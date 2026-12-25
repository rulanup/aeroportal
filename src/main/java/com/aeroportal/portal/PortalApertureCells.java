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
        return blockAt(geometry, u, v, depth);
    }

    /** 批量采样重载：depth 由调用方对同一 geometry 预先算一次，避免每格重算叉积/归一化与 centered 判定。 */
    public static BlockPos blockAt(PortalGeometry geometry, int u, int v, double depth) {
        // 与 PortalGeometry.fromLocal 相同的 origin.fma(u,W).fma(v,H).fma(d,N) 顺序（JOML fma 底层即 Math.fma）；
        // 同包只读 normalRef() 避免每格调 public normal() 再拷一份 Vector3d，实现零 Vector3d 分配。
        Vector3d o = geometry.origin(), w = geometry.axisW(), h = geometry.axisH(), n = geometry.normalRef();
        double lu = u + 0.5, lv = v + 0.5;
        double cx = org.joml.Math.fma(depth, n.x, org.joml.Math.fma(lv, h.x, org.joml.Math.fma(lu, w.x, o.x)));
        double cy = org.joml.Math.fma(depth, n.y, org.joml.Math.fma(lv, h.y, org.joml.Math.fma(lu, w.y, o.y)));
        double cz = org.joml.Math.fma(depth, n.z, org.joml.Math.fma(lv, h.z, org.joml.Math.fma(lu, w.z, o.z)));
        return BlockPos.containing(cx, cy, cz);
    }

    /** Returns whether the portal plane passes through a block layer's center. */
    public static boolean isCenteredOnBlockLayer(PortalGeometry geometry) {
        Vector3d normal = geometry.normalRef();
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
