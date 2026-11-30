package com.aeroportal.portal;

import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PortalGeometryTest {

    private static PortalGeometry unit() {
        // 原点在 (0,0,0)，法向 +Z（axisW=+X, axisH=+Y），宽 2 高 3
        return new PortalGeometry(new Vector3d(0, 0, 0), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
    }

    @Test
    void testLocalRoundTrip() {
        var g = new PortalGeometry(new Vector3d(1, 2, 3), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        var p = new Vector3d(1.5, 3.0, 5.0);
        assertEquals(0.0, g.fromLocal(g.toLocal(p)).distance(p), 1e-12);
    }

    @Test
    void testSignedDistanceSign() {
        assertEquals(-4.0, unit().signedDistance(new Vector3d(0, 0, -4)), 1e-12);
        assertEquals(4.0, unit().signedDistance(new Vector3d(0, 0, 4)), 1e-12);
    }

    @Test
    void testContainsLocalBoundaries() {
        var g = unit();
        assertTrue(g.containsLocal(0, 0));
        assertTrue(g.containsLocal(2, 3));
        assertFalse(g.containsLocal(-1e-9, 0));
        assertFalse(g.containsLocal(2 + 1e-9, 0));
        assertFalse(g.containsLocal(1, 3 + 1e-9));
    }

    @Test
    void testRejectsNonOrthonormalAxes() {
        assertThrows(IllegalArgumentException.class,
                () -> new PortalGeometry(new Vector3d(), new Vector3d(2, 0, 0), new Vector3d(0, 1, 0), 2, 3));
        assertThrows(IllegalArgumentException.class,
                () -> new PortalGeometry(new Vector3d(), new Vector3d(1, 0, 0), new Vector3d(1, 0, 0), 2, 3));
    }
}