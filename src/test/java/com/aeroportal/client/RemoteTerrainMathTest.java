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
    void testNullGeometryIsSafe() {
        assertNull(RemoteTerrainMath.toSourceFrame(null, b(), 0, 0, 0));
        assertNull(RemoteTerrainMath.toSourceFrame(a(), null, 0, 0, 0));
    }
}
