package com.aeroportal.client;

import com.aeroportal.compat.SableCompat;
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
 * <p>第 6 行是速度来源计数（{@code SableCompat.describe()} 里的 direct/fallback），
 * 用来回答"装了 Sable 却一直走降级"这个在游戏里完全不可见的问题。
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

    /**
     * 7 行：前 5 行是渲染管线计数，第 6 行是 Sable 速度来源计数，
     * 第 7 行是虚拟相机姿态（含 roll 是否真的写进了 Camera）。
     *
     * <p>速度那一行单独占一行、而不是挤进已有行里：它回答的是另一个问题
     * （「速度是怎么取到的」而不是「画了几扇门」），混在一起之后任何一次取值都要重读整行。
     *
     * <p>相机姿态那一行同理：斜门是否带 roll、反射通道是否生效，是「门内画面歪不歪」的
     * 第一现场证据；混在 scissor 行里之后，验收时就得逐字比对一串数字。
     */
    private static final int LINE_COUNT = 7;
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
     * 一次性把 6 行都取好：诊断叠加层最怕的就是行与行之间数据对不上，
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
        LINES[5] = sableLine();
        // 斜门的门内画面是否摆正，全看这一位：pose=exact 表示含 roll 的完整姿态
        // 已经写进 Camera（Billboard 实体、雾、天空都跟着对）；
        // 出现 "no roll" 就说明反射通道失效，只剩 yaw/pitch。
        String pose = PortalRenderHook.lastPoseExact ? "exact" : "yaw/pitch only";
        LINES[6] = "virtual camera [" + pose + "]: " + nullSafe(PortalRenderHook.lastCamera);
    }

    /** lastBounds / lastTerrainBox 在首帧之前可能是 null，直接拼进字符串会显示成 "null"。 */
    private static String nullSafe(String value) {
        return value == null || value.isEmpty() ? NONE : value;
    }

    /**
     * Sable 速度来源的一行摘要：{@code direct/fallback} 计数。
     *
     * <p>为什么这一行值得占据 HUD 的一个位置：速度链路是「Sable 直供优先、姿态差分兜底」，
     * 而<b>兜底分支是静默的</b>——它给出的速度同样"看起来像速度"，只是相位滞后、dt 被平均。
     * 没有这一行的话，「装了 Sable 却一直走降级」在游戏里和"一切正常"完全无法区分，
     * 只能靠事后翻日志猜（{@code docs/VELOCITY.md} 5.1 节记的就是这件事）。
     *
     * <p>为什么从 {@link SableCompat#describe()} 的字符串里抠数字，而不是让它多暴露两个 getter：
     * 本轮 {@code SableCompat} 在禁改名单里（主代理占用），叠加层只能读它现有的出口。
     * 解析失败时<b>原样显示整串</b>而不是显示 0/0：把"解析不出来"伪装成"计数为零"
     * 正好会造成这条日志想避免的那种误判。
     *
     * <p>为什么只在 {@code direct == 0 && fallback > 0} 时追加告警标记：
     * 这一行要回答的唯一问题就是「有没有一直走降级」。其余字段（indexed/full/ranged/skipped）
     * 与降级无关，塞进 HUD 只会把这一行挤出屏幕宽度。
     */
    private static String sableLine() {
        String described = SableCompat.describe();
        int direct = countAfter(described, "direct=");
        int fallback = countAfter(described, "fallback=");
        if (direct < 0 || fallback < 0) {
            // describe() 返回 "absent"（没装 Sable）或 "sable=present (describe failed: ...)" 时走这里
            return "sable: " + described;
        }
        return "sable direct/fallback: " + direct + "/" + fallback
                + (direct == 0 && fallback > 0 ? " (fallback only!)" : "");
    }

    /**
     * 读 {@code prefix=} 后面连续的数字；找不到或溢出返回 {@code -1}。
     *
     * <p>返回 -1 而不是 0 是刻意的：0 是一个合法的计数（"一次都没走直供"恰恰是最重要的观测值），
     * 用 0 表示"没找到"会让调用方分不清"没解析到"和"确实是零"。
     */
    private static int countAfter(String text, String prefix) {
        if (text == null) {
            return -1;
        }
        int at = text.indexOf(prefix);
        if (at < 0) {
            return -1;
        }
        int start = at + prefix.length();
        int end = start;
        while (end < text.length() && Character.isDigit(text.charAt(end))) {
            end++;
        }
        if (end == start) {
            return -1;
        }
        try {
            return Integer.parseInt(text.substring(start, end));
        } catch (NumberFormatException overflow) {
            // 计数是 long 累加器，理论上不会溢出 int，但这里没有理由为此抛异常打断渲染
            return -1;
        }
    }
}
