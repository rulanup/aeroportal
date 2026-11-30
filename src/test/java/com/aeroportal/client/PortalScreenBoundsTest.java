package com.aeroportal.client;

import com.aeroportal.portal.PortalGeometry;
import org.joml.Matrix4f;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class PortalScreenBoundsTest {

    @Test
    void testFullScreenQuad() {
        // 单位矩阵做 viewProjection 时，NDC 直接等于输入的 x/y
        PortalGeometry g = new PortalGeometry(new Vector3d(-1, -1, 0), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 2);
        PortalScreenBounds.Bounds bounds = PortalScreenBounds.compute(new Matrix4f(), g, 100, 100).orElseThrow();
        assertEquals(0, bounds.x());
        assertEquals(0, bounds.y());
        assertEquals(100, bounds.width());
        assertEquals(100, bounds.height());
    }

    @Test
    void testQuarterQuad() {
        PortalGeometry g = new PortalGeometry(new Vector3d(0, 0, 0), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 1, 1);
        PortalScreenBounds.Bounds bounds = PortalScreenBounds.compute(new Matrix4f(), g, 100, 100).orElseThrow();
        assertEquals(50, bounds.x());
        assertEquals(50, bounds.y());
        assertEquals(50, bounds.width());
        assertEquals(50, bounds.height());
    }

    @Test
    void testDegenerateBoundsReturnsEmpty() {
        PortalGeometry g = new PortalGeometry(new Vector3d(0, 0, 0), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 1, 1);
        // 全零矩阵让所有角的 w == 0，透视不可靠
        assertTrue(PortalScreenBounds.compute(new Matrix4f().zero(), g, 100, 100).isEmpty());
    }
}
