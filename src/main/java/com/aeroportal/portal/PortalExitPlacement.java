package com.aeroportal.portal;

import java.util.Optional;
import java.util.function.Predicate;
import org.joml.Vector3d;

/** Collision correction is exceptional: a clear aperture preserves the exact rigid transform. */
public final class PortalExitPlacement {
    public static final double DEFAULT_BOTTOM_SNAP_TOLERANCE = 1.0;
    private PortalExitPlacement() { }
    /** Maps a player by eye, requires its projected upright box to fit, then applies collision correction. */
    public static Optional<Vector3d> resolvePlayer(PortalGeometry src, PortalGeometry dst, Vector3d sourceFeet,
            double eyeHeight, double exitSign, double width, double height, Predicate<Vector3d> collisionFree) {
        Vector3d raw = PortalTransform.mapPlayerFeetViaEye(src, dst, sourceFeet, eyeHeight);
        double safeWidth = width > 0.0 && Double.isFinite(width) ? width : 0.0;
        double safeHeight = height > 0.0 && Double.isFinite(height) ? height : 0.0;
        return resolveMapped(dst, raw, exitSign, safeWidth, safeHeight, collisionFree);
    }

    /**
     * 出口孔径归属：竖直墙门要求整只 AABB 装得进去；水平门只要 AABB 与孔径<b>有重叠</b>。
     *
     * <p>水平门的语义是"开口"而不是"洞"。要求整只装进去会把从坑边迈步、AABB 边缘擦框的玩家
     * 判成门外：源侧检测明明命中了，却在出口孔径校验这一步被静默拒绝
     * （sweep 走 {@code rejectSweep(GEOMETRY)} → 源侧恢复，实机表现仍是"没传送"）。
     *
     * <p>判定与 {@link PortalCrossingDetector#isLocalFeetOverAperture} 共用同一份实现，避免两处漂移。
     */
    /**
     * Accepts an otherwise-valid vertical-door landing that overhangs its world-lower edge by at most the
     * supplied tolerance, returning the same feet point translated to that edge (local v=0 for upward axisH).
     * The caller must still check the snapped AABB against world collision before teleporting.
     */
    public static Optional<Vector3d> fitOrSnapPlayerFeetToAperture(PortalGeometry door, Vector3d feet,
            double width, double height, double bottomOverhangTolerance) {
        if (isPlayerApertureFit(door, feet, width, height)) return Optional.of(new Vector3d(feet));
        Optional<Vector3d> snapped=snapPlayerFeetToBottomEdge(door,feet,width,height,bottomOverhangTolerance);
        return snapped.filter(value->isPlayerApertureFit(door,value,width,height));
    }

    /**
     * Snaps only the bottom AABB edge of a mapped endpoint to the corresponding local v edge. It intentionally does not
     * re-run the crossing aperture fit: a swept crossing point may fit while the current endpoint
     * has diagonally overshot the rectangle; final world collision remains mandatory.
     */
    public static Optional<Vector3d> snapPlayerFeetToBottomEdge(PortalGeometry door, Vector3d feet,
            double width, double height, double bottomOverhangTolerance) {
        if (PortalCrossingDetector.isHorizontalDoor(door) || !(bottomOverhangTolerance >= 0.0)
                || !Double.isFinite(bottomOverhangTolerance)) return Optional.of(new Vector3d(feet));
        double safeWidth = width > 0.0 && Double.isFinite(width) ? width : 0.0;
        double safeHeight = height > 0.0 && Double.isFinite(height) ? height : 0.0;
        double supportV = PortalTransform.verticalAabbSupport(door.axisH(), safeWidth, safeHeight);
        Vector3d local = door.toLocal(feet);
        double centerV = local.y + safeHeight * 0.5 * door.axisH().y;
        double lowerV = centerV - supportV;
        double upperV = centerV + supportV;
        double correction;
        if (door.axisH().y >= 0.0) {
            if (lowerV >= -1.0e-9) return Optional.of(new Vector3d(feet));
            correction=-lowerV;
            if(upperV+correction>door.height()+1.0e-9)return Optional.empty();
        } else {
            if (upperV <= door.height()+1.0e-9) return Optional.of(new Vector3d(feet));
            correction=door.height()-upperV;
            if(lowerV+correction < -1.0e-9)return Optional.empty();
        }
        if(Math.abs(correction)>bottomOverhangTolerance+1.0e-9)return Optional.empty();
        return Optional.of(new Vector3d(feet).fma(correction,door.axisH()));
    }

    public static boolean isPlayerApertureFit(PortalGeometry door, Vector3d feet, double width, double height) {
        if (PortalCrossingDetector.isHorizontalDoor(door)) {
            return PortalCrossingDetector.isFeetOverAperture(door, feet, width, height);
        }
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

    /**
     * 穿门落点（按门对朝向选择严格程度）。
     *
     * <p><b>为什么需要这一层：</b>水平↔竖直门对的眼位锚定映射会把脚位推到目标门<b>背面</b>
     * （{@code R(up)} 与世界 up 不共线，竖直偏移 ≈ 2·eyeHeight ≈ 3.24 格）。实机表现就是
     * "跳进地板门后被送到墙门背面一格、随即穿草方块掉下去"。
     *
     * <p>这里只对<b>混合朝向</b>的门对强制"落点在请求侧、离门平面至少一个安全净距"，
     * 墙↔墙与地板↔地板仍走 {@link #resolveMapped} 的原语义（净空时保持严格刚体落点），
     * 既有行为与断言因此不变。
     */
    public static Optional<Vector3d> resolveCrossing(PortalGeometry src, PortalGeometry dst, Vector3d mappedFeet,
            double exitSign, double width, double height, Predicate<Vector3d> collisionFree) {
        boolean mixed = PortalCrossingDetector.isHorizontalDoor(src)
                != PortalCrossingDetector.isHorizontalDoor(dst);
        Vector3d raw = new Vector3d(mappedFeet);
        if (mixed) {
            double sign = exitSign < 0.0 ? -1.0 : 1.0;
            double support = PortalTransform.verticalAabbSupport(dst.normal(), width, height);
            double minDepth = Math.max(PortalTransform.DEFAULT_EXIT_CLEARANCE,
                    support + PortalTransform.ENTITY_COLLISION_SKIN);
            double depth = dst.signedDistance(raw);
            if (sign > 0.0 ? depth < minDepth : depth > -minDepth) {
                raw.fma(sign * minDepth - depth, dst.normal());
            }
        }
        return resolveMapped(dst, raw, exitSign, width, height, collisionFree);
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
