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

    /**
     * src 基底 → dst 基底的旋转：W→-W', H→H', N→-N'。
     *
     * <p>基底矩阵<b>显式按列</b>构造：把基向量作为列写进 {@code S = [W H N]}、{@code D = [-W' H' -N']}，
     * 于是 R·S = D ⇒ R = D·Sᵀ。不要用 9 参构造器那种"按参数顺序"的写法——JOML 的字段是
     * m&lt;col&gt;&lt;row&gt;，一旦把"向量分量连续"误当成行，就会得到转置矩阵；轴对齐门两侧基底都是
     * 对角阵、转置是空操作，所以这种错误只在旋转门上暴露（本项目曾真的踩过）。
     */
    public static Quaterniond rotationBetween(PortalGeometry src, PortalGeometry dst) {
        Matrix3d s = basis(src);
        Matrix3d d = new Matrix3d()
                .setColumn(0, new Vector3d(dst.axisW()).negate())
                .setColumn(1, dst.axisH())
                .setColumn(2, new Vector3d(dst.normal()).negate());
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

    /** 基底矩阵按列构造：列 0/1/2 分别是 W/H/N。 */
    private static Matrix3d basis(PortalGeometry g) {
        return new Matrix3d()
                .setColumn(0, g.axisW())
                .setColumn(1, g.axisH())
                .setColumn(2, g.normal());
    }
}