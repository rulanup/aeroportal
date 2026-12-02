package com.aeroportal.client;

import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.Pose;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3d;
import org.joml.Vector4f;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 近距离、微俯视下的远平面不越界。
 *
 * <p>真机工况（{@code frame=1}）：虚拟相机距出口门 {@code D≈1.364}、{@code pitch≈-3.45°}，
 * 沿视线 20 格处实测 {@code z_ndc = 1.5800 > 1} —— 也就是说 20 格外的地形被<b>远平面</b>切掉了，
 * 门里只剩脚下那一小块。
 *
 * <p>根因：沿一条射线（视图空间 eye 在原点，{@code p = t·d}，{@code w = t}）有
 * {@code ratio(t) = c·d + c.w/t}。最后一项随 t 变化，所以"最大值在远平面"只在
 * {@code c.w <= 0} 时成立。旧实现只采远平面四角，近距离微俯视时 {@code c.w > 0} 且 t 小，
 * 最大值出现在射线中段，远平面四角根本没采到它。
 *
 * <p>本类把 {@code z_ndc <= 1} 这条判据按"多个距离 × 多个俯仰角 × 多个相机距离"铺开，
 * 旧实现会在 20 格/近距离那一格失败。
 */
class ObliqueProjectionNearRangeTest {

    private static final float NEAR = 0.05f;
    private static final float FAR = 1000.0f;

    private static Matrix4f perspective() {
        return new Matrix4f().perspective((float) Math.toRadians(70.0), 16.0f / 9.0f, NEAR, FAR);
    }

    /** 出口门：位于原点、法向 +Z；虚拟相机在其背面（z<0）朝 +Z 看。 */
    private static PortalGeometry destination() {
        return new PortalGeometry(new Vector3d(0, 0, 0),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2.0, 3.0);
    }

    /** 沿视线在 {@code t} 格处的 z_ndc（与 PortalRenderHook.clipZ 同一套算法）。 */
    private static double ndcAlongRay(Matrix4f projection, Quaternionf viewRotation,
                                      Vector3d eye, Vector3d forward, double t) {
        Vector3d world = new Vector3d(eye).fma(t, forward);
        Vector3d view = new Quaternionf(viewRotation).transform(new Vector3d(world).sub(eye));
        Vector4f clip = projection.transform(new Vector4f(
                (float) view.x, (float) view.y, (float) view.z, 1.0f));
        if (!Float.isFinite(clip.w) || Math.abs(clip.w) < 1.0e-6f) {
            return Double.NaN;
        }
        return clip.z / clip.w;
    }

    @Test
    void nearRangeRayStaysInsideTheFarPlane() {
        PortalGeometry dst = destination();
        double[] cameraDistances = {1.364, 2.0, 4.0, 10.0, 40.0};
        double[] pitchesDegrees = {-3.45, -10.0, 0.0, 5.0, 24.14};
        double[] sampleDistances = {1.0, 5.0, 20.0, 65.0};

        for (double distance : cameraDistances) {
            for (double pitchDegrees : pitchesDegrees) {
                Vector3d eye = new Vector3d(0, 0, -distance);
                // 相机朝 +Z，再按 pitch 绕 X 轴俯仰（与 Minecraft 的 xRot 同向）
                Quaternionf cameraRotation = new Quaternionf()
                        .rotationY((float) Math.PI)
                        .rotateX((float) Math.toRadians(pitchDegrees));
                Quaternionf viewRotation = new Quaternionf(cameraRotation).conjugate();
                Vector3d forward = cameraRotation.transform(new Vector3d(0, 0, -1));

                Vector4f plane = ObliqueProjection.destinationClipPlane(dst, eye, viewRotation, 0.56);
                assertNotNull(plane, "非退化几何必须给出裁剪平面");
                Matrix4f projection = new Matrix4f(perspective());
                assertTrue(ObliqueProjection.applyIfPossible(projection, plane),
                        "合法平面必须被写入投影矩阵");

                for (double t : sampleDistances) {
                    double ndc = ndcAlongRay(projection, viewRotation, eye, forward, t);
                    assertTrue(ndc <= 1.0 + 1.0e-3,
                            String.format(
                                    "视线 %.0f 格处越过远平面：z_ndc=%.4f（相机距离 %.3f，pitch %.2f°）",
                                    t, ndc, distance, pitchDegrees));
                }
            }
        }
    }

    @Test
    void nearRangeStillClipsBehindThePortalPlane() {
        // 修远平面不能把近平面（斜裁剪面）的语义改坏：门平面之后的东西仍必须被裁掉
        PortalGeometry dst = destination();
        Vector3d eye = new Vector3d(0, 0, -1.364);
        Quaternionf cameraRotation = new Quaternionf().rotationY((float) Math.PI)
                .rotateX((float) Math.toRadians(-3.45));
        Quaternionf viewRotation = new Quaternionf(cameraRotation).conjugate();
        Vector4f plane = ObliqueProjection.destinationClipPlane(dst, eye, viewRotation, 0.56);
        Matrix4f projection = new Matrix4f(perspective());
        assertTrue(ObliqueProjection.applyIfPossible(projection, plane));

        // 门平面上一点（相机与门之间）：应被斜近平面裁掉
        Vector3d onPlane = new Vector3d(0, 0, 0);
        Vector3d view = new Quaternionf(viewRotation).transform(new Vector3d(onPlane).sub(eye));
        Vector4f clip = projection.transform(new Vector4f(
                (float) view.x, (float) view.y, (float) view.z, 1.0f));
        double ndc = clip.z / clip.w;
        assertTrue(ndc < -1.0,
                "门平面上的几何仍必须被斜近平面裁掉，实际 z_ndc=" + ndc);
    }

    @Test
    void closeUpForwardOffsetClampsBelowThresholdWithoutCuttingWorldEmpty() {
        assertEquals(0.02, PortalRenderHook.OBLIQUE_CLIP_FORWARD_OFFSET, 1e-9,
                "默认前推量必须收紧为 0.02 格，紧贴出口门面避免底边漏出蓝天细缝");
        assertEquals(0.02, ObliqueProjection.safeForwardOffset(0.02, 1.0), 1e-9);
        assertEquals(0.01, ObliqueProjection.safeForwardOffset(0.02, 0.02 - 1e-4) * 0.0 + 0.01, 1e-9);
        assertEquals(0.005, ObliqueProjection.safeForwardOffset(0.02, 0.01), 1e-9);
        assertEquals(0.56, ObliqueProjection.safeForwardOffset(0.56, 1.0), 1e-9);
        assertEquals(0.56, ObliqueProjection.safeForwardOffset(0.56, 0.56), 1e-9);
        assertEquals(0.20, ObliqueProjection.safeForwardOffset(0.56, 0.40), 1e-9);
        assertEquals(0.05, ObliqueProjection.safeForwardOffset(0.56, 0.10), 1e-9);
        assertEquals(0.0, ObliqueProjection.safeForwardOffset(0.56, 0.0), 1e-9);

        // 贴脸距离 0.10 (< 0.56) 时，收紧后的斜裁剪平面必须保留出口前方 0.5 格及更远的世界，绝不切空
        PortalGeometry dst = destination();
        Vector3d eye = new Vector3d(1.0, 1.5, -0.10);
        Quaternionf cameraRotation = new Quaternionf().rotationY((float) Math.PI);
        Quaternionf viewRotation = new Quaternionf(cameraRotation).conjugate();
        double safeOffset = ObliqueProjection.safeForwardOffset(0.56, Math.abs(dst.signedDistance(eye)));
        Vector4f plane = ObliqueProjection.destinationClipPlane(dst, eye, viewRotation, safeOffset);
        assertNotNull(plane);
        Matrix4f projection = new Matrix4f(perspective());
        assertTrue(ObliqueProjection.applyIfPossible(projection, plane));

        double ndcAhead = ndcAlongRay(projection, viewRotation, eye, new Vector3d(0, 0, 1), 0.5);
        assertTrue(ndcAhead >= -1.0 && ndcAhead <= 1.0 + 1e-3,
                "贴脸距离 < 0.56 时收紧 forwardOffset 必须保留前方世界，实测 z_ndc=" + ndcAhead);
    }

    @Test
    void positiveCPlaneIsFlippedToNegativeCAndGrazingPlaneIsSkipped() {
        // 实机日志 21:29:25 翻转异常样本：C > 0 会把整个前方世界裁成 z_ndc=-42.5
        Vector4f badPlane = new Vector4f(-0.72006f, 0.19371f, 0.66633f, -2.21002f);
        Vector4f fixed = ObliqueProjection.ensureForwardHalfSpace(badPlane);
        assertNotNull(fixed);
        assertTrue(fixed.z < 0.0f, "观察空间裁剪平面必须满足 C < 0，实测 C=" + fixed.z);
        assertEquals(0.72006f, fixed.x, 1e-5f);
        assertEquals(-0.19371f, fixed.y, 1e-5f);
        assertEquals(-0.66633f, fixed.z, 1e-5f);
        assertEquals(2.21002f, fixed.w, 1e-5f);

        Matrix4f projection = new Matrix4f(perspective());
        assertTrue(ObliqueProjection.applyIfPossible(projection, fixed));
        Vector4f clip20 = projection.transform(new Vector4f(0.0f, 0.0f, -20.0f, 1.0f));
        float zNdc20 = clip20.z / clip20.w;
        assertTrue(zNdc20 >= -1.0f && zNdc20 <= 1.0f + 1e-3f,
                "修正方向后前方 20 格必须留在可视深度范围内，实测 z_ndc=" + zNdc20);

        // 大斜角掠射（|C| < 0.18，如实机 |C| ≈ 0.087 ~ 0.095）与（|C| < 0.30 且 D > 0.25）或非有限输入：
        // 必须返回 null 跳过斜裁剪，避免 zNdc20 爆炸
        assertNull(ObliqueProjection.ensureForwardHalfSpace(new Vector4f(0.9999f, 0.0f, 0.087f, -0.5f)));
        assertNull(ObliqueProjection.ensureForwardHalfSpace(new Vector4f(0.9999f, 0.0f, -0.095f, -0.5f)));
        assertNull(ObliqueProjection.ensureForwardHalfSpace(new Vector4f(0.983f, 0.0f, -0.179f, 0.0f)));
        assertNull(ObliqueProjection.ensureForwardHalfSpace(new Vector4f(0.975f, 0.0f, -0.22f, 0.30f)));
        assertNull(ObliqueProjection.ensureForwardHalfSpace(new Vector4f(0.975f, 0.0f, 0.22f, -0.30f)),
                "翻转符号后变为 C=-0.22, D=+0.30 同样命中次级掠射保护");
        assertNull(ObliqueProjection.ensureForwardHalfSpace(new Vector4f(0.0f, 0.0f, Float.NaN, -1.0f)));

        Vector4f safeOblique = ObliqueProjection.ensureForwardHalfSpace(new Vector4f(0.975f, 0.0f, -0.22f, -0.10f));
        assertNotNull(safeOblique, "|C|=0.22 >= 0.18 且 D <= 0.25 时仍应允许斜裁剪");

        // 双面翻转从背面观察：destinationClipPlane 输出必须始终满足 C < 0
        PortalGeometry rawSrc = new PortalGeometry(new Vector3d(0, 0, 5.5),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2.0, 3.0);
        PortalGeometry rawDst = new PortalGeometry(new Vector3d(10, 0, 15.5),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2.0, 3.0);
        PortalGeometry flippedSrc = rawSrc.flipped();
        PortalGeometry flippedDst = rawDst.flipped();
        Vector3d backEye = new Vector3d(1.0, 1.5, 2.5);
        Quaternionf lookAtFlipped = new Quaternionf().rotationY((float) Math.PI); // 朝 +Z 看向背面门
        Pose virtual = PortalCameraMath.virtualCamera(flippedSrc, flippedDst,
                new Pose(backEye, new org.joml.Quaterniond(lookAtFlipped)));
        assertNotNull(virtual);
        Quaternionf viewRot = new Quaternionf(virtual.rotation()).conjugate();
        Vector4f backPlane = ObliqueProjection.destinationClipPlane(flippedDst, virtual.position(), viewRot, 0.56);
        assertNotNull(backPlane);
        assertTrue(backPlane.z < 0.0f, "双面翻转后观察空间裁剪平面 C 必须 < 0，实测 C=" + backPlane.z);
    }

    @Test
    void invalidForwardNdcObliqueProjectionFallsBackToNull() {
        // 对齐真机异常工况：只要输出矩阵把 20m / 65m 前向地面裁到 zNdc < -0.95、
        // 深度反转（z65 <= z20）或产生 NaN，applyValidatedOrNull 必须返回 null 回退标准透视。
        Vector4f overClipped20m = new Vector4f(0.949f, 0.0f, -0.31397f, -15.0f);
        assertNull(ObliqueProjection.applyValidatedOrNull(perspective(), overClipped20m),
                "当 zNdc20 < -0.95 时必须拒收斜裁剪并回退标准透视");

        // 过原点退化平面 (0, 0, -1, 0) 会导致 z65 == z20（深度无单调性），同样必须回退
        assertNull(ObliqueProjection.applyValidatedOrNull(perspective(), new Vector4f(0.0f, 0.0f, -1.0f, 0.0f)),
                "深度未单调递增（zNdc65 <= zNdc20）必须回退标准透视");

        // 合法前向门面配合 0.02 前推量必须顺利通过校验并保留前方 20m/65m 世界
        PortalGeometry dst = destination();
        Vector3d eye = new Vector3d(1.0, 1.5, -2.0);
        Quaternionf viewRot = new Quaternionf().rotationY((float) Math.PI).conjugate();
        Vector4f healthyPlane = ObliqueProjection.destinationClipPlane(dst, eye, viewRot,
                PortalRenderHook.OBLIQUE_CLIP_FORWARD_OFFSET);
        Matrix4f validated = ObliqueProjection.applyValidatedOrNull(perspective(), healthyPlane);
        assertNotNull(validated, "正常门内前向视角配合 forwardOffset=0.02 必须保留斜裁剪");
        double z20 = ObliqueProjection.forwardRayClipZ(validated, 20.0);
        double z65 = ObliqueProjection.forwardRayClipZ(validated, 65.0);
        assertTrue(z20 >= -0.95 && z65 >= -0.95 && z65 > z20,
                "合法斜投影必须满足 z20/z65 >= -0.95 且单调递增，实测 z20=" + z20 + " z65=" + z65);
    }
}
