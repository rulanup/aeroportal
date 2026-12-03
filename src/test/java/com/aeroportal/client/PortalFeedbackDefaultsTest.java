package com.aeroportal.client;

import com.aeroportal.config.AeroPortalsConfig;
import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.teleport.PortalTeleportService;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 过门反馈与嵌套门回退的默认行为。
 *
 * <p>两件事都必须"默认安静"：过门不该响一声原版传送音效（无缝穿越的关键是无声），
 * 递归到顶不该出现刺眼的实心浅色大白板。
 */
class PortalFeedbackDefaultsTest {

    @Test
    void testTeleportSoundIsSilentByDefault() {
        // 单测环境里配置从未被 FML 加载：读不到配置时必须回落到静默。
        // 这条路径的失败方向只能是"不响"——默认响一声会把无缝传送直接打回"用了传送道具"。
        assertFalse(PortalTeleportService.playTeleportSoundEnabled(),
                "配置未加载时过门必须完全静默");
    }

    @Test
    void testNestedRenderDepthDefaultsToFourAndMinFpsToEight() {
        // 默认 4 层套娃递归；仅低于 8 FPS（对齐原版 IP）时由自适应控制器逐级降至 1 层。
        assertEquals(4, AeroPortalsConfig.DEFAULT_NESTED_RENDER_DEPTH,
                "默认递归深度必须是 4（支持多层门套门）");
        assertTrue(PortalRenderFrameBuffer.MAX_DEPTH >= 6,
                "FBO 槽位上限必须覆盖 0..5 配置范围并留余量");
        assertTrue(PortalSectionProbe.MAX_DEPTH >= 6,
                "Probe 槽位上限必须覆盖 0..5 配置范围并留余量");
        assertEquals(8, AeroPortalsConfig.DEFAULT_ADAPTIVE_RECURSION_MIN_FPS,
                "默认自适应降级 FPS 阈值必须是 8（避免 Intel UHD 等 24~30 FPS 环境误触发降级）");
        assertEquals(4, AeroPortalsConfig.migrateLegacyNestedRenderDepth(1),
                "旧版配置 nestedRenderDepth=1 必须自动迁移为 4");
        assertEquals(4, AeroPortalsConfig.migrateLegacyNestedRenderDepth(0),
                "旧版配置 nestedRenderDepth<=1 必须自动迁移为 4");
        assertEquals(3, AeroPortalsConfig.migrateLegacyNestedRenderDepth(3));
        assertEquals(8, AeroPortalsConfig.migrateLegacyAdaptiveMinFps(45),
                "旧版配置 adaptiveRecursionMinFps=45 必须自动迁移为 8");
        assertEquals(15, AeroPortalsConfig.migrateLegacyAdaptiveMinFps(15));
    }

    @Test
    void testFallbackInlayIsOpaquePureBlackVoid() {
        // 到达递归上限或低 FPS 降级时，子门必须绘制纯黑（#000000, Alpha=255）不透明虚空遮罩，
        // 严禁半透明透出子门背后的方块或天空雾色。
        assertEquals(0x000000, PortalSurfaceRenderer.FALLBACK_INLAY_RGB,
                "虚空兜底颜色必须是纯黑 #000000");
        assertEquals(1.0F, PortalSurfaceRenderer.FALLBACK_INLAY_ALPHA, 1e-6F,
                "虚空兜底必须完全不透明（Alpha = 255）");
        assertEquals(0xFF000000, PortalSurfaceRenderer.withAlpha(
                PortalSurfaceRenderer.FALLBACK_INLAY_RGB, PortalSurfaceRenderer.FALLBACK_INLAY_ALPHA));
    }

    @Test
    void testFallbackInlayStaysOnThePortalPlane() {
        // 回退面不前推：前推到门框前表面会盖住门框内缘，让门洞看起来比实际大。
        PortalGeometry g = new PortalGeometry(new Vector3d(0, 0, 5.5),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        Vector3d[] corners = PortalSurfaceRenderer.quadCornersWithMarginAndOffset(
                g, PortalSurfaceRenderer.PORTAL_QUAD_EDGE_MARGIN, 0.0);
        for (Vector3d corner : corners) {
            assertEquals(0.0, g.signedDistance(corner), 1e-9,
                    "回退面必须严格落在门平面上");
        }
        // 透视门面同样是零厚度薄片：两条路径都不许前移，否则斜看时会飘出黑曜石边框
        assertEquals(0.0, PortalSurfaceRenderer.apertureCapOffset(g), 1e-9,
                "透视门面与回退内衬都必须贴在中轴平面上");
    }
}
