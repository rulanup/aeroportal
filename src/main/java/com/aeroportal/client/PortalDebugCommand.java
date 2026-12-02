package com.aeroportal.client;

import com.aeroportal.AeroPortals;
import com.mojang.brigadier.CommandDispatcher;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.RegisterClientCommandsEvent;

/**
 * 客户端诊断命令：{@code /aeroportal debug dump}。
 *
 * <p><b>为什么是客户端命令而不是服务端命令：</b>要诊断的东西（虚拟相机姿态、离屏视锥基准、
 * 斜裁剪平面、区块可见性计数）全部只存在于客户端渲染线程。服务端命令拿不到这些量，
 * 而把快照从客户端发到服务端再落盘只会多一层时序噪声。
 *
 * <p>命令只做一件事：置一个"下一帧写快照"的请求位。真正的写入在
 * {@link PortalRenderDebugLogger#publish(PortalRenderDebug)} 里，由渲染帧末触发，
 * 所以玩家点完命令后拿到的一定是**完整的一帧**，而不是半路采样的残片。
 */
@EventBusSubscriber(modid = AeroPortals.MODID, value = Dist.CLIENT)
public final class PortalDebugCommand {

    private PortalDebugCommand() {
    }

    @SubscribeEvent
    public static void onRegisterClientCommands(RegisterClientCommandsEvent event) {
        CommandDispatcher<CommandSourceStack> dispatcher = event.getDispatcher();
        dispatcher.register(Commands.literal("aeroportal")
                .then(Commands.literal("debug")
                        .then(Commands.literal("dump")
                                .executes(context -> {
                                    PortalRenderDebugLogger.requestDump();
                                    context.getSource().sendSuccess(() -> Component.literal(
                                            "[AeroPortals] 已请求渲染诊断快照，将在下一帧渲染结束后写入 "
                                                    + "logs/" + PortalRenderDebugLogger.LOG_FILE_NAME), false);
                                    return 1;
                                }))));
    }
}
