package com.aerin.maidmcp;

import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.items.IItemHandler;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 箱子物流：把玩家/女仆背包里的材料存进附近的箱子、桶或陷阱箱。
 * 目前是服务器直接搬运，女仆开箱动画留到后续。
 */
public final class ChestLogistics {
    private ChestLogistics() {
    }

    public static String storeItems(JsonObject args, ServerPlayer player) {
        ServerLevel level = (ServerLevel) player.level();
        int centerX = intArg(args, "centerX", player.blockPosition().getX());
        int centerZ = intArg(args, "centerZ", player.blockPosition().getZ());
        int radius = Math.max(2, Math.min(32, intArg(args, "radius", 12)));
        String source = stringArg(args, "source", "all");
        if (!"all".equals(source) && !"player".equals(source) && !"maid".equals(source)) {
            throw new IllegalStateException("source 只能是 all / player / maid");
        }
        String maidName = stringArg(args, "maid", "");
        String filter = stringArg(args, "filter", "");
        boolean keepTools = boolArg(args, "keepTools", true);

        FoundContainer found = findContainer(level, player, args, centerX, centerZ, radius);
        if (found == null) {
            throw new IllegalStateException("附近 " + radius + " 格内没有找到箱子/桶");
        }

        List<EntityMaid> maids = findMaids(level, player, maidName);
        if (maidName == null || maidName.isBlank()) {
            if (maids.size() > 1) maids = new ArrayList<>(maids.subList(0, 1));
        }
        if ("maid".equals(source) && maids.isEmpty()) {
            throw new IllegalStateException(maidName.isBlank() ? "附近没有女仆" : "没有找到名字包含“" + maidName + "”的女仆");
        }

        Map<Item, Integer> moved = new HashMap<>();
        int totalMoved = 0;
        int totalLeft = 0;
        int skippedTools = 0;
        if ("all".equals(source) || "player".equals(source)) {
            DepositCounts counts = depositPlayer(player, found.container, filter, keepTools);
            mergeCounts(moved, counts.moved);
            totalMoved += counts.movedTotal;
            totalLeft += counts.leftTotal;
            skippedTools += counts.skippedTools;
        }
        if ("all".equals(source) || "maid".equals(source)) {
            for (EntityMaid maid : maids) {
                DepositCounts counts = depositMaid(maid, found.container, filter, keepTools);
                mergeCounts(moved, counts.moved);
                totalMoved += counts.movedTotal;
                totalLeft += counts.leftTotal;
                skippedTools += counts.skippedTools;
            }
        }

        StringBuilder sb = new StringBuilder();
        sb.append("# 箱子物流\n");
        sb.append("- 方式：服务器直接搬运（开箱动画后续再做）\n");
        sb.append("- 箱子：").append(found.pos.getX()).append(", ")
                .append(found.pos.getY()).append(", ").append(found.pos.getZ()).append('\n');
        sb.append("- 来源：").append(source);
        if (!maids.isEmpty() && ("all".equals(source) || "maid".equals(source))) {
            sb.append("（");
            for (int i = 0; i < maids.size(); i++) {
                if (i > 0) sb.append("、");
                sb.append(maids.get(i).getName().getString());
            }
            sb.append("）");
        }
        sb.append('\n');
        sb.append("- 已存入：").append(totalMoved).append(" 个物品\n");
        if (totalMoved == 0) {
            sb.append("- 没有可存入的物品").append(keepTools ? "（工具/武器已保留）" : "").append('\n');
        } else {
            for (Map.Entry<Item, Integer> entry : moved.entrySet()) {
                sb.append("  - ").append(new ItemStack(entry.getKey()).getHoverName().getString())
                        .append("：").append(entry.getValue()).append('\n');
            }
        }
        if (totalLeft > 0) {
            sb.append("- 箱子满了，留下：").append(totalLeft).append(" 个物品\n");
        }
        if (skippedTools > 0) {
            sb.append("- 保留工具/武器/护甲：").append(skippedTools).append(" 个\n");
        }
        return sb.toString();
    }

    /**
     * 任务结束自动存料。没有箱子时返回提示，不影响任务完成。
     */
    public static String depositTask(ServerLevel level, ServerPlayer player, List<EntityMaid> maids,
                                     int centerX, int centerZ, int radius) {
        FoundContainer found = findContainer(level, player, null, centerX, centerZ, radius);
        if (found == null) {
            return "附近没有箱子，掉落物留在背包";
        }
        Map<Item, Integer> moved = new HashMap<>();
        int totalMoved = 0;
        int totalLeft = 0;
        DepositCounts playerCounts = depositPlayer(player, found.container, "", true);
        mergeCounts(moved, playerCounts.moved);
        totalMoved += playerCounts.movedTotal;
        totalLeft += playerCounts.leftTotal;
        for (EntityMaid maid : maids) {
            DepositCounts counts = depositMaid(maid, found.container, "", true);
            mergeCounts(moved, counts.moved);
            totalMoved += counts.movedTotal;
            totalLeft += counts.leftTotal;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("已存入箱子 ").append(totalMoved).append(" 个");
        if (totalLeft > 0) sb.append("，箱子满留下 ").append(totalLeft).append(" 个");
        return sb.toString();
    }

    /** 指定坐标上的箱子/桶，没有则返回 null。 */
    public static Container containerAt(ServerLevel level, BlockPos pos) {
        if (level == null || pos == null || !level.isLoaded(pos)) return null;
        if (!isContainer(level.getBlockState(pos))) return null;
        return level.getBlockEntity(pos) instanceof Container container ? container : null;
    }

    /** 在指定中心附近找最近的箱子/桶，exclude 指定的箱子不算。 */
    public static BlockPos findContainerNear(ServerLevel level, int centerX, int centerY, int centerZ,
                                             int radius, BlockPos exclude) {
        BlockPos center = new BlockPos(centerX, centerY, centerZ);
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        int vertical = Math.min(radius, 8);
        for (int y = centerY - vertical; y <= centerY + vertical; y++) {
            for (int x = centerX - radius; x <= centerX + radius; x++) {
                for (int z = centerZ - radius; z <= centerZ + radius; z++) {
                    BlockPos pos = new BlockPos(x, y, z);
                    if (exclude != null && pos.equals(exclude)) continue;
                    if (!level.isLoaded(pos)) continue;
                    if (!isContainer(level.getBlockState(pos))) continue;
                    if (!(level.getBlockEntity(pos) instanceof Container)) continue;
                    double dist = pos.distSqr(center);
                    if (dist < bestDist) {
                        bestDist = dist;
                        best = pos;
                    }
                }
            }
        }
        return best;
    }

    /** 女仆背包还能装几组东西（空格 + 未满的堆）。 */
    public static int freeSlots(EntityMaid maid) {
        if (maid == null || maid.isRemoved()) return 0;
        IItemHandler inv = maid.getAvailableBackpackInv();
        int free = 0;
        for (int slot = 0; slot < inv.getSlots(); slot++) {
            ItemStack stack = inv.getStackInSlot(slot);
            if (stack.isEmpty()) {
                free++;
                continue;
            }
            int limit = Math.min(stack.getMaxStackSize(), inv.getSlotLimit(slot));
            if (stack.getCount() < limit) free++;
        }
        return free;
    }

    /** 女仆背包里还有几组“非工具”物品（用来判断倒货是不是真的倒空了）。 */
    public static int nonToolItemCount(EntityMaid maid) {
        if (maid == null || maid.isRemoved()) return 0;
        IItemHandler inv = maid.getAvailableBackpackInv();
        int count = 0;
        for (int slot = 0; slot < inv.getSlots(); slot++) {
            ItemStack stack = inv.getStackInSlot(slot);
            if (stack.isEmpty() || stack.isDamageableItem()) continue;
            count++;
        }
        return count;
    }

    /** 箱子里还有没有能塞东西的位置（空格或没堆满的同类堆）。 */
    public static boolean containerHasSpace(Container container) {
        if (container == null) return false;
        for (int slot = 0; slot < container.getContainerSize(); slot++) {
            ItemStack stack = container.getItem(slot);
            if (stack.isEmpty()) return true;
            int limit = Math.min(stack.getMaxStackSize(), container.getMaxStackSize());
            if (stack.getCount() < limit) return true;
        }
        return false;
    }

    /** 空格算一个、没堆满的同类堆也算一个，用来判断"这口箱子还能吃多少种货"。 */
    public static int containerFreeSlots(Container container) {
        if (container == null) return 0;
        int free = 0;
        for (int slot = 0; slot < container.getContainerSize(); slot++) {
            ItemStack stack = container.getItem(slot);
            if (stack.isEmpty()) {
                free++;
            } else if (stack.getCount() < Math.min(stack.getMaxStackSize(), container.getMaxStackSize())) {
                free++;
            }
        }
        return free;
    }

    /** 在 center 附近找一个还有空间的箱子，排除 exclude 里的位置。 */
    public static BlockPos findContainerWithSpace(ServerLevel level, BlockPos center, int radius,
                                                  BlockPos... exclude) {
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        for (int y = center.getY() - Math.min(radius, 6); y <= center.getY() + Math.min(radius, 6); y++) {
            for (int x = center.getX() - radius; x <= center.getX() + radius; x++) {
                for (int z = center.getZ() - radius; z <= center.getZ() + radius; z++) {
                    BlockPos pos = new BlockPos(x, y, z);
                    for (BlockPos skip : exclude) {
                        if (pos.equals(skip)) {
                            pos = null;
                            break;
                        }
                    }
                    if (pos == null) continue;
                    if (!level.isLoaded(pos)) continue;
                    if (!isContainer(level.getBlockState(pos))) continue;
                    Container container = containerAt(level, pos);
                    if (container == null || !containerHasSpace(container)) continue;
                    double dist = pos.distSqr(center);
                    if (dist < bestDist) {
                        bestDist = dist;
                        best = pos;
                    }
                }
            }
        }
        return best;
    }

    /** 把女仆背包里的非工具物品倒进箱子，返回实际倒出的数量。 */
    public static int depositMaidInto(EntityMaid maid, Container container) {
        if (container == null) return 0;
        return depositMaid(maid, container, "", true).movedTotal;
    }

    /** 从箱子里取物品塞进女仆背包，返回实际取出数量。 */
    public static int withdrawIntoMaid(Container container, EntityMaid maid, int maxItems) {
        if (container == null || maid == null || maid.isRemoved()) return 0;
        IItemHandler inv = maid.getAvailableBackpackInv();
        int moved = 0;
        for (int slot = 0; slot < container.getContainerSize() && moved < maxItems; slot++) {
            ItemStack stack = container.getItem(slot);
            if (stack.isEmpty()) continue;
            int want = Math.min(stack.getCount(), maxItems - moved);
            ItemStack take = stack.copy();
            take.setCount(want);
            for (int i = 0; i < inv.getSlots() && !take.isEmpty(); i++) {
                take = inv.insertItem(i, take, false);
            }
            int got = want - take.getCount();
            if (got <= 0) continue;
            stack.shrink(got);
            if (stack.isEmpty()) container.setItem(slot, ItemStack.EMPTY);
            else container.setItem(slot, stack);
            moved += got;
        }
        container.setChanged();
        return moved;
    }

    private static FoundContainer findContainer(ServerLevel level, ServerPlayer player, JsonObject args,
                                                int centerX, int centerZ, int radius) {
        if (args != null && args.has("chestX") && args.has("chestZ")) {
            int x = intArg(args, "chestX", centerX);
            int z = intArg(args, "chestZ", centerZ);
            int y = intArg(args, "chestY", player.blockPosition().getY());
            for (int dy = -3; dy <= 3; dy++) {
                BlockPos pos = new BlockPos(x, y + dy, z);
                BlockEntity be = level.getBlockEntity(pos);
                if (isContainer(level.getBlockState(pos)) && be instanceof Container container) {
                    return new FoundContainer(pos, container);
                }
            }
            throw new IllegalStateException("指定位置没有箱子/桶：" + x + "," + y + "," + z);
        }

        int centerY = player.blockPosition().getY();
        BlockPos bestPos = null;
        Container bestContainer = null;
        double bestDist = Double.MAX_VALUE;
        for (int y = centerY - 5; y <= centerY + 5; y++) {
            for (int x = centerX - radius; x <= centerX + radius; x++) {
                for (int z = centerZ - radius; z <= centerZ + radius; z++) {
                    BlockPos pos = new BlockPos(x, y, z);
                    if (!isContainer(level.getBlockState(pos))) continue;
                    BlockEntity be = level.getBlockEntity(pos);
                    if (!(be instanceof Container container)) continue;
                    double dist = player.distanceToSqr(x + 0.5D, y + 0.5D, z + 0.5D);
                    if (dist < bestDist) {
                        bestDist = dist;
                        bestPos = pos;
                        bestContainer = container;
                    }
                }
            }
        }
        return bestPos == null ? null : new FoundContainer(bestPos, bestContainer);
    }

    private static boolean isContainer(BlockState state) {
        return state.is(Blocks.CHEST) || state.is(Blocks.TRAPPED_CHEST) || state.is(Blocks.BARREL);
    }

    private static List<EntityMaid> findMaids(ServerLevel level, ServerPlayer player, String maidName) {
        List<EntityMaid> maids = new ArrayList<>(level.getEntitiesOfClass(EntityMaid.class,
                player.getBoundingBox().inflate(32.0D)));
        String name = maidName == null ? "" : maidName.trim();
        if (!name.isBlank()) {
            maids.removeIf(maid -> !maid.getName().getString().contains(name));
        }
        maids.sort(Comparator.comparingDouble(maid -> maid.distanceToSqr(player)));
        if (maids.size() > 4) maids = new ArrayList<>(maids.subList(0, 4));
        return maids;
    }

    private static DepositCounts depositPlayer(ServerPlayer player, Container container,
                                               String filter, boolean keepTools) {
        DepositCounts result = new DepositCounts();
        for (int slot = 0; slot < player.getInventory().getContainerSize(); slot++) {
            ItemStack stack = player.getInventory().getItem(slot);
            if (stack.isEmpty()) continue;
            if (keepTools && stack.isDamageableItem()) {
                result.skippedTools++;
                continue;
            }
            if (!matchesFilter(stack, filter)) continue;
            int before = stack.getCount();
            int remaining = insertIntoContainer(container, stack, stack.getCount());
            int moved = before - remaining;
            if (moved <= 0) {
                result.leftTotal += before;
                continue;
            }
            result.moved.merge(stack.getItem(), moved, Integer::sum);
            result.movedTotal += moved;
            stack.shrink(moved);
            if (stack.isEmpty()) player.getInventory().setItem(slot, ItemStack.EMPTY);
            result.leftTotal += remaining;
        }
        player.getInventory().setChanged();
        return result;
    }

    private static DepositCounts depositMaid(EntityMaid maid, Container container,
                                             String filter, boolean keepTools) {
        DepositCounts result = new DepositCounts();
        if (maid == null || maid.isRemoved()) return result;
        IItemHandler inv = maid.getAvailableBackpackInv();
        for (int slot = 0; slot < inv.getSlots(); slot++) {
            ItemStack stack = inv.getStackInSlot(slot);
            if (stack.isEmpty()) continue;
            if (keepTools && stack.isDamageableItem()) {
                result.skippedTools++;
                continue;
            }
            if (!matchesFilter(stack, filter)) continue;
            ItemStack extracted = inv.extractItem(slot, stack.getCount(), false);
            if (extracted.isEmpty()) continue;
            int actual = extracted.getCount();
            int remaining = insertIntoContainer(container, extracted, actual);
            int moved = actual - remaining;
            if (moved > 0) {
                result.moved.merge(extracted.getItem(), moved, Integer::sum);
                result.movedTotal += moved;
            }
            if (remaining > 0) {
                ItemStack back = extracted.copy();
                back.setCount(remaining);
                ItemStack leftover = inv.insertItem(slot, back, false);
                if (!leftover.isEmpty()) maid.spawnAtLocation(leftover);
                result.leftTotal += remaining;
            }
        }
        return result;
    }

    private static int insertIntoContainer(Container container, ItemStack stack, int amount) {
        int remaining = Math.min(amount, stack.getCount());
        for (int slot = 0; slot < container.getContainerSize() && remaining > 0; slot++) {
            ItemStack existing = container.getItem(slot);
            int max = Math.min(container.getMaxStackSize(), stack.getMaxStackSize());
            if (existing.isEmpty()) {
                if (!container.canPlaceItem(slot, stack)) continue;
                int put = Math.min(remaining, max);
                ItemStack copy = stack.copy();
                copy.setCount(put);
                container.setItem(slot, copy);
                remaining -= put;
            } else if (ItemStack.isSameItemSameTags(existing, stack)) {
                int space = Math.min(max, existing.getMaxStackSize()) - existing.getCount();
                if (space <= 0) continue;
                int put = Math.min(remaining, space);
                existing.grow(put);
                container.setItem(slot, existing);
                remaining -= put;
            }
        }
        container.setChanged();
        return remaining;
    }

    private static boolean matchesFilter(ItemStack stack, String filter) {
        if (filter == null || filter.isBlank()) return true;
        String id = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
        String name = stack.getHoverName().getString();
        for (String token : filter.split("[,\\s]+")) {
            if (token.isBlank()) continue;
            if (id.equals(token) || id.contains(token) || name.contains(token)) return true;
        }
        return false;
    }

    private static void mergeCounts(Map<Item, Integer> target, Map<Item, Integer> source) {
        for (Map.Entry<Item, Integer> entry : source.entrySet()) {
            target.merge(entry.getKey(), entry.getValue(), Integer::sum);
        }
    }

    private static int intArg(JsonObject args, String key, int def) {
        try {
            return args.has(key) ? args.get(key).getAsInt() : def;
        } catch (RuntimeException e) {
            return def;
        }
    }

    private static String stringArg(JsonObject args, String key, String def) {
        try {
            return args.has(key) ? args.get(key).getAsString() : def;
        } catch (RuntimeException e) {
            return def;
        }
    }

    private static boolean boolArg(JsonObject args, String key, boolean def) {
        try {
            return args.has(key) ? args.get(key).getAsBoolean() : def;
        } catch (RuntimeException e) {
            return def;
        }
    }

    private static final class FoundContainer {
        final BlockPos pos;
        final Container container;

        FoundContainer(BlockPos pos, Container container) {
            this.pos = pos;
            this.container = container;
        }
    }

    private static final class DepositCounts {
        final Map<Item, Integer> moved = new HashMap<>();
        int movedTotal;
        int leftTotal;
        int skippedTools;
    }
}
