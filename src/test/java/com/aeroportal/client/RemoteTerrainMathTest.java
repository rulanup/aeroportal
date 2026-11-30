package com.aeroportal.client;

import com.aeroportal.portal.PortalGeometry;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class RemoteTerrainMathTest {

    /** A 在原点朝 -Z（法向指向玩家），B 在 z=8 同朝向。 */
    private static PortalGeometry a() {
        return new PortalGeometry(new Vector3d(0, 0, 0), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
    }

    private static PortalGeometry b() {
        return new PortalGeometry(new Vector3d(0, 0, 8), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
    }

    @Test
    void testMappingIsReversible() {
        assertTrue(RemoteTerrainMath.isReversible(a(), b(), 3, 65, 12));
        assertTrue(RemoteTerrainMath.isReversible(a(), b(), -40, 30, 55));
    }

    @Test
    void testPortalCentersMapToEachOther() {
        // B 侧门面中心应映射到 A 侧门面中心
        Vector3d centerB = new Vector3d(b().origin()).fma(1.0, b().axisW()).fma(1.5, b().axisH());
        Vector3d mapped = RemoteTerrainMath.toSourceFrame(a(), b(), centerB.x, centerB.y, centerB.z);
        assertNotNull(mapped);
        Vector3d local = a().toLocal(mapped);
        assertEquals(1.0, local.x, 1e-9);
        assertEquals(1.5, local.y, 1e-9);
        assertEquals(0.0, local.z, 1e-9);
    }

    @Test
    void testDepthIsMirrored() {
        // B 侧门平面之后 d=+5 的点，映射回 A 侧应在门平面之前 d=-5
        Vector3d behindB = new Vector3d(b().origin()).fma(2.0, b().normal());
        Vector3d mapped = RemoteTerrainMath.toSourceFrame(a(), b(), behindB.x, behindB.y, behindB.z);
        assertNotNull(mapped);
        assertEquals(-2.0, a().signedDistance(mapped), 1e-9);
    }

    @Test
    void testColumnGeometryHasVerticalExtent() {
        // 水平高度场若没有裙边，投影后只有一条线；这里断言竖直方向确有延伸
        Vector3d[] column = RemoteTerrainMath.columnGeometry(a(), b(), 0, 8, 0, 0, 0, 0, 6.0, 1.0);
        assertNotNull(column);
        assertEquals(5, column.length);
        double topY = column[0].y;
        double bottomY = column[4].y;
        assertEquals(6.0, Math.abs(topY - bottomY), 1e-9,
                "裙边必须给出 6 格竖直延伸，否则地形在视平线附近不可见");
    }

    @Test
    void testColumnGeometryCellSizeScalesFootprint() {
        Vector3d[] small = RemoteTerrainMath.columnGeometry(a(), b(), 0, 8, 0, 0, 0, 0, 6.0, 1.0);
        Vector3d[] large = RemoteTerrainMath.columnGeometry(a(), b(), 0, 8, 0, 0, 0, 0, 6.0, 2.0);
        assertNotNull(small);
        assertNotNull(large);
        double smallSpan = small[1].x - small[0].x;
        double largeSpan = large[1].x - large[0].x;
        assertEquals(2.0 * smallSpan, largeSpan, 1e-9);
    }

    @Test
    void testColumnGeometryRejectsMissingFrames() {
        assertNull(RemoteTerrainMath.columnGeometry(null, b(), 0, 8, 0, 0, 0, 0, 6.0, 1.0));
    }

    @Test
    void testNullGeometryIsSafe() {
        assertNull(RemoteTerrainMath.toSourceFrame(null, b(), 0, 0, 0));
        assertNull(RemoteTerrainMath.toSourceFrame(a(), null, 0, 0, 0));
    }
}