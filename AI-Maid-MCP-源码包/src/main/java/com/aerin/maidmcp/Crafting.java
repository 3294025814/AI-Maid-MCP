package com.aerin.maidmcp;

import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.items.IItemHandler;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Predicate;

/**
 * 最小生存合成链：原木→木板→木棍→工作台/门/木工具。
 * 材料从玩家背包和附近箱子/桶扣，产物放回玩家背包。
 */
public final class Crafting {
    private Crafting() {
    }

    private static final List<Item> PLANKS = List.of(
            Items.OAK_PLANKS, Items.SPRUCE_PLANKS, Items.BIRCH_PLANKS, Items.JUNGLE_PLANKS,
            Items.ACACIA_PLANKS, Items.DARK_OAK_PLANKS, Items.MANGROVE_PLANKS, Items.CHERRY_PLANKS,
            Items.BAMBOO_PLANKS);
    private static final List<Item> LOGS = List.of(
            Items.OAK_LOG, Items.SPRUCE_LOG, Items.BIRCH_LOG, Items.JUNGLE_LOG,
            Items.ACACIA_LOG, Items.DARK_OAK_LOG, Items.MANGROVE_LOG, Items.CHERRY_LOG,
            Items.BAMBOO_BLOCK);

    /** give_items 用的中文别名，省得记 minecraft:id。 */
    private static final java.util.Map<String, String> ITEM_ALIASES = java.util.Map.ofEntries(
            java.util.Map.entry("木板", "minecraft:oak_planks"),
            java.util.Map.entry("橡木木板", "minecraft:oak_planks"),
            java.util.Map.entry("云杉木板", "minecraft:spruce_planks"),
            java.util.Map.entry("白桦木板", "minecraft:birch_planks"),
            java.util.Map.entry("木棍", "minecraft:stick"),
            java.util.Map.entry("原木", "minecraft:oak_log"),
            java.util.Map.entry("橡木原木", "minecraft:oak_log"),
            java.util.Map.entry("圆石", "minecraft:cobblestone"),
            java.util.Map.entry("石头", "minecraft:stone"),
            java.util.Map.entry("石砖", "minecraft:stone_bricks"),
            java.util.Map.entry("石台阶", "minecraft:stone_brick_slab"),
            java.util.Map.entry("玻璃", "minecraft:glass"),
            java.util.Map.entry("玻璃板", "minecraft:glass_pane"),
            java.util.Map.entry("沙子", "minecraft:sand"),
            java.util.Map.entry("泥土", "minecraft:dirt"),
            java.util.Map.entry("草方块", "minecraft:grass_block"),
            java.util.Map.entry("箱子", "minecraft:chest"),
            java.util.Map.entry("熔炉", "minecraft:furnace"),
            java.util.Map.entry("火把", "minecraft:torch"),
            java.util.Map.entry("梯子", "minecraft:ladder"),
            java.util.Map.entry("煤", "minecraft:coal"),
            java.util.Map.entry("木炭", "minecraft:charcoal"),
            java.util.Map.entry("羊毛", "minecraft:white_wool"),
            java.util.Map.entry("床", "minecraft:white_bed"),
            java.util.Map.entry("门", "minecraft:oak_door"),
            java.util.Map.entry("工作台", "minecraft:crafting_table"),
            java.util.Map.entry("红砖", "minecraft:bricks"),
            java.util.Map.entry("羊毛毯", "minecraft:white_carpet")
    );


    public static String craftItem(JsonObject args, ServerPlayer player) {
        String item = stringArg(args, "item", "planks").trim().toLowerCase();
        int count = Math.max(1, Math.min(64, intArg(args, "count", 1)));
        String source = stringArg(args, "source", "auto");
        if (!"auto".equals(source) && !"player".equals(source) && !"chest".equals(source)) {
            throw new IllegalStateException("source 只能是 auto / player / chest");
        }
        int radius = Math.max(2, Math.min(32, intArg(args, "radius", 12)));
        int centerX = intArg(args, "centerX", player.blockPosition().getX());
        int centerZ = intArg(args, "centerZ", player.blockPosition().getZ());

        ServerLevel level = (ServerLevel) player.level();
        Container chest = findChest(level, player, centerX, centerZ, radius);
        if ("chest".equals(source) && chest == null) {
            throw new IllegalStateException("附近 " + radius + " 格内没有找到箱子/桶");
        }
        boolean fromMaids = boolArg(args, "fromMaids", false);
        boolean toMaid = boolArg(args, "toMaid", false);
        int maidRadius = Math.max(2, Math.min(32, intArg(args, "maidRadius", 24)));
        List<EntityMaid> maids = new ArrayList<>();
        if (fromMaids || toMaid) {
            maids = level.getEntitiesOfClass(EntityMaid.class, player.getBoundingBox().inflate(maidRadius));
            maids.removeIf(maid -> maid.isRemoved());
            maids.sort(Comparator.comparingDouble(maid -> maid.distanceToSqr(player)));
        }
        if (toMaid && maids.isEmpty()) {
            throw new IllegalStateException("附近 " + maidRadius + " 格内没有女仆，无法把产物放进女仆背包");
        }
        Source src;
        if ("chest".equals(source)) {
            src = new Source(player, chest, false, true, fromMaids ? maids : List.of(), toMaid);
        } else if ("player".equals(source)) {
            src = new Source(player, chest, true, false, fromMaids ? maids : List.of(), toMaid);
        } else {
            src = new Source(player, chest, true, true, fromMaids ? maids : List.of(), toMaid);
        }

        Result result = switch (normalize(item)) {
            case "planks" -> craftPlanks(src, count);
            case "sticks" -> craftSimple(src, count, "木棍",
                    2, stack -> PLANKS.contains(stack.getItem()), 4, new ItemStack(Items.STICK));
            case "crafting_table" -> craftSimple(src, count, "工作台",
                    4, stack -> PLANKS.contains(stack.getItem()), 1, new ItemStack(Items.CRAFTING_TABLE));
            case "door" -> craftSimple(src, count, "木门",
                    6, stack -> PLANKS.contains(stack.getItem()), 3, new ItemStack(Items.OAK_DOOR));
            case "chest" -> craftSimple(src, count, "箱子",
                    8, stack -> PLANKS.contains(stack.getItem()), 1, new ItemStack(Items.CHEST));
            case "furnace" -> craftSimple(src, count, "熔炉",
                    8, stack -> stack.getItem() == Items.COBBLESTONE, "圆石", 1, new ItemStack(Items.FURNACE));
            case "stone_bricks" -> craftSimple(src, count, "石砖",
                    4, stack -> stack.getItem() == Items.COBBLESTONE || stack.getItem() == Items.STONE, "圆石/石头", 4,
                    new ItemStack(Items.STONE_BRICKS));
            case "glass" -> craftSimple(src, count, "玻璃（沙子烧制）",
                    1, stack -> stack.getItem() == Items.SAND || stack.getItem() == Items.RED_SAND, "沙子", 1,
                    new ItemStack(Items.GLASS));
            case "glass_pane" -> craftSimple(src, count, "玻璃板",
                    6, stack -> stack.getItem() == Items.GLASS, "玻璃", 16, new ItemStack(Items.GLASS_PANE));
            case "ladder" -> craftWith(src, count, "梯子",
                    7, stack -> stack.getItem() == Items.STICK, "木棍", 3, new ItemStack(Items.LADDER));
            case "torch" -> craftWith(src, count, "火把",
                    1, stack -> stack.getItem() == Items.COAL || stack.getItem() == Items.CHARCOAL, "煤/木炭",
                    4, new ItemStack(Items.TORCH));
            case "bed" -> craftBed(src, count);
            case "wooden_pickaxe" -> craftTool(src, count, "木镐",
                    3, 2, new ItemStack(Items.WOODEN_PICKAXE));
            case "wooden_axe" -> craftTool(src, count, "木斧",
                    3, 2, new ItemStack(Items.WOODEN_AXE));
            case "wooden_shovel" -> craftTool(src, count, "木锹",
                    1, 2, new ItemStack(Items.WOODEN_SHOVEL));
            case "wooden_sword" -> craftTool(src, count, "木剑",
                    2, 1, new ItemStack(Items.WOODEN_SWORD));
            case "stone_pickaxe" -> craftToolWith(src, count, "石镐",
                    3, 2, stack -> stack.getItem() == Items.COBBLESTONE, "圆石",
                    new ItemStack(Items.STONE_PICKAXE));
            case "stone_axe" -> craftToolWith(src, count, "石斧",
                    3, 2, stack -> stack.getItem() == Items.COBBLESTONE, "圆石",
                    new ItemStack(Items.STONE_AXE));
            case "stone_shovel" -> craftToolWith(src, count, "石锹",
                    1, 2, stack -> stack.getItem() == Items.COBBLESTONE, "圆石",
                    new ItemStack(Items.STONE_SHOVEL));
            case "stone_sword" -> craftToolWith(src, count, "石剑",
                    2, 1, stack -> stack.getItem() == Items.COBBLESTONE, "圆石",
                    new ItemStack(Items.STONE_SWORD));
            default -> throw new IllegalStateException(
                    "不支持的合成：" + item + "。可用：planks(木板)、sticks(木棍)、crafting_table(工作台)、"
                            + "door(木门)、chest(箱子)、furnace(熔炉)、stone_bricks(石砖)、"
                            + "glass(玻璃/沙子烧制)、glass_pane(玻璃板)、torch(火把)、ladder(梯子)、bed(床)、"
                            + "wooden_pickaxe、wooden_axe、wooden_shovel、wooden_sword、"
                            + "stone_pickaxe、stone_axe、stone_shovel、stone_sword");
        };

        StringBuilder sb = new StringBuilder();
        sb.append("# 合成完成\n");
        sb.append("- 产物：").append(result.outputName).append(" ×").append(result.outputCount).append('\n');
        for (String line : result.notes) sb.append("- ").append(line).append('\n');
        return sb.toString();
    }

    private static Result craftPlanks(Source src, int batches) {
        // 选一种数量够的原木，避免混用不同木板颜色。
        Item selectedLog = null;
        int selectedHave = 0;
        String selectedName = "";
        for (int i = 0; i < LOGS.size(); i++) {
            Item log = LOGS.get(i);
            int have = src.count(stack -> stack.getItem() == log);
            if (have > selectedHave) {
                selectedHave = have;
                selectedLog = log;
                selectedName = new ItemStack(log).getHoverName().getString();
            }
        }
        if (selectedLog == null || selectedHave < batches) {
            throw new IllegalStateException("原木不够：需要 " + batches + " 个原木，附近箱子和玩家背包只有 "
                    + (selectedLog == null ? 0 : selectedHave) + " 个同类原木");
        }
        Item chosenLog = selectedLog;
        src.consume(stack -> stack.getItem() == chosenLog, batches);
        Item planks = plankForLog(chosenLog);
        ItemStack output = new ItemStack(planks, batches * 4);
        src.deliver(output);
        return new Result(new ItemStack(planks).getHoverName().getString() + "（来自 " + selectedName + "）",
                batches * 4, List.of("消耗 " + selectedName + " ×" + batches));
    }

    private static Result craftSimple(Source src, int batches, String outputLabel,
                                      int inputPerBatch, Predicate<ItemStack> input, int outputPerBatch,
                                      ItemStack outputTemplate) {
        return craftSimple(src, batches, outputLabel, inputPerBatch, input, "木板", outputPerBatch, outputTemplate);
    }

    private static Result craftSimple(Source src, int batches, String outputLabel,
                                      int inputPerBatch, Predicate<ItemStack> input, String matLabel,
                                      int outputPerBatch, ItemStack outputTemplate) {
        int need = batches * inputPerBatch;
        int have = src.count(input);
        if (have < need) {
            throw new IllegalStateException(outputLabel + "材料不够：需要 " + matLabel + " " + need
                    + " 个，附近箱子和玩家背包只有 " + have);
        }
        src.consume(input, need);
        ItemStack output = outputTemplate.copy();
        output.setCount(batches * outputPerBatch);
        src.deliver(output);
        return new Result(outputLabel, batches * outputPerBatch,
                List.of("消耗 " + matLabel + " ×" + need));
    }

    private static Result craftTool(Source src, int batches, String outputLabel,
                                    int planksPerBatch, int sticksPerBatch, ItemStack outputTemplate) {
        int plankNeed = batches * planksPerBatch;
        int stickNeed = batches * sticksPerBatch;
        int planksHave = src.count(stack -> PLANKS.contains(stack.getItem()));
        int sticksHave = src.count(stack -> stack.getItem() == Items.STICK);
        if (planksHave < plankNeed || sticksHave < stickNeed) {
            throw new IllegalStateException(outputLabel + "材料不够：需要木板 " + plankNeed + "、木棍 " + stickNeed
                    + "，现有木板 " + planksHave + "、木棍 " + sticksHave);
        }
        src.consume(stack -> PLANKS.contains(stack.getItem()), plankNeed);
        src.consume(stack -> stack.getItem() == Items.STICK, stickNeed);
        ItemStack output = outputTemplate.copy();
        output.setCount(batches);
        src.deliver(output);
        return new Result(outputLabel, batches,
                List.of("消耗木板 ×" + plankNeed + "、木棍 ×" + stickNeed));
    }

    private static Result craftWith(Source src, int batches, String outputLabel,
                                    int inputPerBatch, Predicate<ItemStack> input, String inputLabel,
                                    int outputPerBatch, ItemStack outputTemplate) {
        int need = batches * inputPerBatch;
        int have = src.count(input);
        if (have < need) {
            throw new IllegalStateException(outputLabel + "材料不够：需要 " + inputLabel + " " + need
                    + " 个，附近箱子和玩家背包只有 " + have);
        }
        src.consume(input, need);
        ItemStack output = outputTemplate.copy();
        output.setCount(batches * outputPerBatch);
        src.deliver(output);
        return new Result(outputLabel, batches * outputPerBatch, List.of("消耗 " + inputLabel + " ×" + need));
    }

    private static Result craftToolWith(Source src, int batches, String outputLabel,
                                        int matPerBatch, int sticksPerBatch, Predicate<ItemStack> matcher,
                                        String matLabel, ItemStack outputTemplate) {
        int matNeed = batches * matPerBatch;
        int stickNeed = batches * sticksPerBatch;
        int matHave = src.count(matcher);
        int sticksHave = src.count(stack -> stack.getItem() == Items.STICK);
        if (matHave < matNeed || sticksHave < stickNeed) {
            throw new IllegalStateException(outputLabel + "材料不够：需要" + matLabel + " " + matNeed
                    + "、木棍 " + stickNeed + "，现有" + matLabel + " " + matHave + "、木棍 " + sticksHave);
        }
        src.consume(matcher, matNeed);
        src.consume(stack -> stack.getItem() == Items.STICK, stickNeed);
        ItemStack output = outputTemplate.copy();
        output.setCount(batches);
        src.deliver(output);
        return new Result(outputLabel, batches, List.of("消耗" + matLabel + " ×" + matNeed + "、木棍 ×" + stickNeed));
    }

    /** 床：3 木板 + 3 羊毛（任意颜色）。 */
    private static Result craftBed(Source src, int batches) {
        int plankNeed = batches * 3;
        int woolNeed = batches * 3;
        int planksHave = src.count(stack -> PLANKS.contains(stack.getItem()));
        int woolHave = src.count(stack -> stack.getItem() == Items.WHITE_WOOL || stack.getItem().getDescriptionId().endsWith("_wool"));
        if (planksHave < plankNeed || woolHave < woolNeed) {
            throw new IllegalStateException("床材料不够：需要木板 " + plankNeed + "、羊毛 " + woolNeed
                    + "，现有木板 " + planksHave + "、羊毛 " + woolHave);
        }
        src.consume(stack -> PLANKS.contains(stack.getItem()), plankNeed);
        src.consume(stack -> stack.getItem().getDescriptionId().endsWith("_wool"), woolNeed);
        ItemStack output = new ItemStack(Items.WHITE_BED, batches);
        src.deliver(output);
        return new Result("床", batches, List.of("消耗木板 ×" + plankNeed + "、羊毛 ×" + woolNeed));
    }

    /**
     * 测试用：直接生成物品到玩家背包或指定箱子，不消耗任何材料。
     * 只给测试用，正式生存请用 craft_item / 挖矿获得。
     */
    public static String giveItems(JsonObject args, ServerPlayer player) {
        String itemArg = stringArg(args, "item", "").trim();
        int count = Math.max(1, Math.min(1024, intArg(args, "count", 64)));
        Item item = resolveItem(itemArg);
        if (item == null) throw new IllegalStateException("不认识的物品：" + itemArg);
        String target = stringArg(args, "target", "player").trim().toLowerCase();
        ServerLevel level = (ServerLevel) player.level();
        StringBuilder sb = new StringBuilder("# 物品生成\n");
        sb.append("- 物品：").append(new ItemStack(item).getHoverName().getString())
                .append(" ×").append(count).append('\n');
        int left = count;
        if ("chest".equals(target)) {
            int x = intArg(args, "chestX", player.blockPosition().getX());
            int y = intArg(args, "chestY", player.blockPosition().getY());
            int z = intArg(args, "chestZ", player.blockPosition().getZ());
            Container chest = ChestLogistics.containerAt(level, new BlockPos(x, y, z));
            if (chest == null) throw new IllegalStateException("指定位置没有箱子：" + x + "," + y + "," + z);
            left = insertInto(chest, item, count);
        } else {
            addToPlayer(player, new ItemStack(item, count));
            left = 0;
        }
        sb.append("- 去向：").append("chest".equals(target) ? "箱子" : "玩家背包").append('\n');
        sb.append("- 实际放入：").append(count - left).append('\n');
        if (left > 0) sb.append("- 放不下剩余：").append(left).append('\n');
        return sb.toString();
    }

    private static int insertInto(Container container, Item item, int count) {
        int remaining = count;
        for (int i = 0; i < container.getContainerSize() && remaining > 0; i++) {
            ItemStack stack = container.getItem(i);
            if (stack.isEmpty()) {
                int put = Math.min(remaining, Math.min(new ItemStack(item).getMaxStackSize(),
                        container.getMaxStackSize()));
                container.setItem(i, new ItemStack(item, put));
                remaining -= put;
            } else if (stack.getItem() == item && stack.getCount() < stack.getMaxStackSize()) {
                int space = stack.getMaxStackSize() - stack.getCount();
                int put = Math.min(remaining, space);
                stack.grow(put);
                container.setItem(i, stack);
                remaining -= put;
            }
        }
        container.setChanged();
        return remaining;
    }

    private static Item resolveItem(String name) {
        if (name == null || name.isBlank()) return null;
        String lower = name.toLowerCase();
        String alias = ITEM_ALIASES.get(lower);
        String id = alias != null ? alias : (lower.contains(":") ? lower : "minecraft:" + lower);
        var rl = net.minecraft.resources.ResourceLocation.tryParse(id);
        if (rl == null) return null;
        return net.minecraftforge.registries.ForgeRegistries.ITEMS.getValue(rl);
    }


    private static Item plankForLog(Item log) {
        if (log == Items.SPRUCE_LOG) return Items.SPRUCE_PLANKS;
        if (log == Items.BIRCH_LOG) return Items.BIRCH_PLANKS;
        if (log == Items.JUNGLE_LOG) return Items.JUNGLE_PLANKS;
        if (log == Items.ACACIA_LOG) return Items.ACACIA_PLANKS;
        if (log == Items.DARK_OAK_LOG) return Items.DARK_OAK_PLANKS;
        if (log == Items.MANGROVE_LOG) return Items.MANGROVE_PLANKS;
        if (log == Items.CHERRY_LOG) return Items.CHERRY_PLANKS;
        if (log == Items.BAMBOO_BLOCK) return Items.BAMBOO_PLANKS;
        return Items.OAK_PLANKS;
    }

    private static String normalize(String item) {
        return switch (item) {
            case "木板", "plank", "planks" -> "planks";
            case "木棍", "stick", "sticks" -> "sticks";
            case "工作台", "craftingtable", "crafting_table" -> "crafting_table";
            case "门", "木门", "door", "oak_door" -> "door";
            case "箱子", "chest" -> "chest";
            case "熔炉", "furnace" -> "furnace";
            case "石砖", "stonebricks", "stone_bricks" -> "stone_bricks";
            case "玻璃", "glass" -> "glass";
            case "玻璃板", "glasspane", "glass_pane", "pane" -> "glass_pane";
            case "火把", "torch" -> "torch";
            case "梯子", "ladder" -> "ladder";
            case "床", "bed" -> "bed";
            case "木镐", "woodenpickaxe", "wooden_pickaxe", "pickaxe" -> "wooden_pickaxe";
            case "木斧", "woodenaxe", "wooden_axe", "axe" -> "wooden_axe";
            case "木锹", "woodenshovel", "wooden_shovel", "shovel" -> "wooden_shovel";
            case "木剑", "woodensword", "wooden_sword", "sword" -> "wooden_sword";
            case "石镐", "stonepickaxe", "stone_pickaxe" -> "stone_pickaxe";
            case "石斧", "stoneaxe", "stone_axe" -> "stone_axe";
            case "石锹", "stoneshovel", "stone_shovel" -> "stone_shovel";
            case "石剑", "stonesword", "stone_sword" -> "stone_sword";
            default -> item;
        };
    }

    private static void addToPlayer(ServerPlayer player, ItemStack stack) {
        if (stack.isEmpty()) return;
        int remaining = stack.getCount();
        // 不走 Inventory.add：它在部分 Forge 环境会卡在能力系统里。直接按槽位放。
        for (int slot = 0; slot < player.getInventory().getContainerSize() && remaining > 0; slot++) {
            ItemStack existing = player.getInventory().getItem(slot);
            if (existing.isEmpty()) {
                ItemStack part = stack.copy();
                part.setCount(Math.min(remaining, part.getMaxStackSize()));
                player.getInventory().setItem(slot, part);
                remaining -= part.getCount();
            } else if (existing.getItem() == stack.getItem()
                    && existing.getDamageValue() == stack.getDamageValue()
                    && java.util.Objects.equals(existing.getTag(), stack.getTag())) {
                int space = existing.getMaxStackSize() - existing.getCount();
                if (space <= 0) continue;
                int put = Math.min(remaining, space);
                existing.grow(put);
                player.getInventory().setItem(slot, existing);
                remaining -= put;
            }
        }
        if (remaining > 0) {
            ItemStack left = stack.copy();
            left.setCount(remaining);
            player.drop(left, false);
        }
        player.getInventory().setChanged();
    }

    private static Container findChest(ServerLevel level, ServerPlayer player, int centerX, int centerZ, int radius) {
        BlockPos bestPos = null;
        Container best = null;
        double bestDist = Double.MAX_VALUE;
        int centerY = player.blockPosition().getY();
        for (int y = centerY - 6; y <= centerY + 6; y++) {
            for (int x = centerX - radius; x <= centerX + radius; x++) {
                for (int z = centerZ - radius; z <= centerZ + radius; z++) {
                    BlockPos pos = new BlockPos(x, y, z);
                    BlockState state = level.getBlockState(pos);
                    if (!state.is(Blocks.CHEST) && !state.is(Blocks.TRAPPED_CHEST) && !state.is(Blocks.BARREL)) continue;
                    BlockEntity be = level.getBlockEntity(pos);
                    if (!(be instanceof Container container)) continue;
                    double dist = player.distanceToSqr(x + 0.5D, y + 0.5D, z + 0.5D);
                    if (dist < bestDist) {
                        bestDist = dist;
                        bestPos = pos;
                        best = container;
                    }
                }
            }
        }
        return best;
    }

    private static String stringArg(JsonObject args, String key, String fallback) {
        if (args == null || !args.has(key) || args.get(key).isJsonNull()) return fallback;
        return args.get(key).getAsString();
    }

    private static int intArg(JsonObject args, String key, int fallback) {
        if (args == null || !args.has(key) || args.get(key).isJsonNull()) return fallback;
        return args.get(key).getAsInt();
    }

    private static boolean boolArg(JsonObject args, String key, boolean fallback) {
        if (args == null || !args.has(key) || args.get(key).isJsonNull()) return fallback;
        return args.get(key).getAsBoolean();
    }

    private static final class Result {
        final String outputName;
        final int outputCount;
        final List<String> notes;

        Result(String outputName, int outputCount, List<String> notes) {
            this.outputName = outputName;
            this.outputCount = outputCount;
            this.notes = notes;
        }
    }

    /** 玩家背包 + 可选箱子 + 可选女仆背包的统一材料池。 */
    private static final class Source {
        final ServerPlayer player;
        final Container chest;
        final boolean usePlayer;
        final boolean useChest;
        final List<EntityMaid> maids;
        final boolean toMaid;

        Source(ServerPlayer player, Container chest, boolean usePlayer, boolean useChest,
               List<EntityMaid> maids, boolean toMaid) {
            this.player = player;
            this.chest = chest;
            this.usePlayer = usePlayer;
            this.useChest = useChest;
            this.maids = maids;
            this.toMaid = toMaid;
        }

        int count(Predicate<ItemStack> matcher) {
            int total = 0;
            if (usePlayer) {
                for (int i = 0; i < player.getInventory().getContainerSize(); i++) {
                    ItemStack stack = player.getInventory().getItem(i);
                    if (!stack.isEmpty() && matcher.test(stack)) total += stack.getCount();
                }
            }
            if (useChest && chest != null) {
                for (int i = 0; i < chest.getContainerSize(); i++) {
                    ItemStack stack = chest.getItem(i);
                    if (!stack.isEmpty() && matcher.test(stack)) total += stack.getCount();
                }
            }
            for (EntityMaid maid : maids) {
                if (maid == null || maid.isRemoved()) continue;
                IItemHandler inv = maid.getAvailableBackpackInv();
                for (int i = 0; i < inv.getSlots(); i++) {
                    ItemStack stack = inv.getStackInSlot(i);
                    if (!stack.isEmpty() && matcher.test(stack)) total += stack.getCount();
                }
            }
            return total;
        }

        void consume(Predicate<ItemStack> matcher, int amount) {
            int remaining = amount;
            if (usePlayer) remaining = consumeContainer(player.getInventory(), matcher, remaining, false);
            if (useChest && chest != null) remaining = consumeContainer(chest, matcher, remaining, true);
            for (EntityMaid maid : maids) {
                if (remaining <= 0) break;
                if (maid == null || maid.isRemoved()) continue;
                IItemHandler inv = maid.getAvailableBackpackInv();
                for (int i = 0; i < inv.getSlots() && remaining > 0; i++) {
                    ItemStack stack = inv.getStackInSlot(i);
                    if (stack.isEmpty() || !matcher.test(stack)) continue;
                    int take = Math.min(remaining, stack.getCount());
                    ItemStack extracted = inv.extractItem(i, take, false);
                    remaining -= extracted.getCount();
                }
            }
            if (remaining > 0) {
                throw new IllegalStateException("材料不足，还差 " + remaining + " 个");
            }
        }

        /** 产物默认回玩家背包；toMaid 时优先塞进最近一只有空间的女仆背包备。 */
        void deliver(ItemStack stack) {
            if (toMaid && !maids.isEmpty()) {
                ItemStack left = stack;
                for (EntityMaid maid : maids) {
                    if (maid == null || maid.isRemoved()) continue;
                    left = insertIntoMaid(maid, left);
                    if (left.isEmpty()) return;
                }
                if (!left.isEmpty()) addToPlayer(player, left);
                return;
            }
            addToPlayer(player, stack);
        }

        private int consumeContainer(Container container, Predicate<ItemStack> matcher,
                                     int amount, boolean markChanged) {
            int remaining = amount;
            for (int i = 0; i < container.getContainerSize() && remaining > 0; i++) {
                ItemStack stack = container.getItem(i);
                if (stack.isEmpty() || !matcher.test(stack)) continue;
                int take = Math.min(remaining, stack.getCount());
                stack.shrink(take);
                remaining -= take;
                if (stack.isEmpty()) container.setItem(i, ItemStack.EMPTY);
                else container.setItem(i, stack);
            }
            if (markChanged) container.setChanged();
            return remaining;
        }
    }

    private static ItemStack insertIntoMaid(EntityMaid maid, ItemStack stack) {
        IItemHandler inv = maid.getAvailableBackpackInv();
        for (int slot = 0; slot < inv.getSlots() && !stack.isEmpty(); slot++) {
            stack = inv.insertItem(slot, stack, false);
        }
        return stack;
    }
}
