package com.aeroportal.client;

import com.aeroportal.portal.PortalGeometry;
import java.util.Optional;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PortalScreenBoundsTest {

    private static final Quaternionf IDENTITY = new Quaternionf();

    @Test
    void testFullScreenQuad() {
        // 单位投影 + 相机在原点：NDC 直接等于输入的 x/y
        PortalGeometry g = new PortalGeometry(new Vector3d(-1, -1, 0), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 2);
        PortalScreenBounds.Bounds bounds = PortalScreenBounds
                .compute(new Matrix4f(), new Vector3d(), IDENTITY, g, 100, 100)
                .orElseThrow();
        assertEquals(0, bounds.x());
        assertEquals(0, bounds.y());
        assertEquals(100, bounds.width());
        assertEquals(100, bounds.height());
    }

    @Test
    void testQuarterQuad() {
        PortalGeometry g = new PortalGeometry(new Vector3d(0, 0, 0), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 1, 1);
        PortalScreenBounds.Bounds bounds = PortalScreenBounds
                .compute(new Matrix4f(), new Vector3d(), IDENTITY, g, 100, 100)
                .orElseThrow();
        assertEquals(50, bounds.x());
        assertEquals(50, bounds.y());
        assertEquals(50, bounds.width());
        assertEquals(50, bounds.height());
    }

    @Test
    void testCameraOffsetIsApplied() {
        // 相机沿 +X 移动 1 格后，原本占 [0,1] 的门在屏幕上应整体左移
        PortalGeometry g = new PortalGeometry(new Vector3d(0, 0, 0), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 1, 1);
        PortalScreenBounds.Bounds shifted = PortalScreenBounds
                .compute(new Matrix4f(), new Vector3d(1, 0, 0), IDENTITY, g, 100, 100)
                .orElseThrow();
        assertEquals(0, shifted.x());
        assertEquals(50, shifted.width());
    }

    @Test
    void testSlantedPortalStraddlingTheNearPlaneIsClippedNotDropped() {
        // 斜着放的门可能一多半在相机前方、另一半绕到相机背后：这种角的 w <= 0，
        // 直接做齐次除法会得到反向甚至无穷大的 NDC。旧实现一遇到就整块放弃
        // （返回空 → 调用方退回屏幕中央的兜底矩形，门里画面画在错误的位置）。
        // 站得很近、门又斜着绕到相机背后：左侧两角在相机前方（z ≈ -2.7），右侧两角绕到背后（z ≈ +0.73）。
        Matrix4f projection = new Matrix4f().perspective((float) Math.toRadians(70.0), 1.0f, 0.05f, 1000.0f);
        Vector3d axisH = new Vector3d(0.0, 1.0, 0.0);
        Vector3d axisW = new Vector3d(0.5, 0.0, -0.8660254).normalize();
        double width = 4.0;
        double height = 3.0;
        Vector3d origin = new Vector3d(0.0, 1.5, -1.0)
                .fma(-width / 2.0, axisW)
                .fma(-height / 2.0, axisH);
        PortalGeometry slanted = new PortalGeometry(origin, axisW, axisH, width, height);

        Optional<PortalScreenBounds.Bounds> computed = PortalScreenBounds.compute(
                projection, new Vector3d(), IDENTITY, slanted, 200, 100);

        assertTrue(computed.isPresent(), "跨近平面的斜门应当裁出可见部分，而不是整块丢掉");
        PortalScreenBounds.Bounds bounds = computed.get();
        assertTrue(bounds.width() > 0 && bounds.height() > 0, "裁剪后仍应有正的屏幕范围");
        assertTrue(bounds.x() >= 0 && bounds.y() >= 0, "包围盒必须落在屏幕内");
        assertTrue(bounds.x() + bounds.width() <= 200 && bounds.y() + bounds.height() <= 100,
                "包围盒必须落在屏幕内，实测 " + bounds);
        // 可见部分在屏幕的右下象限：包围盒必须真的落到那里，而不是兜底成整屏
        assertTrue(bounds.x() + bounds.width() < 200, "可见部分没有铺满整屏，实测 " + bounds);
        assertTrue(bounds.y() > 0, "可见部分在屏幕中线以下，实测 " + bounds);
    }

    @Test
    void testPortalBehindCameraReturnsEmpty() {
        // 透视投影下，相机背后（z > 0）的门 w <= 0，必须返回空
        Matrix4f projection = new Matrix4f().perspective((float) Math.toRadians(70.0), 1.0f, 0.05f, 1000.0f);
        PortalGeometry behind = new PortalGeometry(new Vector3d(0, 0, 5), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        assertTrue(PortalScreenBounds.compute(projection, new Vector3d(), IDENTITY, behind, 100, 100).isEmpty());
    }

    @Test
    void testIntersectClampsInnerFallbackBoundsInsideOuterPortalOpening() {
        PortalScreenBounds.Bounds outer = new PortalScreenBounds.Bounds(100, 150, 200, 300);
        PortalScreenBounds.Bounds overlapping = new PortalScreenBounds.Bounds(180, 100, 180, 260);

        PortalScreenBounds.Bounds clipped = PortalScreenBounds.intersect(outer, overlapping);
        assertEquals(new PortalScreenBounds.Bounds(180, 150, 120, 210), clipped);

        PortalScreenBounds.Bounds disjoint = new PortalScreenBounds.Bounds(350, 150, 50, 50);
        PortalScreenBounds.Bounds empty = PortalScreenBounds.intersect(outer, disjoint);
        assertEquals(0, empty.width());

        assertEquals(outer, PortalScreenBounds.intersect(null, outer));
        assertEquals(outer, PortalScreenBounds.intersect(outer, null));
    }
}
