package com.aerin.maidmcp;

import com.mojang.logging.LogUtils;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.living.LivingAttackEvent;
import net.minecraftforge.event.server.ServerStartedEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.slf4j.Logger;

/**
 * 最小版本：只启动本地 MCP 服务，暴露 get_game_state。
 * 业务工具（analyze_ground / clear_area / analyze_trees / chop_trees）后续再加。
 */
@Mod(MaidMcpMod.MODID)
public class MaidMcpMod {
    public static final String MODID = "maidmcp";
    public static final Logger LOGGER = LogUtils.getLogger();

    private McpServer mcpServer;

    public MaidMcpMod() {
        MinecraftForge.EVENT_BUS.register(this);
    }

    @SubscribeEvent
    public void onServerStarted(ServerStartedEvent event) {
        try {
            mcpServer = new McpServer(event.getServer());
            mcpServer.start();
            LOGGER.info("[maidmcp] MCP server started on 127.0.0.1:{}", McpServer.PORT);
            ClearAreaTask.load(event.getServer());
        } catch (Exception e) {
            LOGGER.error("[maidmcp] failed to start MCP server", e);
        }
    }

    /**
     * 任务期间执行女仆免伤：怪物、玩家、掉落、火焰等一律不扣血。
     * 只拦正在跑 maidmcp 任务的女仆，不改实体 NBT，任务结束后自动恢复。
     */
    @SubscribeEvent
    public void onLivingAttack(LivingAttackEvent event) {
        if (ClearAreaTask.isTaskGuarded(event.getEntity())) {
            event.setCanceled(true);
        }
    }

    @SubscribeEvent
    public void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase == TickEvent.Phase.START) {
            ClearAreaTask.beforeTick();
        } else {
            ClearAreaTask.tick(event.getServer());
            ClearAreaTask.afterTick();
        }
    }

    @SubscribeEvent
    public void onServerStopping(ServerStoppingEvent event) {
        ClearAreaTask.saveAndReset();
        if (mcpServer != null) {
            mcpServer.stop();
            mcpServer = null;
            LOGGER.info("[maidmcp] MCP server stopped");
        }
    }
}
