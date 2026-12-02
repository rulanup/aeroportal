package com.aeroportal.client;

import com.aeroportal.portal.PortalGeometry;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3d;
import org.joml.Vector4f;

/**
 * 斜近裁剪面（Lengyel）：把投影矩阵的近平面替换成任意平面，从而裁掉门框外的一切。
 *
 * <p>平面用视图空间方程 {@code n·p + d = 0} 表示，保留 {@code n·p + d >= 0} 的一侧。
 *
 * <p><b>索引约定</b>：JOML 的字段是 {@code m<col><row>}（m10 是第 0 列第 1 行），
 * 所以 Lengyel 公式里的 {@code P[row][col]} 对应 JOML 的 {@code m<col><row>}。
 * 写成 m<row><col> 会让修改落到错误的矩阵元素上，表现为"裁剪完全不生效"。
 */
public final class ObliqueProjection {

    private ObliqueProjection() {
    }

    /** 原地修改并返回 {@code projection}。 */
    public static Matrix4f apply(Matrix4f projection, Vector4f plane) {
        if (!PortalFrustumGuard.isFiniteMatrix(projection) || !PortalFrustumGuard.isFiniteVector(plane)) {
            return projection;
        }
        if (Math.abs(projection.m00()) < 1e-9f
                || Math.abs(projection.m11()) < 1e-9f
                || Math.abs(projection.m23()) < 1e-9f) {
            return projection;
        }

        float sign = Math.signum(plane.w);
        if (sign == 0.0f) {
            sign = 1.0f;
        }

        // P[2][0]=m02, P[2][1]=m12, P[2][2]=m22, P[3][2]=m23, P[0][0]=m00, P[1][1]=m11
        Vector4f q = new Vector4f(
                (sign + projection.m02()) / projection.m00(),
                (sign + projection.m12()) / projection.m11(),
                -1.0f,
                (1.0f + projection.m22()) / projection.m23());

        float dot = plane.x * q.x + plane.y * q.y + plane.z * q.z + plane.w * q.w;
        if (!Float.isFinite(dot) || Math.abs(dot) < 1e-9f) {
            return projection; // 退化：平面与近平面平行且过原点，或产生非有限值，保持原样
        }

        Vector4f c = new Vector4f(plane).mul(2.0f / dot);
        float m02 = c.x - projection.m03();
        float m12 = c.y - projection.m13();
        float m22 = c.z - projection.m23();
        float m32 = c.w - projection.m33();
        if (!Float.isFinite(m02) || !Float.isFinite(m12) || !Float.isFinite(m22) || !Float.isFinite(m32)) {
            return projection;
        }

        // 第三行 = c - 第四行：P[3][0]=m03, P[3][1]=m13, P[3][2]=m23, P[3][3]=m33
        projection.m02(m02);
        projection.m12(m12);
        projection.m22(m22);
        projection.m32(m32);
        return projection;
    }

    /**
     * 计算目标侧出口门在视图空间下的斜裁剪平面方程 {@code n·p + d = 0}，
     * 并沿出口外法线前推 {@code forwardOffset} 格，彻底裁掉与出口平面共面或微突出
     * 门框内缘的黑曜石/门框方块（消除门内画面顶部的死黑边）。
     */
    public static Vector4f destinationClipPlane(PortalGeometry destination,
                                                Vector3d cameraEye,
                                                Quaternionf viewRotation,
                                                double forwardOffset) {
        Vector3d normalWorld = destination.normal();
        Vector3d clipOrigin = new Vector3d(destination.origin()).fma(forwardOffset, normalWorld);
        Vector3d normalView = new Quaternionf(viewRotation).transform(normalWorld, new Vector3d());
        Vector3d pointView = new Quaternionf(viewRotation)
                .transform(clipOrigin.sub(cameraEye), new Vector3d());
        double d = -normalView.dot(pointView);
        return new Vector4f((float) normalView.x, (float) normalView.y, (float) normalView.z, (float) d);
    }
}
