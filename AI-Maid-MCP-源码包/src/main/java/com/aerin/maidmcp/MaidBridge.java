package com.aerin.maidmcp;

import com.github.tartaricacid.touhoulittlemaid.api.task.IMaidTask;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;

/**
 * 女仆 API 的最小接入点，先用于验证编译期依赖是否可用。
 */
public final class MaidBridge {
    private MaidBridge() {
    }

    public static String describe(EntityMaid maid) {
        IMaidTask task = maid.getTask();
        String taskId = task == null ? "none" : task.getUid().toString();
        return "女仆 " + maid.getName().getString()
                + "，任务 " + taskId
                + "，手持 " + (maid.getMainHandItem().isEmpty() ? "空手" : maid.getMainHandItem().getHoverName().getString())
                + "，维度 " + maid.level().dimension().location()
                + "，位置 " + maid.blockPosition().toShortString()
                + "，生命 " + String.format("%.1f", maid.getHealth())
                + "/" + String.format("%.1f", maid.getMaxHealth());
    }
}
