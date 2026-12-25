package com.aeroportal.client;

import com.aeroportal.portal.PortalGeometry;
import net.minecraft.world.phys.AABB;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies LocalPlayerPortalClip.shouldRetreat with shared read-only WORLD_AXES and reused scratch cross vectors
 * matches the baseline per-call allocating oracle over thousands of sequential calls (no static vector mutation).
 */
class MainPhase5LocalClipParityTest {

    @Test
    void repeatedSatMatchesBaselineOracleWithoutStaticMutation() {
        Random rng = new Random(9918273L);
        int trueCount = 0;
        for (int i = 0; i < 20000; i++) {
            Vector3d origin = new Vector3d((rng.nextDouble() - 0.5) * 30, (rng.nextDouble() - 0.5) * 30, (rng.nextDouble() - 0.5) * 30);
            double yaw = rng.nextDouble() * Math.PI * 2;
            double pitch = (rng.nextDouble() - 0.5) * Math.PI * 1.4;
            Vector3d axisW = new Vector3d(Math.cos(yaw), 0, Math.sin(yaw));
            Vector3d normal = new Vector3d(Math.sin(yaw) * Math.cos(pitch), Math.sin(pitch), -Math.cos(yaw) * Math.cos(pitch)).normalize();
            Vector3d axisH = normal.cross(axisW, new Vector3d()).normalize();
            axisW = axisH.cross(normal, new Vector3d()).normalize();
            double pw = 0.5 + rng.nextDouble() * 8.0, ph = 0.5 + rng.nextDouble() * 8.0;
            PortalGeometry entry = new PortalGeometry(origin, axisW, axisH, pw, ph);

            double bw = rng.nextDouble() < 0.8 ? 0.6 : rng.nextDouble() * 3.0;
            double bh = rng.nextDouble() < 0.8 ? 1.8 : rng.nextDouble() * 3.0;
            double bd = rng.nextDouble() < 0.8 ? 0.6 : rng.nextDouble() * 3.0;
            Vector3d center = new Vector3d(origin)
                    .fma(pw * (rng.nextDouble() * 1.6 - 0.3), entry.axisW())
                    .fma(ph * (rng.nextDouble() * 1.6 - 0.3), entry.axisH())
                    .fma((rng.nextDouble() - 0.5) * 1.2, entry.normal());
            AABB box = new AABB(center.x - bw * 0.5, center.y - bh * 0.5, center.z - bd * 0.5,
                    center.x + bw * 0.5, center.y + bh * 0.5, center.z + bd * 0.5);
            Vector3d pos = new Vector3d(center.x, box.minY, center.z).add(
                    (rng.nextDouble() - 0.5) * 0.3, 0, (rng.nextDouble() - 0.5) * 0.3);

            boolean expected = refShouldRetreat(entry, box, pos);
            boolean actual = LocalPlayerPortalClip.shouldRetreat(entry, box, pos);
            assertEquals(expected, actual, "SAT mismatch at iteration " + i);
            if (actual) trueCount++;

            // Also repeat exact same call twice to catch any residual crossW/crossH aliasing across calls.
            assertEquals(actual, LocalPlayerPortalClip.shouldRetreat(entry, box, pos));
        }
        assertTrue(trueCount > 500, "enough positive retreat cases exercised: " + trueCount);
        assertFalse(LocalPlayerPortalClip.shouldRetreat(null, new AABB(0, 0, 0, 1, 1, 1), new Vector3d()));
    }

    private static boolean refShouldRetreat(PortalGeometry entry, AABB playerBox, Vector3d playerPosition) {
        if (entry == null || playerBox == null || playerPosition == null) {
            return false;
        }
        double signedDistance = entry.signedDistance(playerPosition);
        if (!Double.isFinite(signedDistance) || Math.abs(signedDistance) >= LocalPlayerPortalClip.RETREAT_DISTANCE) {
            return false;
        }
        Vector3d halfSize = new Vector3d((playerBox.maxX - playerBox.minX) * 0.5,
                (playerBox.maxY - playerBox.minY) * 0.5, (playerBox.maxZ - playerBox.minZ) * 0.5);
        Vector3d center = new Vector3d((playerBox.maxX + playerBox.minX) * 0.5,
                (playerBox.maxY + playerBox.minY) * 0.5, (playerBox.maxZ + playerBox.minZ) * 0.5);
        Vector3d normal = entry.normal();
        double normalRadius = boxRadius(halfSize, normal);
        double centerDistance = entry.signedDistance(center);
        if (!(normalRadius > 0.0) || !Double.isFinite(normalRadius)
                || !(centerDistance > -normalRadius && centerDistance < normalRadius)) {
            return false;
        }
        Vector3d portalCenter = new Vector3d(entry.origin())
                .fma(entry.width() * 0.5, entry.axisW()).fma(entry.height() * 0.5, entry.axisH());
        Vector3d delta = center.sub(portalCenter);
        if (!refOverlaps(entry, halfSize, delta, entry.axisW())
                || !refOverlaps(entry, halfSize, delta, entry.axisH())) {
            return false;
        }
        for (Vector3d worldAxis : new Vector3d[]{new Vector3d(1, 0, 0),
                new Vector3d(0, 1, 0), new Vector3d(0, 0, 1)}) {
            if (!refOverlaps(entry, halfSize, delta, worldAxis)
                    || !refOverlaps(entry, halfSize, delta, new Vector3d(worldAxis).cross(entry.axisW()))
                    || !refOverlaps(entry, halfSize, delta, new Vector3d(worldAxis).cross(entry.axisH()))) {
                return false;
            }
        }
        return true;
    }

    private static boolean refOverlaps(PortalGeometry entry, Vector3d halfSize, Vector3d delta, Vector3d axis) {
        double separation = Math.abs(delta.dot(axis));
        double radius = boxRadius(halfSize, axis)
                + entry.width() * 0.5 * Math.abs(entry.axisW().dot(axis))
                + entry.height() * 0.5 * Math.abs(entry.axisH().dot(axis));
        return Double.isFinite(separation) && Double.isFinite(radius) && separation <= radius + 1e-12;
    }

    private static double boxRadius(Vector3d halfSize, Vector3d axis) {
        return halfSize.x * Math.abs(axis.x) + halfSize.y * Math.abs(axis.y) + halfSize.z * Math.abs(axis.z);
    }
}
