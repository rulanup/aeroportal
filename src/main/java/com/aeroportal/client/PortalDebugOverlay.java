package com.aeroportal.client;

import com.aeroportal.compat.SableCompat;
import com.aeroportal.compat.sodium.SodiumCompat;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.CustomizeGuiOverlayEvent;

/** Supply F3 lines before layout so vanilla and Sodium retain their own rows. */
@EventBusSubscriber(modid = "aeroportal", value = Dist.CLIENT)
public final class PortalDebugOverlay {
    private static final String NONE = "none";
    private static final String[] LINES = new String[7];

    private PortalDebugOverlay() {}

    @SubscribeEvent
    public static void onDebugText(CustomizeGuiOverlayEvent.DebugText event) {
        // 先判 F3 开关再算任何字符串：非调试叠加层状态下一行都不拼接、不调用 SableCompat.describe()。
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.getDebugOverlay() == null || !mc.getDebugOverlay().showDebugScreen()) {
            return;
        }
        refreshLines();
        var left = event.getLeft();
        var right = event.getRight();
        var font = mc.font;
        int width = event.getGuiGraphics().guiWidth() - 8;
        for (String line : LINES) {
            int row = left.size();
            String opposite = row < right.size() ? right.get(row) : null;
            int occupied = opposite == null ? 0 : font.width(opposite) + 8;
            int space = width - occupied;
            // Keep narrow windows readable. The full precision pose is available in the render log.
            if (space < 60) {
                left.add("");
                continue;
            }
            left.add(ChatFormatting.GREEN + (font.width(line) <= space ? line
                    : font.plainSubstrByWidth(line, space - font.width("...")) + "..."));
        }
    }

    private static void refreshLines() {
        int synced = ClientPortalCache.syncedCount();
        int cached = ClientPortalCache.links().size();
        int thisFrame = PortalRenderHook.lastLinkCount;
        int reentrant = PortalRenderHook.reentrantRenders;
        int framesWithPortals = PortalRenderHook.framesWithPortals;
        String scissor = PortalRenderHook.lastBounds;
        int crossDimFrames = PortalRenderHook.crossDimensionFrames;
        String terrainBox = PortalRenderHook.lastTerrainBox;

        LINES[0] = "AeroPortal " + synced + " synced"
                + (SodiumCompat.installed() ? (SodiumCompat.supported() ? " / Sodium" : " / unsupported Sodium") : "");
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
