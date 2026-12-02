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
    void testNestedRenderDepthDefaultsToTwo() {
        // 1 层只画门外世界；2 层才有"门中之门"。配置定义与渲染兜底共用这一个常量。
        assertEquals(2, AeroPortalsConfig.DEFAULT_NESTED_RENDER_DEPTH,
                "默认递归深度必须是 2（门里能看见门）");
    }

    @Test
    void testFallbackInlayIsDarkAndTranslucent() {
        // 上一版用雾色填不透明面，实机上是刺眼的淡蓝大白板。回退面必须是深色 + 半透明。
        int rgb = PortalSurfaceRenderer.FALLBACK_INLAY_RGB;
        int r = (rgb >> 16) & 0xFF;
        int g = (rgb >> 8) & 0xFF;
        int b = rgb & 0xFF;
        assertTrue(r < 0x60 && g < 0x60 && b < 0x60,
                "回退内衬必须是深色（每个通道 < 0x60），实测 r=" + r + " g=" + g + " b=" + b);
        assertTrue(PortalSurfaceRenderer.FALLBACK_INLAY_ALPHA < 1.0F,
                "回退内衬必须半透明，否则就是一块实心板");
        assertTrue(PortalSurfaceRenderer.FALLBACK_INLAY_ALPHA > 0.5F,
                "半透明不等于透明：它要能盖住背后的天空");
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
