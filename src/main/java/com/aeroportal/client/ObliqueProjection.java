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

    /** 原地修改并返回 {@code projection}（等价于 {@link #applyIfPossible}，但丢弃"是否生效"这一位）。 */
    public static Matrix4f apply(Matrix4f projection, Vector4f plane) {
        applyIfPossible(projection, plane);
        return projection;
    }

    /**
     * 原地把近平面换成 {@code plane}，并<b>报告是否真的生效</b>。
     *
     * <p><b>为什么必须回报这一位：</b>本方法有若干退化出口（矩阵/平面非有限、标准透视分量缺失、
     * 平面与近平面近平行导致 {@code dot ≈ 0}）。这些出口原来只是"静默返回原矩阵"，
     * 而静默失效的表现就是<b>门内突然出现一大块目标门框的黑曜石</b>——现象与"裁剪面算错"
     * 完全一样，排查时会去怀疑数学，而真正的原因在这里根本没执行。
     * 调用方拿到 {@code false} 就能把它记进诊断位（{@code PortalRenderHook.lastObliqueApplied}），
     * 让"斜裁剪没生效"变成可观测事实而不是靠肉眼猜。
     *
     * @return true 表示投影矩阵的第三行已被替换（近平面 = 给定平面）
     */
    public static boolean applyIfPossible(Matrix4f projection, Vector4f plane) {
        if (!PortalFrustumGuard.isFiniteMatrix(projection) || !PortalFrustumGuard.isFiniteVector(plane)) {
            return false;
        }
        if (Math.abs(projection.m00()) < 1e-9f
                || Math.abs(projection.m11()) < 1e-9f
                || Math.abs(projection.m23()) < 1e-9f) {
            return false;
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
            return false; // 退化：平面与近平面平行且过原点，或产生非有限值，保持原样
        }

        Vector4f c = new Vector4f(plane).mul(2.0f / dot);
        float m02 = c.x - projection.m03();
        float m12 = c.y - projection.m13();
        float m22 = c.z - projection.m23();
        float m32 = c.w - projection.m33();
        if (!Float.isFinite(m02) || !Float.isFinite(m12) || !Float.isFinite(m22) || !Float.isFinite(m32)) {
            return false;
        }

        // 第三行 = c - 第四行：P[3][0]=m03, P[3][1]=m13, P[3][2]=m23, P[3][3]=m33
        projection.m02(m02);
        projection.m12(m12);
        projection.m22(m22);
        projection.m32(m32);
        return true;
    }

    /**
     * 计算目标侧出口门在视图空间下的斜裁剪平面方程 {@code n·p + d = 0}，
     * 并沿出口外法线前推 {@code forwardOffset} 格，彻底裁掉与出口平面共面或微突出
     * 门框内缘的黑曜石/门框方块（消除门内画面顶部的死黑边）。
     *
     * <p>保留侧是 {@code n·p + d >= 0}，即<b>沿出口外法线那一侧</b>——也就是"出口门前方的目标世界"。
     * 虚拟相机永远落在出口门的<b>背面</b>（{@code d < 0}），所以这条平面同时做到两件事：
     * 裁掉相机与出口平面之间的门框/墙体，保留透过门洞能看到的目标世界。
     *
     * @return 视图空间平面；几何退化（非有限值、法向为零）时返回 {@code null}，
     *         调用方必须据此跳过斜裁剪而不是拿一个坏平面去改投影矩阵
     */
    public static Vector4f destinationClipPlane(PortalGeometry destination,
                                                Vector3d cameraEye,
                                                Quaternionf viewRotation,
                                                double forwardOffset) {
        if (destination == null || cameraEye == null || viewRotation == null) {
            return null;
        }
        Vector3d normalWorld = destination.normal();
        Vector3d clipOrigin = new Vector3d(destination.origin()).fma(forwardOffset, normalWorld);
        Vector3d normalView = new Quaternionf(viewRotation).transform(normalWorld, new Vector3d());
        Vector3d pointView = new Quaternionf(viewRotation)
                .transform(clipOrigin.sub(cameraEye), new Vector3d());
        double d = -normalView.dot(pointView);
        Vector4f plane = new Vector4f((float) normalView.x, (float) normalView.y, (float) normalView.z, (float) d);
        return PortalFrustumGuard.isFiniteVector(plane) ? plane : null;
    }
}
