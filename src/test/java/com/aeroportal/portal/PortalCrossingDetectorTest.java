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

    @Test
    void sizedProviderOverloadPreservesCentralCrossingAndRejectsBothRims() {
        PortalEndpoint portal = PortalEndpoint.onSubLevel(java.util.UUID.randomUUID(),
                new Vector3d(), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        PortalFrameProvider frames = space -> Optional.of(Pose.IDENTITY);
        for (double u : new double[]{0.08, 1.0, 1.92}) {
            var hit = PortalCrossingDetector.detectApertureCrossing(portal, frames, Pose.IDENTITY,
                    new Vector3d(u, 0, 0.25), new Vector3d(u, 0, -0.05), 0.6, 1.8);
            assertEquals(u == 1.0, hit.isPresent());
        }
        assertTrue(PortalCrossingDetector.detectApertureCrossing(portal, frames, Pose.IDENTITY,
                new Vector3d(1.92, 0, 0.25), new Vector3d(1.92, 0, -0.05)).isPresent());
        assertTrue(PortalCrossingDetector.detectApertureCrossing(portal, frames, Pose.IDENTITY,
                new Vector3d(1, 0, 0.25), new Vector3d(1, 0, -0.05), 0.6, 4.0).isEmpty());
    }

    @Test
    void exactPlaneSampleDoesNotLoseTheFollowingReverseCrossing() {
        PortalGeometry g = new PortalGeometry(new Vector3d(6_491_500, -59, -10_756_986),
                new Vector3d(-1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        Vector3d onPlane = g.fromLocal(new Vector3d(1.0, 1.0, 0.0));
        Vector3d backSide = g.fromLocal(new Vector3d(1.0, 1.0, -0.5));
        assertTrue(PortalCrossingDetector.detectApertureCrossing(g, onPlane, backSide).isEmpty());
        assertTrue(PortalCrossingDetector.detectApertureCrossing(g,
                g.fromLocal(new Vector3d(1.0, 1.0, 0.5)), backSide).isPresent());
        assertTrue(PortalCrossingDetector.detectApertureCrossing(g,
                g.fromLocal(new Vector3d(1.0, 1.0, -0.4)),
                g.fromLocal(new Vector3d(1.0, 1.0, 0.1)), 0.6, 1.95).isPresent());
    }

    @Test
    void sideFrameMicroWobbleDoesNotCountAsAnApertureCrossing() {
        // 轨迹只在左门柱安全带内横向微晃；中心线虽过面，实体碰撞箱仍会擦柱，必须拒绝。
        assertTrue(PortalCrossingDetector.detectApertureCrossing(
                unit(), new Vector3d(0.10, 1.0, 0.20), new Vector3d(0.05, 1.0, -0.20)).isEmpty());
    }
}
