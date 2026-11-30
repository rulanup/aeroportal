package com.aeroportal.portal;

import java.util.Optional;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PortalCrossingDetectorTest {

    private static PortalGeometry unit() {
        return new PortalGeometry(new Vector3d(), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
    }

    @Test
    void testSimpleCrossing() {
        Optional<PortalCrossingDetector.Crossing> hit =
                PortalCrossingDetector.detect(unit(), new Vector3d(1, 1, 2), new Vector3d(1, 1, -2));
        assertTrue(hit.isPresent());
        assertEquals(0.0, hit.get().point().z, 1e-9);
    }

    @Test
    void testCoincidentPointDoesNotCross() {
        PortalGeometry g = unit();
        assertTrue(PortalCrossingDetector.detect(g, new Vector3d(1, 1, 0), new Vector3d(1, 1, 0)).isEmpty());
        // 一端正好贴在平面上也不触发，留给下一 tick 用非零距离判定
        assertTrue(PortalCrossingDetector.detect(g, new Vector3d(1, 1, 0), new Vector3d(1, 1, -1)).isEmpty());
    }

    @Test
    void testFastProjectileCrossing() {
        assertTrue(PortalCrossingDetector.detect(unit(), new Vector3d(1, 1, 500), new Vector3d(1, 1, -500)).isPresent());
    }

    @Test
    void testSameSideDoesNotCross() {
        assertTrue(PortalCrossingDetector.detect(unit(), new Vector3d(1, 1, 2), new Vector3d(1, 1, 5)).isEmpty());
    }

    @Test
    void testCrossingOutsideRectIsIgnored() {
        assertTrue(PortalCrossingDetector.detect(unit(), new Vector3d(9, 1, 2), new Vector3d(9, 1, -2)).isEmpty());
    }
}
