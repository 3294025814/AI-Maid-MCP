package com.aerin.maidmcp;

import com.github.tartaricacid.touhoulittlemaid.api.task.IMaidTask;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.github.tartaricacid.touhoulittlemaid.entity.task.TaskManager;
import com.google.gson.JsonObject;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.ai.navigation.PathNavigation;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 直接指挥女仆：跟随、停留、坐下、守卫、过来。
 * 这些是车万女仆本体已有的状态，不需要额外任务。
 */
public final class MaidCommands {
    private static final ResourceLocation IDLE_TASK = new ResourceLocation("touhou_little_maid", "idle");
    private static final ResourceLocation ATTACK_TASK = new ResourceLocation("touhou_little_maid", "attack");

    private MaidCommands() {
    }

    public static String execute(JsonObject args, ServerPlayer player) {
        String action = stringArg(args, "action", "status").toLowerCase();
        String name = stringArg(args, "maid", "");
        String radiusArg = stringArg(args, "radius", "8");
        int radius;
        try {
            radius = Math.max(2, Math.min(32, Integer.parseInt(radiusArg)));
        } catch (NumberFormatException e) {
            radius = 8;
        }

        List<EntityMaid> maids = new ArrayList<>(player.level().getEntitiesOfClass(
                EntityMaid.class, player.getBoundingBox().inflate(64.0D)));
        maids.sort(Comparator.comparingDouble(maid -> maid.distanceToSqr(player)));
        if (maids.isEmpty()) {
            throw new IllegalStateException("附近 64 格内没有女仆");
        }

        EntityMaid maid = null;
        if (!name.isBlank()) {
            String clean = name.trim();
            for (EntityMaid candidate : maids) {
                String candidateName = ChatFormatting.stripFormatting(candidate.getName().getString());
                if (candidateName.contains(clean) || clean.contains(candidateName)) {
                    maid = candidate;
                    break;
                }
            }
            if (maid == null) {
                throw new IllegalStateException("没有找到名字包含“" + name + "”的女仆");
            }
        } else {
            maid = maids.get(0);
        }

        if (ClearAreaTask.isMaidBusy(maid)) {
            throw new IllegalStateException("女仆 " + displayName(maid)
                    + " 正在执行 maidmcp 任务，请先 cancel_task 或等任务完成");
        }

        String result;
        switch (action) {
            case "follow" -> {
                setTask(maid, IDLE_TASK);
                maid.restrictTo(BlockPos.ZERO, 32);
                maid.setHomeModeEnable(false);
                teleportIfFar(maid, player);
                result = "已开始跟随主人";
            }
            case "stay", "stop" -> {
                setTask(maid, IDLE_TASK);
                stopMove(maid);
                maid.getSchedulePos().setHomeModeEnable(maid, maid.blockPosition());
                maid.setHomeModeEnable(true);
                maid.setInSittingPose(false);
                result = "已停在当前位置，不再跟随";
            }
            case "sit" -> {
                setTask(maid, IDLE_TASK);
                stopMove(maid);
                maid.getSchedulePos().setHomeModeEnable(maid, maid.blockPosition());
                maid.setHomeModeEnable(true);
                maid.setInSittingPose(true);
                result = "已坐下";
            }
            case "stand" -> {
                maid.setInSittingPose(false);
                result = "已站起";
            }
            case "guard" -> {
                setTask(maid, ATTACK_TASK);
                maid.getSchedulePos().setHomeModeEnable(maid, maid.blockPosition());
                maid.setHomeModeEnable(true);
                maid.restrictTo(maid.blockPosition(), radius);
                result = "已在当前位置守卫，半径 " + radius + " 格";
            }
            case "attack" -> {
                setTask(maid, ATTACK_TASK);
                maid.setHomeModeEnable(false);
                maid.restrictTo(BlockPos.ZERO, 32);
                result = "已切换为攻击任务";
            }
            case "come" -> {
                setTask(maid, IDLE_TASK);
                maid.setHomeModeEnable(false);
                boolean teleported = maid.teleportToOwner(player);
                if (!teleported) {
                    maid.teleportTo(player.getX(), player.getY(), player.getZ());
                }
                result = "已传送到主人身边";
            }
            case "status" -> result = "读取状态";
            default -> throw new IllegalStateException("action 只能是 follow / stay / stop / sit / stand / guard / attack / come / status");
        }

        StringBuilder sb = new StringBuilder();
        sb.append("# 女仆指令\n");
        sb.append("- 女仆：").append(displayName(maid)).append('\n');
        sb.append("- 动作：").append(action).append('\n');
        sb.append("- 结果：").append(result).append('\n');
        sb.append("- 当前任务：").append(maid.getTask().getUid()).append('\n');
        sb.append("- 跟随状态：").append(maid.isHomeModeEnable() ? "停留/守卫" : "跟随").append('\n');
        sb.append("- 位置：").append(maid.blockPosition().getX()).append(", ")
                .append(maid.blockPosition().getY()).append(", ")
                .append(maid.blockPosition().getZ()).append('\n');
        return sb.toString();
    }

    private static void setTask(EntityMaid maid, ResourceLocation uid) {
        IMaidTask task = TaskManager.findTask(uid)
                .orElseThrow(() -> new IllegalStateException("女仆任务不存在：" + uid));
        maid.setTask(task);
    }

    private static void stopMove(EntityMaid maid) {
        PathNavigation navigation = maid.getNavigationManager().getBasicNavigation();
        navigation.stop();
        maid.getMoveControl().setWantedPosition(maid.getX(), maid.getY(), maid.getZ(), 0.0D);
    }

    private static void teleportIfFar(EntityMaid maid, ServerPlayer player) {
        if (maid.distanceToSqr(player) > 32.0D * 32.0D) {
            boolean ok = maid.teleportToOwner(player);
            if (!ok) {
                maid.teleportTo(player.getX(), player.getY(), player.getZ());
            }
        }
    }

    private static String displayName(EntityMaid maid) {
        return ChatFormatting.stripFormatting(maid.getName().getString());
    }

    private static String stringArg(JsonObject args, String key, String defaultValue) {
        if (args == null || !args.has(key) || args.get(key).isJsonNull()) return defaultValue;
        return args.get(key).getAsString();
    }
}
