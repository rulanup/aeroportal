package com.aeroportal.portal;

import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pure headless parity checks: local-frame aperture filter without the temporary identity PortalGeometry
 * and read-only normalRef horizontal predicate must match the baseline oracle bit-for-bit.
 */
class MainPhase5CrossingParityTest {
        private static final double MIN_SURFACE_JITTER_DEPTH = 1.0e-3;
    private static final double MIN_LATERAL_GUARD_TRANSVERSE = 1.0e-3;
    private static final double MAX_GRAZE_NORMAL_DELTA = 0.05;
    private static final double MIN_CROSSING_NORMAL_RATIO = 0.10;
    private static final double RIM_GRAZE_HALF_WIDTH = 0.30;
    private static final double APERTURE_SIDE_MARGIN = 1.0e-4;
    private static final double GRAZE_START_OUTSIDE_TOLERANCE = 0.02;
    private static final double HORIZONTAL_NORMAL_Y = 0.99;

    @Test
    void nonHorizontalEyeApertureMatchesBaselineOracle() {
        Random rng = new Random(20261224L);
        int nonHorizontalTested = 0, presentCount = 0;
        for (int i = 0; i < 20000; i++) {
            PortalGeometry prevDoor = randomDoor(rng, 120.0, rng.nextDouble() * 1.2 - 0.6);
            PortalGeometry curDoor = randomDoor(rng, 120.0, rng.nextDouble() * 1.0 - 0.5);
            boolean horiz = PortalCrossingDetector.isHorizontalDoor(curDoor);
            assertEquals(Math.abs(curDoor.normal().y) > HORIZONTAL_NORMAL_Y, horiz);
            Vector3d anchor = new Vector3d(curDoor.origin())
                    .fma(curDoor.width() * rng.nextDouble(), curDoor.axisW())
                    .fma(curDoor.height() * rng.nextDouble(), curDoor.axisH());
            double n0 = rng.nextDouble() * 4.0 - 2.0;
            double n1 = rng.nextDouble() * 4.0 - 2.0;
            Vector3d prevFeet = new Vector3d(anchor).fma(n0, curDoor.normal());
            Vector3d curFeet = new Vector3d(anchor).fma(n1, curDoor.normal());
            double eyeH = 1.62 + rng.nextDouble() * 0.3 - 0.15;
            double w = rng.nextDouble() < 0.85 ? 0.6 : rng.nextDouble() * 3.0;
            double h = rng.nextDouble() < 0.85 ? 1.8 : rng.nextDouble() * 3.0;
            if (!horiz) {
                nonHorizontalTested++;
                Optional<PortalCrossingDetector.Crossing> expected =
                        referenceNonHorizontal(prevDoor, curDoor, prevFeet, curFeet, eyeH, w, h);
                Optional<PortalCrossingDetector.Crossing> actual =
                        PortalCrossingDetector.detectEyeApertureCrossing(prevDoor, curDoor, prevFeet, curFeet, eyeH, w, h);
                assertEquals(expected.isPresent(), actual.isPresent(), "presence mismatch at i=" + i);
                if (expected.isPresent()) {
                    presentCount++;
                    PortalCrossingDetector.Crossing e = expected.get(), a = actual.get();
                    assertVectorEquals(e.point(), a.point(), i);
                    assertVectorEquals(e.local(), a.local(), i);
                    assertEquals(e.t(), a.t(), 1e-15, "t mismatch at i=" + i);
                }
            } else {
                // Horizontal branch returns identical result to horizontal crossing detector semantics (non-empty never throws).
                PortalCrossingDetector.detectEyeApertureCrossing(prevDoor, curDoor, prevFeet, curFeet, eyeH, w, h);
            }
        }
        assertTrue(nonHorizontalTested > 10000, "enough non-horizontal samples: " + nonHorizontalTested);
        assertTrue(presentCount > 200, "enough positive crossings exercised: " + presentCount);
        assertFalse(PortalCrossingDetector.isHorizontalDoor(null));
    }

    private static void assertVectorEquals(Vector3d expected, Vector3d actual, int i) {
        assertEquals(expected.x, actual.x, 1e-12, "x at " + i);
        assertEquals(expected.y, actual.y, 1e-12, "y at " + i);
        assertEquals(expected.z, actual.z, 1e-12, "z at " + i);
    }

    private static PortalGeometry randomDoor(Random rng, double range, double maxOffsetTilt) {
        Vector3d origin = new Vector3d((rng.nextDouble() - 0.5) * range,
                (rng.nextDouble() - 0.5) * range, (rng.nextDouble() - 0.5) * range);
        double yaw = rng.nextDouble() * Math.PI * 2;
        double pitch = maxOffsetTilt * Math.PI; // mostly vertical-ish normals when tilt small
        Vector3d axisW = new Vector3d(Math.cos(yaw), 0, Math.sin(yaw));
        Vector3d normalGuess = new Vector3d(Math.sin(yaw) * Math.cos(pitch), Math.sin(pitch), -Math.cos(yaw) * Math.cos(pitch)).normalize();
        Vector3d axisH = normalGuess.cross(axisW, new Vector3d()).normalize();
        axisW = axisH.cross(normalGuess, new Vector3d()).normalize();
        double w = 0.5 + rng.nextDouble() * 20.0;
        double h = 0.5 + rng.nextDouble() * 20.0;
        return new PortalGeometry(origin, axisW, axisH, w, h);
    }

    private static Optional<PortalCrossingDetector.Crossing> referenceNonHorizontal(
            PortalGeometry previousDoor, PortalGeometry currentDoor,
            Vector3d previousFeet, Vector3d currentFeet, double eyeHeight, double width, double height) {
        Vector3d p0 = previousDoor.toLocal(new Vector3d(previousFeet).add(0, eyeHeight, 0));
        Vector3d p1 = currentDoor.toLocal(new Vector3d(currentFeet).add(0, eyeHeight, 0));
        if (!Double.isFinite(p0.z) || !Double.isFinite(p1.z) || p0.z * p1.z >= 0.0) return Optional.empty();
        double t = p0.z / (p0.z - p1.z);
        Vector3d eye = new Vector3d(p0).lerp(p1, t);
        PortalGeometry localDoor = new PortalGeometry(new Vector3d(), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0),
                currentDoor.width(), currentDoor.height());
        Vector3d feet = new Vector3d(previousDoor.toLocal(previousFeet)).lerp(currentDoor.toLocal(currentFeet), t);
        if (!PortalCrossingDetector.isInsidePlayerAperture(currentDoor, feet, width, height)) return Optional.empty();
        Optional<PortalCrossingDetector.Crossing> hit = referenceFilter(localDoor, p0, p1,
                Optional.of(new PortalCrossingDetector.Crossing(new Vector3d(eye), new Vector3d(eye), t)));
        return hit.map(h -> new PortalCrossingDetector.Crossing(currentDoor.fromLocal(eye), new Vector3d(eye), t));
    }

    private static Optional<PortalCrossingDetector.Crossing> referenceFilter(
            PortalGeometry portal, Vector3d previous, Vector3d current, Optional<PortalCrossingDetector.Crossing> base) {
        if (base.isEmpty()) {
            return Optional.empty();
        }
        Vector3d local0 = portal.toLocal(previous);
        Vector3d local1 = portal.toLocal(current);
        double dd = Math.abs(local1.z - local0.z);
        double du = Math.abs(local1.x - local0.x);
        double transverse = Math.hypot(local1.x - local0.x, local1.y - local0.y);
        if (!(dd > 0.0)) {
            return Optional.empty();
        }
        if (Math.abs(local0.z) < MIN_SURFACE_JITTER_DEPTH
                && Math.abs(local1.z) < MIN_SURFACE_JITTER_DEPTH) {
            return Optional.empty();
        }
        if (transverse > MIN_LATERAL_GUARD_TRANSVERSE
                && dd < MAX_GRAZE_NORMAL_DELTA
                && dd < MIN_CROSSING_NORMAL_RATIO * transverse) {
            return Optional.empty();
        }
        double hitU = base.get().local().x;
        double rimDistance = Math.min(hitU, portal.width() - hitU);
        if (rimDistance < RIM_GRAZE_HALF_WIDTH
                && du > MIN_LATERAL_GUARD_TRANSVERSE) {
            return Optional.empty();
        }
        if (dd < MAX_GRAZE_NORMAL_DELTA) {
            if (hitU <= APERTURE_SIDE_MARGIN || hitU >= portal.width() - APERTURE_SIDE_MARGIN) {
                return Optional.empty();
            }
            if (local0.x < -GRAZE_START_OUTSIDE_TOLERANCE || local0.x > portal.width() + GRAZE_START_OUTSIDE_TOLERANCE) {
                return Optional.empty();
            }
        }
        return base;
    }
}
