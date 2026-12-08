package com.aerin.maidmcp;

import com.github.tartaricacid.touhoulittlemaid.api.task.IMaidTask;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.mojang.datafixers.util.Pair;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.entity.ai.behavior.BehaviorControl;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.util.Collections;
import java.util.List;

/**
 * 专用清地任务：不挂任何闲逛 AI，只作为“状态容器”把女仆从 idle 切出来。
 * 真正的寻路、挥手和挖掘由 ClearAreaTask 在服务端 tick 里驱动。
 */
public final class MaidTaskClear implements IMaidTask {
    public static final ResourceLocation UID = new ResourceLocation(MaidMcpMod.MODID, "clear_area");

    @Override
    public ResourceLocation getUid() {
        return UID;
    }

    @Override
    public ItemStack getIcon() {
        return new ItemStack(Items.IRON_SHOVEL);
    }

    @Override
    public SoundEvent getAmbientSound(EntityMaid maid) {
        return SoundEvents.ITEM_PICKUP;
    }

    @Override
    public List<Pair<Integer, BehaviorControl<? super EntityMaid>>> createBrainTasks(EntityMaid maid) {
        return Collections.emptyList();
    }

    @Override
    public boolean enableLookAndRandomWalk(EntityMaid maid) {
        return false;
    }

    @Override
    public boolean enablePanic(EntityMaid maid) {
        return false;
    }

    @Override
    public boolean enableEating(EntityMaid maid) {
        return false;
    }

    @Override
    public boolean isHidden(EntityMaid maid) {
        return true;
    }

    @Override
    public String getMaidActionSummary() {
        return "清地";
    }
}
