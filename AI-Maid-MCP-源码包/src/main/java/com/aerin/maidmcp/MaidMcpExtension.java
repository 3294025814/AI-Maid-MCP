package com.aerin.maidmcp;

import com.github.tartaricacid.touhoulittlemaid.api.ILittleMaid;
import com.github.tartaricacid.touhoulittlemaid.api.LittleMaidExtension;
import com.github.tartaricacid.touhoulittlemaid.entity.task.TaskManager;

/**
 * 向车万女仆注册 maidmcp:clear_area 任务。
 */
@LittleMaidExtension
public final class MaidMcpExtension implements ILittleMaid {
    @Override
    public void addMaidTask(TaskManager manager) {
        manager.add(new MaidTaskClear());
        MaidMcpMod.LOGGER.info("[maidmcp] registered maid task {}", MaidTaskClear.UID);
    }
}
