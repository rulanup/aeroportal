package com.aeroportal.client;

import com.aeroportal.portal.PortalGeometry;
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
    void testPortalBehindCameraReturnsEmpty() {
        // 透视投影下，相机背后（z > 0）的门 w <= 0，必须返回空
        Matrix4f projection = new Matrix4f().perspective((float) Math.toRadians(70.0), 1.0f, 0.05f, 1000.0f);
        PortalGeometry behind = new PortalGeometry(new Vector3d(0, 0, 5), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        assertTrue(PortalScreenBounds.compute(projection, new Vector3d(), IDENTITY, behind, 100, 100).isEmpty());
    }
}
