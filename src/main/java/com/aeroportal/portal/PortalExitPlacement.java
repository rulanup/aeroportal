package com.aeroportal.portal;

import java.util.Optional;
import java.util.function.Predicate;
import org.joml.Vector3d;

/** Collision correction is exceptional: a clear aperture preserves the exact rigid transform. */
public final class PortalExitPlacement {
    private PortalExitPlacement() { }
    /** Maps a player by eye, requires its projected upright box to fit, then applies collision correction. */
    public static Optional<Vector3d> resolvePlayer(PortalGeometry src, PortalGeometry dst, Vector3d sourceFeet,
            double eyeHeight, double exitSign, double width, double height, Predicate<Vector3d> collisionFree) {
        Vector3d raw = PortalTransform.mapPlayerFeetViaEye(src, dst, sourceFeet, eyeHeight);
        double safeWidth = width > 0.0 && Double.isFinite(width) ? width : 0.0;
        double safeHeight = height > 0.0 && Double.isFinite(height) ? height : 0.0;
        return resolveMapped(dst, raw, exitSign, safeWidth, safeHeight, collisionFree);
    }

    /** True iff a world-vertical entity AABB centered at the given feet lies wholly inside the door. */
    public static boolean isPlayerApertureFit(PortalGeometry door, Vector3d feet, double width, double height) {
        double safeWidth = width > 0.0 && Double.isFinite(width) ? width : 0.0;
        double safeHeight = height > 0.0 && Double.isFinite(height) ? height : 0.0;
        double halfHeight = safeHeight * 0.5;
        double supportU = PortalTransform.verticalAabbSupport(door.axisW(), safeWidth, safeHeight);
        double supportV = PortalTransform.verticalAabbSupport(door.axisH(), safeWidth, safeHeight);
        if (supportU * 2.0 > door.width() || supportV * 2.0 > door.height()) {
            return false;
        }
        Vector3d local = door.toLocal(feet);
        double centerU = local.x + halfHeight * door.axisW().y;
        double centerV = local.y + halfHeight * door.axisH().y;
        return centerU - supportU >= -1.0e-9 && centerU + supportU <= door.width() + 1.0e-9
                && centerV - supportV >= -1.0e-9 && centerV + supportV <= door.height() + 1.0e-9;
    }

    public static Optional<Vector3d> resolve(PortalGeometry src, PortalGeometry dst, Vector3d feet,
            double width, double height, Predicate<Vector3d> collisionFree) {
        Vector3d raw = PortalTransform.mapPosition(src,dst,feet);
        double sign = src.signedDistance(feet) > 0.0 ? -1.0 : 1.0;
        return resolveMapped(dst,raw,sign,width,height,collisionFree);
    }
    public static Optional<Vector3d> resolveMapped(PortalGeometry dst, Vector3d mappedFeet, double exitSign,
            double width, double height, Predicate<Vector3d> collisionFree) {
        Vector3d raw=new Vector3d(mappedFeet);
        if (collisionFree.test(new Vector3d(raw))) return Optional.of(raw);
        double sign=exitSign<0.0?-1.0:1.0;
        Vector3d direction = new Vector3d(dst.normal()).mul(sign);
        double support = PortalTransform.verticalAabbSupport(dst.normal(), width, height);
        double limit = Math.min(2.0, Math.max(0.02, support + PortalTransform.ENTITY_COLLISION_SKIN));
        for (int i=1;i<=32;i++) {
            double hi=limit*i/32.0;
            if (!collisionFree.test(new Vector3d(raw).fma(hi,direction))) continue;
            double lo=limit*(i-1)/32.0;
            for(int n=0;n<16;n++) {
                double mid=(lo+hi)*0.5;
                if(collisionFree.test(new Vector3d(raw).fma(mid,direction)))hi=mid;else lo=mid;
            }
            return Optional.of(new Vector3d(raw).fma(hi,direction));
        }
        return Optional.empty();
    }
}
