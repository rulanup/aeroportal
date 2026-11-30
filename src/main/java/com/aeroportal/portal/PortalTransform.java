package com.aeroportal.portal;

import org.joml.Matrix3d;
import org.joml.Quaterniond;
import org.joml.Vector3d;

/**
 * 门两侧之间的刚体变换。
 *
 * <p>约定：{@code (u, v, d) -> (width - u, v, -d)}，即绕 {@code axisH} 旋转 180°。
 * 行列式为 +1（刚体旋转），不是镜像；这一点由 {@code testRotationIsProper} 锁死。
 */
public final class PortalTransform {

    private PortalTransform() {
    }

    public static Vector3d mapPosition(PortalGeometry src, PortalGeometry dst, Vector3d p) {
        Vector3d local = src.toLocal(p);
        return dst.fromLocal(new Vector3d(dst.width() - local.x, local.y, -local.z));
    }

    /** src 基底 → dst 基底的旋转：W→-W', H→H', N→-N'。 */
    public static Quaterniond rotationBetween(PortalGeometry src, PortalGeometry dst) {
        Matrix3d s = basis(src);
        Matrix3d d = new Matrix3d(
                -dst.axisW().x, dst.axisH().x, -dst.normal().x,
                -dst.axisW().y, dst.axisH().y, -dst.normal().y,
                -dst.axisW().z, dst.axisH().z, -dst.normal().z);
        Matrix3d r = d.mul(s.transpose());
        return new Quaterniond().setFromNormalized(r);
    }

    public static Vector3d rotateDirection(PortalGeometry src, PortalGeometry dst, Vector3d v) {
        return rotationBetween(src, dst).transform(new Vector3d(v));
    }

    /**
     * 速度映射：先扣除出发侧参考系速度，旋转到目标侧，再叠加目标侧参考系速度。
     *
     * <p>静止门（两侧 {@link FrameVelocity#ZERO}）时退化为纯旋转，模长不变。
     */
    public static Vector3d mapVelocity(PortalGeometry src, PortalGeometry dst, Vector3d p, Vector3d v,
                                       FrameVelocity srcFrame, FrameVelocity dstFrame) {
        Vector3d relative = new Vector3d(v).sub(srcFrame.at(p));
        Vector3d mapped = rotateDirection(src, dst, relative);
        return mapped.add(dstFrame.at(mapPosition(src, dst, p)));
    }

    public static Quaterniond mapRotation(PortalGeometry src, PortalGeometry dst, Quaterniond q) {
        return rotationBetween(src, dst).mul(new Quaterniond(q), new Quaterniond());
    }

    private static Matrix3d basis(PortalGeometry g) {
        return new Matrix3d(
                g.axisW().x, g.axisH().x, g.normal().x,
                g.axisW().y, g.axisH().y, g.normal().y,
                g.axisW().z, g.axisH().z, g.normal().z);
    }
}
