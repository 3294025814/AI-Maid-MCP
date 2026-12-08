package com.aerin.maidmcp;

import com.github.tartaricacid.touhoulittlemaid.api.task.IMaidTask;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.github.tartaricacid.touhoulittlemaid.entity.task.TaskManager;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.BushBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.items.IItemHandler;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 清地任务。两种执行器：
 * fast：服务端直接 destroyBlock，1 tick 一个，适合大面积快速清场。
 * maid：女仆寻路到方块旁，按硬度/工具计时，挥手并消耗耐久，适合和玩家一起慢慢干。
 */
public final class ClearAreaTask {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final String SAVE_FILE = "maidmcp_task.json";
    private static final String QUEUE_FILE = "maidmcp_queue.json";
    private static Job current;
    private static List<Job> currentJobs = new ArrayList<>();
    private static TaskSpec currentSpec;
    private static SavedTask pendingTask;
    private static MinecraftServer pendingServer;
    private static int saveCooldown;
    private static int pendingRetryCooldown;
    private static final List<QueuedTask> queuedTasks = new ArrayList<>();
    private static boolean queuePaused;
    private static int queueRetryCooldown;
    private static String queueMessage = "";

    private ClearAreaTask() {
    }

    public static String start(JsonObject args, ServerPlayer player) {
        if (hasActiveTask()) {
            throw new IllegalStateException("已有任务 " + activeTaskId() + "：" + activeTaskStatus());
        }
        pendingTask = null;

        ServerLevel level = (ServerLevel) player.level();
        int centerX = intArg(args, "centerX", player.blockPosition().getX());
        int centerZ = intArg(args, "centerZ", player.blockPosition().getZ());
        int sizeX = Math.max(1, Math.min(64, intArg(args, "sizeX", 13)));
        int sizeZ = Math.max(1, Math.min(64, intArg(args, "sizeZ", 13)));
        String mode = stringArg(args, "mode", "fast");
        if (!"fast".equals(mode) && !"maid".equals(mode)) {
            throw new IllegalStateException("mode 只能是 fast 或 maid");
        }
        String toolPolicy = stringArg(args, "toolPolicy", "generate");
        if (!"generate".equals(toolPolicy) && !"borrow".equals(toolPolicy)) {
            throw new IllegalStateException("toolPolicy 只能是 generate 或 borrow");
        }
        int maxMaids = Math.max(1, Math.min(4, intArg(args, "maxMaids", 1)));

        int minX = centerX - sizeX / 2;
        int minZ = centerZ - sizeZ / 2;
        int minBuild = level.getMinBuildHeight();
        int maxBuild = level.getMaxBuildHeight() - 1;

        int[][] ground = new int[sizeX][sizeZ];
        for (int[] row : ground) Arrays.fill(row, Integer.MIN_VALUE);

        int minGround = Integer.MAX_VALUE;
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        for (int xi = 0; xi < sizeX; xi++) {
            int x = minX + xi;
            for (int zi = 0; zi < sizeZ; zi++) {
                int z = minZ + zi;
                int groundY = findGround(level, x, z, minBuild, maxBuild, cursor);
                if (groundY == Integer.MIN_VALUE) continue;
                ground[xi][zi] = groundY;
                minGround = Math.min(minGround, groundY);
            }
        }
        if (minGround == Integer.MAX_VALUE) {
            throw new IllegalStateException("扫描范围内没有找到地面");
        }

        int targetY = intArg(args, "targetY", minGround);
        targetY = Math.max(minBuild, Math.min(maxBuild, targetY));

        List<EntityMaid> maids = "maid".equals(mode) ? findNearestMaids(player, maxMaids) : List.of();
        if ("maid".equals(mode) && maids.isEmpty()) {
            throw new IllegalStateException("附近 32 格内没有女仆，无法使用 maid 模式");
        }

        TaskSpec spec = new TaskSpec();
        spec.id = "clear-" + UUID.randomUUID().toString().substring(0, 8);
        spec.mode = mode;
        spec.centerX = centerX;
        spec.centerZ = centerZ;
        spec.sizeX = sizeX;
        spec.sizeZ = sizeZ;
        spec.targetY = targetY;
        spec.toolPolicy = toolPolicy;
        spec.maxMaids = maxMaids;
        spec.playerUuid = player.getUUID().toString();

        List<BlockPos> positions = new ArrayList<>();
        int skipped = 0;
        for (int xi = 0; xi < sizeX; xi++) {
            int x = minX + xi;
            for (int zi = 0; zi < sizeZ; zi++) {
                int z = minZ + zi;
                int groundY = ground[xi][zi];
                if (groundY == Integer.MIN_VALUE || groundY <= targetY) continue;
                if (nearEntity(x, z, player) || nearAnyMaid(x, z, maids)) {
                    skipped += groundY - targetY;
                    continue;
                }
                for (int y = groundY; y >= targetY + 1; y--) {
                    cursor.set(x, y, z);
                    BlockState state = level.getBlockState(cursor);
                    if (state.isAir()) continue;
                    if (isProtected(state)) {
                        skipped++;
                        continue;
                    }
                    positions.add(new BlockPos(x, y, z));
                }
            }
        }

        if (positions.size() > 20000) {
            throw new IllegalStateException("待挖方块太多：" + positions.size() + "，请缩小范围");
        }

        List<Job> jobs = new ArrayList<>();
        if ("maid".equals(mode)) {
            Map<EntityMaid, List<BlockPos>> split = assignPositions(positions, maids);
            for (EntityMaid maid : maids) {
                List<BlockPos> assigned = split.getOrDefault(maid, List.of());
                if (assigned.isEmpty()) continue;
                Job job = createMaidJob(spec, level, player, maid, assigned, assigned.size(), false);
                jobs.add(job);
            }
            if (jobs.isEmpty()) {
                Job job = createBaseJob(spec, level, player);
                job.status = "SUCCEEDED";
                job.message = "范围内已经没有需要挖的方块";
                jobs.add(job);
            }
        } else {
            Job job = createBaseJob(spec, level, player);
            job.positions = positions;
            job.total = positions.size();
            job.skipped = skipped;
            job.status = positions.isEmpty() ? "SUCCEEDED" : "RUNNING";
            job.message = positions.isEmpty() ? "范围内已经没有需要挖的方块" : "";
            jobs.add(job);
        }

        currentSpec = spec;
        currentJobs = jobs;
        current = jobs.get(0);
        save();

        int total = aggregateTotal();
        StringBuilder sb = new StringBuilder();
        sb.append("# 清地任务已创建\n");
        sb.append("- 任务 ID：").append(spec.id).append('\n');
        sb.append("- 模式：").append(mode).append('\n');
        sb.append("- 中心：").append(centerX).append(", ").append(centerZ).append('\n');
        sb.append("- 范围：").append(sizeX).append("×").append(sizeZ).append('\n');
        sb.append("- 目标高度：").append(targetY).append('\n');
        sb.append("- 待挖：").append(total).append(" 个方块\n");
        sb.append("- 跳过：").append(aggregateSkipped()).append(" 个受保护/安全区方块\n");
        if ("maid".equals(mode)) {
            sb.append("- 工具策略：").append("generate".equals(toolPolicy) ? "generate（无工具时生成铁质工具）" : "borrow（只借用现有工具）").append('\n');
            sb.append("- 执行女仆：").append(jobs.stream().filter(job -> job.maid != null).count()).append(" 只\n");
            for (Job job : jobs) {
                if (job.maid == null) continue;
                sb.append("  - ").append(job.maid.getName().getString())
                        .append("：").append(job.total).append(" 块，工具 ")
                        .append(job.toolName).append('\n');
            }
        }
        sb.append("- 速度：").append("fast".equals(mode) ? "1 方块/tick" : "按硬度/工具计时").append('\n');
        if (total > 0) {
            sb.append("- 用 get_task_status 查询进度\n");
        }
        return sb.toString();
    }

    private static Job createBaseJob(TaskSpec spec, ServerLevel level, ServerPlayer player) {
        Job job = new Job();
        job.id = spec.id;
        job.level = level;
        job.player = player;
        job.targetY = spec.targetY;
        job.mode = spec.mode;
        job.toolPolicy = spec.toolPolicy;
        job.positions = new ArrayList<>();
        return job;
    }

    private static Job createMaidJob(TaskSpec spec, ServerLevel level, ServerPlayer player,
                                     EntityMaid maid, List<BlockPos> positions, int total, boolean treeMode) {
        Job job = createBaseJob(spec, level, player);
        job.mode = "maid";
        job.maid = maid;
        job.positions = positions;
        job.total = total;
        job.treeMode = treeMode;
        job.status = total == 0 ? "SUCCEEDED" : "RUNNING";
        job.message = total == 0 ? "没有需要处理的方块" : "";
        if (total > 0) {
            job.currentPos = positions.get(0);
            equipBestTool(job, level.getBlockState(positions.get(0)));
            bindClearTask(job, maid);
        }
        return job;
    }

    /** 把女仆临时切到 maidmcp 的清地任务，并记住原来的任务与主人，结束时可还原。 */
    private static void bindClearTask(Job job, EntityMaid maid) {
        IMaidTask clearTask = TaskManager.findTask(MaidTaskClear.UID)
                .orElseThrow(() -> new IllegalStateException("maidmcp:clear_area 任务没有注册成功"));
        ResourceLocation currentTask = maid.getTask().getUid();
        // 如果女仆还残留上一次 maidmcp 任务，不要把“残留任务”当成下次要还原的原任务。
        job.originalTaskUid = currentTask.equals(MaidTaskClear.UID)
                ? TaskManager.getIdleTask().getUid() : currentTask;
        job.originalOwnerUuid = maid.getOwnerUUID();
        maid.setTask(clearTask);
    }

    public static String startTrees(JsonObject args, ServerPlayer player) {
        if (hasActiveTask()) {
            throw new IllegalStateException("已有任务 " + activeTaskId() + "：" + activeTaskStatus());
        }
        pendingTask = null;

        ServerLevel level = (ServerLevel) player.level();
        int centerX = intArg(args, "centerX", player.blockPosition().getX());
        int centerZ = intArg(args, "centerZ", player.blockPosition().getZ());
        int radius = Math.max(2, Math.min(32, intArg(args, "radius", 16)));
        int maxTrees = Math.max(1, Math.min(10, intArg(args, "maxTrees", 3)));
        String toolPolicy = stringArg(args, "toolPolicy", "generate");
        if (!"generate".equals(toolPolicy) && !"borrow".equals(toolPolicy)) {
            throw new IllegalStateException("toolPolicy 只能是 generate 或 borrow");
        }
        int maxMaids = Math.max(1, Math.min(4, intArg(args, "maxMaids", 1)));
        boolean replant = boolArg(args, "replant", true);
        boolean clearLeaves = boolArg(args, "clearLeaves", true);
        boolean storeToChest = boolArg(args, "storeToChest", false);

        List<EntityMaid> maids = findNearestMaids(player, maxMaids);
        if (maids.isEmpty()) throw new IllegalStateException("附近 32 格内没有女仆，无法砍树");

        BlockPos center = new BlockPos(centerX, player.blockPosition().getY(), centerZ);
        // 多取一些候选，过滤掉够不到的树后再截到 maxTrees，避免最近的一棵被埋住就误判“没有树”。
        List<TreeInfo> trees = new ArrayList<>(findTrees(level, center, radius, 20, player, null));
        trees.removeIf(tree -> maids.stream().anyMatch(maid ->
                maid.blockPosition().distSqr(tree.base) <= 9.0D));
        // 过滤掉树根被地形埋住、女仆没有任何落脚点的树，避免任务选中后直接跳过。
        trees.removeIf(tree -> findReachPos(level, tree.base) == null);
        if (trees.size() > maxTrees) trees = new ArrayList<>(trees.subList(0, maxTrees));
        if (trees.isEmpty()) throw new IllegalStateException("附近没有找到可砍的树（树根可能被埋住或女仆够不到）");

        TaskSpec spec = new TaskSpec();
        spec.id = "trees-" + UUID.randomUUID().toString().substring(0, 8);
        spec.mode = "trees";
        spec.treeMode = true;
        spec.centerX = centerX;
        spec.centerZ = centerZ;
        spec.radius = radius;
        spec.maxTrees = maxTrees;
        spec.toolPolicy = toolPolicy;
        spec.maxMaids = maxMaids;
        spec.replant = replant;
        spec.clearLeaves = clearLeaves;
        spec.storeToChest = storeToChest;
        spec.playerUuid = player.getUUID().toString();

        Map<EntityMaid, List<TreeInfo>> split = assignTrees(trees, maids);
        List<Job> jobs = new ArrayList<>();
        for (EntityMaid maid : maids) {
            List<TreeInfo> assigned = split.getOrDefault(maid, List.of());
            if (assigned.isEmpty()) continue;
            List<BlockPos> bases = new ArrayList<>();
            int logs = 0;
            for (TreeInfo tree : assigned) {
                bases.add(tree.base);
                logs += tree.size;
            }
            Job job = createMaidJob(spec, level, player, maid, bases, logs, true);
            job.skipped = 0;
            job.replant = replant;
            job.clearLeaves = clearLeaves;
            jobs.add(job);
        }
        if (jobs.isEmpty()) throw new IllegalStateException("没有可分配的树");

        currentSpec = spec;
        currentJobs = jobs;
        current = jobs.get(0);
        save();

        int totalLogs = jobs.stream().mapToInt(job -> job.total).sum();
        StringBuilder sb = new StringBuilder();
        sb.append("# 砍树任务已创建\n");
        sb.append("- 任务 ID：").append(spec.id).append('\n');
        sb.append("- 中心：").append(centerX).append(", ").append(centerZ).append('\n');
        sb.append("- 半径：").append(radius).append(" 格\n");
        sb.append("- 找到树木：").append(trees.size()).append(" 棵\n");
        sb.append("- 原木总数：").append(totalLogs).append(" 个\n");
        sb.append("- 工具策略：").append("generate".equals(toolPolicy) ? "generate（无工具时生成铁质工具）" : "borrow（只借用现有工具）").append('\n');
        sb.append("- 执行女仆：").append(jobs.size()).append(" 只\n");
        for (Job job : jobs) {
            sb.append("  - ").append(job.maid.getName().getString())
                    .append("：").append(job.positions.size()).append(" 棵，")
                    .append(job.total).append(" 个原木，工具 ").append(job.toolName).append('\n');
        }
        sb.append("- 用 get_task_status 查询进度\n");
        return sb.toString();
    }

    public static String startFill(JsonObject args, ServerPlayer player) {
        if (hasActiveTask()) {
            throw new IllegalStateException("已有任务 " + activeTaskId() + "：" + activeTaskStatus());
        }
        pendingTask = null;

        ServerLevel level = (ServerLevel) player.level();
        int centerX = intArg(args, "centerX", player.blockPosition().getX());
        int centerZ = intArg(args, "centerZ", player.blockPosition().getZ());
        int sizeX = Math.max(1, Math.min(64, intArg(args, "sizeX", 13)));
        int sizeZ = Math.max(1, Math.min(64, intArg(args, "sizeZ", 13)));
        int targetY = intArg(args, "targetY", player.blockPosition().getY());
        int minBuild = level.getMinBuildHeight();
        int maxBuild = level.getMaxBuildHeight() - 1;
        targetY = Math.max(minBuild, Math.min(maxBuild, targetY));

        String blockId = stringArg(args, "block", "minecraft:dirt");
        Block fillBlock = BuiltInRegistries.BLOCK.get(new ResourceLocation(blockId));
        if (fillBlock == Blocks.AIR) {
            throw new IllegalStateException("找不到填方方块：" + blockId);
        }
        BlockState fillState = fillBlock.defaultBlockState();

        EntityMaid guardMaid = findNearestMaid(player);
        int minX = centerX - sizeX / 2;
        int minZ = centerZ - sizeZ / 2;
        List<BlockPos> positions = new ArrayList<>();
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        int skipped = 0;
        for (int xi = 0; xi < sizeX; xi++) {
            int x = minX + xi;
            for (int zi = 0; zi < sizeZ; zi++) {
                int z = minZ + zi;
                if (nearEntity(x, z, player) || nearEntity(x, z, guardMaid)) {
                    skipped++;
                    continue;
                }
                int groundY = findGround(level, x, z, minBuild, maxBuild, cursor);
                if (groundY == Integer.MIN_VALUE) continue;
                for (int y = groundY + 1; y <= targetY; y++) {
                    positions.add(new BlockPos(x, y, z));
                }
            }
        }

        if (positions.isEmpty()) {
            throw new IllegalStateException("目标高度 " + targetY + " 不低于范围内地面，没有需要填的方块；如果是要削平，请用 clear_area");
        }

        TaskSpec spec = new TaskSpec();
        spec.id = "fill-" + UUID.randomUUID().toString().substring(0, 8);
        spec.mode = "fill";
        spec.centerX = centerX;
        spec.centerZ = centerZ;
        spec.sizeX = sizeX;
        spec.sizeZ = sizeZ;
        spec.targetY = targetY;
        spec.fillBlock = blockId;
        spec.playerUuid = player.getUUID().toString();

        Job job = createBaseJob(spec, level, player);
        job.mode = "fill";
        job.fillState = fillState;
        job.positions = positions;
        job.total = positions.size();
        job.skipped = skipped;
        job.status = "RUNNING";
        currentSpec = spec;
        currentJobs = List.of(job);
        current = job;
        save();

        StringBuilder sb = new StringBuilder();
        sb.append("# 填方任务已创建\n");
        sb.append("- 任务 ID：").append(job.id).append('\n');
        sb.append("- 中心：").append(centerX).append(", ").append(centerZ).append('\n');
        sb.append("- 范围：").append(sizeX).append("×").append(sizeZ).append('\n');
        sb.append("- 目标高度：").append(targetY).append('\n');
        sb.append("- 填方方块：").append(blockId).append('\n');
        sb.append("- 需要填：").append(job.total).append(" 个方块\n");
        sb.append("- 安全跳过：").append(skipped).append(" 列（玩家/女仆脚下 3×3）\n");
        sb.append("- 用 get_task_status 查询进度\n");
        return sb.toString();
    }

    public static String startLevel(JsonObject args, ServerPlayer player) {
        if (hasActiveTask()) {
            throw new IllegalStateException("已有任务 " + activeTaskId() + "：" + activeTaskStatus());
        }
        pendingTask = null;

        ServerLevel level = (ServerLevel) player.level();
        int centerX = intArg(args, "centerX", player.blockPosition().getX());
        int centerZ = intArg(args, "centerZ", player.blockPosition().getZ());
        int sizeX = Math.max(3, Math.min(32, intArg(args, "sizeX", 9)));
        int sizeZ = Math.max(3, Math.min(32, intArg(args, "sizeZ", 9)));
        int minBuild = level.getMinBuildHeight();
        int maxBuild = level.getMaxBuildHeight() - 1;

        String blockId = stringArg(args, "block", "minecraft:dirt");
        Block fillBlock = BuiltInRegistries.BLOCK.get(new ResourceLocation(blockId));
        if (fillBlock == Blocks.AIR) {
            throw new IllegalStateException("找不到填充方块：" + blockId);
        }
        Item fillItem = Item.BY_BLOCK.get(fillBlock);
        if (fillItem == null || fillItem == Items.AIR) {
            throw new IllegalStateException("填充方块没有对应物品，不能消耗材料：" + blockId);
        }
        BlockState fillState = fillBlock.defaultBlockState();

        int minX = centerX - sizeX / 2;
        int minZ = centerZ - sizeZ / 2;
        List<Integer> heights = new ArrayList<>();
        int[][] ground = new int[sizeX][sizeZ];
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        for (int xi = 0; xi < sizeX; xi++) {
            for (int zi = 0; zi < sizeZ; zi++) {
                int groundY = findGround(level, minX + xi, minZ + zi, minBuild, maxBuild, cursor);
                ground[xi][zi] = groundY;
                if (groundY != Integer.MIN_VALUE) heights.add(groundY);
            }
        }
        if (heights.isEmpty()) {
            throw new IllegalStateException("范围内没有找到地面");
        }
        heights.sort(Integer::compareTo);
        int targetY = intArg(args, "targetY", heights.get(heights.size() / 2));
        targetY = Math.max(minBuild, Math.min(maxBuild, targetY));

        List<EntityMaid> maids = findNearestMaids(player, 4);
        List<BlockPos> positions = new ArrayList<>();
        List<BlockState> states = new ArrayList<>();
        List<Item> items = new ArrayList<>();
        List<Boolean> consumes = new ArrayList<>();
        int skipped = 0;
        int fillCount = 0;
        for (int xi = 0; xi < sizeX; xi++) {
            int x = minX + xi;
            for (int zi = 0; zi < sizeZ; zi++) {
                int z = minZ + zi;
                int groundY = ground[xi][zi];
                if (groundY == Integer.MIN_VALUE) continue;
                if (nearEntity(x, z, player) || nearAnyMaid(x, z, maids)) {
                    skipped++;
                    continue;
                }
                if (groundY > targetY) {
                    for (int y = groundY; y >= targetY + 1; y--) {
                        positions.add(new BlockPos(x, y, z));
                        states.add(Blocks.AIR.defaultBlockState());
                        items.add(null);
                        consumes.add(false);
                    }
                } else if (groundY < targetY) {
                    for (int y = groundY + 1; y <= targetY; y++) {
                        positions.add(new BlockPos(x, y, z));
                        states.add(fillState);
                        items.add(fillItem);
                        consumes.add(true);
                        fillCount++;
                    }
                }
            }
        }
        if (positions.isEmpty()) {
            throw new IllegalStateException("目标高度已经和地面一致，没有需要整平的方块");
        }

        List<MaterialSlot> slots = List.of();
        if (fillCount > 0) {
            slots = collectShelterSources(level, player, maids, "auto", centerX, centerZ, targetY, 24);
            int available = 0;
            for (MaterialSlot slot : slots) {
                if (slot.item == fillItem) available += slot.count();
            }
            if (available < fillCount) {
                throw new IllegalStateException("填方材料不足：需要 " + fillCount + " 个 "
                        + new ItemStack(fillItem).getHoverName().getString() + "，附近箱子和背包只有 " + available);
            }
        }

        TaskSpec spec = new TaskSpec();
        spec.id = "level-" + UUID.randomUUID().toString().substring(0, 8);
        spec.mode = "level";
        spec.centerX = centerX;
        spec.centerZ = centerZ;
        spec.sizeX = sizeX;
        spec.sizeZ = sizeZ;
        spec.targetY = targetY;
        spec.fillBlock = blockId;
        spec.maxMaids = 1;
        spec.playerUuid = player.getUUID().toString();

        Job job = createBaseJob(spec, level, player);
        job.mode = "level";
        job.positions = positions;
        job.buildStates = states;
        job.buildItems = items;
        job.buildConsumes = consumes;
        job.materialSlots = slots;
        job.consumeMaterials = fillCount > 0;
        job.total = positions.size();
        job.skipped = skipped;
        job.status = "RUNNING";
        currentSpec = spec;
        currentJobs = List.of(job);
        current = job;
        save();

        StringBuilder sb = new StringBuilder();
        sb.append("# 整平任务已创建\n");
        sb.append("- 任务 ID：").append(job.id).append('\n');
        sb.append("- 中心：").append(centerX).append(", ").append(centerZ).append('\n');
        sb.append("- 范围：").append(sizeX).append("×").append(sizeZ).append('\n');
        sb.append("- 目标高度：").append(targetY).append('\n');
        sb.append("- 填充方块：").append(blockId).append('\n');
        sb.append("- 需要处理：").append(job.total).append(" 个方块（填 ").append(fillCount)
                .append("，挖 ").append(job.total - fillCount).append("）\n");
        sb.append("- 安全跳过：").append(skipped).append(" 列（玩家/女仆脚下 3×3）\n");
        sb.append("- 填方材料会从箱子/背包扣除，不够会暂停\n");
        return sb.toString();
    }

    public static String startBuild(JsonObject args, ServerPlayer player) {
        if (hasActiveTask()) {
            throw new IllegalStateException("已有任务 " + activeTaskId() + "：" + activeTaskStatus());
        }
        pendingTask = null;

        ServerLevel level = (ServerLevel) player.level();
        int centerX = intArg(args, "centerX", player.blockPosition().getX());
        int centerZ = intArg(args, "centerZ", player.blockPosition().getZ());
        int size = Math.max(4, Math.min(13, intArg(args, "size", 6)));
        String buildMode = stringArg(args, "mode", "fast");
        if (!"fast".equals(buildMode) && !"maid".equals(buildMode)) {
            throw new IllegalStateException("mode 只能是 fast 或 maid");
        }
        int maxMaids = Math.max(1, Math.min(4, intArg(args, "maxMaids", 1)));
        int minBuild = level.getMinBuildHeight();
        int maxBuild = level.getMaxBuildHeight() - 1;
        int baseY = intArg(args, "baseY", Integer.MIN_VALUE);
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        if (baseY == Integer.MIN_VALUE) {
            baseY = findGround(level, centerX, centerZ, minBuild, maxBuild, cursor);
            if (baseY == Integer.MIN_VALUE) {
                throw new IllegalStateException("建房中心没有可站立的地面");
            }
        }
        baseY = Math.max(minBuild, Math.min(maxBuild - 5, baseY));

        int minX = centerX - size / 2;
        int maxX = minX + size - 1;
        int minZ = centerZ - size / 2;
        int maxZ = minZ + size - 1;
        int doorX = minX + size / 2;

        List<EntityMaid> nearbyMaids = findNearestMaids(player, 4);
        for (int x = minX - 1; x <= maxX + 1; x++) {
            for (int z = minZ - 1; z <= maxZ + 1; z++) {
                if (nearEntity(x, z, player)) {
                    throw new IllegalStateException("玩家站在建房范围内，请先走开");
                }
                if (nearAnyMaid(x, z, nearbyMaids)) {
                    throw new IllegalStateException("有女仆站在建房范围内，请先让她走开");
                }
            }
        }
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                int groundY = findGround(level, x, z, minBuild, maxBuild, cursor);
                if (groundY == Integer.MIN_VALUE) {
                    throw new IllegalStateException("建房范围内有空洞：" + x + "," + z);
                }
                if (Math.abs(groundY - baseY) > 1) {
                    throw new IllegalStateException("建房范围内地面不平（" + x + "," + z + " 高 " + groundY
                            + "，基准 " + baseY + "），请先 clear_area 削平");
                }
            }
        }

        BlockState doorLower = Blocks.OAK_DOOR.defaultBlockState()
                .setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.SOUTH)
                .setValue(BlockStateProperties.DOUBLE_BLOCK_HALF, DoubleBlockHalf.LOWER);
        BlockState doorUpper = doorLower.setValue(BlockStateProperties.DOUBLE_BLOCK_HALF, DoubleBlockHalf.UPPER);

        List<BuildColumn> columns = new ArrayList<>();
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                BuildColumn column = new BuildColumn();
                column.add(x, baseY, z, Blocks.STONE_BRICKS.defaultBlockState());

                boolean perimeter = x == minX || x == maxX || z == minZ || z == maxZ;
                if (perimeter) {
                    boolean corner = (x == minX || x == maxX) && (z == minZ || z == maxZ);
                    for (int y = baseY + 1; y <= baseY + 3; y++) {
                        if (z == maxZ && x == doorX && (y == baseY + 1 || y == baseY + 2)) {
                            column.add(x, y, z, y == baseY + 1 ? doorLower : doorUpper,
                                    Items.OAK_DOOR, y == baseY + 1);
                            continue;
                        }
                        BlockState wall = corner ? Blocks.OAK_LOG.defaultBlockState()
                                : Blocks.OAK_PLANKS.defaultBlockState();
                        if (y == baseY + 2 && isHouseWindow(x, z, minX, maxX, minZ, maxZ, doorX)) {
                            wall = Blocks.GLASS.defaultBlockState();
                        }
                        column.add(x, y, z, wall);
                    }
                }

                column.add(x, baseY + 4, z, Blocks.DARK_OAK_PLANKS.defaultBlockState());
                columns.add(column);
            }
        }
        if (!nearEntity(doorX, maxZ + 1, player) && !nearAnyMaid(doorX, maxZ + 1, nearbyMaids)) {
            BuildColumn stoop = new BuildColumn();
            stoop.add(doorX, baseY, maxZ + 1, Blocks.STONE_BRICKS.defaultBlockState());
            columns.add(stoop);
        }

        List<MaterialSlot> slots = collectShelterSources(level, player, nearbyMaids, "auto",
                centerX, centerZ, baseY, 24, true);
        Map<Item, Integer> needed = new LinkedHashMap<>();
        for (BuildColumn column : columns) {
            for (int i = 0; i < column.items.size(); i++) {
                if (!column.consumes.get(i)) continue;
                Item item = column.items.get(i);
                if (item != null) needed.merge(item, 1, Integer::sum);
            }
        }
        Map<Item, Integer> missing = new LinkedHashMap<>();
        for (Map.Entry<Item, Integer> entry : needed.entrySet()) {
            int have = 0;
            for (MaterialSlot slot : slots) {
                if (slot.item == entry.getKey()) have += slot.count();
            }
            if (have < entry.getValue()) missing.put(entry.getKey(), entry.getValue() - have);
        }
        if (!missing.isEmpty()) {
            StringBuilder msg = new StringBuilder("建房材料不足：");
            int shown = 0;
            for (Map.Entry<Item, Integer> entry : missing.entrySet()) {
                if (shown++ > 0) msg.append("、");
                msg.append(new ItemStack(entry.getKey()).getHoverName().getString())
                        .append(" 缺 ").append(entry.getValue());
            }
            msg.append("。请补到箱子或背包后再建，或改用 build_shelter");
            throw new IllegalStateException(msg.toString());
        }

        TaskSpec spec = new TaskSpec();
        spec.id = "build-" + UUID.randomUUID().toString().substring(0, 8);
        spec.mode = "maid".equals(buildMode) ? "buildMaid" : "build";
        spec.centerX = centerX;
        spec.centerZ = centerZ;
        spec.sizeX = size;
        spec.sizeZ = size;
        spec.targetY = baseY;
        spec.maxMaids = maxMaids;
        spec.playerUuid = player.getUUID().toString();

        List<Job> jobs = new ArrayList<>();
        if ("maid".equals(buildMode)) {
            List<EntityMaid> maids = findNearestMaids(player, maxMaids);
            if (maids.isEmpty()) {
                throw new IllegalStateException("附近 32 格内没有女仆，无法使用 maid 模式");
            }
            int anchorGround = findGround(level, doorX, maxZ + 2, minBuild, maxBuild, cursor);
            int anchorY = anchorGround == Integer.MIN_VALUE ? baseY : anchorGround + 1;
            Map<EntityMaid, List<BuildColumn>> split = assignColumns(columns, maids);
            for (EntityMaid maid : maids) {
                List<BuildColumn> assigned = split.getOrDefault(maid, List.of());
                if (assigned.isEmpty()) continue;
                List<BlockPos> positions = new ArrayList<>();
                List<BlockState> states = new ArrayList<>();
                List<Item> items = new ArrayList<>();
                List<Boolean> consumes = new ArrayList<>();
                flattenColumns(assigned, positions, states, items, consumes);

                Job job = createBaseJob(spec, level, player);
                job.mode = "buildMaid";
                job.maid = maid;
                job.positions = positions;
                job.buildStates = states;
                job.buildItems = items;
                job.buildConsumes = consumes;
                job.materialSlots = slots;
                job.consumeMaterials = true;
                job.total = positions.size();
                job.status = "RUNNING";
                job.currentPos = positions.isEmpty() ? null : positions.get(0);
                job.buildAnchor = new BlockPos(doorX, anchorY, maxZ + 2);
                prepareBuildAnchors(job, minX, maxX, minZ, maxZ, baseY);
                IMaidTask buildTask = TaskManager.findTask(MaidTaskClear.UID)
                        .orElseThrow(() -> new IllegalStateException("maidmcp:clear_area 任务没有注册成功"));
                job.originalTaskUid = maid.getTask().getUid();
                job.originalOwnerUuid = maid.getOwnerUUID();
                maid.setTask(buildTask);
                jobs.add(job);
            }
        } else {
            List<BlockPos> positions = new ArrayList<>();
            List<BlockState> states = new ArrayList<>();
            List<Item> items = new ArrayList<>();
            List<Boolean> consumes = new ArrayList<>();
            flattenColumns(columns, positions, states, items, consumes);
            Job job = createBaseJob(spec, level, player);
            job.mode = "build";
            job.positions = positions;
            job.buildStates = states;
            job.buildItems = items;
            job.buildConsumes = consumes;
            job.materialSlots = slots;
            job.consumeMaterials = true;
            job.total = positions.size();
            job.status = "RUNNING";
            jobs.add(job);
        }

        currentSpec = spec;
        currentJobs = jobs;
        current = jobs.get(0);
        save();

        StringBuilder sb = new StringBuilder();
        sb.append("# 建房任务已创建\n");
        sb.append("- 任务 ID：").append(spec.id).append('\n');
        sb.append("- 模式：").append(buildMode).append('\n');
        sb.append("- 中心：").append(centerX).append(", ").append(centerZ).append('\n');
        sb.append("- 外形：").append(size).append("×").append(size).append("（外框），墙高 3，平顶\n");
        sb.append("- 地面高度：").append(baseY).append('\n');
        sb.append("- 需要放置：").append(aggregateTotal()).append(" 个方块\n");
        sb.append("- 实际扣料：共 ").append(needed.values().stream().mapToInt(Integer::intValue).sum()).append(" 个");
        for (Map.Entry<Item, Integer> entry : needed.entrySet()) {
            sb.append("，").append(new ItemStack(entry.getKey()).getHoverName().getString())
                    .append("×").append(entry.getValue());
        }
        sb.append('\n');
        if ("maid".equals(buildMode)) {
            sb.append("- 执行女仆：").append(jobs.size()).append(" 只\n");
            for (Job job : jobs) {
                sb.append("  - ").append(job.maid.getName().getString())
                        .append("：").append(job.total).append(" 块\n");
            }
        }
        sb.append("- 用 get_task_status 查询进度\n");
        return sb.toString();
    }

    private static Map<Item, Integer> autoLevelShelterGround(ServerLevel level, int minX, int maxX, int minZ, int maxZ,
                                                             int baseY, int minBuild, int maxBuild,
                                                             BlockPos.MutableBlockPos cursor, List<MaterialSlot> slots) {
        int fillNeeded = 0;
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                int groundY = findGround(level, x, z, minBuild, maxBuild, cursor);
                if (groundY == Integer.MIN_VALUE) {
                    throw new IllegalStateException("自动整平失败：范围有空洞 " + x + "," + z);
                }
                if (groundY < baseY) fillNeeded += baseY - groundY;
            }
        }
        int available = 0;
        for (MaterialSlot slot : slots) {
            if (!isFillerItem(level, cursor, slot.item)) continue;
            available += slot.count();
        }
        if (available < fillNeeded) {
            throw new IllegalStateException("自动整平需要 " + fillNeeded + " 个填方方块（泥土/圆石等），背包和附近箱子只有 "
                    + available + " 个；请补料，或者把 autoLevel 设为 false 自己先 level_area");
        }
        Map<Item, Integer> used = new LinkedHashMap<>();
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                int groundY = findGround(level, x, z, minBuild, maxBuild, cursor);
                if (groundY > baseY) {
                    for (int y = groundY; y > baseY; y--) {
                        cursor.set(x, y, z);
                        BlockState state = level.getBlockState(cursor);
                        if (state.isAir()) continue;
                        if (isContainerBlock(state)) {
                            throw new IllegalStateException("自动整平会挖到箱子/桶：" + x + "," + y + "," + z
                                    + "，请先挪走");
                        }
                        level.destroyBlock(cursor.immutable(), false);
                    }
                } else if (groundY < baseY) {
                    for (int y = groundY + 1; y <= baseY; y++) {
                        cursor.set(x, y, z);
                        if (isContainerBlock(level.getBlockState(cursor))) {
                            throw new IllegalStateException("自动整平会埋住箱子/桶：" + x + "," + y + "," + z);
                        }
                        MaterialSlot slot = takeFiller(level, cursor, slots);
                        if (slot == null) {
                            throw new IllegalStateException("自动整平材料在整平途中用完了：" + x + "," + z);
                        }
                        used.merge(slot.item, 1, Integer::sum);
                        level.setBlockAndUpdate(cursor.immutable(),
                                ((BlockItem) slot.item).getBlock().defaultBlockState());
                    }
                }
                for (int y = baseY + 1; y <= Math.min(maxBuild, baseY + 4); y++) {
                    cursor.set(x, y, z);
                    BlockState state = level.getBlockState(cursor);
                    if (state.isAir()) continue;
                    if (isContainerBlock(state)) {
                        throw new IllegalStateException("自动整平会破坏箱子/桶：" + x + "," + y + "," + z
                                + "，请先挪走");
                    }
                    level.destroyBlock(cursor.immutable(), false);
                }
            }
        }
        return used;
    }

    private static boolean isFillerItem(ServerLevel level, BlockPos pos, Item item) {
        if (!(item instanceof BlockItem blockItem)) return false;
        Block block = blockItem.getBlock();
        if (block instanceof DoorBlock || block == Blocks.GLASS || block == Blocks.CRAFTING_TABLE) return false;
        if (block instanceof FallingBlock || block instanceof BushBlock || block instanceof SnowLayerBlock) return false;
        BlockState state = block.defaultBlockState();
        if (isLeaves(state) || state.hasBlockEntity()) return false;
        return state.isCollisionShapeFullBlock(level, pos);
    }

    private static MaterialSlot takeFiller(ServerLevel level, BlockPos pos, List<MaterialSlot> slots) {
        MaterialSlot fallback = null;
        for (MaterialSlot slot : slots) {
            if (slot.count() <= 0) continue;
            if (!isFillerItem(level, pos, slot.item)) continue;
            Block block = ((BlockItem) slot.item).getBlock();
            if (isDirtBlock(block)) {
                if (slot.consume()) return slot;
            } else if (fallback == null) {
                fallback = slot;
            }
        }
        if (fallback != null && fallback.consume()) return fallback;
        return null;
    }

    public static String startShelter(JsonObject args, ServerPlayer player) {
        if (hasActiveTask()) {
            throw new IllegalStateException("已有任务 " + activeTaskId() + "：" + activeTaskStatus());
        }
        pendingTask = null;

        ServerLevel level = (ServerLevel) player.level();
        int centerX = intArg(args, "centerX", player.blockPosition().getX());
        int centerZ = intArg(args, "centerZ", player.blockPosition().getZ());
        int size = Math.max(3, Math.min(11, intArg(args, "size", 5)));
        String buildMode = stringArg(args, "mode", "maid");
        if (!"fast".equals(buildMode) && !"maid".equals(buildMode)) {
            throw new IllegalStateException("mode 只能是 fast 或 maid");
        }
        String materialSource = stringArg(args, "materialSource", "auto");
        if (!"auto".equals(materialSource) && !"chest".equals(materialSource)
                && !"player".equals(materialSource) && !"maid".equals(materialSource)) {
            throw new IllegalStateException("materialSource 只能是 auto / chest / player / maid");
        }
        String tierArg = stringArg(args, "tier", "auto");
        if (!"auto".equals(tierArg) && !"hut".equals(tierArg) && !"wood".equals(tierArg)
                && !"stone".equals(tierArg) && !"glass".equals(tierArg)) {
            throw new IllegalStateException("tier 只能是 auto / hut / wood / stone / glass");
        }
        int maxMaids = Math.max(1, Math.min(4, intArg(args, "maxMaids", 2)));
        boolean autoLevel = boolArg(args, "autoLevel", true);
        int minBuild = level.getMinBuildHeight();
        int maxBuild = level.getMaxBuildHeight() - 1;
        int baseY = intArg(args, "baseY", Integer.MIN_VALUE);
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        if (baseY == Integer.MIN_VALUE) {
            baseY = findGround(level, centerX, centerZ, minBuild, maxBuild, cursor);
            if (baseY == Integer.MIN_VALUE) {
                throw new IllegalStateException("庇护所中心没有可站立的地面");
            }
        }
        baseY = Math.max(minBuild, Math.min(maxBuild - 3, baseY));

        int minX = centerX - size / 2;
        int maxX = minX + size - 1;
        int minZ = centerZ - size / 2;
        int maxZ = minZ + size - 1;
        int doorX = minX + size / 2;

        List<EntityMaid> nearbyMaids = findNearestMaids(player, 4);
        for (int x = minX - 1; x <= maxX + 1; x++) {
            for (int z = minZ - 1; z <= maxZ + 1; z++) {
                if (nearEntity(x, z, player)) {
                    throw new IllegalStateException("玩家站在建房范围内，请先走开");
                }
                if (nearAnyMaid(x, z, nearbyMaids)) {
                    throw new IllegalStateException("有女仆站在建房范围内，请先让她走开");
                }
                for (int y = baseY; y <= baseY + 3; y++) {
                    cursor.set(x, y, z);
                    if (isContainerBlock(level.getBlockState(cursor))) {
                        throw new IllegalStateException("箱子/桶在庇护所范围内：" + x + "," + y + "," + z
                                + "，请先把容器挪到屋外");
                    }
                }
            }
        }
        List<MaterialSlot> slots = collectShelterSources(level, player, nearbyMaids, materialSource,
                centerX, centerZ, baseY, 24, true);
        Map<Item, Integer> levelUsed = new LinkedHashMap<>();
        if (autoLevel) {
            levelUsed.putAll(autoLevelShelterGround(level, minX, maxX, minZ, maxZ, baseY, minBuild, maxBuild,
                    cursor, slots));
        }
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                int groundY = findGround(level, x, z, minBuild, maxBuild, cursor);
                if (groundY == Integer.MIN_VALUE) {
                    throw new IllegalStateException("庇护所范围内有空洞：" + x + "," + z);
                }
                if (Math.abs(groundY - baseY) > 1) {
                    throw new IllegalStateException("庇护所范围内地面不平（" + x + "," + z + " 高 " + groundY
                            + "，基准 " + baseY + "），请先 level_area 或 clear_area 削平");
                }
            }
        }

        Item doorItem = null;
        for (MaterialSlot slot : slots) {
            if (slot.item instanceof BlockItem blockItem && blockItem.getBlock() instanceof DoorBlock) {
                doorItem = slot.item;
                break;
            }
        }

        boolean stoneTier = "stone".equals(tierArg) || "glass".equals(tierArg);
        int woodNeed = woodShelterBlockCount(size);
        boolean woodTier;
        if (stoneTier) {
            woodTier = false;
        } else if ("auto".equals(tierArg)) {
            woodTier = countWood(slots) >= woodNeed;
        } else {
            woodTier = "wood".equals(tierArg);
        }
        Item tableItem = null;
        if (woodTier || stoneTier) {
            for (MaterialSlot slot : slots) {
                if (slot.item == Items.CRAFTING_TABLE) {
                    tableItem = slot.item;
                    break;
                }
            }
        }

        List<ShelterPart> parts = new ArrayList<>();
        if (stoneTier) {
            boolean allGlass = "glass".equals(tierArg);
            Item wallItem = allGlass ? Items.GLASS : Items.STONE_BRICKS;
            BlockState wallState = ((BlockItem) wallItem).getBlock().defaultBlockState();
            BlockState floorState = Blocks.STONE_BRICKS.defaultBlockState();
            BlockState glassState = Blocks.GLASS.defaultBlockState();
            // 南墙正中是门，那一格的窗往旁边挪一格，保证四面都有窗
            int windowNorthX = centerX;
            int windowSouthX = doorX == centerX ? (doorX + 1 <= maxX - 1 ? doorX + 1 : doorX - 1) : centerX;
            // 地板：石砖铺满
            for (int x = minX; x <= maxX; x++) {
                for (int z = minZ; z <= maxZ; z++) {
                    parts.add(new ShelterPart(new BlockPos(x, baseY, z), floorState, Items.STONE_BRICKS, true));
                }
            }
            // 墙：石砖（玻璃房整墙玻璃），上排留玻璃窗
            for (int x = minX; x <= maxX; x++) {
                for (int z = minZ; z <= maxZ; z++) {
                    boolean perimeter = x == minX || x == maxX || z == minZ || z == maxZ;
                    if (!perimeter) continue;
                    if (x == doorX && z == maxZ) {
                        if (doorItem != null) {
                            BlockState lower = ((BlockItem) doorItem).getBlock().defaultBlockState()
                                    .setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.SOUTH)
                                    .setValue(BlockStateProperties.DOUBLE_BLOCK_HALF, DoubleBlockHalf.LOWER);
                            BlockState upper = lower.setValue(BlockStateProperties.DOUBLE_BLOCK_HALF, DoubleBlockHalf.UPPER);
                            parts.add(new ShelterPart(new BlockPos(x, baseY + 1, z), lower, doorItem, true));
                            parts.add(new ShelterPart(new BlockPos(x, baseY + 2, z), upper, doorItem, false));
                        }
                        continue;
                    }
                    for (int y = baseY + 1; y <= baseY + 2; y++) {
                        boolean windowSpot = !allGlass && y == baseY + 2
                                && ((x == windowNorthX && z == minZ)
                                || (x == windowSouthX && z == maxZ)
                                || (z == centerZ && (x == minX || x == maxX)));
                        if (windowSpot) {
                            parts.add(new ShelterPart(new BlockPos(x, y, z), glassState, Items.GLASS, true));
                        } else {
                            parts.add(new ShelterPart(new BlockPos(x, y, z), wallState, wallItem, true));
                        }
                    }
                }
            }
            // 平顶
            for (int x = minX; x <= maxX; x++) {
                for (int z = minZ; z <= maxZ; z++) {
                    parts.add(new ShelterPart(new BlockPos(x, baseY + 3, z),
                            allGlass ? glassState : wallState, allGlass ? Items.GLASS : wallItem, true));
                }
            }
            // 屋檐：平顶外沿再铺一圈
            if (!allGlass) {
                for (int x = minX - 1; x <= maxX + 1; x++) {
                    for (int z = minZ - 1; z <= maxZ + 1; z++) {
                        boolean edge = x == minX - 1 || x == maxX + 1 || z == minZ - 1 || z == maxZ + 1;
                        if (!edge) continue;
                        parts.add(new ShelterPart(new BlockPos(x, baseY + 3, z), wallState, wallItem, true));
                    }
                }
            }
            // 屋脊：屋顶正中一排抬高
            if (size >= 5) {
                for (int x = minX; x <= maxX; x++) {
                    parts.add(new ShelterPart(new BlockPos(x, baseY + 4, centerZ),
                            allGlass ? glassState : wallState, allGlass ? Items.GLASS : wallItem, true));
                }
            }
        } else {
            for (int x = minX; x <= maxX; x++) {
                for (int z = minZ; z <= maxZ; z++) {
                    boolean perimeter = x == minX || x == maxX || z == minZ || z == maxZ;
                    if (woodTier) {
                        // 木屋地板整片铺满（含墙脚），避免屋里只有中间一小块地板、四周还是泥地
                        parts.add(new ShelterPart(new BlockPos(x, baseY, z), null, null, true));
                    }
                    if (x == doorX && z == maxZ) {
                        if (doorItem != null) {
                            BlockState lower = ((BlockItem) doorItem).getBlock().defaultBlockState()
                                    .setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.SOUTH)
                                    .setValue(BlockStateProperties.DOUBLE_BLOCK_HALF, DoubleBlockHalf.LOWER);
                            BlockState upper = lower.setValue(BlockStateProperties.DOUBLE_BLOCK_HALF, DoubleBlockHalf.UPPER);
                            parts.add(new ShelterPart(new BlockPos(x, baseY + 1, z), lower, doorItem, true));
                            parts.add(new ShelterPart(new BlockPos(x, baseY + 2, z), upper, doorItem, false));
                        }
                    } else if (perimeter) {
                        for (int y = baseY + 1; y <= baseY + 2; y++) {
                            parts.add(new ShelterPart(new BlockPos(x, y, z), null, null, true));
                        }
                    }
                    parts.add(new ShelterPart(new BlockPos(x, baseY + 3, z), null, null, true));
                }
            }
            if (woodTier) {
                // 屋檐：平顶外沿再铺一圈
                for (int x = minX - 1; x <= maxX + 1; x++) {
                    for (int z = minZ - 1; z <= maxZ + 1; z++) {
                        boolean edge = x == minX - 1 || x == maxX + 1 || z == minZ - 1 || z == maxZ + 1;
                        if (!edge) continue;
                        parts.add(new ShelterPart(new BlockPos(x, baseY + 3, z), null, null, true));
                    }
                }
                // 屋脊：屋顶正中一排抬高
                if (size >= 5) {
                    for (int x = minX; x <= maxX; x++) {
                        parts.add(new ShelterPart(new BlockPos(x, baseY + 4, centerZ), null, null, true));
                    }
                }
            }
        }
        if ((woodTier || stoneTier) && tableItem != null) {
            BlockState tableState = ((BlockItem) tableItem).getBlock().defaultBlockState();
            parts.add(new ShelterPart(new BlockPos(centerX, baseY + 1, centerZ), tableState, tableItem, true));
        }
        // 内饰：四角火把 + 一个箱子（有材料就放）
        Item torchItem = null;
        Item chestItem = null;
        if (woodTier || stoneTier) {
            for (MaterialSlot slot : slots) {
                if (torchItem == null && slot.item == Items.TORCH) torchItem = slot.item;
                if (chestItem == null && slot.item == Items.CHEST) chestItem = slot.item;
            }
        }
        if (torchItem != null && size >= 5) {
            BlockState torchState = Blocks.TORCH.defaultBlockState();
            int[][] corners = {{minX + 1, minZ + 1}, {maxX - 1, minZ + 1}, {minX + 1, maxZ - 1}, {maxX - 1, maxZ - 1}};
            for (int[] c : corners) {
                parts.add(new ShelterPart(new BlockPos(c[0], baseY + 1, c[1]), torchState, torchItem, true));
            }
        }
        if (chestItem != null && size >= 5) {
            int chestX = centerX + 1 <= maxX - 1 ? centerX + 1 : centerX - 1;
            // 放在工作台旁边而不是对角，避免抢掉四角火把的位置
            int chestZ = centerZ;
            BlockState chestState = ((BlockItem) chestItem).getBlock().defaultBlockState()
                    .setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.NORTH);
            parts.add(new ShelterPart(new BlockPos(chestX, baseY + 1, chestZ), chestState, chestItem, true));
        }

        // 石砖/玻璃房：先核对指定材料够不够，缺什么直接报出来。
        if (stoneTier) {
            Map<Item, Integer> need = new LinkedHashMap<>();
            for (ShelterPart part : parts) {
                if (part.item != null && part.consume) need.merge(part.item, 1, Integer::sum);
            }
            Map<Item, Integer> have = new LinkedHashMap<>();
            for (MaterialSlot slot : slots) have.merge(slot.item, slot.count(), Integer::sum);
            for (Map.Entry<Item, Integer> entry : need.entrySet()) {
                int has = have.getOrDefault(entry.getKey(), 0);
                if (has < entry.getValue()) {
                    throw new IllegalStateException(new ItemStack(entry.getKey()).getHoverName().getString()
                            + "不够：需要 " + entry.getValue() + " 个，箱子和背包只有 " + has
                            + " 个。测试期可以用 give_items 直接生成。");
                }
            }
        }

        // 已经放好的同款木方块直接跳过，方便中断后补完同一栋房子，不重复扣材料。
        if (woodTier) {
            List<ShelterPart> missingParts = new ArrayList<>();
            for (ShelterPart part : parts) {
                BlockState existing = level.getBlockState(part.pos);
                if (part.state != null && existing.equals(part.state)) continue;
                if (part.state == null && !existing.isAir()
                        && isWoodMaterial(existing.getBlock().asItem())) continue;
                missingParts.add(part);
            }
            parts = missingParts;
        }

        int normalNeed = 0;
        for (ShelterPart part : parts) {
            if (part.item == null) normalNeed++;
        }
        Map<Item, Integer> counts = new LinkedHashMap<>();
        for (MaterialSlot slot : slots) {
            if (woodTier ? !isWoodMaterial(slot.item) : materialRank(slot.item) >= 9) continue;
            int count = slot.count();
            if (count > 0) counts.merge(slot.item, count, Integer::sum);
        }
        int available = 0;
        for (int count : counts.values()) available += count;
        if (available < normalNeed) {
            if (woodTier) {
                throw new IllegalStateException("木头不够：木屋需要 " + normalNeed + " 个木板/原木，附近箱子和背包只有 "
                        + available + " 个。请多放木板或原木，或改用 tier=hut");
            }
            throw new IllegalStateException("材料不足：需要 " + normalNeed + " 个方块，附近箱子和背包只有 "
                    + available + " 个可用方块。请放木头、圆石或泥土到箱子");
        }

        List<Item> candidates = new ArrayList<>(counts.keySet());
        if (woodTier) {
            candidates.sort((a, b) -> {
                boolean plankA = isPlankMaterial(a);
                boolean plankB = isPlankMaterial(b);
                if (plankA != plankB) return plankA ? -1 : 1;
                int rank = Integer.compare(materialRank(a), materialRank(b));
                if (rank != 0) return rank;
                return Integer.compare(counts.get(b), counts.get(a));
            });
        } else {
            candidates.sort((a, b) -> {
                int rank = Integer.compare(materialRank(a), materialRank(b));
                if (rank != 0) return rank;
                return Integer.compare(counts.get(b), counts.get(a));
            });
        }
        List<Item> allocation = new ArrayList<>();
        Item primary = null;
        for (Item candidate : candidates) {
            if (counts.get(candidate) >= normalNeed) {
                primary = candidate;
                break;
            }
        }
        if (primary != null) {
            for (int i = 0; i < normalNeed; i++) allocation.add(primary);
        } else {
            int remaining = normalNeed;
            for (Item candidate : candidates) {
                if (remaining <= 0) break;
                int take = Math.min(remaining, counts.get(candidate));
                for (int i = 0; i < take; i++) allocation.add(candidate);
                remaining -= take;
            }
            if (remaining > 0) {
                throw new IllegalStateException("材料不足：还缺 " + remaining + " 个方块");
            }
        }

        int allocated = 0;
        for (ShelterPart part : parts) {
            if (part.item != null) continue;
            Item item = allocation.get(allocated++);
            part.item = item;
            part.state = ((BlockItem) item).getBlock().defaultBlockState();
        }

        Map<String, BuildColumn> byColumn = new LinkedHashMap<>();
        for (ShelterPart part : parts) {
            String key = part.pos.getX() + "," + part.pos.getZ();
            BuildColumn column = byColumn.computeIfAbsent(key, ignored -> new BuildColumn());
            column.add(part.pos, part.state, part.item, part.consume);
        }
        List<BuildColumn> columns = new ArrayList<>(byColumn.values());

        TaskSpec spec = new TaskSpec();
        spec.id = "shelter-" + UUID.randomUUID().toString().substring(0, 8);
        spec.mode = "maid".equals(buildMode) ? "shelterMaid" : "shelter";
        spec.centerX = centerX;
        spec.centerZ = centerZ;
        spec.sizeX = size;
        spec.sizeZ = size;
        spec.targetY = baseY;
        spec.maxMaids = maxMaids;
        spec.playerUuid = player.getUUID().toString();

        List<Job> jobs = new ArrayList<>();
        if ("maid".equals(buildMode)) {
            List<EntityMaid> maids = findNearestMaids(player, maxMaids);
            if (maids.isEmpty()) {
                throw new IllegalStateException("附近 32 格内没有女仆，无法使用 maid 模式");
            }
            int anchorGround = findGround(level, doorX, maxZ + 2, minBuild, maxBuild, cursor);
            int anchorY = anchorGround == Integer.MIN_VALUE ? baseY : anchorGround + 1;
            Map<EntityMaid, List<BuildColumn>> split = assignColumns(columns, maids);
            for (EntityMaid maid : maids) {
                List<BuildColumn> assigned = split.getOrDefault(maid, List.of());
                if (assigned.isEmpty()) continue;
                List<BlockPos> positions = new ArrayList<>();
                List<BlockState> states = new ArrayList<>();
                List<Item> items = new ArrayList<>();
                List<Boolean> consumes = new ArrayList<>();
                flattenColumns(assigned, positions, states, items, consumes);

                Job job = createBaseJob(spec, level, player);
                job.mode = "shelterMaid";
                job.maid = maid;
                job.positions = positions;
                job.buildStates = states;
                job.buildItems = items;
                job.buildConsumes = consumes;
                job.materialSlots = slots;
                job.consumeMaterials = true;
                job.total = positions.size();
                job.status = "RUNNING";
                job.currentPos = positions.isEmpty() ? null : positions.get(0);
                job.buildAnchor = new BlockPos(doorX, anchorY, maxZ + 2);
                prepareBuildAnchors(job, minX, maxX, minZ, maxZ, baseY);
                IMaidTask buildTask = TaskManager.findTask(MaidTaskClear.UID)
                        .orElseThrow(() -> new IllegalStateException("maidmcp:clear_area 任务没有注册成功"));
                job.originalTaskUid = maid.getTask().getUid();
                job.originalOwnerUuid = maid.getOwnerUUID();
                maid.setTask(buildTask);
                jobs.add(job);
            }
        } else {
            List<BlockPos> positions = new ArrayList<>();
            List<BlockState> states = new ArrayList<>();
            List<Item> items = new ArrayList<>();
            List<Boolean> consumes = new ArrayList<>();
            flattenColumns(columns, positions, states, items, consumes);
            Job job = createBaseJob(spec, level, player);
            job.mode = "shelter";
            job.positions = positions;
            job.buildStates = states;
            job.buildItems = items;
            job.buildConsumes = consumes;
            job.materialSlots = slots;
            job.consumeMaterials = true;
            job.total = positions.size();
            job.status = "RUNNING";
            jobs.add(job);
        }

        currentSpec = spec;
        currentJobs = jobs;
        current = jobs.get(0);
        save();

        Map<Item, Integer> used = new LinkedHashMap<>();
        for (Item item : allocation) used.merge(item, 1, Integer::sum);
        if ((woodTier || stoneTier) && tableItem != null) used.merge(tableItem, 1, Integer::sum);
        if (stoneTier) {
            for (ShelterPart part : parts) {
                if (part.item != null && part.consume) used.merge(part.item, 1, Integer::sum);
            }
        }
        StringBuilder sb = new StringBuilder();
        sb.append(stoneTier ? ("glass".equals(tierArg) ? "# 玻璃房任务已创建\n" : "# 石砖屋任务已创建\n")
                : woodTier ? "# 木屋任务已创建\n" : "# 简陋庇护所任务已创建\n");
        sb.append("- 任务 ID：").append(spec.id).append('\n');
        sb.append("- 模式：").append(buildMode).append('\n');
        sb.append("- 档位：").append(stoneTier
                ? ("glass".equals(tierArg) ? "glass（玻璃房：石砖地板 + 全玻璃墙/顶）" : "stone（石砖屋：石砖墙、玻璃窗、石砖平顶）")
                : woodTier ? "wood（木板/原木木屋）" : "hut（简陋屋）").append('\n');
        if ("auto".equals(tierArg)) {
            sb.append("- 自动选材：").append(woodTier ? "木头够，建木屋" : "木头不够，建简陋屋").append('\n');
        }
        sb.append("- 中心：").append(centerX).append(", ").append(centerZ).append('\n');
        sb.append("- 外形：").append(size).append("×").append(size)
                .append(stoneTier
                        ? ("glass".equals(tierArg) ? "，石砖地板、玻璃墙、玻璃平顶" : "，石砖地板、石砖墙、4 个玻璃窗、石砖平顶")
                        : woodTier ? "，木地板、木墙、木平顶" : "，墙高 2，平顶，无玻璃").append('\n');
        sb.append("- 地面高度：").append(baseY).append('\n');
        if (autoLevel) {
            if (levelUsed.isEmpty()) {
                sb.append("- 自动整平：地面已经够平，没有补方，未消耗材料\n");
            } else {
                sb.append("- 自动整平：已削/填到基准高度，实扣填方材料");
                for (Map.Entry<Item, Integer> entry : levelUsed.entrySet()) {
                    sb.append(' ').append(new ItemStack(entry.getKey()).getHoverName().getString())
                            .append("×").append(entry.getValue());
                }
                sb.append('\n');
            }
        }
        sb.append("- 材料来源：").append(materialSource).append('\n');
        sb.append("- 门：").append(doorItem == null ? "留 1×2 入口（没有可用门）" : "使用 1 个门物品").append('\n');
        if (woodTier) {
            sb.append("- 工作台：").append(tableItem == null ? "未找到，屋内不放置" : "放置 1 个").append('\n');
        }
        sb.append("- 需要放置：").append(parts.size()).append(" 个方块\n");
        int usedSum = 0;
        for (int v : used.values()) usedSum += v;
        sb.append("- 预计消耗：").append(usedSum).append(" 个方块");
        if (doorItem != null) sb.append(" + 1 个门");
        if (woodTier && tableItem != null) sb.append(" + 1 个工作台");
        sb.append('\n');
        for (Map.Entry<Item, Integer> entry : used.entrySet()) {
            sb.append("  - ").append(new ItemStack(entry.getKey()).getHoverName().getString())
                    .append("：").append(entry.getValue()).append('\n');
        }
        if ("maid".equals(buildMode)) {
            sb.append("- 执行女仆：").append(jobs.size()).append(" 只\n");
            for (Job job : jobs) {
                sb.append("  - ").append(job.maid.getName().getString())
                        .append("：").append(job.total).append(" 块\n");
            }
        }
        sb.append("- 材料不够会暂停，补料后 resume_task 继续\n");
        return sb.toString();
    }

    /**
     * 一键生存闭环：缺木头就先去砍树，再把原木合成木板/工作台/门/箱子，
     * 然后让女仆把木屋盖起来，最后把余料塞回附近箱子。
     * 内部复用任务队列，所以中途退出也能按队列续跑。
     */
    public static String autoBuild(JsonObject args, ServerPlayer player) {
        if (hasActiveTask()) {
            throw new IllegalStateException("已有任务 " + activeTaskId() + "：" + activeTaskStatus());
        }
        if (pendingTask != null) {
            throw new IllegalStateException("有等待恢复的任务 " + pendingTask.id + "，请先 resume_task 或 cancel_task");
        }
        if (!queuedTasks.isEmpty()) {
            throw new IllegalStateException("队列里还有任务，请先 cancel_task 清空队列");
        }

        ServerLevel level = (ServerLevel) player.level();
        int centerX = intArg(args, "centerX", player.blockPosition().getX());
        int centerZ = intArg(args, "centerZ", player.blockPosition().getZ());
        int size = Math.max(3, Math.min(9, intArg(args, "size", 5)));
        int maxMaids = Math.max(1, Math.min(4, intArg(args, "maxMaids", 2)));
        int chopRadius = Math.max(8, Math.min(32, intArg(args, "chopRadius", 16)));
        int forceTrees = Math.max(0, Math.min(10, intArg(args, "maxTrees", 0)));

        int minBuild = level.getMinBuildHeight();
        int maxBuild = level.getMaxBuildHeight() - 1;
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        int baseY = findGround(level, centerX, centerZ, minBuild, maxBuild, cursor);
        if (baseY == Integer.MIN_VALUE) throw new IllegalStateException("建房中心没有可站立的地面");

        List<EntityMaid> maids = findNearestMaids(player, maxMaids);
        if (maids.isEmpty()) throw new IllegalStateException("附近 32 格内没有女仆，无法自动建房");

        int minX = centerX - size / 2;
        int maxX = minX + size - 1;
        int minZ = centerZ - size / 2;
        int maxZ = minZ + size - 1;
        for (int x = minX - 1; x <= maxX + 1; x++) {
            for (int z = minZ - 1; z <= maxZ + 1; z++) {
                if (nearEntity(x, z, player)) {
                    throw new IllegalStateException("玩家站在建房范围内，请先走开");
                }
                if (nearAnyMaid(x, z, maids)) {
                    throw new IllegalStateException("有女仆站在建房范围内，请先让她走开或换个位置");
                }
                for (int y = baseY; y <= baseY + 3; y++) {
                    cursor.set(x, y, z);
                    if (isContainerBlock(level.getBlockState(cursor))) {
                        throw new IllegalStateException("箱子/桶在屋子范围内：" + x + "," + y + "," + z
                                + "，请先把容器挪到屋外");
                    }
                }
            }
        }

        List<MaterialSlot> slots = collectShelterSources(level, player, maids, "auto",
                centerX, centerZ, baseY, 24, true);
        int planks = 0;
        int logs = 0;
        int coal = 0;
        for (MaterialSlot slot : slots) {
            if (slot.item == null) continue;
            int count = slot.count();
            if (count <= 0) continue;
            BlockState state = slot.item instanceof BlockItem blockItem
                    ? blockItem.getBlock().defaultBlockState() : null;
            if (state != null && state.is(BlockTags.PLANKS)) planks += count;
            else if (state != null && state.is(BlockTags.LOGS)) logs += count;
            else if (slot.item == Items.COAL || slot.item == Items.CHARCOAL) coal += count;
        }

        // 木屋需要的“无指定材质”方块数：地板沿 + 两层墙 + 平顶 + 屋檐 + 屋脊。
        int needWood = shelterWoodNeed(size);
        // 额外要合成的东西：工作台 4 木板、门 6 木板、箱子 8 木板。
        int needExtras = 18;
        int totalNeed = needWood + needExtras;
        int totalWood = planks + logs;
        int trees = 0;
        if (totalWood < totalNeed) {
            trees = (int) Math.ceil((totalNeed - totalWood) / 5.0D);
            trees = Math.max(1, Math.min(10, trees));
            if (forceTrees > 0) trees = forceTrees;
        } else if (forceTrees > 0) {
            trees = forceTrees;
        }
        int planksShort = Math.max(0, needExtras - planks);
        int batches = Math.min(64, (int) Math.ceil(planksShort / 4.0D));

        StringBuilder log = new StringBuilder("# 自动建房已排入队列\n");
        log.append("- 中心：").append(centerX).append(", ").append(centerZ)
                .append("（").append(size).append("×").append(size).append(" 木屋，地面 y=").append(baseY).append("）\n");
        log.append("- 现有木料：木板 ").append(planks).append("、原木 ").append(logs)
                .append("；木屋需要约 ").append(needWood).append(" 个木方块 + 合成 ").append(needExtras).append(" 木板\n");

        int step = 1;
        if (trees > 0) {
            JsonObject chop = new JsonObject();
            chop.addProperty("centerX", centerX);
            chop.addProperty("centerZ", centerZ);
            chop.addProperty("radius", chopRadius);
            chop.addProperty("maxTrees", trees);
            chop.addProperty("toolPolicy", "generate");
            chop.addProperty("maxMaids", maxMaids);
            chop.addProperty("replant", true);
            chop.addProperty("clearLeaves", true);
            chop.addProperty("storeToChest", false);
            enqueue("chop_trees", chop, player);
            log.append("- ").append(step++).append(". 砍树 ").append(trees)
                    .append(" 棵（半径 ").append(chopRadius).append("）\n");
        }
        if (batches > 0) {
            JsonObject craft = new JsonObject();
            craft.addProperty("item", "planks");
            craft.addProperty("count", batches);
            craft.addProperty("source", "auto");
            craft.addProperty("fromMaids", true);
            craft.addProperty("toMaid", true);
            craft.addProperty("centerX", centerX);
            craft.addProperty("centerZ", centerZ);
            craft.addProperty("radius", 24);
            enqueue("craft_item", craft, player);
            log.append("- ").append(step++).append(". 原木→木板 ").append(batches * 4)
                    .append(" 块（直接进女仆背包）\n");
        }
        JsonObject table = new JsonObject();
        table.addProperty("item", "crafting_table");
        table.addProperty("count", 1);
        table.addProperty("source", "auto");
        table.addProperty("fromMaids", true);
        table.addProperty("toMaid", true);
        table.addProperty("centerX", centerX);
        table.addProperty("centerZ", centerZ);
        table.addProperty("radius", 24);
        enqueue("craft_item", table, player);
        log.append("- ").append(step++).append(". 合成工作台 ×1\n");

        JsonObject door = new JsonObject();
        door.addProperty("item", "door");
        door.addProperty("count", 1);
        door.addProperty("source", "auto");
        door.addProperty("fromMaids", true);
        door.addProperty("toMaid", true);
        door.addProperty("centerX", centerX);
        door.addProperty("centerZ", centerZ);
        door.addProperty("radius", 24);
        enqueue("craft_item", door, player);
        log.append("- ").append(step++).append(". 合成木门 ×1（产出 3 扇）\n");

        JsonObject chest = new JsonObject();
        chest.addProperty("item", "chest");
        chest.addProperty("count", 1);
        chest.addProperty("source", "auto");
        chest.addProperty("fromMaids", true);
        chest.addProperty("toMaid", true);
        chest.addProperty("centerX", centerX);
        chest.addProperty("centerZ", centerZ);
        chest.addProperty("radius", 24);
        enqueue("craft_item", chest, player);
        log.append("- ").append(step++).append(". 合成箱子 ×1\n");

        if (coal > 0) {
            JsonObject torch = new JsonObject();
            torch.addProperty("item", "torch");
            torch.addProperty("count", 1);
            torch.addProperty("source", "auto");
            torch.addProperty("fromMaids", true);
            torch.addProperty("toMaid", true);
            torch.addProperty("centerX", centerX);
            torch.addProperty("centerZ", centerZ);
            torch.addProperty("radius", 24);
            enqueue("craft_item", torch, player);
            log.append("- ").append(step++).append(". 合成火把 ×4（消耗 1 煤）\n");
        }

        JsonObject shelter = new JsonObject();
        shelter.addProperty("centerX", centerX);
        shelter.addProperty("centerZ", centerZ);
        shelter.addProperty("size", size);
        shelter.addProperty("mode", "maid");
        shelter.addProperty("materialSource", "auto");
        shelter.addProperty("tier", "wood");
        shelter.addProperty("maxMaids", maxMaids);
        shelter.addProperty("autoLevel", true);
        enqueue("build_shelter", shelter, player);
        log.append("- ").append(step).append(". 女仆盖木屋（自动整平，完工余料入箱）\n");
        log.append("- 用 get_task_status 看进度；缺料队列会每 30 秒自动重试\n");
        return log.toString();
    }

    private static int shelterWoodNeed(int size) {
        int floor = size * size;
        int walls = (4 * size - 4) * 2 - 2;
        int roof = size * size;
        int eave = (size + 2) * (size + 2) - size * size;
        int ridge = size >= 5 ? size : 0;
        return floor + walls + roof + eave + ridge;
    }

    private static void enqueue(String tool, JsonObject taskArgs, ServerPlayer player) {
        JsonObject wrapper = new JsonObject();
        wrapper.addProperty("tool", tool);
        wrapper.add("arguments", taskArgs);
        queueTask(wrapper, player);
    }

    /** 按蓝图建房：读取 .litematic / .schem，女仆或服务器按方块清单逐块放置。 */
    public static String startPlan(JsonObject args, ServerPlayer player) {
        if (hasActiveTask()) {
            throw new IllegalStateException("已有任务 " + activeTaskId() + "：" + activeTaskStatus());
        }
        pendingTask = null;

        final ServerLevel level = (ServerLevel) player.level();
        String fileArg = stringArg(args, "file", "");
        if (fileArg.isBlank()) {
            throw new IllegalStateException("file 必填：蓝图文件（.litematic / .schem，可写相对世界目录的路径）");
        }
        Path file = Path.of(fileArg);
        if (!file.isAbsolute()) {
            file = level.getServer().getWorldPath(LevelResource.ROOT).resolve(fileArg);
        }
        if (!Files.exists(file)) {
            throw new IllegalStateException("找不到蓝图文件：" + file);
        }
        SchematicLoader.Plan plan;
        try {
            plan = SchematicLoader.load(file);
        } catch (Exception e) {
            throw new IllegalStateException("蓝图读取失败：" + e.getMessage());
        }
        if (plan.parts.isEmpty()) {
            throw new IllegalStateException("蓝图里没有可放置的方块");
        }

        int rotate = intArg(args, "rotate", 0);
        rotate = ((rotate % 360) + 360) % 360;
        if (rotate % 90 != 0) {
            throw new IllegalStateException("rotate 只能是 0 / 90 / 180 / 270");
        }
        String buildMode = stringArg(args, "mode", "maid");
        if (!"fast".equals(buildMode) && !"maid".equals(buildMode)) {
            throw new IllegalStateException("mode 只能是 fast 或 maid");
        }
        String materialSource = stringArg(args, "materialSource", "auto");
        if (!"auto".equals(materialSource) && !"chest".equals(materialSource)
                && !"player".equals(materialSource) && !"maid".equals(materialSource)) {
            throw new IllegalStateException("materialSource 只能是 auto / chest / player / maid");
        }
        boolean clearSite = boolArg(args, "clearSite", false);
        boolean allowMissing = boolArg(args, "allowMissing", true);
        int maxMaids = Math.max(1, Math.min(4, intArg(args, "maxMaids", 2)));

        int centerX = intArg(args, "centerX", player.blockPosition().getX());
        int centerZ = intArg(args, "centerZ", player.blockPosition().getZ());
        int baseY = intArg(args, "baseY", Integer.MIN_VALUE);
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        if (baseY == Integer.MIN_VALUE) {
            baseY = findGround(level, centerX, centerZ, level.getMinBuildHeight(), level.getMaxBuildHeight() - 1, cursor);
            if (baseY == Integer.MIN_VALUE) {
                throw new IllegalStateException("蓝图中心没有可站立的地面，请用 baseY 指定底部高度");
            }
        }
        baseY = Math.max(level.getMinBuildHeight(), Math.min(level.getMaxBuildHeight() - 3, baseY));

        int halfW = plan.width / 2;
        int halfD = plan.length / 2;
        int skippedNear = 0;
        int minX = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE;
        int minZ = Integer.MAX_VALUE, maxZ = Integer.MIN_VALUE;
        List<BlockPos> planPositions = new ArrayList<>();
        List<BlockState> planStates = new ArrayList<>();
        List<Item> planItems = new ArrayList<>();
        List<Boolean> planConsumes = new ArrayList<>();
        for (SchematicLoader.PlanPart part : plan.parts) {
            int lx = part.x - halfW;
            int lz = part.z - halfD;
            int rx = lx, rz = lz;
            if (rotate == 90) {
                rx = -lz;
                rz = lx;
            } else if (rotate == 180) {
                rx = -lx;
                rz = -lz;
            } else if (rotate == 270) {
                rx = lz;
                rz = -lx;
            }
            BlockPos pos = new BlockPos(centerX + rx, baseY + part.y, centerZ + rz);
            if (nearEntity(pos.getX(), pos.getZ(), player)
                    && Math.abs(pos.getY() - player.blockPosition().getY()) <= 3) {
                skippedNear++;
                continue;
            }
            BlockState state = rotate == 0 ? part.state
                    : part.state.rotate(level, pos, rotate == 90
                    ? net.minecraft.world.level.block.Rotation.CLOCKWISE_90
                    : rotate == 180
                    ? net.minecraft.world.level.block.Rotation.CLOCKWISE_180
                    : net.minecraft.world.level.block.Rotation.COUNTERCLOCKWISE_90);
            Item item = Item.BY_BLOCK.get(state.getBlock());
            boolean consume = item != null && item != Items.AIR;
            planPositions.add(pos);
            planStates.add(state);
            planItems.add(item);
            planConsumes.add(consume);
            minX = Math.min(minX, pos.getX());
            maxX = Math.max(maxX, pos.getX());
            minZ = Math.min(minZ, pos.getZ());
            maxZ = Math.max(maxZ, pos.getZ());
        }
        if (planPositions.isEmpty()) {
            throw new IllegalStateException("蓝图方块全被跳过（玩家站在蓝图范围内？）");
        }

        int cleared = 0;
        if (clearSite) {
            for (int x = minX; x <= maxX; x++) {
                for (int z = minZ; z <= maxZ; z++) {
                    for (int y = baseY; y < baseY + plan.height; y++) {
                        cursor.set(x, y, z);
                        BlockState old = level.getBlockState(cursor);
                        if (old.isAir() || isProtected(old)) continue;
                        level.setBlockAndUpdate(cursor, Blocks.AIR.defaultBlockState());
                        cleared++;
                    }
                }
            }
        }

        List<EntityMaid> nearbyMaids = findNearestMaids(player, maxMaids);
        List<MaterialSlot> slots = collectPlanSources(level, player, nearbyMaids, materialSource,
                centerX, centerZ, baseY, 32, baseY + plan.height + 4, cursor);

        Map<Item, Integer> need = new LinkedHashMap<>();
        for (int i = 0; i < planItems.size(); i++) {
            if (!planConsumes.get(i) || planItems.get(i) == null) continue;
            need.merge(planItems.get(i), 1, Integer::sum);
        }
        Map<Item, Integer> have = new LinkedHashMap<>();
        for (MaterialSlot slot : slots) {
            if (slot.item == null || slot.item == Items.AIR) continue;
            have.merge(slot.item, slot.count(), Integer::sum);
        }
        StringBuilder missing = new StringBuilder();
        for (Map.Entry<Item, Integer> entry : need.entrySet()) {
            int available = have.getOrDefault(entry.getKey(), 0);
            if (available < entry.getValue()) {
                if (missing.length() > 0) missing.append('、');
                missing.append(new ItemStack(entry.getKey()).getHoverName().getString())
                        .append(" 缺 ").append(entry.getValue() - available);
            }
        }
        if (missing.length() > 0 && !allowMissing) {
            throw new IllegalStateException("材料不够：" + missing + "。补料后重试，或 allowMissing=true 边建边等");
        }

        StringBuilder sb = new StringBuilder();
        if ("fast".equals(buildMode)) {
            int placed = 0, skipped = 0;
            for (int i = 0; i < planPositions.size(); i++) {
                BlockPos pos = planPositions.get(i);
                BlockState target = planStates.get(i);
                blockStep:
                {
                    BlockState old = level.getBlockState(pos);
                    if (old.equals(target)) break blockStep;
                    if (!old.isAir() && isProtected(old)) {
                        skipped++;
                        break blockStep;
                    }
                    if (planConsumes.get(i) && !takeMaterial(slots, planItems.get(i))) {
                        sb.append("# 蓝图放置中断\n");
                        sb.append("- 材料不够：").append(new ItemStack(planItems.get(i)).getHoverName().getString()).append('\n');
                        sb.append("- 已放置：").append(placed).append(" / ").append(planPositions.size()).append('\n');
                        return sb.toString();
                    }
                    level.setBlockAndUpdate(pos, target);
                    placed++;
                }
            }
            sb.append("# 蓝图已放置\n");
            sb.append("- 文件：").append(plan.source).append('\n');
            sb.append("- 尺寸：").append(plan.width).append("×").append(plan.height).append("×").append(plan.length)
                    .append("（宽×高×深），旋转 ").append(rotate).append("°\n");
            sb.append("- 底部高度：").append(baseY).append('\n');
            sb.append("- 放置：").append(placed).append(" 块，跳过：").append(skipped).append(" 块（保护方块）\n");
            if (skippedNear > 0) sb.append("- 玩家脚下跳过：").append(skippedNear).append(" 块\n");
            if (clearSite) sb.append("- 清空旧方块：").append(cleared).append(" 块\n");
            if (missing.length() > 0) sb.append("- 材料不足（会边建边停）：").append(missing).append('\n');
            return sb.toString();
        }

        if (nearbyMaids.isEmpty()) {
            throw new IllegalStateException("附近 32 格内没有女仆，无法用 maid 模式建蓝图");
        }
        Map<Long, BuildColumn> columnMap = new LinkedHashMap<>();
        for (int i = 0; i < planPositions.size(); i++) {
            BlockPos pos = planPositions.get(i);
            long key = ((long) pos.getX() << 32) ^ (pos.getZ() & 0xFFFFFFFFL);
            BuildColumn column = columnMap.computeIfAbsent(key, k -> new BuildColumn());
            column.add(pos, planStates.get(i), planItems.get(i), planConsumes.get(i));
        }
        List<BuildColumn> columns = new ArrayList<>(columnMap.values());
        // 每个柱子内部按高度从下往上放
        sortColumnsByHeight(columns);

        TaskSpec spec = new TaskSpec();
        spec.id = "plan-" + Long.toHexString(System.nanoTime());
        spec.mode = "plan";
        spec.centerX = centerX;
        spec.centerZ = centerZ;
        spec.sizeX = maxX - minX + 1;
        spec.sizeZ = maxZ - minZ + 1;
        spec.targetY = baseY;
        spec.maxMaids = maxMaids;
        spec.planFile = file.toAbsolutePath().toString();
        spec.planRotate = rotate;
        spec.planClear = clearSite;

        Map<EntityMaid, List<BuildColumn>> split = assignColumns(columns, nearbyMaids);
        List<Job> jobs = new ArrayList<>();
        for (EntityMaid maid : nearbyMaids) {
            List<BuildColumn> assigned = split.getOrDefault(maid, List.of());
            if (assigned.isEmpty()) continue;
            List<BlockPos> positions = new ArrayList<>();
            List<BlockState> states = new ArrayList<>();
            List<Item> items = new ArrayList<>();
            List<Boolean> consumes = new ArrayList<>();
            flattenColumns(assigned, positions, states, items, consumes);

            Job job = createBaseJob(spec, level, player);
            job.mode = "shelterMaid";
            job.freeReach = true;
            job.maid = maid;
            job.positions = positions;
            job.buildStates = states;
            job.buildItems = items;
            job.buildConsumes = consumes;
            job.materialSlots = slots;
            job.consumeMaterials = true;
            job.total = positions.size();
            job.status = "RUNNING";
            job.currentPos = positions.get(0);
            job.buildAnchor = new BlockPos(centerX, baseY + 1, maxZ + 2);
            prepareBuildAnchors(job, minX, maxX, minZ, maxZ, baseY);
            bindClearTask(job, maid);
            jobs.add(job);
        }
        if (jobs.isEmpty()) {
            throw new IllegalStateException("没有可分到活的女仆");
        }
        currentSpec = spec;
        currentJobs = jobs;
        current = jobs.get(0);
        save();

        sb.append("# 蓝图建造任务已创建\n");
        sb.append("- 任务 ID：").append(spec.id).append('\n');
        sb.append("- 文件：").append(plan.source).append('\n');
        sb.append("- 尺寸：").append(plan.width).append("×").append(plan.height).append("×").append(plan.length)
                .append("（宽×高×深），旋转 ").append(rotate).append("°\n");
        sb.append("- 底部高度：").append(baseY).append('\n');
        sb.append("- 方块数：").append(planPositions.size());
        if (skippedNear > 0) sb.append("（玩家脚下跳过 ").append(skippedNear).append(" 块）");
        sb.append('\n');
        if (clearSite) sb.append("- 已清空旧方块：").append(cleared).append(" 块\n");
        if (missing.length() > 0) sb.append("- 材料还缺：").append(missing).append("，会先建着、缺料暂停\n");
        sb.append("- 执行女仆：").append(jobs.size()).append(" 只\n");
        for (Job job : jobs) {
            sb.append("  - ").append(job.maid.getName().getString())
                    .append("：").append(job.total).append(" 块\n");
        }
        return sb.toString();
    }

    private static void sortColumnsByHeight(List<BuildColumn> columns) {
        for (BuildColumn column : columns) {
            List<Integer> order = new ArrayList<>();
            for (int i = 0; i < column.positions.size(); i++) order.add(i);
            order.sort((a, b) -> Integer.compare(column.positions.get(a).getY(), column.positions.get(b).getY()));
            List<BlockPos> positions = new ArrayList<>(column.positions);
            List<BlockState> states = new ArrayList<>(column.states);
            List<Item> items = new ArrayList<>(column.items);
            List<Boolean> consumes = new ArrayList<>(column.consumes);
            column.positions.clear();
            column.states.clear();
            column.items.clear();
            column.consumes.clear();
            for (int index : order) {
                column.positions.add(positions.get(index));
                column.states.add(states.get(index));
                column.items.add(items.get(index));
                column.consumes.add(consumes.get(index));
            }
        }
    }

    private static List<MaterialSlot> collectPlanSources(ServerLevel level, ServerPlayer player,
                                                         List<EntityMaid> maids, String source,
                                                         int centerX, int centerZ, int baseY,
                                                         int radius, int topY, BlockPos.MutableBlockPos cursor) {
        List<MaterialSlot> slots = new ArrayList<>();
        boolean usePlayer = "auto".equals(source) || "player".equals(source);
        boolean useMaid = "auto".equals(source) || "maid".equals(source);
        boolean useChest = "auto".equals(source) || "chest".equals(source);
        if (usePlayer) {
            for (int slot = 0; slot < player.getInventory().getContainerSize(); slot++) {
                ItemStack stack = player.getInventory().getItem(slot);
                if (stack.isEmpty()) continue;
                slots.add(new MaterialSlot(null, null, player, slot, stack.getItem()));
            }
        }
        if (useMaid) {
            for (EntityMaid maid : maids) {
                IItemHandler inv = maid.getAvailableBackpackInv();
                for (int slot = 0; slot < inv.getSlots(); slot++) {
                    ItemStack stack = inv.getStackInSlot(slot);
                    if (stack.isEmpty()) continue;
                    slots.add(new MaterialSlot(null, inv, null, slot, stack.getItem()));
                }
            }
        }
        if (useChest) {
            for (int x = centerX - radius; x <= centerX + radius; x++) {
                for (int z = centerZ - radius; z <= centerZ + radius; z++) {
                    for (int y = Math.max(level.getMinBuildHeight(), baseY - 3); y <= topY; y++) {
                        cursor.set(x, y, z);
                        if (!isContainerBlock(level.getBlockState(cursor))) continue;
                        BlockEntity blockEntity = level.getBlockEntity(cursor);
                        if (!(blockEntity instanceof Container container)) continue;
                        for (int slot = 0; slot < container.getContainerSize(); slot++) {
                            ItemStack stack = container.getItem(slot);
                            if (stack.isEmpty()) continue;
                            slots.add(new MaterialSlot(container, null, null, slot, stack.getItem()));
                        }
                    }
                }
            }
        }
        return slots;
    }

    private static boolean takeMaterial(List<MaterialSlot> slots, Item item) {
        if (item == null || item == Items.AIR) return true;
        for (MaterialSlot slot : slots) {
            if (slot.item == item && slot.count() > 0 && slot.consume()) return true;
        }
        return false;
    }

    /** 复杂地形搭桥：两点之间铺一条走道，自动加桥墩；生成 .schem 后复用 build_plan 的施工流程。 */
    public static String startBridge(JsonObject args, ServerPlayer player) {
        if (hasActiveTask()) {
            throw new IllegalStateException("已有任务 " + activeTaskId() + "：" + activeTaskStatus());
        }
        pendingTask = null;

        ServerLevel level = (ServerLevel) player.level();
        int x1 = intArg(args, "x1", player.blockPosition().getX());
        int z1 = intArg(args, "z1", player.blockPosition().getZ());
        int x2 = intArg(args, "x2", Integer.MIN_VALUE);
        int z2 = intArg(args, "z2", Integer.MIN_VALUE);
        if (x2 == Integer.MIN_VALUE || z2 == Integer.MIN_VALUE) {
            throw new IllegalStateException("搭桥需要 x2 / z2（终点坐标）");
        }
        int y = intArg(args, "y", Integer.MIN_VALUE);
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        if (y == Integer.MIN_VALUE) {
            int ground = findGround(level, x1, z1, level.getMinBuildHeight(), level.getMaxBuildHeight() - 1, cursor);
            if (ground == Integer.MIN_VALUE) {
                throw new IllegalStateException("起点没有可站立的地面，请用 y 指定桥面高度");
            }
            y = ground + 1;
        }
        int width = Math.max(1, Math.min(5, intArg(args, "width", 3)));
        boolean supports = boolArg(args, "supports", true);
        boolean railing = boolArg(args, "railing", false);
        String mode = stringArg(args, "mode", "maid");
        if (!"fast".equals(mode) && !"maid".equals(mode)) {
            throw new IllegalStateException("mode 只能是 fast 或 maid");
        }
        int maxMaids = Math.max(1, Math.min(4, intArg(args, "maxMaids", 2)));
        String materialSource = stringArg(args, "materialSource", "auto");

        Block deckBlock = blockById(stringArg(args, "material", "minecraft:oak_planks"));
        Block supportBlock = blockById(stringArg(args, "support", "minecraft:cobblestone"));
        if (deckBlock == null) throw new IllegalStateException("material 不是有效方块 ID");
        if (supportBlock == null) throw new IllegalStateException("support 不是有效方块 ID");

        int dx = x2 - x1;
        int dz = z2 - z1;
        int steps = Math.max(Math.abs(dx), Math.abs(dz));
        if (steps == 0) throw new IllegalStateException("起点和终点重合");
        if (steps > 160) throw new IllegalStateException("桥太长（最多 160 格）");

        Map<BlockPos, BlockState> cells = new LinkedHashMap<>();
        for (int i = 0; i <= steps; i++) {
            int x = Math.round(x1 + dx * (i / (float) steps));
            int z = Math.round(z1 + dz * (i / (float) steps));
            if (Math.abs(dx) >= Math.abs(dz)) {
                for (int off = -(width / 2); off <= width - 1 - width / 2; off++) {
                    cells.putIfAbsent(new BlockPos(x, y, z + off), deckBlock.defaultBlockState());
                }
            } else {
                for (int off = -(width / 2); off <= width - 1 - width / 2; off++) {
                    cells.putIfAbsent(new BlockPos(x + off, y, z), deckBlock.defaultBlockState());
                }
            }
            if (railing) {
                if (Math.abs(dx) >= Math.abs(dz)) {
                    cells.putIfAbsent(new BlockPos(x, y + 1, z - width / 2), deckBlock.defaultBlockState());
                    cells.putIfAbsent(new BlockPos(x, y + 1, z + width - 1 - width / 2), deckBlock.defaultBlockState());
                } else {
                    cells.putIfAbsent(new BlockPos(x - width / 2, y + 1, z), deckBlock.defaultBlockState());
                    cells.putIfAbsent(new BlockPos(x + width - 1 - width / 2, y + 1, z), deckBlock.defaultBlockState());
                }
            }
            if (supports && i % 5 == 0) {
                for (int yy = y - 1; yy >= Math.max(level.getMinBuildHeight() + 1, y - 24); yy--) {
                    cursor.set(x, yy, z);
                    BlockState ground = level.getBlockState(cursor);
                    if (!ground.isAir() && ground.isSolid()) break;
                    cells.put(new BlockPos(x, yy, z), supportBlock.defaultBlockState());
                }
            }
        }

        int minX = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE;
        int minY = Integer.MAX_VALUE, maxY = Integer.MIN_VALUE;
        int minZ = Integer.MAX_VALUE, maxZ = Integer.MIN_VALUE;
        for (BlockPos pos : cells.keySet()) {
            minX = Math.min(minX, pos.getX());
            maxX = Math.max(maxX, pos.getX());
            minY = Math.min(minY, pos.getY());
            maxY = Math.max(maxY, pos.getY());
            minZ = Math.min(minZ, pos.getZ());
            maxZ = Math.max(maxZ, pos.getZ());
        }

        Path outDir = level.getServer().getWorldPath(LevelResource.ROOT).resolve("blueprints");
        String fileName = "bridge-" + Long.toHexString(System.nanoTime()) + ".schem";
        Path outFile = outDir.resolve(fileName);
        try {
            Files.createDirectories(outDir);
            writeSchem(outFile, cells, minX, minY, minZ, maxX, maxY, maxZ);
        } catch (IOException e) {
            throw new IllegalStateException("生成桥蓝图失败：" + e.getMessage());
        }

        JsonObject planArgs = new JsonObject();
        planArgs.addProperty("file", outFile.toAbsolutePath().toString());
        planArgs.addProperty("centerX", (minX + maxX) / 2);
        planArgs.addProperty("centerZ", (minZ + maxZ) / 2);
        planArgs.addProperty("baseY", minY);
        planArgs.addProperty("rotate", 0);
        planArgs.addProperty("clearSite", false);
        planArgs.addProperty("mode", mode);
        planArgs.addProperty("maxMaids", maxMaids);
        planArgs.addProperty("materialSource", materialSource);
        planArgs.addProperty("allowMissing", true);
        String result = startPlan(planArgs, player);
        return "# 搭桥任务（已生成临时蓝图 " + fileName + "）\n" + result
                + "\n- 桥面高度：" + y + "，长度 " + (steps + 1) + " 格，宽度 " + width + "\n";
    }

    private static Block blockById(String id) {
        ResourceLocation rl = ResourceLocation.tryParse(id);
        if (rl == null) return null;
        Block block = BuiltInRegistries.BLOCK.get(rl);
        return block == Blocks.AIR ? null : block;
    }

    private static void writeSchem(Path out, Map<BlockPos, BlockState> cells,
                                   int minX, int minY, int minZ, int maxX, int maxY, int maxZ) throws IOException {
        int width = maxX - minX + 1;
        int height = maxY - minY + 1;
        int length = maxZ - minZ + 1;
        Map<BlockState, Integer> palette = new LinkedHashMap<>();
        palette.put(Blocks.AIR.defaultBlockState(), 0);
        for (BlockState state : cells.values()) {
            palette.computeIfAbsent(state, k -> palette.size());
        }
        byte[] blockData = new byte[width * height * length * 2];
        int dataLen = 0;
        for (int y = 0; y < height; y++) {
            for (int z = 0; z < length; z++) {
                for (int x = 0; x < width; x++) {
                    BlockState state = cells.getOrDefault(new BlockPos(minX + x, minY + y, minZ + z),
                            Blocks.AIR.defaultBlockState());
                    int id = palette.getOrDefault(state, 0);
                    while ((id & ~0x7F) != 0) {
                        blockData[dataLen++] = (byte) ((id & 0x7F) | 0x80);
                        id >>>= 7;
                    }
                    blockData[dataLen++] = (byte) (id & 0x7F);
                }
            }
        }
        byte[] trimmed = new byte[dataLen];
        System.arraycopy(blockData, 0, trimmed, 0, dataLen);

        CompoundTag paletteTag = new CompoundTag();
        for (Map.Entry<BlockState, Integer> entry : palette.entrySet()) {
            paletteTag.putInt(stateName(entry.getKey()), entry.getValue());
        }
        CompoundTag schematic = new CompoundTag();
        schematic.putInt("Version", 2);
        schematic.putInt("DataVersion", 3463);
        schematic.putShort("Width", (short) width);
        schematic.putShort("Height", (short) height);
        schematic.putShort("Length", (short) length);
        schematic.putIntArray("Offset", new int[]{0, 0, 0});
        schematic.putInt("PaletteMax", palette.size());
        schematic.put("Palette", paletteTag);
        schematic.putByteArray("BlockData", trimmed);
        CompoundTag root = new CompoundTag();
        root.put("Schematic", schematic);
        try (java.io.OutputStream stream = new java.io.BufferedOutputStream(Files.newOutputStream(out))) {
            NbtIo.writeCompressed(root, stream);
        }
    }

    private static String stateName(BlockState state) {
        StringBuilder sb = new StringBuilder(BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString());
        if (!state.getProperties().isEmpty()) {
            sb.append('[');
            boolean first = true;
            for (Property<?> property : state.getProperties()) {
                if (!first) sb.append(',');
                first = false;
                sb.append(property.getName()).append('=').append(state.getValue(property).toString());
            }
            sb.append(']');
        }
        return sb.toString();
    }

    /** 只读方块扫描：按层输出字符地图和方块统计，用来核对建筑结果（不需要看游戏画面）。 */
    public static String scanBlocks(JsonObject args, ServerPlayer player) {
        ServerLevel level = (ServerLevel) player.level();
        int x1 = intArg(args, "x1", player.blockPosition().getX() - 6);
        int y1 = intArg(args, "y1", player.blockPosition().getY() - 4);
        int z1 = intArg(args, "z1", player.blockPosition().getZ() - 6);
        int x2 = intArg(args, "x2", x1 + 12);
        int y2 = intArg(args, "y2", y1 + 8);
        int z2 = intArg(args, "z2", z1 + 12);
        int minX = Math.min(x1, x2), maxX = Math.max(x1, x2);
        int minY = Math.min(y1, y2), maxY = Math.max(y1, y2);
        int minZ = Math.min(z1, z2), maxZ = Math.max(z1, z2);
        int width = maxX - minX + 1;
        int depth = maxZ - minZ + 1;
        int height = maxY - minY + 1;
        if (width * depth * height > 20000) {
            throw new IllegalStateException("扫描范围太大（" + width + "×" + depth + "×" + height + "），请缩小");
        }
        boolean detail = boolArg(args, "detail", true);
        if (width > 48 || depth > 48) detail = false;

        Map<String, Integer> counts = new LinkedHashMap<>();
        Map<String, Character> legend = new LinkedHashMap<>();
        String symbols = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789abcdefghijklmnopqrstuvwxyz";
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();

        for (int y = minY; y <= maxY; y++) {
            for (int z = minZ; z <= maxZ; z++) {
                for (int x = minX; x <= maxX; x++) {
                    BlockState state = level.getBlockState(cursor.set(x, y, z));
                    if (state.isAir()) continue;
                    String id = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
                    counts.merge(id, 1, Integer::sum);
                    legend.computeIfAbsent(id, k -> {
                        int index = legend.size();
                        return index < symbols.length() ? symbols.charAt(index) : '#';
                    });
                }
            }
        }

        StringBuilder sb = new StringBuilder();
        sb.append("# 方块扫描 ").append(minX).append(',').append(minY).append(',').append(minZ)
                .append(" → ").append(maxX).append(',').append(maxY).append(',').append(maxZ)
                .append("（").append(width).append('×').append(depth).append('×').append(height).append("）\n");
        sb.append("- 非空气方块：").append(counts.values().stream().mapToInt(Integer::intValue).sum()).append('\n');
        int printed = 0;
        for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            if (printed++ >= 15) {
                sb.append("  - ……其余 ").append(counts.size() - 15).append(" 种省略\n");
                break;
            }
            sb.append("  - ").append(entry.getKey()).append(" ×").append(entry.getValue()).append('\n');
        }
        if (detail) {
            for (int y = maxY; y >= minY; y--) {
                sb.append("\n## y=").append(y).append('\n');
                boolean empty = true;
                for (int z = minZ; z <= maxZ; z++) {
                    StringBuilder row = new StringBuilder("  ");
                    for (int x = minX; x <= maxX; x++) {
                        BlockState state = level.getBlockState(cursor.set(x, y, z));
                        if (state.isAir()) {
                            row.append('.');
                        } else {
                            String id = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
                            row.append(legend.getOrDefault(id, '#'));
                            empty = false;
                        }
                    }
                    sb.append(row).append('\n');
                }
                if (empty) sb.append("  （空层）\n");
            }
            sb.append("\n## 图例\n");
            for (Map.Entry<String, Character> entry : legend.entrySet()) {
                sb.append("  ").append(entry.getValue()).append('=').append(entry.getKey()).append('\n');
            }
        }
        return sb.toString();
    }

    public static String startMine(JsonObject args, ServerPlayer player) {
        if (hasActiveTask()) {
            throw new IllegalStateException("已有任务 " + activeTaskId() + "：" + activeTaskStatus());
        }
        pendingTask = null;

        ServerLevel level = (ServerLevel) player.level();
        int centerX = intArg(args, "centerX", player.blockPosition().getX());
        int centerZ = intArg(args, "centerZ", player.blockPosition().getZ());
        int startY = intArg(args, "startY", player.blockPosition().getY());
        int length = Math.max(4, Math.min(128, intArg(args, "length", 32)));
        int height = Math.max(1, Math.min(3, intArg(args, "height", 2)));
        String mode = stringArg(args, "mode", "fast");
        if (!"fast".equals(mode) && !"maid".equals(mode)) {
            throw new IllegalStateException("mode 只能是 fast 或 maid");
        }
        String toolPolicy = stringArg(args, "toolPolicy", "generate");
        if (!"generate".equals(toolPolicy) && !"borrow".equals(toolPolicy)) {
            throw new IllegalStateException("toolPolicy 只能是 generate 或 borrow");
        }
        int maxMaids = Math.max(1, Math.min(4, intArg(args, "maxMaids", 1)));
        boolean storeToChest = boolArg(args, "storeToChest", false);
        boolean hauler = boolArg(args, "hauler", false);
        if (hauler && !"maid".equals(mode)) {
            throw new IllegalStateException("运输分工只在 mode=maid 下有效");
        }
        String haulerName = stringArg(args, "haulerName", "");
        String haulerUuid = stringArg(args, "haulerUuid", "");
        boolean veinExpand = boolArg(args, "veinExpand", true);
        int veinCap = Math.max(8, Math.min(128, intArg(args, "veinCap", 32)));
        String directionName = stringArg(args, "direction", "auto").toLowerCase();

        Direction direction;
        switch (directionName) {
            case "north" -> direction = Direction.NORTH;
            case "south" -> direction = Direction.SOUTH;
            case "east" -> direction = Direction.EAST;
            case "west" -> direction = Direction.WEST;
            case "auto" -> direction = player.getDirection();
            default -> throw new IllegalStateException("direction 只能是 auto / north / south / east / west");
        }

        int minBuild = level.getMinBuildHeight();
        int maxBuild = level.getMaxBuildHeight() - 1;
        startY = Math.max(minBuild, Math.min(maxBuild - height + 1, startY));

        boolean staircase = boolArg(args, "staircase", false);
        int stairTargetY = intArg(args, "targetY", startY - 40);
        int branchSpacing = Math.max(0, Math.min(16, intArg(args, "branchSpacing", 3)));
        int branchLength = Math.max(0, Math.min(48, intArg(args, "branchLength", 12)));
        if (staircase && !args.has("height")) {
            // 阶梯矿道默认挖 3 格高：2 格只够 1.8 身高的玩家贴着天花板走，
            // 女仆模型更高时会顶头，看起来就像“上半身那格没挖”。
            height = 3;
        }
        if (staircase) {
            if (stairTargetY >= startY) {
                throw new IllegalStateException("staircase=true 时 targetY 必须低于 startY");
            }
            stairTargetY = Math.max(minBuild + 1, stairTargetY);
        }

        List<List<BlockPos>> columns = new ArrayList<>();
        int[] skipped = new int[]{0};
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        if (staircase) {
            // 阶梯段：每下 1 格前进 1 格，保证女仆能走下去，不用跳跃。
            int x = centerX;
            int z = centerZ;
            int y = startY;
            while (y > stairTargetY) {
                x += direction.getStepX();
                z += direction.getStepZ();
                y--;
                addDigColumn(level, columns, cursor, x, y, z, height, skipped);
            }
            // 水平主巷 + 鱼骨分支：不靠透视，按固定间隔往两边瞎挖。
            int mainX = x;
            int mainZ = z;
            Direction left = direction.getCounterClockWise();
            Direction right = direction.getClockWise();
            for (int step = 1; step <= length; step++) {
                int mx = mainX + direction.getStepX() * step;
                int mz = mainZ + direction.getStepZ() * step;
                addDigColumn(level, columns, cursor, mx, y, mz, height, skipped);
                if (branchSpacing > 0 && branchLength > 0 && step % branchSpacing == 0) {
                    for (int b = 1; b <= branchLength; b++) {
                        addDigColumn(level, columns, cursor,
                                mx + left.getStepX() * b, y, mz + left.getStepZ() * b, height, skipped);
                    }
                    for (int b = 1; b <= branchLength; b++) {
                        addDigColumn(level, columns, cursor,
                                mx + right.getStepX() * b, y, mz + right.getStepZ() * b, height, skipped);
                    }
                }
            }
        } else {
            for (int step = 1; step <= length; step++) {
                int x = centerX + direction.getStepX() * step;
                int z = centerZ + direction.getStepZ() * step;
                addDigColumn(level, columns, cursor, x, startY, z, height, skipped);
            }
        }
        int skippedCount = skipped[0];
        List<BlockPos> positions = new ArrayList<>();
        for (List<BlockPos> column : columns) positions.addAll(column);
        if (positions.isEmpty()) {
            throw new IllegalStateException("矿道方向上没有可挖的方块");
        }

        List<EntityMaid> maids = "maid".equals(mode) ? findNearestMaids(player, maxMaids) : List.of();
        if ("maid".equals(mode) && maids.isEmpty()) {
            throw new IllegalStateException("附近 32 格内没有女仆，无法使用 maid 模式");
        }

        // 矿口箱子（矿工累了往里倒）和仓库箱子（运输工往里搬）。
        BlockPos dropChest = resolveChest(args, "dropChest", level, centerX, startY, centerZ, 16, null);
        BlockPos storeChest = resolveChest(args, "storeChest", level,
                player.blockPosition().getX(), player.blockPosition().getY(), player.blockPosition().getZ(),
                16, dropChest);
        EntityMaid haulerMaid = null;
        List<EntityMaid> miners = new ArrayList<>(maids);
        if (hauler) {
            if (maids.size() < 2) {
                throw new IllegalStateException("运输分工至少需要 2 只女仆（1 挖矿 + 1 运输），现在只有 "
                        + maids.size() + " 只");
            }
            if (dropChest == null) {
                throw new IllegalStateException("没有找到矿口箱子：请在矿道口放一个箱子，或用 dropChestX/Y/Z 指定");
            }
            if (storeChest == null || storeChest.equals(dropChest)) {
                throw new IllegalStateException("没有找到仓库箱子（不能和矿口箱子是同一个）：请换个地方放一个，或用 storeChestX/Y/Z 指定");
            }
            haulerMaid = pickHauler(maids, haulerName, haulerUuid);
            miners.remove(haulerMaid);
        }

        TaskSpec spec = new TaskSpec();
        spec.id = "mine-" + UUID.randomUUID().toString().substring(0, 8);
        spec.mode = "mine";
        spec.centerX = centerX;
        spec.centerZ = centerZ;
        spec.targetY = startY;
        spec.radius = length;
        spec.mineLength = length;
        spec.mineHeight = height;
        spec.mineDirection = directionName;
        spec.mineStaircase = staircase;
        spec.mineTargetY = staircase ? stairTargetY : startY;
        spec.mineBranchSpacing = branchSpacing;
        spec.mineBranchLength = branchLength;
        spec.toolPolicy = toolPolicy;
        spec.maxMaids = maxMaids;
        spec.storeToChest = storeToChest;
        spec.dropChest = dropChest;
        spec.storeChest = storeChest;
        spec.hauler = hauler;
        spec.veinExpand = veinExpand;
        spec.veinCap = veinCap;
        spec.playerUuid = player.getUUID().toString();

        List<Job> jobs = new ArrayList<>();
        if ("maid".equals(mode)) {
            Map<EntityMaid, List<BlockPos>> split = assignMineColumns(columns, miners);
            for (EntityMaid maid : miners) {
                List<BlockPos> assigned = split.getOrDefault(maid, List.of());
                if (assigned.isEmpty()) continue;
                Job job = createMaidJob(spec, level, player, maid, assigned, assigned.size(), false);
                job.mode = "mine";
                job.role = "miner";
                job.seen = new HashSet<>(assigned);
                job.dropChest = dropChest;
                job.storeChest = storeChest;
                job.veinExpand = veinExpand;
                job.veinCap = veinCap;
                jobs.add(job);
            }
            if (haulerMaid != null) {
                Job job = createMaidJob(spec, level, player, haulerMaid, List.of(), 0, false);
                job.mode = "mine";
                job.role = "hauler";
                job.status = "RUNNING";
                job.message = "";
                job.dropChest = dropChest;
                job.storeChest = storeChest;
                bindClearTask(job, haulerMaid);
                jobs.add(job);
            }
            if (jobs.isEmpty()) {
                throw new IllegalStateException("没有可分配的女仆");
            }
        } else {
            Job job = createBaseJob(spec, level, player);
            job.mode = "mine";
            job.positions = positions;
            job.total = positions.size();
            job.skipped = skippedCount;
            job.status = "RUNNING";
            jobs.add(job);
        }

        currentSpec = spec;
        currentJobs = jobs;
        current = jobs.get(0);
        save();

        StringBuilder sb = new StringBuilder();
        sb.append("# 矿道任务已创建\n");
        sb.append("- 任务 ID：").append(spec.id).append('\n');
        sb.append("- 模式：").append(mode).append('\n');
        sb.append("- 起点：").append(centerX).append(", ").append(startY).append(", ").append(centerZ).append('\n');
        sb.append("- 方向：").append(direction).append("（").append(directionName).append("）\n");
        sb.append("- 长度：").append(length).append(" 格，高度 ").append(height).append(" 格\n");
        if (staircase) {
            sb.append("- 阶梯：").append(startY).append(" → ").append(stairTargetY)
                    .append("，主巷 ").append(length)
                    .append(" 格，分支每 ").append(branchSpacing).append(" 格 × ").append(branchLength).append(" 格\n");
        }
        sb.append("- 待挖：").append(positions.size()).append(" 个方块\n");
        sb.append("- 跳过：").append(skippedCount).append(" 个受保护方块\n");
        sb.append("- 矿脉扩展：").append(veinExpand ? "开（单脉最多 " + veinCap + " 块）" : "关").append('\n');
        if (dropChest != null) {
            sb.append("- 矿口箱：").append(dropChest.getX()).append(", ")
                    .append(dropChest.getY()).append(", ").append(dropChest.getZ())
                    .append("（背包快满时矿工自己来倒货）\n");
        }
        if (storeChest != null && !storeChest.equals(dropChest)) {
            sb.append("- 仓库箱：").append(storeChest.getX()).append(", ")
                    .append(storeChest.getY()).append(", ").append(storeChest.getZ()).append('\n');
        }
        if ("maid".equals(mode)) {
            sb.append("- 工具策略：").append("generate".equals(toolPolicy) ? "generate（无工具时生成铁质工具）" : "borrow（只借用现有工具）").append('\n');
            sb.append("- 执行女仆：").append(jobs.size()).append(" 只\n");
            for (Job job : jobs) {
                sb.append("  - ").append(job.maid.getName().getString())
                        .append("（").append("hauler".equals(job.role) ? "运输工" : "挖矿工").append("）")
                        .append("：").append(job.total).append(" 块，工具 ")
                        .append(job.toolName).append('\n');
            }
        }
        sb.append("- 用 get_task_status 查询进度\n");
        return sb.toString();
    }


    /**
     * 往矿道里加一列要挖的方块（先上后下，避免女仆头部卡在未挖方块里）。
     * 整列都是空气就不加，受保护方块计入 skipped。
     */
    private static void addDigColumn(ServerLevel level, List<List<BlockPos>> columns,
                                     BlockPos.MutableBlockPos cursor, int x, int y, int z,
                                     int height, int[] skipped) {
        List<BlockPos> column = new ArrayList<>();
        for (int yy = y + height - 1; yy >= y; yy--) {
            cursor.set(x, yy, z);
            BlockState state = level.getBlockState(cursor);
            if (state.isAir()) continue;
            if (isProtected(state)) {
                skipped[0]++;
                continue;
            }
            column.add(new BlockPos(x, yy, z));
        }
        if (!column.isEmpty()) columns.add(column);
    }

    private static void addBuildPart(List<BlockPos> positions, List<BlockState> states,
                                     int x, int y, int z, BlockState state) {
        positions.add(new BlockPos(x, y, z));
        states.add(state);
    }

    private static boolean isHouseWindow(int x, int z, int minX, int maxX, int minZ, int maxZ, int doorX) {
        if (z == maxZ) {
            return (x == minX + 1 || x == maxX - 1) && x != doorX;
        }
        if (z == minZ) {
            return x == minX + 1 || x == maxX - 1;
        }
        if (x == minX || x == maxX) {
            return z == minZ + 2;
        }
        return false;
    }

    public static String analyzeTrees(JsonObject args, ServerPlayer player) {
        ServerLevel level = (ServerLevel) player.level();
        int centerX = intArg(args, "centerX", player.blockPosition().getX());
        int centerZ = intArg(args, "centerZ", player.blockPosition().getZ());
        int radius = Math.max(2, Math.min(32, intArg(args, "radius", 16)));
        int maxTrees = Math.max(1, Math.min(20, intArg(args, "maxTrees", 10)));
        BlockPos center = new BlockPos(centerX, player.blockPosition().getY(), centerZ);
        List<TreeInfo> trees = findTrees(level, center, radius, maxTrees, player, null);

        StringBuilder sb = new StringBuilder();
        sb.append("# 树木分析（只读）\n");
        sb.append("- 中心：").append(centerX).append(", ").append(centerZ).append('\n');
        sb.append("- 半径：").append(radius).append(" 格\n");
        if (trees.isEmpty()) {
            sb.append("- 没有找到成片的树（至少 3 个原木相连）\n");
            return sb.toString();
        }
        int totalLogs = 0;
        for (TreeInfo tree : trees) totalLogs += tree.size;
        sb.append("- 找到树木：").append(trees.size()).append(" 棵\n");
        sb.append("- 原木总数：").append(totalLogs).append(" 个\n");
        sb.append("- 明细：\n");
        for (TreeInfo tree : trees) {
            sb.append("  - 树根 (").append(tree.base.getX()).append(", ")
                    .append(tree.base.getY()).append(", ").append(tree.base.getZ())
                    .append(")，原木 ").append(tree.size).append(" 个，距离 ")
                    .append(String.format("%.1f", Math.sqrt(tree.dist))).append(" 格\n");
        }
        sb.append("- 用 chop_trees 创建砍树任务\n");
        return sb.toString();
    }

    public static String scanOres(JsonObject args, ServerPlayer player) {
        ServerLevel level = (ServerLevel) player.level();
        int centerX = intArg(args, "centerX", player.blockPosition().getX());
        int centerZ = intArg(args, "centerZ", player.blockPosition().getZ());
        int radius = Math.max(1, Math.min(32, intArg(args, "radius", 16)));
        int verticalRange = Math.max(8, Math.min(128, intArg(args, "verticalRange", 32)));
        int maxResults = Math.max(1, Math.min(50, intArg(args, "maxResults", 12)));

        int minX = centerX - radius;
        int maxX = centerX + radius;
        int minZ = centerZ - radius;
        int maxZ = centerZ + radius;
        int minY = Math.max(level.getMinBuildHeight(), player.blockPosition().getY() - verticalRange);
        int maxY = Math.min(level.getMaxBuildHeight() - 1, player.blockPosition().getY() + verticalRange);

        Map<String, Integer> counts = new HashMap<>();
        List<OreHit> hits = new ArrayList<>();
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                for (int y = minY; y <= maxY; y++) {
                    cursor.set(x, y, z);
                    BlockState state = level.getBlockState(cursor);
                    if (state.isAir() || !isOre(state)) continue;
                    String name = state.getBlock().builtInRegistryHolder().key().location().getPath();
                    counts.merge(name, 1, Integer::sum);
                    hits.add(new OreHit(name, new BlockPos(x, y, z), cursor.distSqr(player.blockPosition())));
                }
            }
        }

        StringBuilder sb = new StringBuilder();
        sb.append("# 矿物扫描（只读）\n");
        sb.append("- 范围：").append(maxX - minX + 1).append("×").append(maxZ - minZ + 1)
                .append("，y ").append(minY).append("..").append(maxY).append('\n');
        if (hits.isEmpty()) {
            sb.append("- 没有找到矿物\n");
            return sb.toString();
        }
        sb.append("- 矿物总数：").append(hits.size()).append(" 个\n");
        sb.append("- 分类：\n");
        counts.entrySet().stream()
                .sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
                .forEach(entry -> sb.append("  - ").append(entry.getKey()).append("：").append(entry.getValue()).append(" 个\n"));
        hits.sort(Comparator.comparingDouble(hit -> hit.dist));
        sb.append("- 最近矿点（最多 ").append(maxResults).append(" 个）：\n");
        for (int i = 0; i < Math.min(maxResults, hits.size()); i++) {
            OreHit hit = hits.get(i);
            sb.append("  - ").append(hit.name).append(" (").append(hit.pos.getX()).append(", ")
                    .append(hit.pos.getY()).append(", ").append(hit.pos.getZ())
                    .append(")，距离 ").append(String.format("%.1f", Math.sqrt(hit.dist))).append(" 格\n");
        }
        return sb.toString();
    }

    public static String suggestSite(JsonObject args, ServerPlayer player) {
        ServerLevel level = (ServerLevel) player.level();
        int radius = Math.max(8, Math.min(64, intArg(args, "radius", 32)));
        int size = Math.max(3, Math.min(25, intArg(args, "size", 13)));
        int step = Math.max(4, Math.min(16, intArg(args, "step", 8)));
        int minBuild = level.getMinBuildHeight();
        int maxBuild = level.getMaxBuildHeight() - 1;

        BlockPos playerPos = player.blockPosition();
        List<SiteCandidate> candidates = new ArrayList<>();
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        for (int cx = playerPos.getX() - radius; cx <= playerPos.getX() + radius; cx += step) {
            for (int cz = playerPos.getZ() - radius; cz <= playerPos.getZ() + radius; cz += step) {
                int[] heights = new int[size * size];
                int count = 0;
                int noGround = 0;
                for (int x = cx - size / 2; x < cx - size / 2 + size; x++) {
                    for (int z = cz - size / 2; z < cz - size / 2 + size; z++) {
                        int groundY = findGround(level, x, z, minBuild, maxBuild, cursor);
                        if (groundY == Integer.MIN_VALUE) {
                            noGround++;
                            continue;
                        }
                        heights[count++] = groundY;
                    }
                }
                if (count == 0 || noGround > size * size / 3) continue;
                Arrays.sort(heights, 0, count);
                int min = heights[0];
                int max = heights[count - 1];
                int median = heights[count / 2];
                int protectedCount = 0;
                for (int x = cx - size / 2; x < cx - size / 2 + size; x++) {
                    for (int z = cz - size / 2; z < cz - size / 2 + size; z++) {
                        int groundY = findGround(level, x, z, minBuild, maxBuild, cursor);
                        if (groundY == Integer.MIN_VALUE) continue;
                        for (int y = median + 1; y <= groundY; y++) {
                            cursor.set(x, y, z);
                            if (isProtected(level.getBlockState(cursor))) protectedCount++;
                        }
                    }
                }
                int dig = 0;
                int fill = 0;
                for (int i = 0; i < count; i++) {
                    int groundY = heights[i];
                    if (groundY > median) dig += groundY - median;
                    if (groundY < median) fill += median - groundY;
                }
                double dist = Math.sqrt((cx - playerPos.getX()) * (cx - playerPos.getX())
                        + (cz - playerPos.getZ()) * (cz - playerPos.getZ()));
                double score = (max - min) * 12.0 + protectedCount * 8.0 + dig * 0.08 + fill * 0.08 + dist * 0.35;
                candidates.add(new SiteCandidate(cx, cz, min, max, median, dig, fill, protectedCount, dist, score));
            }
        }

        StringBuilder sb = new StringBuilder();
        sb.append("# 选址分析（只读）\n");
        sb.append("- 搜索半径：").append(radius).append(" 格，候选地大小：").append(size).append("×").append(size).append('\n');
        if (candidates.isEmpty()) {
            sb.append("- 附近没有找到完整的地面候选区\n");
            return sb.toString();
        }
        candidates.sort(Comparator.comparingDouble(candidate -> candidate.score));
        sb.append("- 推荐前 ").append(Math.min(3, candidates.size())).append(" 个：\n");
        for (int i = 0; i < Math.min(3, candidates.size()); i++) {
            SiteCandidate c = candidates.get(i);
            sb.append("  ").append(i + 1).append(". 中心 (").append(c.x).append(", ").append(c.z)
                    .append(")，地面 ").append(c.min).append("..").append(c.max)
                    .append("，目标 ").append(c.median)
                    .append("，挖 ").append(c.dig).append(" / 填 ").append(c.fill)
                    .append("，受保护 ").append(c.protectedCount)
                    .append("，距离 ").append(String.format("%.1f", c.dist)).append(" 格\n");
        }
        SiteCandidate best = candidates.get(0);
        sb.append("- 建议：clear_area centerX=").append(best.x)
                .append(" centerZ=").append(best.z)
                .append(" sizeX=").append(size).append(" sizeZ=").append(size)
                .append(" targetY=").append(best.median).append(" mode=fast\n");
        sb.append("- 如果选中的地需要补低洼处，再执行 fill_area，目标高度同样用 ").append(best.median).append('\n');
        return sb.toString();
    }

    private static EntityMaid findNearestMaid(ServerPlayer player) {
        List<EntityMaid> maids = player.level().getEntitiesOfClass(EntityMaid.class, player.getBoundingBox().inflate(32.0D));
        EntityMaid nearest = null;
        double nearestDist = Double.MAX_VALUE;
        for (EntityMaid maid : maids) {
            double dist = maid.distanceToSqr(player);
            if (dist < nearestDist) {
                nearestDist = dist;
                nearest = maid;
            }
        }
        return nearest;
    }

    private static List<TreeInfo> findTrees(ServerLevel level, BlockPos center, int radius,
                                            int maxTrees, ServerPlayer player, EntityMaid maid) {
        int minY = Math.max(level.getMinBuildHeight(), center.getY() - 8);
        int maxY = Math.min(level.getMaxBuildHeight() - 1, center.getY() + 40);
        Set<BlockPos> logs = new HashSet<>();
        for (int x = center.getX() - radius; x <= center.getX() + radius; x++) {
            for (int z = center.getZ() - radius; z <= center.getZ() + radius; z++) {
                for (int y = minY; y <= maxY; y++) {
                    BlockPos pos = new BlockPos(x, y, z);
                    if (level.getBlockState(pos).is(BlockTags.LOGS)) {
                        logs.add(pos);
                    }
                }
            }
        }

        Set<BlockPos> visited = new HashSet<>();
        List<TreeInfo> trees = new ArrayList<>();
        for (BlockPos start : logs) {
            if (visited.contains(start)) continue;
            List<BlockPos> cluster = new ArrayList<>();
            ArrayDeque<BlockPos> queue = new ArrayDeque<>();
            queue.add(start);
            visited.add(start);
            while (!queue.isEmpty()) {
                BlockPos pos = queue.poll();
                cluster.add(pos);
                for (int dx = -1; dx <= 1; dx++) {
                    for (int dy = -1; dy <= 1; dy++) {
                        for (int dz = -1; dz <= 1; dz++) {
                            if (Math.abs(dx) + Math.abs(dy) + Math.abs(dz) != 1) continue;
                            BlockPos next = pos.offset(dx, dy, dz);
                            if (!logs.contains(next) || !visited.add(next)) continue;
                            queue.add(next);
                        }
                    }
                }
            }
            if (cluster.size() < 3) continue;

            int baseY = Integer.MAX_VALUE;
            for (BlockPos pos : cluster) baseY = Math.min(baseY, pos.getY());
            BlockPos base = null;
            double bestDist = Double.MAX_VALUE;
            for (BlockPos pos : cluster) {
                if (pos.getY() != baseY) continue;
                double dist = pos.distSqr(center);
                if (dist < bestDist) {
                    bestDist = dist;
                    base = pos;
                }
            }
            if (base == null || nearEntity(base.getX(), base.getZ(), player)
                    || nearEntity(base.getX(), base.getZ(), maid)) {
                continue;
            }
            trees.add(new TreeInfo(base, cluster.size(), bestDist));
        }

        trees.sort(Comparator.comparingDouble(tree -> tree.dist));
        if (trees.size() > maxTrees) trees = trees.subList(0, maxTrees);
        return trees;
    }

    public static boolean isMaidBusy(EntityMaid maid) {
        for (Job job : currentJobs) {
            if (job.maid == maid && isActive(job.status)) return true;
        }
        return false;
    }

    public static String status() {        if (currentJobs.isEmpty()) {
            if (pendingTask != null) {
                return "# 任务等待恢复\n- 任务 ID：" + pendingTask.id
                        + "\n- 状态：" + pendingTask.status
                        + "\n- 等待玩家和女仆上线后自动继续\n";
            }
            return "当前没有清地任务。";
        }
        Job job = current;
        TaskSpec spec = currentSpec;
        String mode = spec == null ? job.mode : spec.mode;
        String status = aggregateStatus();
        StringBuilder sb = new StringBuilder();
        sb.append("# 任务状态\n");
        sb.append("- 任务 ID：").append(job.id).append('\n');
        sb.append("- 模式：").append(mode).append('\n');
        if (job.treeMode || "trees".equals(mode)) sb.append("- 类型：砍树\n");
        if ("fill".equals(mode)) sb.append("- 类型：填方\n");
        if ("build".equals(mode)) sb.append("- 类型：建房（服务器放置）\n");
        if ("buildMaid".equals(mode)) sb.append("- 类型：建房（女仆逐块放置）\n");
        if ("shelter".equals(mode)) sb.append("- 类型：木屋/庇护所（服务器放置，消耗材料）\n");
        if ("shelterMaid".equals(mode)) sb.append("- 类型：木屋/庇护所（女仆逐块放置，消耗材料）\n");
        if ("level".equals(mode)) sb.append("- 类型：一键整平（服务器放置/挖掘，填方消耗材料）\n");
        if ("mine".equals(mode)) {
            sb.append("- 类型：矿道\n");
            if (spec != null) {
                sb.append("- 矿道长度：").append(spec.mineLength).append(" 格，高度 ")
                        .append(spec.mineHeight).append(" 格，方向 ")
                        .append(spec.mineDirection == null ? "auto" : spec.mineDirection).append('\n');
                sb.append("- 矿脉扩展：").append(spec.veinExpand ? "开（单脉最多 " + spec.veinCap + " 块）" : "关").append('\n');
                if (spec.dropChest != null) {
                    sb.append("- 矿口箱：").append(spec.dropChest.getX()).append(", ")
                            .append(spec.dropChest.getY()).append(", ").append(spec.dropChest.getZ()).append('\n');
                }
                if (spec.storeChest != null && !spec.storeChest.equals(spec.dropChest)) {
                    sb.append("- 仓库箱：").append(spec.storeChest.getX()).append(", ")
                            .append(spec.storeChest.getY()).append(", ").append(spec.storeChest.getZ()).append('\n');
                }
                sb.append("- 分工：").append(spec.hauler ? "挖矿工 + 运输工" : "全员挖矿").append('\n');
            }
        }
        sb.append("- 状态：").append(status).append('\n');
        if (!"trees".equals(mode)) {
            sb.append("- 目标高度：").append(job.targetY).append('\n');
        }
        int leftNow = 0;
        for (Job j : currentJobs) {
            leftNow += Math.max(0, j.positions.size() - j.index);
        }
        sb.append("- 进度：").append(aggregateDone()).append("/").append(aggregateDone() + leftNow).append('\n');
        sb.append("- ").append("fill".equals(mode) ? "已填" : "已处理").append("：").append(aggregateDone()).append('\n');
        sb.append("- 跳过：").append(aggregateSkipped()).append('\n');
        sb.append("- 已收集掉落物：").append(aggregateCollected()).append(" 个物品实体\n");
        sb.append(getQueueStatus());
        if (currentJobs.size() > 1) {
            sb.append("- 执行女仆：").append(currentJobs.size()).append(" 只\n");
            for (Job child : currentJobs) {
                sb.append("  - ").append(child.maid == null ? "未知" : child.maid.getName().getString())
                        .append("（").append("hauler".equals(child.role) ? "运输工" : "挖矿工").append("）")
                        .append("：").append(child.done).append("/").append(child.total);
                if ("hauler".equals(child.role)) {
                    sb.append("，已搬 ").append(child.trips).append(" 趟/")
                            .append(child.dumped).append(" 个")
                            .append("，手上 ").append(child.maid == null ? 0 : ChestLogistics.nonToolItemCount(child.maid)).append(" 组")
                            .append("，阶段 ").append(child.haulPhase);
                } else if (child.veinExtra > 0) {
                    sb.append("，矿脉加挖 ").append(child.veinExtra).append(" 块");
                }
                sb.append("，状态 ").append(child.status)
                        .append("，工具 ").append(child.toolName);
                if (!child.message.isEmpty()) sb.append("，提示：").append(child.message);
                sb.append('\n');
            }
        } else if (job.maid != null) {
            sb.append("- 女仆：").append(job.maid.getName().getString()).append('\n');
            sb.append("- 工具：").append(job.toolName).append('\n');
        }
        if (job.currentPos != null) {
            sb.append("- 当前方块：").append(job.currentPos.getX()).append(", ")
                    .append(job.currentPos.getY()).append(", ")
                    .append(job.currentPos.getZ()).append('\n');
        }
        if (!job.message.isEmpty()) {
            sb.append("- 提示：").append(job.message).append('\n');
        }
        return sb.toString();
    }

    public static String cancel() {
        if (currentJobs.isEmpty()) {
            if (pendingTask != null) {
                deleteSave();
                pendingTask = null;
                queuedTasks.clear();
                queuePaused = false;
                queueMessage = "";
                deleteQueue(pendingServer);
                return "已取消等待恢复的任务。";
            }
            queuedTasks.clear();
            queuePaused = false;
            queueMessage = "";
            deleteQueue(pendingServer);
            return "当前没有可取消的清地任务。";
        }
        for (Job job : currentJobs) {
            if (!isActive(job.status)) continue;
            job.status = "CANCELLED";
            job.message = "已手动取消";
            stopMaid(job);
        }
        queuedTasks.clear();
        queuePaused = false;
        queueMessage = "";
        deleteSave();
        deleteQueue(currentServer());
        return "已取消任务 " + currentJobs.get(0).id + "。";
    }

    /**
     * 多任务队列：当前任务还在跑时，先把下一项参数存起来；
     * 当前任务全部成功后，由 finishGroup 自动启动下一项。
     */
    public static String queueTask(JsonObject args, ServerPlayer player) {
        String tool = stringArg(args, "tool", "");
        if (!isQueueableTool(tool)) {
            throw new IllegalStateException("不支持排队的任务：" + tool);
        }
        JsonObject taskArgs = new JsonObject();
        if (args.has("arguments") && args.get("arguments").isJsonObject()) {
            JsonObject source = args.getAsJsonObject("arguments");
            for (String key : source.keySet()) taskArgs.add(key, source.get(key));
        }
        taskArgs.remove("queue");

        if (!hasActiveTask()) {
            if (pendingTask != null) {
                throw new IllegalStateException("有等待恢复的任务 " + pendingTask.id + "，请先 resume_task 或 cancel_task");
            }
            if (!queuedTasks.isEmpty() || queuePaused) {
                queuedTasks.add(new QueuedTask(tool, taskArgs));
                saveQueue(player.getServer());
                if (!queuePaused) {
                    String started = startNextQueued(player);
                    return "# 队列任务\n- 已加入队列并尝试启动\n" + started;
                }
                return "# 队列任务\n- 已加入队列，队列当前处于暂停状态，请用 resume_task 恢复\n";
            }
            String started = startByTool(tool, taskArgs, player);
            saveQueue(player.getServer());
            return "# 队列任务\n- 当前没有活动任务，已直接开始\n" + started;
        }
        queuedTasks.add(new QueuedTask(tool, taskArgs));
        saveQueue(player.getServer());
        StringBuilder sb = new StringBuilder();
        sb.append("# 任务已加入队列\n");
        sb.append("- 任务：").append(tool).append('\n');
        sb.append("- 队列位置：").append(queuedTasks.size()).append('\n');
        sb.append("- 当前任务：").append(activeTaskId()).append('（').append(activeTaskStatus()).append("）\n");
        sb.append("- 当前任务完成后自动开始\n");
        return sb.toString();
    }

    private static boolean isQueueableTool(String tool) {
        return "clear_area".equals(tool) || "chop_trees".equals(tool) || "fill_area".equals(tool)
                || "level_area".equals(tool) || "build_house".equals(tool) || "build_shelter".equals(tool)
                || "mine_tunnel".equals(tool) || "craft_item".equals(tool);
    }

    private static String startByTool(String tool, JsonObject args, ServerPlayer player) {
        if ("clear_area".equals(tool)) return start(args, player);
        if ("chop_trees".equals(tool)) return startTrees(args, player);
        if ("fill_area".equals(tool)) return startFill(args, player);
        if ("level_area".equals(tool)) return startLevel(args, player);
        if ("build_house".equals(tool)) return startBuild(args, player);
        if ("build_shelter".equals(tool)) return startShelter(args, player);
        if ("mine_tunnel".equals(tool)) return startMine(args, player);
        if ("craft_item".equals(tool)) return Crafting.craftItem(args, player);
        throw new IllegalStateException("不支持排队的任务：" + tool);
    }

    private static String startNextQueued(ServerPlayer player) {
        StringBuilder notes = new StringBuilder();
        if (queuePaused) return "";
        while (!queuedTasks.isEmpty()) {
            QueuedTask queued = queuedTasks.remove(0);
            try {
                String started = startByTool(queued.tool, queued.args, player);
                notes.append("；队列任务已启动：").append(queued.tool);
                if (!hasActiveTask()) {
                    // craft_item 这类瞬间完成的工具没有 Job，继续尝试队列里的下一项。
                    if (started != null && !started.isBlank()) {
                        notes.append("（立即完成：").append(firstLine(started)).append("）");
                    }
                    queuePaused = false;
                    queueMessage = "";
                    saveQueue(player.getServer());
                    continue;
                }
                queuePaused = false;
                queueMessage = "";
                saveQueue(player.getServer());
                return notes.toString();
            } catch (Exception e) {
                queuedTasks.add(0, queued);
                queuePaused = true;
                queueMessage = queued.tool + " 启动失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
                notes.append("；队列已暂停：").append(queueMessage);
                saveQueue(player.getServer());
                return notes.toString();
            }
        }
        saveQueue(player.getServer());
        return notes.toString();
    }

    private static String firstLine(String text) {
        int nl = text.indexOf('\n');
        return nl < 0 ? text : text.substring(0, nl);
    }

    public static String getQueueStatus() {
        if (queuedTasks.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        if (queuePaused) {
            sb.append("- 队列状态：已暂停");
            if (queueMessage != null && !queueMessage.isBlank()) sb.append("（").append(queueMessage).append("）");
            sb.append('\n');
        }
        sb.append("- 队列中：").append(queuedTasks.size()).append(" 项\n");
        for (int i = 0; i < queuedTasks.size(); i++) {
            sb.append("  ").append(i + 1).append(". ").append(queuedTasks.get(i).tool).append('\n');
        }
        return sb.toString();
    }

    public static String resume() {
        // 注意：currentJobs 里可能还留着上一条已经完成的任务，这里必须用“有没有活动任务”判断，
        // 否则队列因某项启动失败而暂停后，resume_task 会直接返回“不需要恢复”，队列永远卡住。
        if (!hasActiveTask()) {
            if (pendingTask != null && "PAUSED".equals(pendingTask.status)) {
                pendingTask.status = "RUNNING";
                savePendingOnly();
                return "已恢复等待中的任务，玩家上线后继续。";
            }
            if (!queuedTasks.isEmpty() && queuePaused) {
                queuePaused = false;
                queueMessage = "";
                saveQueue(pendingServer);
                if (pendingServer != null) {
                    List<ServerPlayer> players = pendingServer.getPlayerList().getPlayers();
                    if (!players.isEmpty()) {
                        String note = startNextQueued(players.get(0));
                        return "已恢复任务队列。" + (note.isBlank() ? "" : "\n" + note);
                    }
                }
                return "已恢复任务队列，玩家上线后继续。";
            }
            return "当前没有清地任务。";
        }
        boolean resumed = false;
        for (Job job : currentJobs) {
            if ("PAUSED".equals(job.status)) {
                job.status = "RUNNING";
                job.message = "";
                job.healthPaused = false;
                resumed = true;
            }
        }
        if (!resumed) return "当前任务状态是 " + aggregateStatus() + "，不需要恢复。";
        save();
        return "已恢复任务 " + currentJobs.get(0).id + "。";
    }

    public static void tick(MinecraftServer server) {
        if (currentJobs.isEmpty()) {
            if (pendingTask != null && pendingRetryCooldown-- <= 0) {
                tryRestore(server);
                pendingRetryCooldown = 200;
            }
            if (pendingTask == null && !queuedTasks.isEmpty() && !queuePaused) {
                List<ServerPlayer> players = server.getPlayerList().getPlayers();
                if (!players.isEmpty()) {
                    String note = startNextQueued(players.get(0));
                    if (!note.isBlank()) MaidMcpMod.LOGGER.info("[maidmcp] {}", note);
                }
            }
            // 队列因为缺料暂停后，每 30 秒自动重试一次：材料补上就自己接着跑，不用手动 resume_task
            if (pendingTask == null && queuePaused && !queuedTasks.isEmpty()) {
                if (queueRetryCooldown-- <= 0) {
                    queueRetryCooldown = 600;
                    List<ServerPlayer> players = server.getPlayerList().getPlayers();
                    if (!players.isEmpty()) {
                        String note = startNextQueued(players.get(0));
                        if (!note.isBlank()) MaidMcpMod.LOGGER.info("[maidmcp] {}", note);
                    }
                }
            }
            return;
        }

        boolean anyRunning = false;
        for (Job job : currentJobs) {
            if (job.maid != null && !job.maid.isRemoved() && job.healthPaused
                    && "PAUSED".equals(job.status)) {
                float health = job.maid.getHealth();
                if (health >= 12.0F) {
                    job.status = "RUNNING";
                    job.healthPaused = false;
                    job.message = "";
                    MaidMcpMod.LOGGER.info("[maidmcp] 女仆血量恢复到 {}，任务 {} 自动继续", health, job.id);
                    save();
                } else {
                    anyRunning = true;
                    continue;
                }
            }
            if (!"RUNNING".equals(job.status)) continue;
            if (job.maid != null && !job.maid.isRemoved()) {
                float health = job.maid.getHealth();
                if (health < 8.0F) {
                    pauseForHealth(job);
                    anyRunning = true;
                    continue;
                }
            }
            anyRunning = true;
            if ("hauler".equals(job.role)) {
                tickHauler(job);
                continue;
            }
            if (job.index >= job.positions.size()) {
                finish(job);
                continue;
            }
            if ("fill".equals(job.mode)) {
                tickFill(job);
            } else if ("build".equals(job.mode) || "shelter".equals(job.mode) || "level".equals(job.mode)) {
                tickBuild(job);
            } else if ("buildMaid".equals(job.mode) || "shelterMaid".equals(job.mode)) {
                tickBuildMaid(job);
            } else if ("mine".equals(job.mode) && job.maid != null) {
                tickMaid(job);
            } else if ("maid".equals(job.mode)) {
                tickMaid(job);
            } else {
                tickFast(job);
            }
        }

        if (!anyRunning && allSucceeded()) {
            finishGroup();
        }
        if (saveCooldown-- <= 0) {
            save();
            saveCooldown = 100;
        }
    }

    /**
     * 女仆模式需要在实体 tick 期间暂时清空主人 UUID，避免跟随主人任务抢走移动控制。
     * 只在服务端 tick 的 START/END 之间生效，退出存档时不会把空主人写进 NBT。
     */
    public static void beforeTick() {
        for (Job job : currentJobs) {
            if (!"RUNNING".equals(job.status) || job.maid == null) continue;
            if (job.originalTaskUid == null) continue;
            job.maid.setOwnerUUID(null);
        }
    }

    public static void afterTick() {
        for (Job job : currentJobs) {
            if (job.maid == null || job.originalTaskUid == null) continue;
            job.maid.setOwnerUUID(job.originalOwnerUuid);
        }
    }

    private static void tickFast(Job job) {
        BlockPos pos = job.positions.get(job.index);
        job.currentPos = pos;

        if (!job.level.isLoaded(pos)) {
            job.index++;
            job.skipped++;
            return;
        }

        BlockState state = job.level.getBlockState(pos);
        if (state.isAir()) {
            job.index++;
            job.done++;
            return;
        }
        if (isProtected(state)) {
            job.index++;
            job.skipped++;
            return;
        }

        boolean broken = job.level.destroyBlock(pos, true);
        job.index++;
        if (!broken) {
            job.skipped++;
            return;
        }
        job.done++;

        if (!collectNear(job, pos)) {
            job.status = "PAUSED";
            job.message = "背包已满，清理空间后调用 resume_task";
            return;
        }

        if (job.index >= job.positions.size()) {
            finish(job);
        }
    }

    private static void tickFill(Job job) {
        BlockPos pos = job.positions.get(job.index);
        job.currentPos = pos;

        if (!job.level.isLoaded(pos)) {
            job.index++;
            job.skipped++;
            return;
        }

        BlockState state = job.level.getBlockState(pos);
        if (state.equals(job.fillState)) {
            job.index++;
            job.done++;
            return;
        }
        if (isProtected(state)) {
            job.index++;
            job.skipped++;
            return;
        }

        boolean placed = job.level.setBlockAndUpdate(pos, job.fillState);
        job.index++;
        if (!placed) {
            job.skipped++;
            return;
        }
        job.done++;

        if (job.index >= job.positions.size()) {
            finish(job);
        }
    }

    private static void tickBuild(Job job) {
        BlockPos pos = job.positions.get(job.index);
        job.currentPos = pos;

        if (!job.level.isLoaded(pos)) {
            job.index++;
            job.skipped++;
            return;
        }

        BlockState target = job.buildStates.get(job.index);
        BlockState state = job.level.getBlockState(pos);
        if (state.equals(target)) {
            job.index++;
            job.done++;
            return;
        }
        if (!state.isAir() && isProtected(state)) {
            job.index++;
            job.skipped++;
            return;
        }

        if (!consumeBuildItem(job, job.index)) return;

        boolean placed;
        if (target.isAir()) {
            placed = job.level.destroyBlock(pos, true);
            if (placed && !collectNear(job, pos)) {
                job.status = "PAUSED";
                job.message = "背包已满，清理空间后调用 resume_task";
                return;
            }
        } else {
            placed = job.level.setBlockAndUpdate(pos, target);
        }
        job.index++;
        if (!placed) {
            job.skipped++;
            return;
        }
        job.done++;

        if (job.index >= job.positions.size()) {
            finish(job);
        }
    }

    private static boolean consumeBuildItem(Job job, int index) {
        if (!job.consumeMaterials || index >= job.buildItems.size() || index >= job.buildConsumes.size()) {
            return true;
        }
        if (!job.buildConsumes.get(index)) return true;
        Item item = job.buildItems.get(index);
        if (item == null) return true;
        for (MaterialSlot slot : job.materialSlots) {
            if (slot.item == item && slot.count() > 0 && slot.consume()) {
                return true;
            }
        }
        job.status = "PAUSED";
        job.message = "材料不足：" + new ItemStack(item).getHoverName().getString()
                + "，补到箱子或背包后调用 resume_task";
        if (job.maid != null) {
            job.maid.setSwingingArms(false);
        }
        return false;
    }

    private static void tickBuildMaid(Job job) {
        EntityMaid maid = job.maid;
        if (maid == null || maid.isRemoved() || !maid.isAlive()) {
            job.status = "PAUSED";
            job.message = "女仆不在了，任务暂停";
            return;
        }

        BlockPos pos = job.positions.get(job.index);
        job.currentPos = pos;
        BlockState target = job.buildStates.get(job.index);

        if (!job.level.isLoaded(pos)) {
            skipBuildMaidBlock(job);
            return;
        }
        BlockState state = job.level.getBlockState(pos);
        if (state.equals(target)) {
            job.index++;
            job.done++;
            resetBuildMaidPhase(job);
            if (job.index >= job.positions.size()) finish(job);
            return;
        }
        if (!state.isAir() && isProtected(state)) {
            skipBuildMaidBlock(job);
            return;
        }

        // 卡在同一块超过 12 秒、又离得不远（6 格内），就直接伸手放，别再绕路
        if (job.stallIndex == job.index) {
            job.stallTicks++;
        } else {
            job.stallIndex = job.index;
            job.stallTicks = 0;
        }
        double posDistSqr = maid.distanceToSqr(pos.getX() + 0.5D, pos.getY() + 0.5D, pos.getZ() + 0.5D);
        if (job.freeReach) {
            // 蓝图施工：只算水平距离，高空方块也能伸手放
            double dx = maid.getX() - (pos.getX() + 0.5D);
            double dz = maid.getZ() - (pos.getZ() + 0.5D);
            posDistSqr = dx * dx + dz * dz;
        }
        if (job.stallTicks > 240) {
            if (posDistSqr > 144.0D) {
                job.stallTicks = 0;
                job.stallIndex = -1;
                job.message = "卡住太久，已传送到目标附近";
                forceNear(job, pos);
                resetBuildMaidPhase(job);
                return;
            }
            if (!consumeBuildItem(job, job.index)) {
                resetBuildMaidPhase(job);
                return;
            }
            boolean placedNow = job.level.setBlockAndUpdate(pos, target);
            maid.swing(InteractionHand.MAIN_HAND);
            job.index++;
            if (placedNow) {
                job.done++;
            } else {
                job.skipped++;
            }
            job.stallTicks = 0;
            job.stallIndex = -1;
            job.message = "卡住太久，已直接放置";
            resetBuildMaidPhase(job);
            if (job.index >= job.positions.size()) finish(job);
            return;
        }

        int segment = job.index / 6;
        if (segment != job.buildSegment) {
            job.buildSegment = segment;
            BlockPos nextAnchor = chooseBuildAnchor(job, pos);
            if (nextAnchor != null && !nextAnchor.equals(job.buildAnchor)) {
                job.buildAnchor = nextAnchor;
                resetBuildMaidPhase(job);
                maid.getNavigationManager().getBasicNavigation().stop();
            }
        }

        BlockPos anchor = job.buildAnchor == null ? pos : job.buildAnchor;
        double anchorDistSqr = maid.distanceToSqr(anchor.getX() + 0.5D, anchor.getY(), anchor.getZ() + 0.5D);
        // 人已经离目标 6 格以内，就当她够得着，直接放，别再为了找锚点绕墙
        if (anchorDistSqr > 9.0D && posDistSqr > 144.0D) {
            job.maidPhase = 0;
            if (job.moveTicks++ > 160) {
                if (isSafeStand(job.level, anchor)) {
                    maid.teleportTo(anchor.getX() + 0.5D, anchor.getY(), anchor.getZ() + 0.5D);
                } else {
                    BlockPos reach = findReachPos(job.level, pos, maid);
                    if (reach != null) {
                        job.buildAnchor = reach;
                        maid.teleportTo(reach.getX() + 0.5D, reach.getY(), reach.getZ() + 0.5D);
                        job.message = "分段锚点不可站立，已切到目标附近";
                    } else if (maid.distanceToSqr(pos.getX() + 0.5D, pos.getY() + 0.5D,
                            pos.getZ() + 0.5D) <= 81.0D) {
                        job.buildAnchor = maid.blockPosition();
                        job.message = "寻路超时，改从当前位置放置";
                    } else {
                        skipBuildMaidBlock(job);
                        return;
                    }
                }
                job.moveTicks = 0;
                job.navCooldown = 0;
                job.reachPos = null;
                job.lastMaidPos = null;
                job.stuckTicks = 0;
                return;
            }
            if (job.navCooldown-- <= 0 || job.reachPos == null) {
                BlockPos safe = isSafeStand(job.level, anchor) ? anchor : findSafeBuildSpot(job.level, anchor);
                if (safe == null) {
                    if (maid.distanceToSqr(pos.getX() + 0.5D, pos.getY() + 0.5D, pos.getZ() + 0.5D) <= 144.0D) {
                        job.moveTicks = 0;
                        job.navCooldown = 0;
                        job.reachPos = null;
                        job.stuckTicks = 0;
                        // 连续找不到落脚点就别原地干等：先试着放到目标上方，再不行就隔空放/跳过
                        if (++job.buildRetry > 60) {
                            job.buildRetry = 0;
                            BlockPos fallback = pos.above();
                            if (isSafeStand(job.level, fallback)) {
                                maid.teleportTo(fallback.getX() + 0.5D, fallback.getY(), fallback.getZ() + 0.5D);
                                job.buildAnchor = fallback;
                                job.lastMaidPos = null;
                                job.message = "寻路卡住，已直接送到目标上方";
                            } else if (maid.distanceToSqr(pos.getX() + 0.5D, pos.getY() + 0.5D,
                                    pos.getZ() + 0.5D) <= 25.0D) {
                                job.buildAnchor = maid.blockPosition();
                                job.lastMaidPos = null;
                                job.message = "落脚点不可用，改为原地隔空放置";
                            } else {
                                skipBuildMaidBlock(job);
                                return;
                            }
                        }
                    } else {
                        skipBuildMaidBlock(job);
                        return;
                    }
                } else {
                    job.reachPos = safe;
                    PathNavigation navigation = maid.getNavigationManager().getBasicNavigation();
                    navigation.moveTo(safe.getX() + 0.5D, safe.getY(), safe.getZ() + 0.5D, 1.0D);
                    job.navCooldown = 20;
                }
            }
            if (job.reachPos != null) {
                maid.getMoveControl().setWantedPosition(
                        job.reachPos.getX() + 0.5D, job.reachPos.getY(), job.reachPos.getZ() + 0.5D, 1.0D);
            }
            if (job.lastMaidPos != null && maid.distanceToSqr(job.lastMaidPos) < 0.25D) {
                job.stuckTicks++;
            } else {
                job.stuckTicks = 0;
            }
            job.lastMaidPos = maid.position();
            if (job.stuckTicks > 40 && job.reachPos != null) {
                maid.teleportTo(job.reachPos.getX() + 0.5D, job.reachPos.getY(), job.reachPos.getZ() + 0.5D);
                job.stuckTicks = 0;
                job.navCooldown = 0;
                job.reachPos = null;
                job.lastMaidPos = null;
            }
            return;
        }

        if (job.maidPhase == 0) {
            job.maidPhase = 1;
            job.buildTicks = 8;
            job.moveTicks = 0;
            job.navCooldown = 0;
            job.reachPos = null;
            job.lastMaidPos = null;
            job.stuckTicks = 0;
            maid.getNavigationManager().getBasicNavigation().stop();
            maid.getMoveControl().setWantedPosition(maid.getX(), maid.getY(), maid.getZ(), 0.0D);
            maid.setSwingingArms(true);
            return;
        }

        if (job.buildTicks > 0) {
            if (job.buildTicks % 4 == 0) maid.swing(InteractionHand.MAIN_HAND);
            job.buildTicks--;
            if (job.buildTicks > 0) return;
        }

        if (!consumeBuildItem(job, job.index)) {
            resetBuildMaidPhase(job);
            return;
        }

        boolean placed = job.level.setBlockAndUpdate(pos, target);
        maid.swing(InteractionHand.MAIN_HAND);
        maid.setSwingingArms(false);
        job.index++;
        if (placed) {
            job.done++;
        } else {
            job.skipped++;
        }
        resetBuildMaidPhase(job);
        if (job.index >= job.positions.size()) {
            finish(job);
        }
    }

    private static void skipBuildMaidBlock(Job job) {
        job.index++;
        job.skipped++;
        if (job.maid != null) job.maid.setSwingingArms(false);
        resetBuildMaidPhase(job);
        if (job.index >= job.positions.size()) {
            finish(job);
        }
    }

    private static void resetBuildMaidPhase(Job job) {
        job.maidPhase = 0;
        job.buildTicks = 0;
        job.moveTicks = 0;
        job.navCooldown = 0;
        job.reachPos = null;
        job.lastMaidPos = null;
        job.stuckTicks = 0;
        job.buildRetry = 0;
        job.stallIndex = -1;
        job.stallTicks = 0;
    }

    private static BlockPos findSafeBuildSpot(ServerLevel level, BlockPos anchor) {
        if (anchor == null) return null;
        BlockPos[] candidates = new BlockPos[] {
                anchor, anchor.above(), anchor.north(), anchor.south(), anchor.east(), anchor.west(),
                anchor.north().above(), anchor.south().above(), anchor.east().above(), anchor.west().above()
        };
        for (BlockPos candidate : candidates) {
            if (!level.getBlockState(candidate).isAir()) continue;
            if (level.getBlockState(candidate.below()).isAir()) continue;
            return candidate;
        }
        return null;
    }

    /**
     * 建房女仆的分段站位：在房子外圈生成一组安全落脚点。
     * 每放 6 块就换到离下一块最近的外圈站位，女仆会真的沿房子走动，
     * 而不是从头到尾站在门口隔空放方块。
     */
    private static void prepareBuildAnchors(Job job, int minX, int maxX, int minZ, int maxZ, int baseY) {
        job.buildAnchors.clear();
        if (job.buildAnchor != null && isSafeStand(job.level, job.buildAnchor)) {
            job.buildAnchors.add(job.buildAnchor);
        }
        int pad = 2;
        List<BlockPos> candidates = new ArrayList<>();
        for (int x = minX - pad; x <= maxX + pad; x++) {
            candidates.add(new BlockPos(x, 0, minZ - pad));
            candidates.add(new BlockPos(x, 0, maxZ + pad));
        }
        for (int z = minZ - pad + 1; z <= maxZ + pad - 1; z++) {
            candidates.add(new BlockPos(minX - pad, 0, z));
            candidates.add(new BlockPos(maxX + pad, 0, z));
        }
        int minBuild = job.level.getMinBuildHeight();
        int maxBuild = job.level.getMaxBuildHeight() - 1;
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        for (BlockPos candidate : candidates) {
            int groundY = findGround(job.level, candidate.getX(), candidate.getZ(), minBuild, maxBuild, cursor);
            if (groundY == Integer.MIN_VALUE) continue;
            BlockPos feet = new BlockPos(candidate.getX(), groundY + 1, candidate.getZ());
            if (!isSafeStand(job.level, feet)) continue;
            if (!job.buildAnchors.contains(feet)) job.buildAnchors.add(feet);
        }
        if (job.buildAnchors.isEmpty() && job.buildAnchor != null) {
            job.buildAnchors.add(job.buildAnchor);
        }
    }

    private static BlockPos chooseBuildAnchor(Job job, BlockPos target) {
        BlockPos best = job.buildAnchor;
        double bestDist = Double.MAX_VALUE;
        for (BlockPos anchor : job.buildAnchors) {
            if (!job.level.isLoaded(anchor)) continue;
            double dx = anchor.getX() - target.getX();
            double dy = anchor.getY() - target.getY();
            double dz = anchor.getZ() - target.getZ();
            double dist = dx * dx + dy * dy + dz * dz;
            if (dist < bestDist) {
                bestDist = dist;
                best = anchor;
            }
        }
        return best;
    }

    private static void tickMaid(Job job) {
        EntityMaid maid = job.maid;
        if (maid == null || maid.isRemoved() || !maid.isAlive()) {
            job.status = "PAUSED";
            job.message = "女仆不在了，任务暂停";
            return;
        }

        if (job.mineDump) {
            tickMinerDump(job);
            return;
        }
        if (job.dumpCooldown > 0) job.dumpCooldown--;

        BlockPos pos = job.positions.get(job.index);
        job.currentPos = pos;

        if (!job.level.isLoaded(pos)) {
            skipMaidBlock(job);
            return;
        }

        BlockState state = job.level.getBlockState(pos);
        if (state.isAir()) {
            skipMaidBlock(job);
            return;
        }
        if (isProtected(state)) {
            skipMaidBlock(job);
            return;
        }

        double distSqr = maid.distanceToSqr(pos.getX() + 0.5D, pos.getY() + 0.5D, pos.getZ() + 0.5D);
        if (job.maidPhase == 0) {
            if (distSqr <= 20.25D) {
                job.maidPhase = 1;
                ensureTool(job, state);
                job.mineTicks = miningTicks(job, state);
                job.moveTicks = 0;
                job.reachPos = null;
                job.lastMaidPos = null;
                job.stuckTicks = 0;
                maid.getNavigationManager().getBasicNavigation().stop();
                maid.getMoveControl().setWantedPosition(maid.getX(), maid.getY(), maid.getZ(), 0.0D);
                if (!maid.isSwingingArms()) maid.setSwingingArms(true);
                return;
            }
            if (job.moveTicks++ > 200) {
                if (job.reachPos != null) {
                    maid.teleportTo(job.reachPos.getX() + 0.5D, job.reachPos.getY(), job.reachPos.getZ() + 0.5D);
                    job.moveTicks = 0;
                    job.navCooldown = 0;
                    job.reachPos = null;
                    job.lastMaidPos = null;
                    job.stuckTicks = 0;
                    return;
                }
                skipMaidBlock(job);
                return;
            }
            if (job.navCooldown-- <= 0 || job.reachPos == null) {
                BlockPos reach = findReachPos(job.level, pos, maid);
                if (reach == null) {
                    skipMaidBlock(job);
                    return;
                }
                job.reachPos = reach;
                PathNavigation navigation = maid.getNavigationManager().getBasicNavigation();
                navigation.moveTo(reach.getX() + 0.5D, reach.getY(), reach.getZ() + 0.5D, 1.0D);
                job.navCooldown = 20;
            }
            if (job.reachPos != null) {
                maid.getMoveControl().setWantedPosition(
                        job.reachPos.getX() + 0.5D, job.reachPos.getY(), job.reachPos.getZ() + 0.5D, 1.0D);
            }
            if (job.lastMaidPos != null && maid.distanceToSqr(job.lastMaidPos) < 0.25D) {
                job.stuckTicks++;
            } else {
                job.stuckTicks = 0;
            }
            job.lastMaidPos = maid.position();
            if (job.stuckTicks > 40 && job.reachPos != null) {
                maid.teleportTo(job.reachPos.getX() + 0.5D, job.reachPos.getY(), job.reachPos.getZ() + 0.5D);
                job.stuckTicks = 0;
                job.navCooldown = 0;
                job.reachPos = null;
                job.lastMaidPos = null;
            }
            return;
        }

        if (distSqr > 25.0D) {
            job.maidPhase = 0;
            job.navCooldown = 0;
            job.reachPos = null;
            job.lastMaidPos = null;
            job.stuckTicks = 0;
            return;
        }

        if (job.mineTicks > 0) {
            if (job.mineTicks % 4 == 0) {
                maid.swing(InteractionHand.MAIN_HAND);
            }
            job.mineTicks--;
            return;
        }

        boolean broken = job.level.destroyBlock(pos, true, maid);
        if (broken) {
            damageTool(job, state);
            job.done++;
            if (job.treeMode) {
                job.done += fellTree(job, pos);
                if ("PAUSED".equals(job.status)) return;
                if (job.clearLeaves) {
                    clearTreeLeaves(job, pos);
                    if ("PAUSED".equals(job.status)) return;
                }
                if (job.replant) {
                    replantTree(job, pos, state);
                }
            }
            if ("mine".equals(job.mode)) expandVein(job, pos);
            if (!collectNear(job, pos)) {
                if (startDumpTrip(job)) return;
                job.status = "PAUSED";
                job.message = "背包已满，清理空间后调用 resume_task";
                return;
            }
            if ("mine".equals(job.mode) && maybeStartDump(job)) return;
        } else {
            job.skipped++;
        }
        job.index++;
        job.maidPhase = 0;
        job.navCooldown = 0;
        job.reachPos = null;
        job.lastMaidPos = null;
        job.stuckTicks = 0;
        job.moveTicks = 0;
        maid.setSwingingArms(false);

        if (job.index >= job.positions.size()) {
            finish(job);
        }
    }

    /**
     * 矿工背包快满时，自己走到矿口箱子倒货再回来；没有箱子就退回原来的暂停行为。
     */
    private static boolean maybeStartDump(Job job) {
        if (job.dropChest == null) return false;
        if (ChestLogistics.freeSlots(job.maid) > 1) return false;
        return startDumpTrip(job);
    }

    private static boolean startDumpTrip(Job job) {
        if (job.dropChest == null || job.maid == null) return false;
        if (job.dumpCooldown > 0) return false;
        if (ChestLogistics.containerAt(job.level, job.dropChest) == null) return false;
        job.mineDump = true;
        stopNav(job);
        return true;
    }

    private static void tickMinerDump(Job job) {
        EntityMaid maid = job.maid;
        Container chest = ChestLogistics.containerAt(job.level, job.dropChest);
        if (chest == null) {
            job.mineDump = false;
            return;
        }
        maid.setSwingingArms(false);
        // 箱子被围住时女仆可能挤不到跟前，5 格内就算到位（开箱是服务器直接搬运，不看距离）。
        if (!stepToward(job, job.dropChest, 25.0D)) return;
        int moved = ChestLogistics.depositMaidInto(maid, chest);
        job.dumped += moved;
        job.mineDump = false;
        stopNav(job);
        if (moved <= 0 && ChestLogistics.nonToolItemCount(maid) > 0) {
            // 矿口箱满了：先别再跑来跑去，等玩家清箱子。
            job.dumpCooldown = 400;
        }
        // 倒完货把刚才没捡起来的掉落物补收一遍。
        collectNear(job, job.currentPos == null ? job.dropChest : job.currentPos);
    }

    /**
     * 走到目标附近：到了返回 true。卡住或导航失败太久就传送到落脚点，和挖掘阶段一致。
     */
    private static boolean stepToward(Job job, BlockPos target, double arriveSqr) {
        EntityMaid maid = job.maid;
        if (maid == null || target == null) return false;
        double distSqr = maid.distanceToSqr(target.getX() + 0.5D, target.getY() + 0.5D, target.getZ() + 0.5D);
        if (distSqr <= arriveSqr) {
            stopNav(job);
            return true;
        }
        if (job.moveTicks == 0) job.bestDistSqr = distSqr;
        if (distSqr < job.bestDistSqr - 0.01D) {
            job.bestDistSqr = distSqr;
            job.progressTick = job.moveTicks;
        }
        // 40 tick 一点没靠近，就当卡住了，直接放到目标旁边，别一直站着。
        if (job.moveTicks > 40 && job.moveTicks - job.progressTick > 40) {
            forceNear(job, target);
            return false;
        }
        if (job.moveTicks++ > 240) {
            forceNear(job, target);
            return false;
        }
        if (job.navCooldown-- <= 0 || job.reachPos == null) {
            BlockPos reach = findReachPos(job.level, target, maid);
            if (reach == null) {
                job.navCooldown = 40;
                if (++job.reachMiss >= 3) {
                    job.reachMiss = 0;
                    forceNear(job, target);
                }
                return false;
            }
            job.reachPos = reach;
            maid.getNavigationManager().getBasicNavigation()
                    .moveTo(reach.getX() + 0.5D, reach.getY(), reach.getZ() + 0.5D, 1.0D);
            job.navCooldown = 20;
        }
        if (job.reachPos != null) {
            maid.getMoveControl().setWantedPosition(
                    job.reachPos.getX() + 0.5D, job.reachPos.getY(), job.reachPos.getZ() + 0.5D, 1.0D);
        }
        if (job.lastMaidPos != null && maid.distanceToSqr(job.lastMaidPos) < 0.25D) {
            job.stuckTicks++;
        } else {
            job.stuckTicks = 0;
        }
        job.lastMaidPos = maid.position();
        if (job.stuckTicks > 40 && job.reachPos != null) {
            forceNear(job, target);
            return false;
        }
        return false;
    }

    /**
     * 兜底传送：在目标附近找一个能站的位置（找不到就放宽到 3 格），直接把人放过去。
     * 这是"走不到就送到"的保险，避免运输工站在半路发呆。
     */
    private static void forceNear(Job job, BlockPos target) {
        EntityMaid maid = job.maid;
        if (maid == null) return;
        BlockPos reach = findReachPos(job.level, target, maid);
        if (reach == null) {
            for (int dy = 0; dy <= 2 && reach == null; dy++) {
                for (int dx = -3; dx <= 3 && reach == null; dx++) {
                    for (int dz = -3; dz <= 3; dz++) {
                        BlockPos p = target.offset(dx, dy, dz);
                        if (!job.level.isLoaded(p)) continue;
                        if (!job.level.getBlockState(p).isAir()) continue;
                        if (!job.level.getBlockState(p.above()).isAir()) continue;
                        if (p.getY() < job.level.getMinBuildHeight()) continue;
                        reach = p;
                        break;
                    }
                }
            }
        }
        if (reach == null) reach = target.above();
        maid.teleportTo(reach.getX() + 0.5D, reach.getY(), reach.getZ() + 0.5D);
        stopNav(job);
    }

    private static void stopNav(Job job) {
        if (job.maid != null) job.maid.getNavigationManager().getBasicNavigation().stop();
        job.reachPos = null;
        job.lastMaidPos = null;
        job.stuckTicks = 0;
        job.moveTicks = 0;
        job.navCooldown = 0;
        job.bestDistSqr = Double.MAX_VALUE;
        job.progressTick = 0;
        job.reachMiss = 0;
    }

    /**
     * 运输工：矿口箱 → 仓库箱往返搬。矿工全部完工且矿口箱空了就收工。
     */
    private static void tickHauler(Job job) {
        EntityMaid maid = job.maid;
        if (maid == null || maid.isRemoved() || !maid.isAlive()) {
            job.status = "PAUSED";
            job.message = "运输女仆不在了，任务暂停";
            return;
        }
        Container dropChest = ChestLogistics.containerAt(job.level, job.dropChest);
        Container storeChest = ChestLogistics.containerAt(job.level, job.storeChest);
        if (dropChest == null || storeChest == null) {
            job.status = "PAUSED";
            job.message = "矿口或仓库的箱子不见了，放回箱子后调用 resume_task";
            return;
        }
        job.currentPos = job.haulPhase == 2 ? job.storeChest : job.dropChest;

        boolean minersDone = true;
        for (Job other : currentJobs) {
            if (other == job) continue;
            if (!"SUCCEEDED".equals(other.status)) {
                minersDone = false;
                break;
            }
        }

        if (job.haulPhase == 0) {
            if (dropChest.isEmpty()) {
                if (minersDone) {
                    finish(job);
                    job.message = "运输完成，矿口箱已清空";
                    return;
                }
                // 矿工还在挖：站到仓库旁边等着，别堵在矿道口。
                if (job.storeChest != null) stepToward(job, job.storeChest, 36.0D);
                return;
            }
            job.haulPhase = 1;
            stopNav(job);
            return;
        }

        if (job.haulPhase == 1) {
            if (!stepToward(job, job.dropChest, 25.0D)) return;
            if (ChestLogistics.freeSlots(maid) <= 1) {
                job.haulPhase = 2; // 背包没空间先去仓库腾一下
                stopNav(job);
                return;
            }
            int moved = ChestLogistics.withdrawIntoMaid(dropChest, maid, 2304);
            if (moved <= 0) {
                job.haulPhase = 0;
                stopNav(job);
                return;
            }
            job.haulPhase = 2;
            stopNav(job);
            return;
        }

        if (!stepToward(job, job.storeChest, 25.0D)) return;
        int put = depositWarehouse(job, maid);
        job.dumped += put;
        if (put > 0) job.trips++;
        job.haulPhase = 0;
        stopNav(job);
        if (ChestLogistics.nonToolItemCount(maid) > 0) {
            job.status = "PAUSED";
            job.message = "仓库箱都满了，16 格内没有能塞货的箱子；清一口箱子或再放一个，然后调用 resume_task";
        }
    }

    /**
     * 往仓库区塞货：当前仓库箱塞不下就就近换下一口还有空位的箱子，
     * 直到手上清空或者附近再也找不到能塞的箱子。返回总共存进去多少个。
     */
    private static int depositWarehouse(Job job, EntityMaid maid) {
        int total = 0;
        int rounds = 0;
        while (rounds++ < 8) {
            Container chest = ChestLogistics.containerAt(job.level, job.storeChest);
            int put = ChestLogistics.depositMaidInto(maid, chest);
            total += put;
            if (ChestLogistics.nonToolItemCount(maid) <= 0) break;
            if (put > 0) continue;  // 这口箱子里还有位置，接着往这口塞
            BlockPos alt = ChestLogistics.findContainerWithSpace(job.level, job.storeChest, 16,
                    job.storeChest, job.dropChest);
            if (alt == null) break;
            job.storeChest = alt;
        }
        return total;
    }

    /**
     * 挖到矿时把整条相连矿脉加进队列（6 方向连通，单脉上限 veinCap、单任务上限 512）。
     */
    private static void expandVein(Job job, BlockPos origin) {
        if (!job.veinExpand || job.veinCap <= 0) return;
        int remaining = Math.min(job.veinCap, 512 - job.veinExtraUsed);
        if (remaining <= 0) return;
        Set<BlockPos> visited = new HashSet<>();
        ArrayDeque<BlockPos> queue = new ArrayDeque<>();
        List<BlockPos> extra = new ArrayList<>();
        visited.add(origin);
        queue.add(origin);
        while (!queue.isEmpty() && extra.size() < remaining) {
            BlockPos cur = queue.poll();
            for (Direction dir : Direction.values()) {
                BlockPos next = cur.relative(dir);
                if (!visited.add(next)) continue;
                if (!job.level.isLoaded(next)) continue;
                BlockState state = job.level.getBlockState(next);
                if (state.isAir() || !isOre(state)) continue;
                if (isProtected(state)) continue;
                if (job.seen != null && job.seen.contains(next)) continue;
                extra.add(next);
                queue.add(next);
                if (extra.size() >= remaining) break;
            }
        }
        if (extra.isEmpty()) return;
        job.positions.addAll(Math.min(job.index + 1, job.positions.size()), extra);
        if (job.seen == null) job.seen = new HashSet<>();
        job.seen.addAll(extra);
        job.total += extra.size();
        job.veinExtraUsed += extra.size();
        job.veinExtra += extra.size();
    }

    /**
     * 从树根开始把整棵树的原木一起放倒，掉落物逐个收集。
     * 树根已经由 tickMaid 挖掉，这里只处理剩余原木。
     */
    private static int fellTree(Job job, BlockPos base) {
        Set<BlockPos> logs = new HashSet<>();
        ArrayDeque<BlockPos> queue = new ArrayDeque<>();
        queue.add(base);
        logs.add(base);
        while (!queue.isEmpty()) {
            BlockPos pos = queue.poll();
            for (int dx = -1; dx <= 1; dx++) {
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        if (Math.abs(dx) + Math.abs(dy) + Math.abs(dz) != 1) continue;
                        BlockPos next = pos.offset(dx, dy, dz);
                        if (!logs.add(next)) continue;
                        if (job.level.getBlockState(next).is(BlockTags.LOGS)) {
                            queue.add(next);
                        }
                    }
                }
            }
        }

        int removed = 0;
        for (BlockPos pos : logs) {
            if (pos.equals(base)) continue;
            BlockState state = job.level.getBlockState(pos);
            if (!state.is(BlockTags.LOGS) || isProtected(state)) continue;
            if (!job.level.destroyBlock(pos, true, job.maid)) {
                job.skipped++;
                continue;
            }
            removed++;
            if (!collectNear(job, pos)) {
                job.status = "PAUSED";
                job.message = "背包已满，清理空间后调用 resume_task";
                return removed;
            }
        }
        return removed;
    }

    private static void clearTreeLeaves(Job job, BlockPos base) {
        int removed = 0;
        for (int dx = -3; dx <= 3; dx++) {
            for (int dz = -3; dz <= 3; dz++) {
                for (int dy = 0; dy <= 8; dy++) {
                    BlockPos pos = base.offset(dx, dy, dz);
                    BlockState state = job.level.getBlockState(pos);
                    if (!isLeaves(state) || isProtected(state)) continue;
                    if (job.level.destroyBlock(pos, true, job.maid)) {
                        removed++;
                        if (!collectNear(job, pos)) {
                            job.status = "PAUSED";
                            job.message = "背包已满，清理空间后调用 resume_task";
                            return;
                        }
                    }
                }
            }
        }
    }

    private static void replantTree(Job job, BlockPos base, BlockState logState) {
        Block sapling = saplingForLog(logState);
        if (sapling == null) return;
        if (!job.level.getBlockState(base).isAir()) return;
        BlockState soil = job.level.getBlockState(base.below());
        if (soil.isAir() || !soil.getFluidState().isEmpty()) return;

        Item saplingItem = Item.BY_BLOCK.get(sapling);
        if (saplingItem == null || saplingItem == Items.AIR) return;
        if (!consumeSapling(job, saplingItem)) return;
        job.level.setBlockAndUpdate(base, sapling.defaultBlockState());
    }

    private static boolean consumeSapling(Job job, Item sapling) {
        IItemHandler maidInv = job.maid == null ? null : job.maid.getAvailableBackpackInv();
        if (maidInv != null) {
            for (int slot = 0; slot < maidInv.getSlots(); slot++) {
                ItemStack stack = maidInv.getStackInSlot(slot);
                if (stack.getItem() == sapling && !stack.isEmpty()) {
                    maidInv.extractItem(slot, 1, false);
                    return true;
                }
            }
        }
        for (int slot = 0; slot < job.player.getInventory().getContainerSize(); slot++) {
            ItemStack stack = job.player.getInventory().getItem(slot);
            if (stack.getItem() == sapling && !stack.isEmpty()) {
                stack.shrink(1);
                return true;
            }
        }
        return false;
    }

    private static Block saplingForLog(BlockState logState) {
        String path = logState.getBlock().builtInRegistryHolder().key().location().getPath();
        if (path.contains("dark_oak")) return Blocks.DARK_OAK_SAPLING;
        if (path.contains("oak")) return Blocks.OAK_SAPLING;
        if (path.contains("spruce")) return Blocks.SPRUCE_SAPLING;
        if (path.contains("birch")) return Blocks.BIRCH_SAPLING;
        if (path.contains("jungle")) return Blocks.JUNGLE_SAPLING;
        if (path.contains("acacia")) return Blocks.ACACIA_SAPLING;
        if (path.contains("mangrove")) return Blocks.MANGROVE_PROPAGULE;
        if (path.contains("cherry")) return Blocks.CHERRY_SAPLING;
        return null;
    }

    private static void skipMaidBlock(Job job) {
        job.index++;
        job.skipped++;
        job.maidPhase = 0;
        job.navCooldown = 0;
        job.reachPos = null;
        job.lastMaidPos = null;
        job.stuckTicks = 0;
        job.moveTicks = 0;
        if (job.maid != null) job.maid.setSwingingArms(false);
    }

    /**
     * 给女仆换一把对当前方块有效的工具。
     * 优先用现有工具（主手/背包/玩家背包）；generate 策略下没有工具就直接生成铁质工具。
     */
    private static void equipBestTool(Job job, BlockState sample) {
        if (job.maid == null) return;
        ItemStack current = job.maid.getMainHandItem();
        if (isGoodTool(current, sample)) {
            job.toolName = current.getHoverName().getString();
            return;
        }

        int bestSlot = -1;
        float bestSpeed = 0.0F;
        IItemHandler maidInv = job.maid.getAvailableBackpackInv();
        for (int slot = 0; slot < maidInv.getSlots(); slot++) {
            ItemStack stack = maidInv.getStackInSlot(slot);
            if (!isGoodTool(stack, sample)) continue;
            float speed = stack.getDestroySpeed(sample);
            if (speed > bestSpeed) {
                bestSpeed = speed;
                bestSlot = slot;
            }
        }
        if (bestSlot >= 0) {
            ItemStack tool = maidInv.extractItem(bestSlot, maidInv.getStackInSlot(bestSlot).getCount(), false);
            if (!tool.isEmpty()) {
                job.originalMainHand = current.copy();
                job.maid.setItemInHand(InteractionHand.MAIN_HAND, tool);
                job.toolEquipped = true;
                job.toolFromPlayer = false;
                job.toolGenerated = false;
                job.toolSourceSlot = bestSlot;
                job.toolName = tool.getHoverName().getString();
                return;
            }
        }

        int playerSlot = -1;
        // 挖矿任务不借用玩家背包里的工具：换方块类型时会把工具塞回玩家背包，
        // 玩家就会看到镐子铲子在自己背包里跳来跳去。挖矿只用女仆自己的工具或生成。
        if (!"mine".equals(job.mode)) {
            bestSpeed = 0.0F;
            for (int slot = 0; slot < job.player.getInventory().getContainerSize(); slot++) {
                ItemStack stack = job.player.getInventory().getItem(slot);
                if (!isGoodTool(stack, sample)) continue;
                float speed = stack.getDestroySpeed(sample);
                if (speed > bestSpeed) {
                    bestSpeed = speed;
                    playerSlot = slot;
                }
            }
        }
        if (playerSlot >= 0) {
            ItemStack tool = job.player.getInventory().getItem(playerSlot).copy();
            job.player.getInventory().setItem(playerSlot, ItemStack.EMPTY);
            job.originalMainHand = current.copy();
            job.maid.setItemInHand(InteractionHand.MAIN_HAND, tool);
            job.toolEquipped = true;
            job.toolFromPlayer = true;
            job.toolGenerated = false;
            job.toolSourceSlot = playerSlot;
            job.toolName = tool.getHoverName().getString();
            return;
        }

        if ("generate".equals(job.toolPolicy)) {
            ItemStack tool = createToolFor(sample);
            if (!tool.isEmpty()) {
                job.originalMainHand = current.copy();
                job.maid.setItemInHand(InteractionHand.MAIN_HAND, tool);
                job.toolEquipped = true;
                job.toolFromPlayer = false;
                job.toolGenerated = true;
                job.toolSourceSlot = -1;
                job.toolName = tool.getHoverName().getString() + "（生成）";
                return;
            }
        }

        job.toolName = current.isEmpty() ? "徒手（未找到工具）" : current.getHoverName().getString() + "（不是有效工具）";
    }

    private static ItemStack createToolFor(BlockState state) {
        if (state.is(BlockTags.MINEABLE_WITH_AXE)) return new ItemStack(Items.IRON_AXE);
        if (state.is(BlockTags.MINEABLE_WITH_PICKAXE)) return new ItemStack(Items.IRON_PICKAXE);
        if (state.is(BlockTags.MINEABLE_WITH_SHOVEL)) return new ItemStack(Items.IRON_SHOVEL);
        if (state.is(BlockTags.MINEABLE_WITH_HOE)) return new ItemStack(Items.IRON_HOE);
        return new ItemStack(Items.IRON_SHOVEL);
    }

    /**
     * 每块开始前检查工具；工具坏了或换方块类型时重新选/生成。
     */
    private static void ensureTool(Job job, BlockState state) {
        if (job.maid == null) return;
        ItemStack hand = job.maid.getMainHandItem();
        if (isGoodTool(hand, state)) {
            job.toolName = hand.getHoverName().getString();
            return;
        }
        if (job.toolEquipped) {
            if (job.toolGenerated) {
                ItemStack oldTool = hand.copy();
                job.maid.setItemInHand(InteractionHand.MAIN_HAND, job.originalMainHand.copy());
                if (!oldTool.isEmpty()) {
                    ItemStack leftover = insertIntoMaid(job.maid, oldTool);
                    if (!leftover.isEmpty()) job.maid.spawnAtLocation(leftover);
                }
                job.toolEquipped = false;
                job.toolGenerated = false;
                job.originalMainHand = ItemStack.EMPTY;
            } else {
                restoreTool(job);
            }
        }
        equipBestTool(job, state);
    }

    private static boolean isGoodTool(ItemStack stack, BlockState state) {
        if (stack.isEmpty()) return false;
        ItemStack preferred = createToolFor(state);
        return preferred.getItem().getClass().isInstance(stack.getItem())
                && stack.getDestroySpeed(state) > 1.0F;
    }

    private static void restoreTool(Job job) {
        if (!job.toolEquipped || job.maid == null || job.maid.isRemoved()) return;
        if (job.toolGenerated) {
            ItemStack generated = job.maid.getMainHandItem().copy();
            job.maid.setItemInHand(InteractionHand.MAIN_HAND, job.originalMainHand.copy());
            if (!generated.isEmpty()) {
                ItemStack leftover = insertIntoMaid(job.maid, generated);
                if (!leftover.isEmpty()) job.maid.spawnAtLocation(leftover);
            }
            job.toolEquipped = false;
            job.toolGenerated = false;
            job.originalMainHand = ItemStack.EMPTY;
            return;
        }
        ItemStack tool = job.maid.getMainHandItem().copy();
        job.maid.setItemInHand(InteractionHand.MAIN_HAND, job.originalMainHand.copy());
        if (!tool.isEmpty()) {
            if (job.toolFromPlayer) {
                if (!job.player.getInventory().add(tool)) {
                    job.player.drop(tool, false);
                }
            } else {
                ItemStack leftover = insertIntoMaid(job.maid, tool);
                if (!leftover.isEmpty()) {
                    job.maid.spawnAtLocation(leftover);
                }
            }
        }
        job.toolEquipped = false;
    }

    private static int miningTicks(Job job, BlockState state) {
        float hardness = state.getDestroySpeed(job.level, job.currentPos);
        if (hardness < 0.0F) return 1;
        ItemStack tool = job.maid.getMainHandItem();
        float speed = Math.max(1.0F, tool.getDestroySpeed(state));
        float factor = isGoodTool(tool, state) ? 30.0F : 100.0F;
        int ticks = (int) Math.ceil(hardness * factor / speed);
        return Math.max(1, Math.min(ticks, 240));
    }

    private static void damageTool(Job job, BlockState state) {
        ItemStack tool = job.maid.getMainHandItem();
        if (!tool.isEmpty() && isGoodTool(tool, state)) {
            tool.hurtAndBreak(1, job.maid, entity -> { });
        }
    }

    private static BlockPos findReachPos(ServerLevel level, BlockPos target) {
        return findReachPos(level, target, null);
    }

    /**
     * 在目标周围 5×5×5 内找安全落脚点，而不是只看紧贴的 10 个位置。
     * 这样树根被草/雪/台阶挡住、矿道口有斜坡时，女仆仍能找到一个可站立的位置；
     * 有女仆时优先选离她最近的点，减少绕路。
     */
    private static BlockPos findReachPos(ServerLevel level, BlockPos target, EntityMaid maid) {
        BlockPos best = null;
        double bestScore = Double.MAX_VALUE;
        for (int dx = -2; dx <= 2; dx++) {
            for (int dy = -2; dy <= 2; dy++) {
                for (int dz = -2; dz <= 2; dz++) {
                    BlockPos candidate = target.offset(dx, dy, dz);
                    if (!level.isLoaded(candidate)) continue;
                    if (!isSafeStand(level, candidate)) continue;
                    double dist = candidate.distSqr(target);
                    double score = dist;
                    if (maid != null) {
                        score += candidate.distSqr(maid.blockPosition()) * 0.08D;
                    }
                    if (score < bestScore) {
                        bestScore = score;
                        best = candidate;
                    }
                }
            }
        }
        return best;
    }

    private static void finish(Job job) {
        collectNear(job, job.currentPos == null ? job.player.blockPosition() : job.currentPos);
        ensureMaidSafe(job);
        job.status = "SUCCEEDED";
        job.message = job.treeMode ? "砍树完成" : "fill".equals(job.mode) ? "填方完成"
                : "build".equals(job.mode) ? "建房完成"
                : "buildMaid".equals(job.mode) ? "女仆建房完成"
                : currentSpec != null && "plan".equals(currentSpec.mode) && "shelterMaid".equals(job.mode) ? "蓝图建造完成"
                : "shelter".equals(job.mode) || "shelterMaid".equals(job.mode) ? "木屋/庇护所完成"
                : "level".equals(job.mode) ? "整平完成"
                : "mine".equals(job.mode) ? "矿道完成" : "清地完成";
        stopMaid(job);
    }

    private static void finishGroup() {
        if (currentJobs.isEmpty()) return;
        if (currentSpec != null && currentSpec.groupFinished) return;
        if (currentSpec != null) currentSpec.groupFinished = true;
        String message = "全部完成";
        if (currentSpec != null && currentSpec.storeToChest
                && ("trees".equals(currentSpec.mode) || "mine".equals(currentSpec.mode))) {
            List<EntityMaid> maids = new ArrayList<>();
            for (Job job : currentJobs) {
                if (job.maid != null && !job.maid.isRemoved()) maids.add(job.maid);
            }
            try {
                String deposit = ChestLogistics.depositTask(currentJobs.get(0).level, currentJobs.get(0).player,
                        maids, currentSpec.centerX, currentSpec.centerZ, 16);
                if (deposit != null && !deposit.isBlank()) message += "；" + deposit;
            } catch (RuntimeException e) {
                message += "；自动存箱失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            }
        }
        if (currentSpec != null && ("shelter".equals(currentSpec.mode) || "shelterMaid".equals(currentSpec.mode))) {
            // 建房结束，把女仆背包里剩下的木料/砖块自动塞回附近箱子
            try {
                ServerLevel lvl = currentJobs.get(0).level;
                BlockPos base = new BlockPos(currentSpec.centerX, currentSpec.targetY + 1, currentSpec.centerZ);
                BlockPos chestPos = ChestLogistics.findContainerWithSpace(lvl, base, 24);
                if (chestPos != null) {
                    Container container = ChestLogistics.containerAt(lvl, chestPos);
                    int moved = 0;
                    for (Job job : currentJobs) {
                        if (job.maid != null && !job.maid.isRemoved() && container != null) {
                            moved += ChestLogistics.depositMaidInto(job.maid, container);
                        }
                    }
                    if (moved > 0) {
                        message += "；余料已入库 " + moved + " 个到 " + chestPos.toShortString();
                    }
                }
            } catch (RuntimeException e) {
                message += "；余料入库失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            }
        }
        currentJobs.get(0).message = message;
        deleteSave();
        String queueNote = startNextQueued(currentJobs.get(0).player);
        if (!queueNote.isEmpty()) {
            MaidMcpMod.LOGGER.info("[maidmcp] {}", queueNote);
        }
    }

    private static void pauseForHealth(Job job) {
        job.healthPaused = true;
        job.status = "PAUSED";
        job.message = "女仆血量低于 4 颗心，已暂停并传回主人身边；回到 6 颗心后自动继续";
        if (job.maid != null && !job.maid.isRemoved()) {
            job.maid.getNavigationManager().getBasicNavigation().stop();
            job.maid.setSwingingArms(false);
            ServerPlayer owner = job.player;
            if (owner != null) {
                BlockPos safe = findSafeStandNear(job.level, owner.blockPosition(), 3);
                if (safe != null) {
                    job.maid.teleportTo(safe.getX() + 0.5D, safe.getY(), safe.getZ() + 0.5D);
                } else {
                    job.maid.teleportTo(owner.getX(), owner.getY(), owner.getZ());
                }
            }
        }
        MaidMcpMod.LOGGER.warn("[maidmcp] 女仆血量 {}，暂停任务 {} 并传回主人身边", job.maid == null ? 0 : job.maid.getHealth(), job.id);
        save();
    }

    private static void stopMaid(Job job) {
        if (job.maid == null) return;
        job.maid.getNavigationManager().getBasicNavigation().stop();
        job.maid.setSwingingArms(false);
        restoreTool(job);
        restoreMaidTask(job);
    }

    private static void ensureMaidSafe(Job job) {
        if (job.maid == null || job.maid.isRemoved()) return;
        if (isSafeStand(job.level, job.maid.blockPosition())) return;
        BlockPos center = job.currentPos == null ? job.player.blockPosition() : job.currentPos;
        BlockPos safe = findSafeStandNear(job.level, center, 4);
        if (safe == null) safe = findSafeStandNear(job.level, job.player.blockPosition(), 4);
        if (safe != null) {
            job.maid.teleportTo(safe.getX() + 0.5D, safe.getY(), safe.getZ() + 0.5D);
            job.maid.getNavigationManager().getBasicNavigation().stop();
        }
    }

    private static BlockPos findSafeStandNear(ServerLevel level, BlockPos center, int radius) {
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        for (int r = 0; r <= radius; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (r > 0 && Math.abs(dx) != r && Math.abs(dz) != r) continue;
                    for (int dy = 1; dy >= -2; dy--) {
                        cursor.set(center.getX() + dx, center.getY() + dy, center.getZ() + dz);
                        if (!level.isLoaded(cursor)) continue;
                        if (isSafeStand(level, cursor)) return cursor.immutable();
                    }
                }
            }
        }
        return null;
    }

    private static boolean isSafeStand(ServerLevel level, BlockPos feet) {
        if (!level.isLoaded(feet)) return false;
        if (!level.getBlockState(feet).isAir()) return false;
        if (!level.getBlockState(feet.above()).isAir()) return false;
        BlockState below = level.getBlockState(feet.below());
        return !below.isAir() && below.getFluidState().isEmpty();
    }

    private static boolean hasActiveTask() {
        for (Job job : currentJobs) {
            if (job != null && isActive(job.status)) return true;
        }
        return false;
    }

    /**
     * 正在执行 maidmcp 任务的女仆在任务期间免伤（由 MaidMcpMod 的 LivingAttackEvent 调用）。
     * 走事件而不是 setInvulnerable，避免无敌状态被写进实体 NBT、退游后永久生效。
     */
    public static boolean isTaskGuarded(Entity entity) {
        if (entity == null) return false;
        for (Job job : currentJobs) {
            if (job == null || job.maid != entity) continue;
            if (isActive(job.status)) return true;
        }
        return false;
    }

    private static String activeTaskId() {
        if (!currentJobs.isEmpty()) return currentJobs.get(0).id;
        return pendingTask == null ? "-" : pendingTask.id;
    }

    private static String activeTaskStatus() {
        if (!currentJobs.isEmpty()) return aggregateStatus();
        return pendingTask == null ? "IDLE" : pendingTask.status;
    }

    private static int aggregateTotal() {
        int total = 0;
        for (Job job : currentJobs) total += job.total;
        return total;
    }

    private static int aggregateDone() {
        int done = currentSpec == null ? 0 : currentSpec.restoredDone;
        for (Job job : currentJobs) done += job.done;
        return done;
    }

    private static int aggregateSkipped() {
        int skipped = currentSpec == null ? 0 : currentSpec.restoredSkipped;
        for (Job job : currentJobs) skipped += job.skipped;
        return skipped;
    }

    private static int aggregateCollected() {
        int collected = currentSpec == null ? 0 : currentSpec.restoredCollected;
        for (Job job : currentJobs) collected += job.collected;
        return collected;
    }

    private static String aggregateStatus() {
        if (currentJobs.isEmpty()) return pendingTask == null ? "IDLE" : pendingTask.status;
        boolean running = false;
        boolean paused = false;
        boolean cancelled = false;
        boolean succeeded = true;
        for (Job job : currentJobs) {
            if ("RUNNING".equals(job.status)) running = true;
            if ("PAUSED".equals(job.status)) paused = true;
            if ("CANCELLED".equals(job.status)) cancelled = true;
            if (!"SUCCEEDED".equals(job.status)) succeeded = false;
        }
        if (running) return "RUNNING";
        if (paused) return "PAUSED";
        if (cancelled) return "CANCELLED";
        if (succeeded) return "SUCCEEDED";
        return currentJobs.get(0).status;
    }

    private static boolean allSucceeded() {
        if (currentJobs.isEmpty()) return false;
        for (Job job : currentJobs) {
            if (!"SUCCEEDED".equals(job.status)) return false;
        }
        return true;
    }

    private static List<EntityMaid> findNearestMaids(ServerPlayer player, int max) {
        List<EntityMaid> maids = player.level().getEntitiesOfClass(
                EntityMaid.class, player.getBoundingBox().inflate(32.0D));
        maids.sort(Comparator.comparingDouble(maid -> maid.distanceToSqr(player)));
        if (maids.size() > max) {
            return new ArrayList<>(maids.subList(0, max));
        }
        return new ArrayList<>(maids);
    }

    private static List<EntityMaid> findSavedMaids(ServerPlayer player, List<String> uuids) {
        if (uuids == null || uuids.isEmpty()) return List.of();
        Set<String> wanted = new HashSet<>(uuids);
        List<EntityMaid> maids = player.level().getEntitiesOfClass(
                EntityMaid.class, player.getBoundingBox().inflate(64.0D));
        List<EntityMaid> result = new ArrayList<>();
        for (EntityMaid maid : maids) {
            if (wanted.contains(maid.getUUID().toString())) result.add(maid);
        }
        return result;
    }

    /**
     * 解析“矿口箱/仓库箱”：传了 dropChestX/Y/Z 就用指定坐标（允许 y 上下浮动几格找箱子），
     * 否则在 fallback 附近找最近的箱子。
     */
    private static BlockPos resolveChest(JsonObject args, String prefix, ServerLevel level,
                                         int fallbackX, int fallbackY, int fallbackZ,
                                         int radius, BlockPos exclude) {
        if (args != null && args.has(prefix + "X") && args.has(prefix + "Z")) {
            int x = intArg(args, prefix + "X", fallbackX);
            int y = intArg(args, prefix + "Y", fallbackY);
            int z = intArg(args, prefix + "Z", fallbackZ);
            for (int dy = 0; dy <= 3; dy++) {
                BlockPos up = new BlockPos(x, y + dy, z);
                if (ChestLogistics.containerAt(level, up) != null) return up;
                if (dy == 0) continue;
                BlockPos down = new BlockPos(x, y - dy, z);
                if (ChestLogistics.containerAt(level, down) != null) return down;
            }
            throw new IllegalStateException(prefix + " 指定的位置没有箱子：" + x + "," + y + "," + z);
        }
        return ChestLogistics.findContainerNear(level, fallbackX, fallbackY, fallbackZ, radius, exclude);
    }

    /**
     * 选运输女仆：先按 UUID（存档恢复用），再按名字包含，最后退回“离玩家最远的一只”
     * ——通常那只已经在基地，不用把她从矿道里叫回来。
     */
    private static EntityMaid pickHauler(List<EntityMaid> maids, String name, String uuid) {
        if (uuid != null && !uuid.isBlank()) {
            for (EntityMaid maid : maids) {
                if (uuid.equals(maid.getUUID().toString())) return maid;
            }
        }
        if (name != null && !name.isBlank()) {
            EntityMaid best = null;
            for (EntityMaid maid : maids) {
                if (!maid.getName().getString().contains(name)) continue;
                if (best == null) best = maid;
            }
            if (best != null) return best;
        }
        return maids.get(maids.size() - 1);
    }

    private static Map<EntityMaid, List<BlockPos>> assignMineColumns(List<List<BlockPos>> columns,
                                                                     List<EntityMaid> maids) {
        Map<EntityMaid, List<BlockPos>> result = new LinkedHashMap<>();
        for (EntityMaid maid : maids) result.put(maid, new ArrayList<>());
        if (maids.isEmpty() || columns.isEmpty()) return result;
        int cap = (int) Math.ceil((double) columns.size() / maids.size());
        for (List<BlockPos> column : columns) {
            double cx = 0.0D;
            double cy = 0.0D;
            double cz = 0.0D;
            for (BlockPos pos : column) {
                cx += pos.getX();
                cy += pos.getY();
                cz += pos.getZ();
            }
            cx /= column.size();
            cy /= column.size();
            cz /= column.size();

            EntityMaid best = null;
            double bestScore = Double.MAX_VALUE;
            for (EntityMaid maid : maids) {
                int count = result.get(maid).size();
                if (count >= cap) continue;
                double score = maid.distanceToSqr(cx, cy, cz) * (1.0D + count * 0.15D);
                if (score < bestScore) {
                    bestScore = score;
                    best = maid;
                }
            }
            if (best == null) {
                double nearest = Double.MAX_VALUE;
                for (EntityMaid maid : maids) {
                    double dist = maid.distanceToSqr(cx, cy, cz);
                    if (dist < nearest) {
                        nearest = dist;
                        best = maid;
                    }
                }
            }
            if (best != null) result.get(best).addAll(column);
        }
        return result;
    }

    private static Map<EntityMaid, List<BlockPos>> assignPositions(List<BlockPos> positions, List<EntityMaid> maids) {
        Map<EntityMaid, List<BlockPos>> result = new LinkedHashMap<>();
        for (EntityMaid maid : maids) result.put(maid, new ArrayList<>());
        if (maids.isEmpty() || positions.isEmpty()) return result;
        int cap = (int) Math.ceil((double) positions.size() / maids.size());
        for (BlockPos pos : positions) {
            EntityMaid best = null;
            double bestScore = Double.MAX_VALUE;
            for (EntityMaid maid : maids) {
                int count = result.get(maid).size();
                if (count >= cap) continue;
                double dist = pos.distSqr(maid.blockPosition());
                double score = dist * (1.0D + count * 0.15D);
                if (score < bestScore) {
                    bestScore = score;
                    best = maid;
                }
            }
            if (best == null) {
                double nearest = Double.MAX_VALUE;
                for (EntityMaid maid : maids) {
                    double dist = pos.distSqr(maid.blockPosition());
                    if (dist < nearest) {
                        nearest = dist;
                        best = maid;
                    }
                }
            }
            if (best != null) result.get(best).add(pos);
        }
        return result;
    }

    private static Map<EntityMaid, List<TreeInfo>> assignTrees(List<TreeInfo> trees, List<EntityMaid> maids) {
        Map<EntityMaid, List<TreeInfo>> result = new LinkedHashMap<>();
        for (EntityMaid maid : maids) result.put(maid, new ArrayList<>());
        if (maids.isEmpty() || trees.isEmpty()) return result;
        int cap = (int) Math.ceil((double) trees.size() / maids.size());
        for (TreeInfo tree : trees) {
            EntityMaid best = null;
            double bestScore = Double.MAX_VALUE;
            for (EntityMaid maid : maids) {
                int count = result.get(maid).size();
                if (count >= cap) continue;
                double dist = tree.base.distSqr(maid.blockPosition());
                double score = dist * (1.0D + count * 0.15D);
                if (score < bestScore) {
                    bestScore = score;
                    best = maid;
                }
            }
            if (best == null) {
                double nearest = Double.MAX_VALUE;
                for (EntityMaid maid : maids) {
                    double dist = tree.base.distSqr(maid.blockPosition());
                    if (dist < nearest) {
                        nearest = dist;
                        best = maid;
                    }
                }
            }
            if (best != null) result.get(best).add(tree);
        }
        return result;
    }

    private static Map<EntityMaid, List<BuildColumn>> assignColumns(List<BuildColumn> columns, List<EntityMaid> maids) {
        Map<EntityMaid, List<BuildColumn>> result = new LinkedHashMap<>();
        for (EntityMaid maid : maids) result.put(maid, new ArrayList<>());
        if (maids.isEmpty() || columns.isEmpty()) return result;
        int cap = (int) Math.ceil((double) columns.size() / maids.size());
        for (BuildColumn column : columns) {
            EntityMaid best = null;
            double bestScore = Double.MAX_VALUE;
            for (EntityMaid maid : maids) {
                int count = result.get(maid).size();
                if (count >= cap) continue;
                double dist = column.center().distSqr(maid.blockPosition());
                double score = dist * (1.0D + count * 0.15D);
                if (score < bestScore) {
                    bestScore = score;
                    best = maid;
                }
            }
            if (best == null) {
                double nearest = Double.MAX_VALUE;
                for (EntityMaid maid : maids) {
                    double dist = column.center().distSqr(maid.blockPosition());
                    if (dist < nearest) {
                        nearest = dist;
                        best = maid;
                    }
                }
            }
            if (best != null) result.get(best).add(column);
        }
        return result;
    }

    private static void flattenColumns(List<BuildColumn> columns, List<BlockPos> positions, List<BlockState> states) {
        for (BuildColumn column : columns) {
            positions.addAll(column.positions);
            states.addAll(column.states);
        }
    }

    private static void flattenColumns(List<BuildColumn> columns, List<BlockPos> positions, List<BlockState> states,
                                       List<Item> items, List<Boolean> consumes) {
        for (BuildColumn column : columns) {
            positions.addAll(column.positions);
            states.addAll(column.states);
            items.addAll(column.items);
            consumes.addAll(column.consumes);
        }
    }

    private static boolean nearAnyMaid(int x, int z, List<EntityMaid> maids) {
        for (EntityMaid maid : maids) {
            if (nearEntity(x, z, maid)) return true;
        }
        return false;
    }

    private static List<MaterialSlot> collectShelterSources(ServerLevel level, ServerPlayer player,
                                                            List<EntityMaid> maids, String source,
                                                            int centerX, int centerZ, int baseY, int radius) {
        return collectShelterSources(level, player, maids, source, centerX, centerZ, baseY, radius, false);
    }

    private static List<MaterialSlot> collectShelterSources(ServerLevel level, ServerPlayer player,
                                                            List<EntityMaid> maids, String source,
                                                            int centerX, int centerZ, int baseY, int radius,
                                                            boolean forHouse) {
        List<MaterialSlot> slots = new ArrayList<>();
        boolean usePlayer = "auto".equals(source) || "player".equals(source);
        boolean useMaid = "auto".equals(source) || "maid".equals(source);
        boolean useChest = "auto".equals(source) || "chest".equals(source);

        if (usePlayer) {
            for (int slot = 0; slot < player.getInventory().getContainerSize(); slot++) {
                ItemStack stack = player.getInventory().getItem(slot);
                if (isShelterMaterial(level, player.blockPosition(), stack, forHouse)) {
                    slots.add(new MaterialSlot(null, null, player, slot, stack.getItem()));
                }
            }
        }
        if (useMaid) {
            for (EntityMaid maid : maids) {
                IItemHandler inv = maid.getAvailableBackpackInv();
                for (int slot = 0; slot < inv.getSlots(); slot++) {
                    ItemStack stack = inv.getStackInSlot(slot);
                    if (isShelterMaterial(level, maid.blockPosition(), stack, forHouse)) {
                        slots.add(new MaterialSlot(null, inv, null, slot, stack.getItem()));
                    }
                }
            }
        }
        if (useChest) {
            BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
            for (int x = centerX - radius; x <= centerX + radius; x++) {
                for (int z = centerZ - radius; z <= centerZ + radius; z++) {
                    for (int y = baseY - 2; y <= baseY + 3; y++) {
                        cursor.set(x, y, z);
                        if (!isContainerBlock(level.getBlockState(cursor))) continue;
                        BlockEntity blockEntity = level.getBlockEntity(cursor);
                        if (!(blockEntity instanceof Container container)) continue;
                        for (int slot = 0; slot < container.getContainerSize(); slot++) {
                            ItemStack stack = container.getItem(slot);
                            if (isShelterMaterial(level, cursor, stack, forHouse)) {
                                slots.add(new MaterialSlot(container, null, null, slot, stack.getItem()));
                            }
                        }
                    }
                }
            }
        }
        return slots;
    }

    private static boolean isContainerBlock(BlockState state) {
        return state.is(Blocks.CHEST) || state.is(Blocks.TRAPPED_CHEST) || state.is(Blocks.BARREL);
    }

    private static boolean isShelterMaterial(ServerLevel level, BlockPos pos, ItemStack stack) {
        return isShelterMaterial(level, pos, stack, false);
    }

    private static boolean isShelterMaterial(ServerLevel level, BlockPos pos, ItemStack stack, boolean allowGlass) {
        if (stack.isEmpty() || !(stack.getItem() instanceof BlockItem blockItem)) return false;
        Block block = blockItem.getBlock();
        if (block instanceof DoorBlock) return true;
        if (block == Blocks.CRAFTING_TABLE) return true;
        if (allowGlass && block == Blocks.GLASS) return true;
        // 屋内装饰也算建房材料：火把、箱子允许进材料池，方便直接放屋里
        if (allowGlass && (block == Blocks.TORCH || block == Blocks.WALL_TORCH)) return true;
        if (allowGlass && (block == Blocks.CHEST || block == Blocks.TRAPPED_CHEST)) return true;
        if (block instanceof FallingBlock) return false;
        BlockState state = block.defaultBlockState();
        if (!state.isCollisionShapeFullBlock(level, pos)) return false;
        if (isLeaves(state)) return false;
        if (state.hasBlockEntity()) return false;
        return true;
    }

    private static int woodShelterBlockCount(int size) {
        int interior = Math.max(1, size - 2);
        int walls = (4 * size - 4) * 2 - 2;
        return interior * interior + walls + size * size;
    }

    private static int countWood(List<MaterialSlot> slots) {
        int count = 0;
        for (MaterialSlot slot : slots) {
            if (isWoodMaterial(slot.item)) count += slot.count();
        }
        return count;
    }

    private static boolean isWoodMaterial(Item item) {
        if (!(item instanceof BlockItem blockItem)) return false;
        BlockState state = blockItem.getBlock().defaultBlockState();
        return state.is(BlockTags.PLANKS) || state.is(BlockTags.LOGS);
    }

    private static boolean isPlankMaterial(Item item) {
        if (!(item instanceof BlockItem blockItem)) return false;
        return blockItem.getBlock().defaultBlockState().is(BlockTags.PLANKS);
    }

    private static int materialRank(Item item) {
        if (!(item instanceof BlockItem blockItem)) return 9;
        Block block = blockItem.getBlock();
        if (block instanceof DoorBlock || block instanceof FallingBlock || block == Blocks.GLASS) return 9;
        BlockState state = block.defaultBlockState();
        if (state.is(BlockTags.LOGS) || state.is(BlockTags.PLANKS)) return 0;
        if (isStoneBlock(block)) return 1;
        if (isDirtBlock(block)) return 2;
        return 3;
    }

    private static boolean isStoneBlock(Block block) {
        return block == Blocks.COBBLESTONE || block == Blocks.STONE || block == Blocks.STONE_BRICKS
                || block == Blocks.MOSSY_COBBLESTONE || block == Blocks.MOSSY_STONE_BRICKS
                || block == Blocks.DEEPSLATE || block == Blocks.COBBLED_DEEPSLATE
                || block == Blocks.DEEPSLATE_BRICKS || block == Blocks.DEEPSLATE_TILES
                || block == Blocks.POLISHED_DEEPSLATE || block == Blocks.ANDESITE
                || block == Blocks.DIORITE || block == Blocks.GRANITE
                || block == Blocks.POLISHED_ANDESITE || block == Blocks.POLISHED_DIORITE
                || block == Blocks.POLISHED_GRANITE || block == Blocks.BLACKSTONE
                || block == Blocks.POLISHED_BLACKSTONE;
    }

    private static boolean isDirtBlock(Block block) {
        return block == Blocks.DIRT || block == Blocks.COARSE_DIRT || block == Blocks.ROOTED_DIRT
                || block == Blocks.PODZOL || block == Blocks.MYCELIUM || block == Blocks.GRASS_BLOCK;
    }

    private static final class MaterialSlot {
        final Container container;
        final IItemHandler handler;
        final ServerPlayer player;
        final int slot;
        final Item item;

        MaterialSlot(Container container, IItemHandler handler, ServerPlayer player, int slot, Item item) {
            this.container = container;
            this.handler = handler;
            this.player = player;
            this.slot = slot;
            this.item = item;
        }

        private ItemStack stack() {
            if (player != null) return player.getInventory().getItem(slot);
            if (handler != null) return handler.getStackInSlot(slot);
            if (container != null) return container.getItem(slot);
            return ItemStack.EMPTY;
        }

        int count() {
            ItemStack stack = stack();
            return stack.is(item) ? stack.getCount() : 0;
        }

        boolean consume() {
            if (player != null) {
                ItemStack stack = player.getInventory().getItem(slot);
                if (!stack.is(item) || stack.isEmpty()) return false;
                stack.shrink(1);
                if (stack.isEmpty()) player.getInventory().setItem(slot, ItemStack.EMPTY);
                player.getInventory().setChanged();
                return true;
            }
            if (handler != null) {
                return !handler.extractItem(slot, 1, false).isEmpty();
            }
            if (container != null) {
                ItemStack stack = container.getItem(slot);
                if (!stack.is(item) || stack.isEmpty()) return false;
                stack.shrink(1);
                if (stack.isEmpty()) container.setItem(slot, ItemStack.EMPTY);
                container.setChanged();
                return true;
            }
            return false;
        }
    }

    private static Path savePath(MinecraftServer server) {
        return server.getWorldPath(LevelResource.ROOT).resolve(SAVE_FILE);
    }

    private static Path queuePath(MinecraftServer server) {
        return server.getWorldPath(LevelResource.ROOT).resolve(QUEUE_FILE);
    }

    private static void saveQueue(MinecraftServer server) {
        if (server == null) return;
        try {
            Path path = queuePath(server);
            if (queuedTasks.isEmpty() && !queuePaused) {
                Files.deleteIfExists(path);
                return;
            }
            Files.createDirectories(path.getParent());
            SavedQueue saved = new SavedQueue();
            saved.paused = queuePaused;
            saved.message = queueMessage;
            saved.items = new ArrayList<>(queuedTasks);
            Files.writeString(path, GSON.toJson(saved), StandardCharsets.UTF_8);
        } catch (IOException e) {
            MaidMcpMod.LOGGER.warn("[maidmcp] 保存任务队列失败", e);
        }
    }

    private static void loadQueue(MinecraftServer server) {
        queuedTasks.clear();
        queuePaused = false;
        queueMessage = "";
        if (server == null) return;
        try {
            Path path = queuePath(server);
            if (!Files.exists(path)) return;
            String text = Files.readString(path, StandardCharsets.UTF_8);
            SavedQueue saved = GSON.fromJson(text, SavedQueue.class);
            if (saved == null) return;
            if (saved.items != null) {
                for (QueuedTask item : saved.items) {
                    if (item != null && item.tool != null && item.args != null) queuedTasks.add(item);
                }
            }
            queuePaused = saved.paused && !queuedTasks.isEmpty();
            queueMessage = saved.message == null ? "" : saved.message;
        } catch (Exception e) {
            MaidMcpMod.LOGGER.warn("[maidmcp] 读取任务队列失败", e);
        }
    }

    private static void deleteQueue(MinecraftServer server) {
        if (server == null) return;
        try {
            Files.deleteIfExists(queuePath(server));
        } catch (IOException e) {
            MaidMcpMod.LOGGER.warn("[maidmcp] 删除任务队列文件失败", e);
        }
    }

    private static MinecraftServer currentServer() {
        if (!currentJobs.isEmpty() && currentJobs.get(0).level != null) {
            return currentJobs.get(0).level.getServer();
        }
        return pendingServer;
    }

    private static void save() {
        if (currentSpec == null || currentJobs.isEmpty()) return;
        if (!hasActiveTask()) {
            deleteSave();
            return;
        }
        SavedTask saved = new SavedTask();
        saved.id = currentSpec.id;
        saved.mode = currentSpec.mode;
        saved.treeMode = currentSpec.treeMode;
        saved.centerX = currentSpec.centerX;
        saved.centerZ = currentSpec.centerZ;
        saved.sizeX = currentSpec.sizeX;
        saved.sizeZ = currentSpec.sizeZ;
        saved.targetY = currentSpec.targetY;
        saved.radius = currentSpec.radius;
        saved.maxTrees = currentSpec.maxTrees;
        saved.maxMaids = currentSpec.maxMaids;
        saved.toolPolicy = currentSpec.toolPolicy;
        saved.replant = currentSpec.replant;
        saved.clearLeaves = currentSpec.clearLeaves;
        saved.storeToChest = currentSpec.storeToChest;
        saved.fillBlock = currentSpec.fillBlock;
        saved.mineLength = currentSpec.mineLength;
        saved.mineHeight = currentSpec.mineHeight;
        saved.mineDirection = currentSpec.mineDirection;
        saved.mineStaircase = currentSpec.mineStaircase;
        saved.mineTargetY = currentSpec.mineTargetY;
        saved.mineBranchSpacing = currentSpec.mineBranchSpacing;
        saved.mineBranchLength = currentSpec.mineBranchLength;
        saved.hauler = currentSpec.hauler;
        saved.veinExpand = currentSpec.veinExpand;
        saved.veinCap = currentSpec.veinCap;
        saved.planFile = currentSpec.planFile;
        saved.planRotate = currentSpec.planRotate;
        saved.planClear = currentSpec.planClear;
        if (currentSpec.dropChest != null) {
            saved.dropChestX = currentSpec.dropChest.getX();
            saved.dropChestY = currentSpec.dropChest.getY();
            saved.dropChestZ = currentSpec.dropChest.getZ();
        }
        if (currentSpec.storeChest != null) {
            saved.storeChestX = currentSpec.storeChest.getX();
            saved.storeChestY = currentSpec.storeChest.getY();
            saved.storeChestZ = currentSpec.storeChest.getZ();
        }
        saved.playerUuid = currentSpec.playerUuid;
        saved.status = aggregateStatus();
        saved.done = aggregateDone();
        saved.skipped = aggregateSkipped();
        saved.collected = aggregateCollected();
        saved.maidUuids = new ArrayList<>();
        saved.pausedMaidUuids = new ArrayList<>();
        saved.jobProgress = new ArrayList<>();
        for (Job job : currentJobs) {
            JobProgress progress = new JobProgress();
            progress.maidUuid = job.maid == null ? null : job.maid.getUUID().toString();
            progress.role = job.role;
            progress.index = job.index;
            progress.done = job.done;
            progress.skipped = job.skipped;
            progress.collected = job.collected;
            saved.jobProgress.add(progress);
            if (job.maid == null) continue;
            String uuid = job.maid.getUUID().toString();
            saved.maidUuids.add(uuid);
            if ("hauler".equals(job.role)) saved.haulerUuid = uuid;
            if ("PAUSED".equals(job.status)) saved.pausedMaidUuids.add(uuid);
        }
        MinecraftServer server = currentJobs.get(0).level.getServer();
        writeSaved(server, saved);
    }

    private static void savePendingOnly() {
        if (pendingTask == null || pendingServer == null) return;
        writeSaved(pendingServer, pendingTask);
    }

    private static void writeSaved(MinecraftServer server, SavedTask saved) {
        try {
            Path path = savePath(server);
            Files.createDirectories(path.getParent());
            Files.writeString(path, GSON.toJson(saved), StandardCharsets.UTF_8);
        } catch (IOException e) {
            MaidMcpMod.LOGGER.warn("[maidmcp] 保存任务失败", e);
        }
    }

    private static void deleteSave() {
        MinecraftServer server = pendingServer;
        if (!currentJobs.isEmpty()) server = currentJobs.get(0).level.getServer();
        deleteSave(server);
    }

    private static void deleteSave(MinecraftServer server) {
        if (server == null) return;
        try {
            Files.deleteIfExists(savePath(server));
        } catch (IOException e) {
            MaidMcpMod.LOGGER.warn("[maidmcp] 删除任务存档失败", e);
        }
    }

    public static void load(MinecraftServer server) {
        pendingServer = server;
        loadQueue(server);
        Path path = savePath(server);
        if (!Files.exists(path)) return;
        try {
            SavedTask saved = GSON.fromJson(Files.readString(path, StandardCharsets.UTF_8), SavedTask.class);
            if (saved == null || saved.id == null || saved.status == null
                    || "SUCCEEDED".equals(saved.status) || "CANCELLED".equals(saved.status)) {
                deleteSave(server);
                return;
            }
            if (saved.maxMaids <= 0) saved.maxMaids = 1;
            pendingTask = saved;
            pendingRetryCooldown = 0;
            MaidMcpMod.LOGGER.info("[maidmcp] 发现未完成任务 {}，等待玩家上线后恢复", saved.id);
        } catch (Exception e) {
            MaidMcpMod.LOGGER.warn("[maidmcp] 读取任务存档失败", e);
        }
    }

    private static void tryRestore(MinecraftServer server) {
        SavedTask saved = pendingTask;
        if (saved == null) return;
        List<ServerPlayer> players = server.getPlayerList().getPlayers();
        if (players.isEmpty()) return;

        ServerPlayer player = null;
        if (saved.playerUuid != null) {
            for (ServerPlayer candidate : players) {
                if (candidate.getUUID().toString().equals(saved.playerUuid)) {
                    player = candidate;
                    break;
                }
            }
            if (player == null) return;
        } else {
            player = players.get(0);
        }

        List<EntityMaid> maids = findSavedMaids(player, saved.maidUuids);
        if (maids.isEmpty()) maids = findNearestMaids(player, saved.maxMaids);
        if (maids.isEmpty()) return;

        JsonObject args = new JsonObject();
        args.addProperty("centerX", saved.centerX);
        args.addProperty("centerZ", saved.centerZ);
        args.addProperty("sizeX", saved.sizeX <= 0 ? 13 : saved.sizeX);
        args.addProperty("sizeZ", saved.sizeZ <= 0 ? 13 : saved.sizeZ);
        args.addProperty("targetY", saved.targetY);
        args.addProperty("radius", saved.radius <= 0 ? 16 : saved.radius);
        args.addProperty("maxTrees", saved.maxTrees <= 0 ? 3 : saved.maxTrees);
        args.addProperty("maxMaids", saved.maxMaids <= 0 ? 1 : saved.maxMaids);
        args.addProperty("replant", saved.replant);
        args.addProperty("clearLeaves", saved.clearLeaves);
        args.addProperty("storeToChest", saved.storeToChest);
        if (saved.toolPolicy != null) args.addProperty("toolPolicy", saved.toolPolicy);
        if (saved.fillBlock != null) args.addProperty("block", saved.fillBlock);

        try {
            if ("trees".equals(saved.mode)) {
                startTrees(args, player);
            } else if ("fill".equals(saved.mode)) {
                startFill(args, player);
            } else if ("build".equals(saved.mode) || "buildMaid".equals(saved.mode)) {
                args.addProperty("size", saved.sizeX <= 0 ? 6 : saved.sizeX);
                args.addProperty("baseY", saved.targetY);
                if ("buildMaid".equals(saved.mode)) {
                    args.addProperty("mode", "maid");
                    args.addProperty("maxMaids", saved.maxMaids <= 0 ? 1 : saved.maxMaids);
                }
                startBuild(args, player);
            } else if ("shelter".equals(saved.mode) || "shelterMaid".equals(saved.mode)) {
                args.addProperty("size", saved.sizeX <= 0 ? 5 : saved.sizeX);
                args.addProperty("baseY", saved.targetY);
                args.addProperty("materialSource", "auto");
                if ("shelterMaid".equals(saved.mode)) {
                    args.addProperty("mode", "maid");
                    args.addProperty("maxMaids", saved.maxMaids <= 0 ? 1 : saved.maxMaids);
                } else {
                    args.addProperty("mode", "fast");
                }
                startShelter(args, player);
            } else if ("plan".equals(saved.mode)) {
                if (saved.planFile == null || saved.planFile.isBlank()) {
                    deleteSave(server);
                    pendingTask = null;
                    return;
                }
                args.addProperty("file", saved.planFile);
                args.addProperty("centerX", saved.centerX);
                args.addProperty("centerZ", saved.centerZ);
                args.addProperty("baseY", saved.targetY);
                args.addProperty("rotate", saved.planRotate);
                args.addProperty("clearSite", saved.planClear);
                args.addProperty("materialSource", "auto");
                args.addProperty("allowMissing", true);
                args.addProperty("maxMaids", saved.maxMaids <= 0 ? 2 : saved.maxMaids);
                args.addProperty("mode", saved.maidUuids != null && !saved.maidUuids.isEmpty() ? "maid" : "fast");
                startPlan(args, player);
            } else if ("level".equals(saved.mode)) {
                args.addProperty("sizeX", saved.sizeX <= 0 ? 9 : saved.sizeX);
                args.addProperty("sizeZ", saved.sizeZ <= 0 ? 9 : saved.sizeZ);
                args.addProperty("targetY", saved.targetY);
                args.addProperty("block", saved.fillBlock == null ? "minecraft:dirt" : saved.fillBlock);
                startLevel(args, player);
            } else if ("mine".equals(saved.mode)) {
                args.addProperty("centerX", saved.centerX);
                args.addProperty("centerZ", saved.centerZ);
                args.addProperty("startY", saved.targetY);
                args.addProperty("length", saved.mineLength <= 0 ? 32 : saved.mineLength);
                args.addProperty("height", saved.mineHeight <= 0 ? 2 : saved.mineHeight);
                if (saved.mineDirection != null) args.addProperty("direction", saved.mineDirection);
                if (saved.mineStaircase) {
                    args.addProperty("staircase", true);
                    args.addProperty("targetY", saved.mineTargetY);
                    args.addProperty("branchSpacing", saved.mineBranchSpacing);
                    args.addProperty("branchLength", saved.mineBranchLength);
                }
                if (saved.hauler) {
                    args.addProperty("hauler", true);
                    if (saved.haulerUuid != null && !saved.haulerUuid.isBlank()) {
                        args.addProperty("haulerUuid", saved.haulerUuid);
                    }
                }
                args.addProperty("veinExpand", saved.veinExpand);
                args.addProperty("veinCap", saved.veinCap <= 0 ? 32 : saved.veinCap);
                args.addProperty("mode", saved.maidUuids != null && !saved.maidUuids.isEmpty() ? "maid" : "fast");
                startMine(args, player);
            } else {
                args.addProperty("mode", saved.mode == null ? "fast" : saved.mode);
                start(args, player);
            }
        } catch (IllegalStateException e) {
            String message = e.getMessage() == null ? "" : e.getMessage();
            if (message.contains("目标高度") || message.contains("没有找到可砍的树")
                    || message.contains("没有可挖的方块")) {
                deleteSave(server);
                pendingTask = null;
                return;
            }
            MaidMcpMod.LOGGER.warn("[maidmcp] 任务 {} 恢复失败：{}", saved.id, message);
            return;
        } catch (Exception e) {
            MaidMcpMod.LOGGER.warn("[maidmcp] 任务 {} 恢复失败", saved.id, e);
            return;
        }

        pendingTask = null;
        if (currentSpec != null) {
            currentSpec.restoredDone = 0;
            currentSpec.restoredSkipped = 0;
            currentSpec.restoredCollected = 0;
            currentSpec.playerUuid = player.getUUID().toString();
            applyRestoredProgress(saved);
            if ("PAUSED".equals(saved.status)) {
                Set<String> paused = saved.pausedMaidUuids == null
                        ? Set.of() : new HashSet<>(saved.pausedMaidUuids);
                for (Job job : currentJobs) {
                    if (job.status.equals("SUCCEEDED")) continue;
                    if (paused.isEmpty() || (job.maid != null && paused.contains(job.maid.getUUID().toString()))) {
                        job.status = "PAUSED";
                        job.message = "任务已暂停，调用 resume_task 继续";
                    }
                }
            }
        }
        save();
        MaidMcpMod.LOGGER.info("[maidmcp] 任务 {} 已恢复", saved.id);
    }

    private static void applyRestoredProgress(SavedTask saved) {
        if (saved.jobProgress == null || saved.jobProgress.isEmpty()) return;
        for (int i = 0; i < currentJobs.size(); i++) {
            Job job = currentJobs.get(i);
            JobProgress progress = null;
            String uuid = job.maid == null ? null : job.maid.getUUID().toString();
            if (uuid != null) {
                for (JobProgress candidate : saved.jobProgress) {
                    if (uuid.equals(candidate.maidUuid)) {
                        progress = candidate;
                        break;
                    }
                }
            }
            if (progress == null && i < saved.jobProgress.size()) {
                progress = saved.jobProgress.get(i);
            }
            if (progress == null) continue;
            if (progress.role != null) job.role = progress.role;
            if ("hauler".equals(job.role)) {
                job.status = "RUNNING";
                job.haulPhase = 0;
                continue;
            }
            job.index = Math.max(0, Math.min(progress.index, job.positions.size()));
            job.done = Math.max(0, progress.done);
            job.skipped = Math.max(0, progress.skipped);
            job.collected = Math.max(0, progress.collected);
            if (job.index >= job.positions.size()) {
                job.status = "SUCCEEDED";
                job.message = "任务已完成";
            }
        }
    }

    private static void restoreMaidTask(Job job) {
        if (job.maid == null || job.maid.isRemoved() || job.originalTaskUid == null) return;
        ResourceLocation originalUid = job.originalTaskUid;
        if (originalUid.equals(MaidTaskClear.UID)) {
            originalUid = TaskManager.getIdleTask().getUid();
        }
        IMaidTask original = TaskManager.findTask(originalUid).orElse(TaskManager.getIdleTask());
        job.maid.setTask(original);
        job.maid.setOwnerUUID(job.originalOwnerUuid);
        job.originalTaskUid = null;
    }

    private static boolean collectNear(Job job, BlockPos center) {
        AABB area = new AABB(center).inflate(4.0D);
        List<ItemEntity> items = job.level.getEntitiesOfClass(ItemEntity.class, area);
        for (ItemEntity item : items) {
            if (item.isRemoved()) continue;
            ItemStack stack = item.getItem();
            if (stack.isEmpty()) {
                item.discard();
                continue;
            }
            if (job.maid != null) {
                stack = insertIntoMaid(job.maid, stack);
            }
            if (stack.isEmpty()) {
                job.collected++;
                item.discard();
                continue;
            }
            // 矿工配了矿口箱时不要把溢出的东西塞进玩家背包，留给她自己跑去倒货。
            if ("mine".equals(job.mode) && job.dropChest != null) {
                return false;
            }
            if (job.player.getInventory().add(stack)) {
                job.collected++;
                item.discard();
            } else {
                return false;
            }
        }
        return true;
    }

    private static ItemStack insertIntoMaid(EntityMaid maid, ItemStack stack) {
        IItemHandler inv = maid.getAvailableBackpackInv();
        for (int slot = 0; slot < inv.getSlots() && !stack.isEmpty(); slot++) {
            stack = inv.insertItem(slot, stack, false);
        }
        return stack;
    }

    private static int findGround(ServerLevel level, int x, int z, int minBuild, int maxBuild, BlockPos.MutableBlockPos cursor) {
        for (int y = maxBuild; y >= minBuild; y--) {
            cursor.set(x, y, z);
            BlockState state = level.getBlockState(cursor);
            if (state.isAir()) continue;
            if (!isGroundLike(state)) continue;
            FluidState fluid = state.getFluidState();
            if (!fluid.isEmpty()) continue;
            return y;
        }
        return Integer.MIN_VALUE;
    }

    /**
     * 能不能当作“地面”。草、花、树苗、雪层这类薄层不算地面，
     * 否则 baseY 会高 1 格，整栋房子跟着悬空。
     */
    public static boolean isGroundLike(BlockState state) {
        if (state.is(BlockTags.LEAVES) || state.is(BlockTags.LOGS)) return false;
        if (state.getBlock() instanceof BushBlock) return false;
        if (state.getBlock() instanceof SnowLayerBlock) return false;
        return true;
    }

    private static boolean nearEntity(int x, int z, Entity entity) {
        if (entity == null) return false;
        BlockPos pos = entity.blockPosition();
        return Math.abs(x - pos.getX()) <= 1 && Math.abs(z - pos.getZ()) <= 1;
    }

    private static boolean isOre(BlockState state) {
        String path = state.getBlock().builtInRegistryHolder().key().location().getPath();
        return path.endsWith("_ore") || "ancient_debris".equals(path);
    }

    private static boolean isLeaves(BlockState state) {
        return state.is(BlockTags.LEAVES) || state.getBlock() instanceof LeavesBlock;
    }

    private static boolean isProtected(BlockState state) {
        return state.is(Blocks.BEDROCK)
                || state.hasBlockEntity()
                || !state.getFluidState().isEmpty();
    }

    private static boolean isActive(String status) {
        return "RUNNING".equals(status) || "PAUSED".equals(status);
    }

    private static int intArg(JsonObject args, String key, int defaultValue) {
        if (args == null || !args.has(key) || args.get(key).isJsonNull()) return defaultValue;
        return args.get(key).getAsInt();
    }

    private static String stringArg(JsonObject args, String key, String defaultValue) {
        if (args == null || !args.has(key) || args.get(key).isJsonNull()) return defaultValue;
        return args.get(key).getAsString();
    }

    private static boolean boolArg(JsonObject args, String key, boolean defaultValue) {
        if (args == null || !args.has(key) || args.get(key).isJsonNull()) return defaultValue;
        return args.get(key).getAsBoolean();
    }

    public static void reset() {
        for (Job job : currentJobs) {
            stopMaid(job);
        }
        currentJobs = new ArrayList<>();
        current = null;
        currentSpec = null;
        saveCooldown = 0;
        pendingRetryCooldown = 0;
    }

    public static void saveAndReset() {
        save();
        reset();
    }

    private static final class BuildColumn {
        final List<BlockPos> positions = new ArrayList<>();
        final List<BlockState> states = new ArrayList<>();
        final List<Item> items = new ArrayList<>();
        final List<Boolean> consumes = new ArrayList<>();

        void add(int x, int y, int z, BlockState state) {
            add(new BlockPos(x, y, z), state, Item.BY_BLOCK.get(state.getBlock()), true);
        }

        void add(BlockPos pos, BlockState state) {
            add(pos, state, Item.BY_BLOCK.get(state.getBlock()), true);
        }

        void add(BlockPos pos, BlockState state, Item item, boolean consume) {
            positions.add(pos);
            states.add(state);
            items.add(item);
            consumes.add(consume);
        }

        void add(int x, int y, int z, BlockState state, Item item, boolean consume) {
            add(new BlockPos(x, y, z), state, item, consume);
        }

        BlockPos center() {
            if (positions.isEmpty()) return BlockPos.ZERO;
            return positions.get(0);
        }
    }

    private static final class ShelterPart {
        final BlockPos pos;
        BlockState state;
        Item item;
        final boolean consume;

        ShelterPart(BlockPos pos, BlockState state, Item item, boolean consume) {
            this.pos = pos;
            this.state = state;
            this.item = item;
            this.consume = consume;
        }
    }

    private static final class TreeInfo {
        final BlockPos base;
        final int size;
        final double dist;

        TreeInfo(BlockPos base, int size, double dist) {
            this.base = base;
            this.size = size;
            this.dist = dist;
        }
    }

    private static final class OreHit {
        final String name;
        final BlockPos pos;
        final double dist;

        OreHit(String name, BlockPos pos, double dist) {
            this.name = name;
            this.pos = pos;
            this.dist = dist;
        }
    }

    private static final class SiteCandidate {
        final int x;
        final int z;
        final int min;
        final int max;
        final int median;
        final int dig;
        final int fill;
        final int protectedCount;
        final double dist;
        final double score;

        SiteCandidate(int x, int z, int min, int max, int median, int dig, int fill,
                      int protectedCount, double dist, double score) {
            this.x = x;
            this.z = z;
            this.min = min;
            this.max = max;
            this.median = median;
            this.dig = dig;
            this.fill = fill;
            this.protectedCount = protectedCount;
            this.dist = dist;
            this.score = score;
        }
    }

    private static final class TaskSpec {
        String id;
        String mode = "fast";
        boolean treeMode;
        int centerX;
        int centerZ;
        int sizeX = 13;
        int sizeZ = 13;
        int targetY;
        int radius = 16;
        int maxTrees = 3;
        int maxMaids = 1;
        String toolPolicy = "generate";
        boolean replant = true;
        boolean clearLeaves = true;
        boolean storeToChest;
        boolean groupFinished;
        String fillBlock = "minecraft:dirt";
        int mineLength = 32;
        int mineHeight = 2;
        String mineDirection = "auto";
        boolean mineStaircase;
        int mineTargetY;
        int mineBranchSpacing = 3;
        int mineBranchLength = 12;
        boolean hauler;
        BlockPos dropChest;
        BlockPos storeChest;
        boolean veinExpand = true;
        int veinCap = 32;
        String playerUuid;
        int restoredDone;
        int restoredSkipped;
        int restoredCollected;
        String planFile;
        int planRotate;
        boolean planClear;
    }

    private static final class SavedTask {
        String id;
        String mode;
        boolean treeMode;
        int centerX;
        int centerZ;
        int sizeX;
        int sizeZ;
        int targetY;
        int radius;
        int maxTrees;
        int maxMaids;
        String toolPolicy;
        boolean replant;
        boolean clearLeaves;
        boolean storeToChest;
        String fillBlock;
        int mineLength;
        int mineHeight;
        String mineDirection;
        boolean mineStaircase;
        int mineTargetY;
        int mineBranchSpacing;
        int mineBranchLength;
        boolean hauler;
        boolean veinExpand;
        int veinCap;
        int dropChestX;
        int dropChestY;
        int dropChestZ;
        int storeChestX;
        int storeChestY;
        int storeChestZ;
        String haulerUuid;
        String playerUuid;
        String status;
        int done;
        int skipped;
        int collected;
        List<String> maidUuids;
        List<String> pausedMaidUuids;
        List<JobProgress> jobProgress;
        String planFile;
        int planRotate;
        boolean planClear;
    }

    private static final class JobProgress {
        String maidUuid;
        String role;
        int index;
        int done;
        int skipped;
        int collected;
    }

    private static final class QueuedTask {
        String tool;
        JsonObject args;

        QueuedTask() {
        }

        QueuedTask(String tool, JsonObject args) {
            this.tool = tool;
            this.args = args;
        }
    }

    private static final class SavedQueue {
        boolean paused;
        String message;
        List<QueuedTask> items;
    }

    private static final class Job {
        String id;
        String mode = "fast";
        String role = "miner";
        String toolPolicy = "generate";
        boolean treeMode;
        boolean replant = true;
        boolean clearLeaves = true;
        Set<BlockPos> seen;
        boolean veinExpand = true;
        int veinCap = 32;
        int veinExtraUsed;
        int veinExtra;
        BlockPos dropChest;
        BlockPos storeChest;
        boolean mineDump;
        int dumpCooldown;
        int haulPhase;
        int trips;
        int dumped;
        double bestDistSqr = Double.MAX_VALUE;
        int progressTick;
        int reachMiss;
        ServerLevel level;
        ServerPlayer player;
        EntityMaid maid;
        int targetY;
        BlockState fillState;
        List<BlockPos> positions;
        List<BlockState> buildStates = new ArrayList<>();
        List<Item> buildItems = new ArrayList<>();
        List<Boolean> buildConsumes = new ArrayList<>();
        List<MaterialSlot> materialSlots = List.of();
        boolean consumeMaterials;
        /** 蓝图模式：水平够近就放，不要求站在方块旁边（高空/悬空施工）。 */
        boolean freeReach;
        int index;
        int total;
        int done;
        int skipped;
        int collected;
        String status = "RUNNING";
        String message = "";
        boolean healthPaused;
        BlockPos currentPos;
        BlockPos reachPos;
        BlockPos buildAnchor;
        List<BlockPos> buildAnchors = new ArrayList<>();
        int buildSegment = -1;
        int buildRetry;
        int stallIndex = -1;
        int stallTicks;
        Vec3 lastMaidPos;
        int stuckTicks;
        ResourceLocation originalTaskUid;
        UUID originalOwnerUuid;
        int maidPhase;
        int mineTicks;
        int buildTicks;
        int navCooldown;
        int moveTicks;
        ItemStack originalMainHand = ItemStack.EMPTY;
        boolean toolEquipped;
        boolean toolFromPlayer;
        boolean toolGenerated;
        int toolSourceSlot = -1;
        String toolName = "徒手";
    }
}



