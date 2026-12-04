package com.aeroportal.client;

import com.aeroportal.AeroPortals;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;

/**
 * 客户端跨门交互状态的「断线/换世界」清理点。
 *
 * <h2>为什么必须有这一处</h2>
 * <p>这条链路上有三份<b>客户端进程级静态状态</b>：{@link CrossPortalPick} 的每 tick 缓存、
 * {@link CrossPortalDigging} 的挖掘会话、{@link RemoteBlockUpdates} 的诊断计数。
 * 它们都不会自己过期，而 {@code Minecraft} 的实例在换世界/重连时是<b>复用</b>的，
 * 于是上一局的状态会原样带进下一局：
 * <ul>
 *   <li>{@code CrossPortalDigging.active} 仍为 {@code true} → 进新世界第一个 tick 就把
 *       {@code continueAttack} 吞掉，表现为「刚上线左键挖不动方块」，必须松手一次才恢复；</li>
 *   <li>{@code finishedPos} 抑制仍然生效 → 新世界里同一坐标的挖掘被当成「刚刚挖完」而不重发；</li>
 *   <li>{@link CrossPortalPick} 的旧 {@code Target} 带着上一世界的几何 → 渲染层拿它画选框，
 *       会出现「门已经不在了，门洞位置还挂着一个方块轮廓」。</li>
 * </ul>
 * <p>三者的 {@code reset()} 此前都没有调用方，这里补上唯一的一处。
 *
 * <h2>为什么挂在 LoggingOut 而不是 LoggingIn</h2>
 * <p>{@code LoggingIn} 时旧状态可能已经被新一局的第一 tick 读过一次；{@code LoggingOut} 是
 * 「连接已经没了、世界还没换」的那个点，早一步清干净，新世界从零开始。
 */
@EventBusSubscriber(modid = AeroPortals.MODID, value = Dist.CLIENT)
public final class CrossPortalClientLifecycle {

    private CrossPortalClientLifecycle() {
    }

    @SubscribeEvent
    public static void onLoggingOut(ClientPlayerNetworkEvent.LoggingOut event) {
        resetAll();
    }

    /** 供冒烟 harness 与调试指令复用；可重复调用。 */
    public static void resetAll() {
        CrossPortalDigging.reset();
        CrossPortalPick.reset();
        RemoteBlockUpdates.reset();
    }
}
