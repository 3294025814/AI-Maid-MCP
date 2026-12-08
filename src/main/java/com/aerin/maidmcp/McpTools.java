package com.aerin.maidmcp;

import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * 工具注册与执行。所有读取游戏世界的内容都切到服务端主线程。
 */
public final class McpTools {
    private McpTools() {
    }

    public static JsonObject list() {
        JsonObject result = new JsonObject();
        JsonArray tools = new JsonArray();
        tools.add(tool("get_game_state",
                "读取当前 Minecraft 服务器状态：玩家列表、女仆列表、所在维度与坐标、游戏时间。",
                new JsonObject()));

        JsonObject analyzeProps = new JsonObject();
        analyzeProps.add("centerX", property("integer", "扫描中心 X，默认玩家所在 X"));
        analyzeProps.add("centerZ", property("integer", "扫描中心 Z，默认玩家所在 Z"));
        analyzeProps.add("sizeX", property("integer", "X 方向宽度，默认 13，最大 64"));
        analyzeProps.add("sizeZ", property("integer", "Z 方向宽度，默认 13，最大 64"));
        analyzeProps.add("targetY", property("integer", "目标地面高度，默认按 allowFill 自动计算"));
        analyzeProps.add("allowFill", property("boolean", "是否允许填方，默认 false（只挖不填）"));
        tools.add(tool("analyze_ground",
                "只读分析一块地的地面高度、挖方量、填方量和障碍，不修改世界。",
                analyzeProps, new JsonArray()));

        JsonObject clearProps = new JsonObject();
        clearProps.add("centerX", property("integer", "清地中心 X，默认玩家所在 X"));
        clearProps.add("centerZ", property("integer", "清地中心 Z，默认玩家所在 Z"));
        clearProps.add("sizeX", property("integer", "X 方向宽度，默认 13，最大 64"));
        clearProps.add("sizeZ", property("integer", "Z 方向宽度，默认 13，最大 64"));
        clearProps.add("targetY", property("integer", "要削到的目标高度，默认取范围内最低地面"));
        JsonObject modeProp = property("string", "执行器：fast 直接快速删除，maid 由女仆寻路挥手挖掘");
        JsonArray modes = new JsonArray();
        modes.add("fast");
        modes.add("maid");
        modeProp.add("enum", modes);
        clearProps.add("mode", modeProp);
        JsonObject toolPolicyProp = property("string", "maid 工具策略：generate 无工具时生成铁质工具（默认），borrow 只借用现有工具");
        JsonArray toolPolicies = new JsonArray();
        toolPolicies.add("generate");
        toolPolicies.add("borrow");
        toolPolicyProp.add("enum", toolPolicies);
        clearProps.add("toolPolicy", toolPolicyProp);
        clearProps.add("maxMaids", property("integer", "maid 模式最多使用几只女仆，默认 1，最大 4；多只会按位置分配方块"));
        tools.add(tool("clear_area",
                "创建清地任务。fast 模式逐 tick 直接删除方块；maid 模式由女仆寻路到方块旁，自动换用有效工具；toolPolicy=generate 时没有工具会直接生成铁质工具，按硬度和工具计时挖掘。maxMaids>1 时会把区域分给附近多只女仆并行处理。两种模式都会跳过玩家和女仆脚下 3×3。",
                clearProps, new JsonArray()));

        JsonObject chopProps = new JsonObject();
        chopProps.add("centerX", property("integer", "搜索中心 X，默认玩家所在 X"));
        chopProps.add("centerZ", property("integer", "搜索中心 Z，默认玩家所在 Z"));
        chopProps.add("radius", property("integer", "搜索半径，默认 16，最大 32"));
        chopProps.add("maxTrees", property("integer", "最多砍几棵树，默认 3，最大 10"));
        JsonObject chopToolPolicy = property("string", "工具策略：generate 没有工具时生成铁质工具（默认），borrow 只借用现有工具");
        JsonArray chopToolPolicies = new JsonArray();
        chopToolPolicies.add("generate");
        chopToolPolicies.add("borrow");
        chopToolPolicy.add("enum", chopToolPolicies);
        chopProps.add("toolPolicy", chopToolPolicy);
        chopProps.add("maxMaids", property("integer", "最多使用几只女仆，默认 1，最大 4；多只会按树的位置分配"));
        chopProps.add("replant", property("boolean", "砍完是否用背包里的同类树苗补种，默认 true"));
        chopProps.add("clearLeaves", property("boolean", "是否顺手清掉这棵树的树叶并收集掉落，默认 true"));
        chopProps.add("storeToChest", property("boolean", "任务结束后是否把玩家和女仆背包里的材料存进附近箱子，默认 false"));
        tools.add(tool("chop_trees",
                "让女仆走到树根，砍掉树根后把整棵树的原木一起放倒并收集掉落物。默认最多 3 棵，只处理原木，树叶随后自然消失；maxMaids>1 时多只女仆分树并行。",
                chopProps, new JsonArray()));

        JsonObject fillProps = new JsonObject();
        fillProps.add("centerX", property("integer", "填方中心 X，默认玩家所在 X"));
        fillProps.add("centerZ", property("integer", "填方中心 Z，默认玩家所在 Z"));
        fillProps.add("sizeX", property("integer", "X 方向宽度，默认 13，最大 64"));
        fillProps.add("sizeZ", property("integer", "Z 方向宽度，默认 13，最大 64"));
        fillProps.add("targetY", property("integer", "要填到的目标高度，默认玩家当前高度"));
        fillProps.add("block", property("string", "填方方块 ID，默认 minecraft:dirt"));
        tools.add(tool("fill_area",
                "把一块地低于目标高度的部分用方块填平，逐 tick 放置，跳过玩家脚下 3×3。只填不挖；要削平先用 clear_area。",
                fillProps, new JsonArray()));

        JsonObject levelProps = new JsonObject();
        levelProps.add("centerX", property("integer", "整平中心 X，默认玩家所在 X"));
        levelProps.add("centerZ", property("integer", "整平中心 Z，默认玩家所在 Z"));
        levelProps.add("sizeX", property("integer", "X 方向宽度，默认 9，最大 32"));
        levelProps.add("sizeZ", property("integer", "Z 方向宽度，默认 9，最大 32"));
        levelProps.add("targetY", property("integer", "目标高度，默认取范围内地面高度中位数"));
        levelProps.add("block", property("string", "低处填充方块 ID，默认 minecraft:dirt；填方会消耗箱子/背包材料"));
        tools.add(tool("level_area",
                "一键整平：高于目标高度的方块挖掉，低于目标高度的用指定方块填平。填方材料从附近箱子和背包扣除，不够会直接报错不开始；挖方为服务器直接处理。适合建庇护所前快速找平。",
                levelProps, new JsonArray()));

        JsonObject buildProps = new JsonObject();
        buildProps.add("centerX", property("integer", "房屋中心 X，默认玩家所在 X"));
        buildProps.add("centerZ", property("integer", "房屋中心 Z，默认玩家所在 Z"));
        buildProps.add("size", property("integer", "房屋外框边长，默认 6，范围 4–13"));
        buildProps.add("baseY", property("integer", "地板高度，默认取中心地面高度"));
        JsonObject buildModeProp = property("string", "执行器：fast 服务器逐 tick 直接放置（默认），maid 女仆走到屋外挥手逐块放置");
        JsonArray buildModes = new JsonArray();
        buildModes.add("fast");
        buildModes.add("maid");
        buildModeProp.add("enum", buildModes);
        buildProps.add("mode", buildModeProp);
        buildProps.add("maxMaids", property("integer", "maid 模式最多使用几只女仆，默认 1，最大 4；按建造列分配"));
        tools.add(tool("build_house",
                "建造一栋方形小屋：石砖地板、橡木墙、原木角柱、玻璃窗、深色橡木平顶、正面橡木门。mode=fast 服务器逐 tick 直接放置；mode=maid 由女仆走到屋外挥手逐块放置（服务器辅助落块）。材料（石砖/橡木/原木/玻璃/深色橡木/门）从背包和附近箱子实扣，不足会在开始前报错。要求地面已削平且玩家/女仆不在建房范围内。",
                buildProps, new JsonArray()));

        JsonObject shelterProps = new JsonObject();
        shelterProps.add("centerX", property("integer", "庇护所中心 X，默认玩家所在 X"));
        shelterProps.add("centerZ", property("integer", "庇护所中心 Z，默认玩家所在 Z"));
        shelterProps.add("size", property("integer", "外框边长，默认 5，范围 3–11；7 及以上带屋檐、屋脊和四角火把，材料翻倍"));
        shelterProps.add("baseY", property("integer", "地面高度，默认取中心地面高度"));
        JsonObject shelterMode = property("string", "执行器：fast 服务器放置，maid 女仆逐块放置");
        JsonArray shelterModes = new JsonArray();
        shelterModes.add("fast");
        shelterModes.add("maid");
        shelterMode.add("enum", shelterModes);
        shelterProps.add("mode", shelterMode);
        JsonObject shelterSource = property("string", "材料来源：auto 附近箱子+玩家+女仆，chest 只从箱子，player 只从玩家背包，maid 只从女仆背包");
        JsonArray shelterSources = new JsonArray();
        shelterSources.add("auto");
        shelterSources.add("chest");
        shelterSources.add("player");
        shelterSources.add("maid");
        shelterSource.add("enum", shelterSources);
        shelterProps.add("materialSource", shelterSource);
        JsonObject shelterTier = property("string", "档位：auto 木头够就建木屋、否则简陋屋；hut 强制简陋屋；wood 强制木屋（木板/原木、工作台、门）；stone 石砖屋（石砖地板/墙、4 个玻璃窗、石砖平顶）；glass 玻璃房（石砖地板、全玻璃墙和顶）");
        JsonArray shelterTiers = new JsonArray();
        shelterTiers.add("auto");
        shelterTiers.add("hut");
        shelterTiers.add("wood");
        shelterTiers.add("stone");
        shelterTiers.add("glass");
        shelterTier.add("enum", shelterTiers);
        shelterProps.add("tier", shelterTier);
        shelterProps.add("autoLevel", property("boolean", "建房前自动整平：true 时把庇护所范围削/填到 baseY，填方实扣泥土/圆石等，材料不够会报错；默认 true"));
        shelterProps.add("maxMaids", property("integer", "maid 模式最多使用几只女仆，默认 2，最大 4"));
        tools.add(tool("build_shelter",
                "生存建房：默认 auto，自动从附近箱子/背包判断木头是否足够。tier=wood 建木板/原木墙、木地板、木平顶、屋檐、屋脊，有工作台/箱子/火把就放屋内，有门就用门；tier=stone 建石砖屋，留 4 个玻璃窗，带屋檐、屋脊和四角火把；tier=glass 建玻璃房；tier=hut 保留原来的简陋方盒。放一块扣一个物品，材料不够会暂停。",
                shelterProps, new JsonArray()));

        JsonObject autoProps = new JsonObject();
        autoProps.add("centerX", property("integer", "建房中心 X，默认玩家所在 X"));
        autoProps.add("centerZ", property("integer", "建房中心 Z，默认玩家所在 Z"));
        autoProps.add("size", property("integer", "房子边长 3–9，默认 5"));
        autoProps.add("maxMaids", property("integer", "最多用几只女仆，默认 2，最大 4"));
        autoProps.add("chopRadius", property("integer", "找树半径 8–32，默认 16"));
        autoProps.add("maxTrees", property("integer", "强制指定砍几棵树 0–10；0 表示按缺料自动算"));
        tools.add(tool("auto_build",
                "一键生存建房闭环：先看现有木板/原木够不够，不够就派人去砍树（掉落直接进女仆背包），再自动把原木合成木板、工作台、门、箱子（有煤还会做火把），最后让女仆把木屋盖起来并自动整平，完工余料塞回附近箱子。中途退出可按队列续跑。适合“什么都没有，要自己从树开始”的生存场景。",
                autoProps, new JsonArray()));

        JsonObject planProps = new JsonObject();
        planProps.add("file", property("string", "蓝图文件：.litematic（Litematica）或 .schem（WorldEdit/Sponge），可写相对世界目录的路径，例如 schematics/house.schem；绝对路径也行"));
        planProps.add("centerX", property("integer", "蓝图中心 X，默认玩家所在 X"));
        planProps.add("centerZ", property("integer", "蓝图中心 Z，默认玩家所在 Z"));
        planProps.add("baseY", property("integer", "蓝图最底层的 Y，默认取中心地面高度"));
        JsonObject planRotateObj = property("integer", "整体旋转角度：0 / 90 / 180 / 270，默认 0");
        JsonArray planRotations = new JsonArray();
        planRotations.add(0);
        planRotations.add(90);
        planRotations.add(180);
        planRotations.add(270);
        planRotateObj.add("enum", planRotations);
        planProps.add("rotate", planRotateObj);
        planProps.add("clearSite", property("boolean", "true 时先把蓝图范围内的旧方块清空（保护方块如基岩/箱子会跳过），默认 false"));
        JsonObject planMode = property("string", "mode：maid 女仆逐块放（默认），fast 服务器立刻放完（测试用）");
        JsonArray planModes = new JsonArray();
        planModes.add("maid");
        planModes.add("fast");
        planMode.add("enum", planModes);
        planProps.add("mode", planMode);
        planProps.add("maxMaids", property("integer", "maid 模式最多使用几只女仆，默认 2，最大 4"));
        JsonObject planSource = property("string", "材料来源：auto 附近箱子+玩家+女仆（默认），chest 只箱子，player 只玩家，maid 只女仆");
        JsonArray planSources = new JsonArray();
        planSources.add("auto");
        planSources.add("chest");
        planSources.add("player");
        planSources.add("maid");
        planSource.add("enum", planSources);
        planProps.add("materialSource", planSource);
        planProps.add("allowMissing", property("boolean", "材料不足时是否照常开工、缺料自动暂停；默认 true"));
        tools.add(tool("build_plan",
                "按蓝图建房：读取 .litematic 或 .schem，把每个方块还原成方块状态（门、楼梯朝向都保留），女仆逐块放置，材料不够自动暂停。适合复刻成品建筑、别人给的存档建筑；fast 模式可一次性放完用于校对蓝图。",
                planProps, new JsonArray()));

        JsonObject bridgeProps = new JsonObject();
        bridgeProps.add("x1", property("integer", "起点 X，默认玩家所在 X"));
        bridgeProps.add("z1", property("integer", "起点 Z，默认玩家所在 Z"));
        bridgeProps.add("x2", property("integer", "终点 X（必填）"));
        bridgeProps.add("z2", property("integer", "终点 Z（必填）"));
        bridgeProps.add("y", property("integer", "桥面高度 Y，默认起点地面上一格"));
        bridgeProps.add("width", property("integer", "桥面宽度 1–5，默认 3"));
        bridgeProps.add("supports", property("boolean", "是否自动往下打桥墩直到地面，默认 true"));
        bridgeProps.add("railing", property("boolean", "是否在两侧加一格护栏，默认 false"));
        bridgeProps.add("material", property("string", "桥面方块 ID，默认 minecraft:oak_planks"));
        bridgeProps.add("support", property("string", "桥墩方块 ID，默认 minecraft:cobblestone"));
        JsonObject bridgeMode = property("string", "mode：maid 女仆铺（默认），fast 服务器立刻铺完");
        JsonArray bridgeModes = new JsonArray();
        bridgeModes.add("maid");
        bridgeModes.add("fast");
        bridgeMode.add("enum", bridgeModes);
        bridgeProps.add("mode", bridgeMode);
        bridgeProps.add("maxMaids", property("integer", "maid 模式最多使用几只女仆，默认 2，最大 4"));
        JsonObject bridgeSource = property("string", "材料来源：auto / chest / player / maid，默认 auto");
        JsonArray bridgeSources = new JsonArray();
        bridgeSources.add("auto");
        bridgeSources.add("chest");
        bridgeSources.add("player");
        bridgeSources.add("maid");
        bridgeSource.add("enum", bridgeSources);
        bridgeProps.add("materialSource", bridgeSource);
        tools.add(tool("build_bridge",
                "复杂地形搭桥：在两点之间铺一条宽度 1–5 的走道，自动向下打桥墩到地面，可选护栏；女仆或服务器施工，材料从背包/箱子扣。跨越峡谷、水面、起伏地形时用。",
                bridgeProps, new JsonArray()));

        JsonObject scanProps = new JsonObject();
        scanProps.add("x1", property("integer", "扫描起点 X，默认玩家 X-6"));
        scanProps.add("y1", property("integer", "扫描最低 Y，默认玩家 Y-4"));
        scanProps.add("z1", property("integer", "扫描起点 Z，默认玩家 Z-6"));
        scanProps.add("x2", property("integer", "扫描终点 X，默认玩家 X+6"));
        scanProps.add("y2", property("integer", "扫描最高 Y，默认玩家 Y+4"));
        scanProps.add("z2", property("integer", "扫描终点 Z，默认玩家 Z+6"));
        scanProps.add("detail", property("boolean", "true 输出逐层字符地图（每层 z 行、x 列），默认 true"));
        tools.add(tool("scan_blocks",
                "只读方块扫描：按 Y 层输出方块字符地图和图例，不用进游戏也能核对建筑有没有盖对（门洞位置、工作台、箱子、火把、屋顶）。范围 48×48 以内建议开 detail。",
                scanProps, new JsonArray()));

        JsonObject storeProps = new JsonObject();
        storeProps.add("centerX", property("integer", "搜索箱子中心 X，默认玩家所在 X"));
        storeProps.add("centerZ", property("integer", "搜索箱子中心 Z，默认玩家所在 Z"));
        storeProps.add("radius", property("integer", "搜索箱子/女仆半径，默认 12，最大 32"));
        JsonObject storeSource = property("string", "来源：all 玩家+最近的几只女仆，player 只玩家，maid 只女仆");
        JsonArray storeSources = new JsonArray();
        storeSources.add("all");
        storeSources.add("player");
        storeSources.add("maid");
        storeSource.add("enum", storeSources);
        storeProps.add("source", storeSource);
        storeProps.add("maid", property("string", "只操作名字包含这段文字的女仆，默认最近的女仆"));
        storeProps.add("filter", property("string", "只存这些物品，逗号分隔物品 ID 或名称片段；留空表示非工具物品全存"));
        storeProps.add("keepTools", property("boolean", "保留有耐久的工具、武器、护甲，默认 true"));
        storeProps.add("chestX", property("integer", "指定箱子 X，可省略"));
        storeProps.add("chestY", property("integer", "指定箱子 Y，可省略"));
        storeProps.add("chestZ", property("integer", "指定箱子 Z，可省略"));
        tools.add(tool("store_items",
                "箱子物流：把玩家和女仆背包里的材料存进附近最近的箱子/桶，或指定坐标的箱子。默认保留工具/武器/护甲；箱子满会留下剩余并报告数量。",
                storeProps, new JsonArray()));

        JsonObject craftProps = new JsonObject();
        JsonObject craftItem = property("string", "合成物：planks / sticks / crafting_table / door / wooden_pickaxe / wooden_axe / wooden_shovel / wooden_sword（也支持中文名）");
        JsonArray craftItems = new JsonArray();
        craftItems.add("planks");
        craftItems.add("sticks");
        craftItems.add("crafting_table");
        craftItems.add("door");
        craftItems.add("wooden_pickaxe");
        craftItems.add("wooden_axe");
        craftItems.add("wooden_shovel");
        craftItems.add("wooden_sword");
        craftItem.add("enum", craftItems);
        craftProps.add("item", craftItem);
        craftProps.add("count", property("integer", "合成批数/数量，默认 1，最大 64；木板一次出 4 个，木门一次出 3 个"));
        JsonObject craftSource = property("string", "材料来源：auto 玩家背包+附近箱子（默认），player 只玩家，chest 只箱子");
        JsonArray craftSources = new JsonArray();
        craftSources.add("auto");
        craftSources.add("player");
        craftSources.add("chest");
        craftSource.add("enum", craftSources);
        craftProps.add("source", craftSource);
        craftProps.add("centerX", property("integer", "箱子搜索中心 X，默认玩家所在 X"));
        craftProps.add("centerZ", property("integer", "箱子搜索中心 Z，默认玩家所在 Z"));
        craftProps.add("radius", property("integer", "箱子搜索半径，默认 12，最大 32"));
        craftProps.add("fromMaids", property("boolean", "是否从附近女仆背包取材料，默认 false；女仆砍树/挖矿后的原木常在这里"));
        craftProps.add("toMaid", property("boolean", "是否把产物优先放进附近女仆背包，默认 false；放不下才回玩家背包"));
        craftProps.add("maidRadius", property("integer", "女仆搜索半径，默认 24，最大 32；fromMaids 或 toMaid 为 true 时生效"));
        tools.add(tool("craft_item",
                "最小生存合成：原木→木板、木板→木棍/工作台/木门/箱子/熔炉/石砖/玻璃/玻璃板/火把/梯子/床，以及木制、石制工具；材料从玩家背包和附近箱子/桶扣，产物回玩家背包。可被 queue_task 排队。",
                craftProps, new JsonArray()));

        JsonObject giveProps = new JsonObject();
        giveProps.add("item", property("string", "物品名或 id，支持中文别名（石砖/玻璃/沙子/圆石/木板/原木/箱子/熔炉/火把/梯子/床/羊毛…）或 minecraft:id"));
        giveProps.add("count", property("integer", "生成数量，默认 64，最大 1024"));
        giveProps.add("target", property("string", "player（默认，进玩家背包）或 chest（配合 chestX/Y/Z 塞进指定箱子）"));
        giveProps.add("chestX", property("integer", "target=chest 时的箱子 X"));
        giveProps.add("chestY", property("integer", "target=chest 时的箱子 Y"));
        giveProps.add("chestZ", property("integer", "target=chest 时的箱子 Z"));
        tools.add(tool("give_items",
                "测试专用：直接生成物品到玩家背包或箱子，不消耗材料，方便造房/合成测试；正式生存请用 craft_item 或挖矿获得。",
                giveProps, new JsonArray()));

        JsonObject queueProps = new JsonObject();
        JsonObject queueTool = property("string", "要排队的任务：clear_area / chop_trees / fill_area / level_area / build_house / build_shelter / mine_tunnel / craft_item");
        JsonArray queueTools = new JsonArray();
        queueTools.add("clear_area");
        queueTools.add("chop_trees");
        queueTools.add("fill_area");
        queueTools.add("level_area");
        queueTools.add("build_house");
        queueTools.add("build_shelter");
        queueTools.add("mine_tunnel");
        queueTools.add("craft_item");
        queueTool.add("enum", queueTools);
        queueProps.add("tool", queueTool);
        queueProps.add("arguments", property("object", "任务参数对象，和直接调用该工具时的参数一致"));
        tools.add(tool("queue_task",
                "多任务队列：当前任务还在跑时，把下一项任务排进队列；当前任务全部成功后自动启动下一项。没有活动任务时会直接开始。",
                queueProps, new JsonArray()));

        JsonObject mineProps = new JsonObject();
        mineProps.add("centerX", property("integer", "矿道起点 X，默认玩家所在 X"));
        mineProps.add("centerZ", property("integer", "矿道起点 Z，默认玩家所在 Z"));
        mineProps.add("startY", property("integer", "矿道脚底高度，默认玩家当前脚底高度"));
        mineProps.add("length", property("integer", "矿道长度（格），默认 32，最大 128"));
        mineProps.add("height", property("integer", "矿道高度（格），最大 3，默认 2；staircase=true 且没传时默认 3，留足头部空间"));
        JsonObject mineDirectionProp = property("string", "方向：auto 按玩家朝向（默认），或 north/south/east/west");
        JsonArray mineDirections = new JsonArray();
        mineDirections.add("auto");
        mineDirections.add("north");
        mineDirections.add("south");
        mineDirections.add("east");
        mineDirections.add("west");
        mineDirectionProp.add("enum", mineDirections);
        mineProps.add("direction", mineDirectionProp);
        JsonObject mineModeProp = property("string", "执行器：fast 服务器逐 tick 直接挖（默认），maid 女仆寻路挥手挖掘");
        JsonArray mineModes = new JsonArray();
        mineModes.add("fast");
        mineModes.add("maid");
        mineModeProp.add("enum", mineModes);
        mineProps.add("mode", mineModeProp);
        JsonObject mineToolPolicy = property("string", "maid 工具策略：generate 无工具时生成铁质工具（默认），borrow 只借用现有工具");
        JsonArray mineToolPolicies = new JsonArray();
        mineToolPolicies.add("generate");
        mineToolPolicies.add("borrow");
        mineToolPolicy.add("enum", mineToolPolicies);
        mineProps.add("toolPolicy", mineToolPolicy);
        mineProps.add("storeToChest", property("boolean", "任务结束后是否把玩家和女仆背包里的材料存进附近箱子，默认 false"));
        mineProps.add("maxMaids", property("integer", "maid 模式最多使用几只女仆，默认 1，最大 4；按矿道段分配"));
        mineProps.add("staircase", property("boolean", "true 时先挖阶梯下到 targetY，再挖主巷和鱼骨分支（像玩家一样盲挖），默认 false"));
        mineProps.add("targetY", property("integer", "staircase=true 时的目标深度，默认 startY-40；不能高于 startY"));
        mineProps.add("branchSpacing", property("integer", "主巷每隔几格向左右各开一条分支，0 表示不分支，默认 3"));
        mineProps.add("branchLength", property("integer", "分支长度，默认 12"));
        mineProps.add("veinExpand", property("boolean", "挖到矿时把 6 方向相连的整条矿脉一起挖掉，默认 true"));
        mineProps.add("veinCap", property("integer", "单条矿脉最多加挖几块，默认 32，范围 8–128"));
        mineProps.add("hauler", property("boolean", "true 时留一只女仆当运输工：矿工背包快满就自己走到矿口箱倒货，运输工再把矿口箱搬回仓库箱。需要矿口和仓库各一个箱子，默认 false"));
        mineProps.add("haulerName", property("string", "指定运输女仆名字包含的文字，默认离玩家最远的一只"));
        mineProps.add("dropChestX", property("integer", "矿口箱 X，配合 dropChestZ 使用，默认自动找矿道口 16 格内最近的箱子"));
        mineProps.add("dropChestY", property("integer", "矿口箱 Y，可省略"));
        mineProps.add("dropChestZ", property("integer", "矿口箱 Z，配合 dropChestX 使用"));
        mineProps.add("storeChestX", property("integer", "仓库箱 X，配合 storeChestZ 使用，默认自动找玩家 16 格内最近的箱子"));
        mineProps.add("storeChestY", property("integer", "仓库箱 Y，可省略"));
        mineProps.add("storeChestZ", property("integer", "仓库箱 Z，配合 storeChestX 使用"));
        tools.add(tool("mine_tunnel",
                "从起点开挖矿道，默认 2 格高、32 格长，沿途矿物和圆石都会收集；挖到矿会把相连矿脉一起挖。staircase=true 时先挖阶梯下到 targetY，再在目标深度挖主巷并按 branchSpacing 开鱼骨分支——不依赖 scan_ores，靠密度撞矿。mode=fast 服务器直接挖，mode=maid 由女仆寻路逐块挖；hauler=true 时再留一只女仆当运输工，形成挖矿工/运输工分工。",
                mineProps, new JsonArray()));

        JsonObject commandProps = new JsonObject();
        JsonObject commandAction = property("string", "动作：follow 跟随、stay/stop 停留、sit 坐下、stand 站起、guard 守卫、attack 攻击、come 传送到身边、status 查状态");
        JsonArray commandActions = new JsonArray();
        commandActions.add("follow");
        commandActions.add("stay");
        commandActions.add("stop");
        commandActions.add("sit");
        commandActions.add("stand");
        commandActions.add("guard");
        commandActions.add("attack");
        commandActions.add("come");
        commandActions.add("status");
        commandAction.add("enum", commandActions);
        commandProps.add("action", commandAction);
        commandProps.add("maid", property("string", "女仆名字包含的文字，默认最近的一只"));
        commandProps.add("radius", property("integer", "guard 守卫半径，默认 8，范围 2–32"));
        tools.add(tool("maid_command",
                "直接指挥女仆本体状态：跟随、停留、坐下、站起、守卫、攻击、传送到身边。不创建挖掘任务；女仆正在执行 maidmcp 任务时会拒绝。",
                commandProps, new JsonArray()));

        JsonObject treeProps = new JsonObject();
        treeProps.add("centerX", property("integer", "搜索中心 X，默认玩家所在 X"));
        treeProps.add("centerZ", property("integer", "搜索中心 Z，默认玩家所在 Z"));
        treeProps.add("radius", property("integer", "搜索半径，默认 16，最大 32"));
        treeProps.add("maxTrees", property("integer", "最多返回几棵树，默认 10，最大 20"));
        tools.add(tool("analyze_trees",
                "只读扫描附近的树，返回树根坐标、原木数量和距离，不创建任务、不修改世界。",
                treeProps, new JsonArray()));

        JsonObject oreProps = new JsonObject();
        oreProps.add("centerX", property("integer", "扫描中心 X，默认玩家所在 X"));
        oreProps.add("centerZ", property("integer", "扫描中心 Z，默认玩家所在 Z"));
        oreProps.add("radius", property("integer", "水平扫描半径，默认 16（约 32×32），最大 32"));
        oreProps.add("verticalRange", property("integer", "上下扫描范围，默认 32，最大 128"));
        oreProps.add("maxResults", property("integer", "最多列出几个最近矿点，默认 12，最大 50"));
        tools.add(tool("scan_ores",
                "只读扫描附近 32×32 范围的矿物，返回矿物分类计数和最近矿点坐标，不挖矿。",
                oreProps, new JsonArray()));

        JsonObject siteProps = new JsonObject();
        siteProps.add("radius", property("integer", "搜索半径，默认 32，最大 64"));
        siteProps.add("size", property("integer", "候选地边长，默认 13，最大 25"));
        siteProps.add("step", property("integer", "候选中心间隔，默认 8"));
        tools.add(tool("suggest_site",
                "只读分析附近地块，按平整度、挖填量和距离推荐前 3 个适合修建的选址，并给出 clear_area 参数。",
                siteProps, new JsonArray()));

        tools.add(tool("get_task_status",
                "查询当前任务（清地/填方/建房/砍树/矿道）的进度、已处理数量、跳过数量和已收集掉落物。",
                new JsonObject()));
        tools.add(tool("cancel_task",
                "取消当前女仆任务。",
                new JsonObject()));
        tools.add(tool("resume_task",
                "背包腾出空间后，恢复因背包满而暂停的任务。",
                new JsonObject()));
        result.add("tools", tools);
        return result;
    }

    public static String call(String name, JsonObject arguments, MinecraftServer server) throws Exception {
        if ("get_game_state".equals(name)) {
            return onMain(server, () -> gameState(server));
        }
        if ("analyze_ground".equals(name)) {
            return onMain(server, () -> analyzeGround(server, arguments));
        }
        if ("clear_area".equals(name)) {
            return onMain(server, () -> {
                List<ServerPlayer> players = server.getPlayerList().getPlayers();
                if (players.isEmpty()) throw new IllegalStateException("没有玩家在线");
                return ClearAreaTask.start(arguments, players.get(0));
            });
        }
        if ("chop_trees".equals(name)) {
            return onMain(server, () -> {
                List<ServerPlayer> players = server.getPlayerList().getPlayers();
                if (players.isEmpty()) throw new IllegalStateException("没有玩家在线");
                return ClearAreaTask.startTrees(arguments, players.get(0));
            });
        }
        if ("fill_area".equals(name)) {
            return onMain(server, () -> {
                List<ServerPlayer> players = server.getPlayerList().getPlayers();
                if (players.isEmpty()) throw new IllegalStateException("没有玩家在线");
                return ClearAreaTask.startFill(arguments, players.get(0));
            }, 20);
        }
        if ("level_area".equals(name)) {
            return onMain(server, () -> {
                List<ServerPlayer> players = server.getPlayerList().getPlayers();
                if (players.isEmpty()) throw new IllegalStateException("没有玩家在线");
                return ClearAreaTask.startLevel(arguments, players.get(0));
            }, 20);
        }
        if ("build_house".equals(name)) {
            return onMain(server, () -> {
                List<ServerPlayer> players = server.getPlayerList().getPlayers();
                if (players.isEmpty()) throw new IllegalStateException("没有玩家在线");
                return ClearAreaTask.startBuild(arguments, players.get(0));
            }, 20);
        }
        if ("build_shelter".equals(name)) {
            return onMain(server, () -> {
                List<ServerPlayer> players = server.getPlayerList().getPlayers();
                if (players.isEmpty()) throw new IllegalStateException("没有玩家在线");
                return ClearAreaTask.startShelter(arguments, players.get(0));
            }, 20);
        }
        if ("auto_build".equals(name)) {
            return onMain(server, () -> {
                List<ServerPlayer> players = server.getPlayerList().getPlayers();
                if (players.isEmpty()) throw new IllegalStateException("没有玩家在线");
                return ClearAreaTask.autoBuild(arguments, players.get(0));
            }, 10);
        }
        if ("build_plan".equals(name)) {
            return onMain(server, () -> {
                List<ServerPlayer> players = server.getPlayerList().getPlayers();
                if (players.isEmpty()) throw new IllegalStateException("没有玩家在线");
                return ClearAreaTask.startPlan(arguments, players.get(0));
            }, 20);
        }
        if ("build_bridge".equals(name)) {
            return onMain(server, () -> {
                List<ServerPlayer> players = server.getPlayerList().getPlayers();
                if (players.isEmpty()) throw new IllegalStateException("没有玩家在线");
                return ClearAreaTask.startBridge(arguments, players.get(0));
            }, 20);
        }
        if ("scan_blocks".equals(name)) {
            return onMain(server, () -> {
                List<ServerPlayer> players = server.getPlayerList().getPlayers();
                if (players.isEmpty()) throw new IllegalStateException("没有玩家在线");
                return ClearAreaTask.scanBlocks(arguments, players.get(0));
            }, 20);
        }
        if ("store_items".equals(name)) {
            return onMain(server, () -> {
                List<ServerPlayer> players = server.getPlayerList().getPlayers();
                if (players.isEmpty()) throw new IllegalStateException("没有玩家在线");
                return ChestLogistics.storeItems(arguments, players.get(0));
            }, 20);
        }
        if ("craft_item".equals(name)) {
            return onMain(server, () -> {
                List<ServerPlayer> players = server.getPlayerList().getPlayers();
                if (players.isEmpty()) throw new IllegalStateException("没有玩家在线");
                return Crafting.craftItem(arguments, players.get(0));
            }, 20);
        }

        if ("give_items".equals(name)) {
            return onMain(server, () -> {
                List<ServerPlayer> players = server.getPlayerList().getPlayers();
                if (players.isEmpty()) throw new IllegalStateException("没有玩家在线");
                return Crafting.giveItems(arguments, players.get(0));
            }, 20);
        }
        if ("queue_task".equals(name)) {
            return onMain(server, () -> {
                List<ServerPlayer> players = server.getPlayerList().getPlayers();
                if (players.isEmpty()) throw new IllegalStateException("没有玩家在线");
                return ClearAreaTask.queueTask(arguments, players.get(0));
            }, 20);
        }
        if ("mine_tunnel".equals(name)) {
            return onMain(server, () -> {
                List<ServerPlayer> players = server.getPlayerList().getPlayers();
                if (players.isEmpty()) throw new IllegalStateException("没有玩家在线");
                return ClearAreaTask.startMine(arguments, players.get(0));
            }, 20);
        }
        if ("maid_command".equals(name)) {
            return onMain(server, () -> {
                List<ServerPlayer> players = server.getPlayerList().getPlayers();
                if (players.isEmpty()) throw new IllegalStateException("没有玩家在线");
                return MaidCommands.execute(arguments, players.get(0));
            }, 20);
        }
        if ("analyze_trees".equals(name)) {
            return onMain(server, () -> {
                List<ServerPlayer> players = server.getPlayerList().getPlayers();
                if (players.isEmpty()) throw new IllegalStateException("没有玩家在线");
                return ClearAreaTask.analyzeTrees(arguments, players.get(0));
            }, 20);
        }
        if ("scan_ores".equals(name)) {
            return onMain(server, () -> {
                List<ServerPlayer> players = server.getPlayerList().getPlayers();
                if (players.isEmpty()) throw new IllegalStateException("没有玩家在线");
                return ClearAreaTask.scanOres(arguments, players.get(0));
            }, 30);
        }
        if ("suggest_site".equals(name)) {
            return onMain(server, () -> {
                List<ServerPlayer> players = server.getPlayerList().getPlayers();
                if (players.isEmpty()) throw new IllegalStateException("没有玩家在线");
                return ClearAreaTask.suggestSite(arguments, players.get(0));
            }, 30);
        }
        if ("get_task_status".equals(name)) {
            return onMain(server, ClearAreaTask::status);
        }
        if ("cancel_task".equals(name)) {
            return onMain(server, ClearAreaTask::cancel);
        }
        if ("resume_task".equals(name)) {
            return onMain(server, ClearAreaTask::resume);
        }
        throw new ToolException("未知工具：" + name);
    }

    private static JsonObject tool(String name, String description, JsonObject properties) {
        return tool(name, description, properties, new JsonArray());
    }

    private static JsonObject tool(String name, String description, JsonObject properties, JsonArray required) {
        JsonObject tool = new JsonObject();
        tool.addProperty("name", name);
        tool.addProperty("description", description);

        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        schema.add("properties", properties);
        schema.add("required", required);
        tool.add("inputSchema", schema);
        return tool;
    }

    private static JsonObject property(String type, String description) {
        JsonObject property = new JsonObject();
        property.addProperty("type", type);
        property.addProperty("description", description);
        return property;
    }

    private static int intArg(JsonObject args, String key, int defaultValue) {
        JsonElement value = args.get(key);
        return value == null || value.isJsonNull() ? defaultValue : value.getAsInt();
    }

    private static boolean boolArg(JsonObject args, String key, boolean defaultValue) {
        JsonElement value = args.get(key);
        return value == null || value.isJsonNull() ? defaultValue : value.getAsBoolean();
    }

    private static String gameState(MinecraftServer server) {
        StringBuilder sb = new StringBuilder();
        sb.append("# Minecraft 状态\n");
        sb.append("- 玩家数：").append(server.getPlayerCount()).append('\n');

        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            sb.append("- 玩家 ").append(player.getName().getString())
                    .append("：").append(player.level().dimension().location())
                    .append(" @ ").append(player.blockPosition().getX())
                    .append(", ").append(player.blockPosition().getY())
                    .append(", ").append(player.blockPosition().getZ())
                    .append('\n');
        }

        int maidCount = 0;
        StringBuilder maidLines = new StringBuilder();
        for (ServerLevel level : server.getAllLevels()) {
            for (Entity entity : level.getAllEntities()) {
                if (entity instanceof EntityMaid maid) {
                    maidCount++;
                    maidLines.append("- ").append(MaidBridge.describe(maid)).append('\n');
                }
            }
        }
        sb.append("- 女仆数：").append(maidCount).append('\n');
        sb.append(maidLines);

        sb.append("- 游戏时间：").append(server.overworld().getDayTime()).append(" tick\n");
        sb.append("- 维度：");
        boolean first = true;
        for (ServerLevel level : server.getAllLevels()) {
            if (!first) sb.append("、");
            sb.append(level.dimension().location());
            first = false;
        }
        sb.append('\n');
        return sb.toString();
    }

    private static String analyzeGround(MinecraftServer server, JsonObject args) {
        List<ServerPlayer> players = server.getPlayerList().getPlayers();
        if (players.isEmpty()) throw new IllegalStateException("没有玩家在线");
        ServerPlayer player = players.get(0);
        ServerLevel level = (ServerLevel) player.level();

        int centerX = intArg(args, "centerX", player.blockPosition().getX());
        int centerZ = intArg(args, "centerZ", player.blockPosition().getZ());
        int sizeX = Math.max(1, Math.min(64, intArg(args, "sizeX", 13)));
        int sizeZ = Math.max(1, Math.min(64, intArg(args, "sizeZ", 13)));
        boolean allowFill = boolArg(args, "allowFill", false);

        int minX = centerX - sizeX / 2;
        int maxX = minX + sizeX - 1;
        int minZ = centerZ - sizeZ / 2;
        int maxZ = minZ + sizeZ - 1;

        int minBuild = level.getMinBuildHeight();
        int maxBuild = level.getMaxBuildHeight() - 1;

        int[][] ground = new int[sizeX][sizeZ];
        for (int[] row : ground) Arrays.fill(row, Integer.MIN_VALUE);

        int[] heights = new int[sizeX * sizeZ];
        int groundCount = 0;
        int noGround = 0;
        List<String> obstacles = new ArrayList<>();
        int obstacleCount = 0;
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();

        for (int xi = 0; xi < sizeX; xi++) {
            int x = minX + xi;
            for (int zi = 0; zi < sizeZ; zi++) {
                int z = minZ + zi;
                int groundY = Integer.MIN_VALUE;
                for (int y = maxBuild; y >= minBuild; y--) {
                    pos.set(x, y, z);
                    BlockState state = level.getBlockState(pos);
                    if (state.isAir()) continue;
                    if (!ClearAreaTask.isGroundLike(state)) continue;
                    FluidState fluid = state.getFluidState();
                    if (!fluid.isEmpty()) {
                        obstacleCount++;
                        if (obstacles.size() < 20) {
                            obstacles.add("(" + x + "," + y + "," + z + ") " + state.getBlock().getName().getString());
                        }
                        continue;
                    }
                    groundY = y;
                    break;
                }
                if (groundY == Integer.MIN_VALUE) {
                    noGround++;
                    continue;
                }
                ground[xi][zi] = groundY;
                heights[groundCount++] = groundY;
            }
        }

        if (groundCount == 0) throw new IllegalStateException("扫描范围内没有找到地面");

        Arrays.sort(heights, 0, groundCount);
        int minGround = heights[0];
        int maxGround = heights[groundCount - 1];
        int median = heights[groundCount / 2];
        int targetY = intArg(args, "targetY", allowFill ? median : minGround);
        targetY = Math.max(minBuild, Math.min(maxBuild, targetY));
        boolean manualTarget = args.has("targetY") && !args.get("targetY").isJsonNull();

        int digCount = 0;
        int fillCount = 0;
        int protectedCount = 0;

        for (int xi = 0; xi < sizeX; xi++) {
            int x = minX + xi;
            for (int zi = 0; zi < sizeZ; zi++) {
                int z = minZ + zi;
                int groundY = ground[xi][zi];
                if (groundY == Integer.MIN_VALUE) continue;

                if (groundY < targetY) {
                    fillCount += targetY - groundY;
                }
                for (int y = groundY + 1; y <= targetY; y++) {
                    pos.set(x, y, z);
                    BlockState state = level.getBlockState(pos);
                    if (!state.isAir() && !state.getFluidState().isEmpty()) {
                        obstacleCount++;
                        if (obstacles.size() < 20) {
                            obstacles.add("(" + x + "," + y + "," + z + ") " + state.getBlock().getName().getString());
                        }
                    }
                }

                for (int y = targetY + 1; y <= groundY; y++) {
                    pos.set(x, y, z);
                    BlockState state = level.getBlockState(pos);
                    if (state.isAir()) continue;
                    if (state.is(Blocks.BEDROCK) || state.hasBlockEntity() || !state.getFluidState().isEmpty()) {
                        protectedCount++;
                        if (obstacles.size() < 20) {
                            obstacles.add("(" + x + "," + y + "," + z + ") " + state.getBlock().getName().getString());
                        }
                        continue;
                    }
                    digCount++;
                }
            }
        }

        StringBuilder sb = new StringBuilder();
        sb.append("# 地面分析\n");
        sb.append("- 中心：").append(centerX).append(", ").append(centerZ).append('\n');
        sb.append("- 范围：").append(sizeX).append("×").append(sizeZ)
                .append("（x ").append(minX).append("..").append(maxX)
                .append("，z ").append(minZ).append("..").append(maxZ).append("）\n");
        sb.append("- 地面高度：最低 ").append(minGround)
                .append("，最高 ").append(maxGround)
                .append("，中位 ").append(median).append('\n');
        sb.append("- 目标高度：").append(targetY)
                .append(manualTarget ? "（手动指定）" : allowFill ? "（允许填方，默认取中位数）" : "（只挖不填，默认取最低点）").append('\n');
        sb.append("- 可挖方块：").append(digCount).append(" 个\n");
        sb.append("- 需要填方：").append(fillCount).append(" 个\n");
        sb.append("- 受保护/障碍：").append(protectedCount).append(" 处\n");
        sb.append("- 无地面列：").append(noGround).append(" 列\n");
        sb.append("- 建议分块：").append((sizeX + 4) / 5).append("×").append((sizeZ + 4) / 5)
                .append(" 个 5×5 子区域\n");
        if (!obstacles.isEmpty()) {
            sb.append("- 障碍示例（最多 20 条）：\n");
            for (String obstacle : obstacles) {
                sb.append("  - ").append(obstacle).append('\n');
            }
        }
        return sb.toString();
    }

    private static <T> T onMain(MinecraftServer server, Supplier<T> supplier) throws Exception {
        return onMain(server, supplier, 10);
    }

    private static <T> T onMain(MinecraftServer server, Supplier<T> supplier, int timeoutSeconds) throws Exception {
        CompletableFuture<T> future = new CompletableFuture<>();
        server.execute(() -> {
            try {
                future.complete(supplier.get());
            } catch (Throwable t) {
                future.completeExceptionally(t);
            }
        });
        return future.get(timeoutSeconds, TimeUnit.SECONDS);
    }

    public static class ToolException extends Exception {
        public ToolException(String message) {
            super(message);
        }
    }
}

