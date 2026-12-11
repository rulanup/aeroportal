package com.aeroportal.portal;

import net.minecraft.core.BlockPos;
import org.joml.Vector3d;

/**
 * Maps local aperture cells to the Minecraft block layer that physically occupies the doorway.
 *
 * <p>The portal-frame path places its plane on a block boundary, so the cavity cell center is at
 * {@code d = -0.5}. The obsidian scanner places its plane through the frame block center, so that
 * cell center is at {@code d = 0}. Each portal endpoint is sampled from its own geometry so
 * reversing a centered plane's normal cannot move the cavity lookup outside the frame.
 */
public final class PortalApertureCells {

    private static final double CENTER_PLANE_EPSILON = 1.0e-9;

    private PortalApertureCells() {
    }

    /** Returns the block containing the center of local aperture cell {@code (u, v)}. */
    public static BlockPos blockAt(PortalGeometry geometry, int u, int v) {
        double depth = isCenteredOnBlockLayer(geometry) ? 0.0 : -0.5;
        Vector3d center = geometry.fromLocal(new Vector3d(u + 0.5, v + 0.5, depth));
        return BlockPos.containing(center.x, center.y, center.z);
    }

    /** Returns whether the portal plane passes through a block layer's center. */
    public static boolean isCenteredOnBlockLayer(PortalGeometry geometry) {
        Vector3d normal = geometry.normal();
        Vector3d origin = geometry.origin();
        double absX = Math.abs(normal.x);
        double absY = Math.abs(normal.y);
        double absZ = Math.abs(normal.z);
        if (Math.max(absX, Math.max(absY, absZ)) < 1.0 - CENTER_PLANE_EPSILON) {
            return false;
        }
        double planeCoordinate;
        if (absX >= absY && absX >= absZ) {
            planeCoordinate = origin.x;
        } else if (absY >= absZ) {
            planeCoordinate = origin.y;
        } else {
            planeCoordinate = origin.z;
        }
        double distanceFromInteger = Math.abs(planeCoordinate - Math.rint(planeCoordinate));
        return Math.abs(distanceFromInteger - 0.5) <= CENTER_PLANE_EPSILON;
    }
}
