package com.aeroportal.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.DebugScreenOverlay;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.RenderGuiLayerEvent;
import net.neoforged.neoforge.client.gui.VanillaGuiLayers;

/**
 * F3 调试叠加层：把传送门渲染管线的运行时计数直接画在左上角，省掉「看日志猜帧数」。
 *
 * <p>为什么挂 {@code RenderGuiLayerEvent.Post} 而不是 {@code CustomizeGuiOverlayEvent.DebugText}：
 * 后者在 {@code DebugScreenOverlay#render} 里、原版文本之前派发（NeoForge 21.1.249 的补丁源码可见），
 * 在那里画出来的东西会被原版从 (2, 2) 起的 9px 行高背景条连同白字盖掉，等于看不见。
 * 前者是逐层派发的，挑中 {@link VanillaGuiLayers#DEBUG_OVERLAY} 这一层的 Post，
 * 时刻正好是「原版调试文本已经画完」，画出来才压在它上面；同时每帧只命中一次，
 * 不像 RenderGuiLayerEvent 不分层那样一帧被几十个层各调一次、把同样的文本叠几十遍。
 *
 * <p>为什么门控用 {@code DebugScreenOverlay#showDebugScreen()} 而不是 {@code Options#renderDebug}：
 * 1.21.1 里 renderDebug 是 {@code DebugScreenOverlay} 的私有字段，Options 上没有这个字段，
 * 写 options.renderDebug 根本编译不过；showDebugScreen() 是 public 的，且正是 F3 开关的真实状态
 * （F3 与 reducedDebugInfo 都会反映在里面），所以直接用它。
 */
@EventBusSubscriber(modid = "aeroportal", value = Dist.CLIENT)
public final class PortalDebugOverlay {

    /** 统一亮绿：门框描边是青/红、原版调试文本是白色，用绿色一眼能分出哪些行是本 mod 的。 */
    private static final int TEXT_COLOR = 0xFF00FF00;
    private static final int LEFT = 4;
    private static final int TOP = 4;
    private static final int LINE_HEIGHT = 10;
    private static final int LINE_COUNT = 5;
    private static final String NONE = "none";

    /** 渲染线程专用，预先分配好避免每帧 new 一个数组（HUD 路径上能省则省）。 */
    private static final String[] LINES = new String[LINE_COUNT];

    private PortalDebugOverlay() {
    }

    @SubscribeEvent
    public static void onRenderGuiLayer(RenderGuiLayerEvent.Post event) {
        if (!VanillaGuiLayers.DEBUG_OVERLAY.equals(event.getName())) {
            return;
        }
        Minecraft minecraft = Minecraft.getInstance();
        DebugScreenOverlay debugOverlay = minecraft.getDebugOverlay();
        // 这一层的 lambda 自己会在 F3 关闭时什么都不画，但 Post 事件照样派发，所以门控必须放在这里
        if (debugOverlay == null || !debugOverlay.showDebugScreen()) {
            return;
        }
        refreshLines();
        GuiGraphics graphics = event.getGuiGraphics();
        for (int i = 0; i < LINE_COUNT; i++) {
            graphics.drawString(minecraft.font, LINES[i], LEFT, TOP + i * LINE_HEIGHT, TEXT_COLOR);
        }
    }

    /**
     * 一次性把 5 行都取好：诊断叠加层最怕的就是行与行之间数据对不上，
     * 所以先在同一个帧里把 volatile 字段读进局部变量，再拼字符串。
     */
    private static void refreshLines() {
        int synced = ClientPortalCache.syncedCount();
        int cached = ClientPortalCache.links().size();
        int thisFrame = PortalRenderHook.lastLinkCount;
        int reentrant = PortalRenderHook.reentrantRenders;
        int framesWithPortals = PortalRenderHook.framesWithPortals;
        String scissor = PortalRenderHook.lastBounds;
        int crossDimFrames = PortalRenderHook.crossDimensionFrames;
        String terrainBox = PortalRenderHook.lastTerrainBox;

        LINES[0] = "synced portals: " + synced;
        LINES[1] = "portals this frame: " + thisFrame + " (cached " + cached + ")";
        LINES[2] = "reentrant frames: " + reentrant + " (frames with portals: " + framesWithPortals + ")";
        LINES[3] = "scissor: " + nullSafe(scissor);
        LINES[4] = "cross-dim frames: " + crossDimFrames + " terrain box: " + nullSafe(terrainBox);
    }

    /** lastBounds / lastTerrainBox 在首帧之前可能是 null，直接拼进字符串会显示成 "null"。 */
    private static String nullSafe(String value) {
        return value == null || value.isEmpty() ? NONE : value;
    }
}
