package com.aeroportal.client;

import com.aeroportal.portal.PortalGeometry;
import net.minecraft.world.phys.AABB;
import org.joml.Vector3d;

/** LocalPlayer-only adjustment for an oblique exit plane while the body crosses its entry aperture. */
final class LocalPlayerPortalClip {
    static final double RETREAT_DISTANCE = 0.55;
    /** Read-only unit basis axes; cross(v, dest) writes dest and never mutates this. */
    private static final Vector3d[] WORLD_AXES = {
            new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), new Vector3d(0, 0, 1)
    };

    private LocalPlayerPortalClip() {
    }

    static boolean shouldRetreat(PortalGeometry entry, AABB playerBox, Vector3d playerPosition) {
        if (entry == null || playerBox == null || playerPosition == null) {
            return false;
        }
        double signedDistance = entry.signedDistance(playerPosition);
        if (!Double.isFinite(signedDistance) || Math.abs(signedDistance) >= RETREAT_DISTANCE) {
            return false;
        }
        Vector3d halfSize = new Vector3d((playerBox.maxX - playerBox.minX) * 0.5,
                (playerBox.maxY - playerBox.minY) * 0.5, (playerBox.maxZ - playerBox.minZ) * 0.5);
        Vector3d center = new Vector3d((playerBox.maxX + playerBox.minX) * 0.5,
                (playerBox.maxY + playerBox.minY) * 0.5, (playerBox.maxZ + playerBox.minZ) * 0.5);
        Vector3d normal = entry.normal();
        double normalRadius = boxRadius(halfSize, normal);
        double centerDistance = entry.signedDistance(center);
        // Touching has no body volume behind the plane. Both sides must contain part of the AABB.
        if (!(normalRadius > 0.0) || !Double.isFinite(normalRadius)
                || !(centerDistance > -normalRadius && centerDistance < normalRadius)) {
            return false;
        }

        Vector3d portalCenter = new Vector3d(entry.origin())
                .fma(entry.width() * 0.5, entry.axisW()).fma(entry.height() * 0.5, entry.axisH());
        Vector3d delta = center.sub(portalCenter);
        // Exact AABB/finite-rectangle SAT: plane overlap alone or independent local u/v ranges
        // can accept a box near a rotated aperture corner whose actual plane slice misses the hole.
        if (!overlapsOnAxis(entry, halfSize, delta, entry.axisW())
                || !overlapsOnAxis(entry, halfSize, delta, entry.axisH())) {
            return false;
        }
        Vector3d crossW = new Vector3d(), crossH = new Vector3d();
        for (Vector3d worldAxis : WORLD_AXES) {
            worldAxis.cross(entry.axisW(), crossW);
            worldAxis.cross(entry.axisH(), crossH);
            if (!overlapsOnAxis(entry, halfSize, delta, worldAxis)
                    || !overlapsOnAxis(entry, halfSize, delta, crossW)
                    || !overlapsOnAxis(entry, halfSize, delta, crossH)) {
                return false;
            }
        }
        return true;
    }

    private static boolean overlapsOnAxis(PortalGeometry entry, Vector3d halfSize, Vector3d delta,
                                          Vector3d axis) {
        double separation = Math.abs(delta.dot(axis));
        double radius = boxRadius(halfSize, axis)
                + entry.width() * 0.5 * Math.abs(entry.axisW().dot(axis))
                + entry.height() * 0.5 * Math.abs(entry.axisH().dot(axis));
        return Double.isFinite(separation) && Double.isFinite(radius) && separation <= radius + 1e-12;
    }

    private static double boxRadius(Vector3d halfSize, Vector3d axis) {
        return halfSize.x * Math.abs(axis.x) + halfSize.y * Math.abs(axis.y) + halfSize.z * Math.abs(axis.z);
    }

    /**
     * Retreat along the exit normal by up to 0.55, preserving the existing per-portal bias.
     * A near plane behind the virtual eye reverses perspective depth; keep it at least 1 cm in front
     * of that eye (or half the remaining eye/exit gap for sub-2-cm views), using the same oblique plane.
     */
    static double forwardOffset(double existingForwardOffset, PortalGeometry entry, PortalGeometry exit,
                                AABB playerBox, Vector3d playerPosition, Vector3d virtualEye) {
        if (exit == null || virtualEye == null || !Double.isFinite(existingForwardOffset)
                || !shouldRetreat(entry, playerBox, playerPosition)) {
            return existingForwardOffset;
        }
        double eyeDistance = exit.signedDistance(virtualEye);
        if (!Double.isFinite(eyeDistance) || eyeDistance >= 0.0) {
            return existingForwardOffset;
        }
        double eyeMargin = Math.min(0.01, -eyeDistance * 0.5);
        return Math.max(existingForwardOffset - RETREAT_DISTANCE, eyeDistance + eyeMargin);
    }
}
