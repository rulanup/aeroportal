package com.aeroportal.client;

import com.aeroportal.portal.PortalGeometry;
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
 * 斜投影的**远平面**上界回归：前方 20m/65m 的地面被映射到 {@code z_ndc > 1} 时整片被 GPU 裁掉。
 *
 * <p><b>实机缺陷</b>（探针 {@code 23:14:53.786}）：{@code oblique: applied=true
 * plane(A=0.63700 B=0.00134 C=-0.77086 D=-1.29218) forwardOffset=0.02 farScale=0.0500
 * zNdc20=5.2869 zNdc65=5.6851} —— 也就是说斜投影<b>被判为生效</b>，但 20 格与 65 格外的
 * 地面在 NDC 深度上是 5.29 / 5.69，远超 {@code z_ndc = 1}，被远裁剪面整片切掉：
 * 门内只剩近处（约 6.5m）的本地玩家与 {@code #000000} 虚空兜底块悬在蓝天里。
 *
 * <p><b>根因</b>：{@code isForwardDepthValid} 只校验了 NDC 近平面下界（{@code zNdc < -0.95}），
 * 没有校验远平面上界。{@code farPlaneSafeScale} 把缩放系数压到下限 {@code 0.05} 之后，
 * 剩余的不安全余量没有任何人检查，于是"压缩到下限却依然越界"这种自相矛盾的矩阵被当成合法输出。
 *
 * <p><b>数值上为什么是这个平面</b>：沿视线 {@code z_ndc(t) = farScale·(-c.z + c.w/t) - 1}，
 * 其中 {@code c = 2·plane/(plane·q)}。本用例的平面使 {@code plane·q ≈ +0.0111}（小正数），
 * 于是 {@code c.z ≈ -138.8}、{@code c.w ≈ -232.6}：{@code -c.z} 把整条视线的深度推到 138 附近，
 * {@code farScale} 撞到 0.05 后仍留下 {@code 0.05·138.8 - 1 ≈ 5.9} 的越界量。
 * 该平面 {@code |C| = 0.7709 > 0.30}，不触发掠射保护，所以确实会走到投影矩阵替换这一步。
 */
class ObliqueProjectionFarClipTest {

    /** 实机探针记录的观察空间裁剪平面（已通过 ensureForwardHalfSpace，C &lt; 0）。 */
    private static final Vector4f PROBE_PLANE =
            new Vector4f(0.63700f, 0.00134f, -0.77086f, -1.29218f);

    /**
     * 与 Minecraft 默认一致的标准透视（fov 70、near 0.05、far 256）。
     *
     * <p>宽高比取 1.70 而不是 16:9：探针的 {@code zNdc20=5.2869 / zNdc65=5.6851} 只有在
     * {@code m00 = 1/tan(fov/2)/aspect ≈ 0.840} 时成立（16:9 下 m00 ≈ 0.803，同一平面走的是
     * {@code plane·q < 0} 那条分支，前方被压到 {@code z_ndc < -1}，属于**近平面**越界，
     * 旧实现已经能拦下）。实机窗口宽高比没有被探针记录，1.70 是把探针数值复现到 0.05 以内的取值。
     */
    private static Matrix4f perspective(float aspect) {
        return new Matrix4f().perspective((float) Math.toRadians(70.0), aspect, 0.05f, 256.0f);
    }

    private static double zAt(Matrix4f projection, double distance) {
        return ObliqueProjection.forwardRayClipZ(projection, distance);
    }

    /**
     * 视图空间前向 {@code distance} 格处的点是否落在裁剪面<b>保留侧</b>
     * （{@code n·p + d >= 0}，{@code p = (0, 0, -distance)}）。
     *
     * <p>为什么这个判据必须在：相机在出口门后方 8 格时，视线 5 格处的点还在门平面**背后**，
     * 被斜近平面裁掉（{@code z_ndc < -1}）是**正确**行为——相机与门之间的一切本来就该裁掉。
     * 对这类点要求 {@code z_ndc >= -0.95} 会把正常姿态误判成退化。
     */
    private static boolean onKeepSide(Vector4f plane, double distance) {
        return -plane.z * distance + plane.w >= 0.0;
    }

    /**
     * 断言矩阵在 5m / 20m / 65m 三个采样点上都留在 {@code [-0.95, 0.98]} 且随距离单调递增。
     *
     * <p>下界只对**保留侧**的采样点生效（见 {@link #onKeepSide}），上界对全部采样点生效
     * （被裁掉的点 {@code z_ndc < -1}，不可能越过 +0.98）。
     */
    private static void assertForwardSamplesInRange(Matrix4f projection, Vector4f plane, String where) {
        double z5 = zAt(projection, 5.0);
        double z20 = zAt(projection, 20.0);
        double z65 = zAt(projection, 65.0);
        String detail = where + " z5=" + z5 + " z20=" + z20 + " z65=" + z65
                + " plane=(" + plane.x + "," + plane.y + "," + plane.z + "," + plane.w + ")";
        assertTrue(Double.isFinite(z5) && Double.isFinite(z20) && Double.isFinite(z65),
                "采样点必须有限：" + detail);
        if (onKeepSide(plane, 5.0)) {
            assertTrue(z5 >= ObliqueProjection.FORWARD_SAMPLE_MIN_Z_NDC,
                    "保留侧 5m 处被斜近平面裁空：" + detail);
        }
        if (onKeepSide(plane, 20.0)) {
            assertTrue(z20 >= ObliqueProjection.FORWARD_SAMPLE_MIN_Z_NDC,
                    "保留侧 20m 处被斜近平面裁空：" + detail);
        }
        if (onKeepSide(plane, 65.0)) {
            assertTrue(z65 >= ObliqueProjection.FORWARD_SAMPLE_MIN_Z_NDC,
                    "保留侧 65m 处被斜近平面裁空：" + detail);
        }
        assertTrue(z20 <= ObliqueProjection.FORWARD_SAMPLE_MAX_Z_NDC,
                "20m 处越过远平面：" + detail);
        assertTrue(z65 <= ObliqueProjection.FORWARD_SAMPLE_MAX_Z_NDC,
                "65m 处越过远平面：" + detail);
        assertTrue(z5 <= z20 && z20 <= z65,
                "前向深度必须随距离单调递增：" + detail);
    }

    /**
     * 直接复现探针工况：同一个平面 + 同一套标准透视参数，{@code applyValidatedOrNull} 必须返回
     * {@code null}（回退标准对称透视），而不是返回一个把 20m/65m 地面全裁掉的矩阵。
     *
     * <p>修复前（提交 2c2296e）这个断言是红的：宽高比 1.70 时它返回非 null，
     * {@code z5=3.5907 z20=5.3272 z65=5.7279}，与探针的 5.2869 / 5.6851 是同一现象。
     */
    @Test
    void probePlaneFallsBackInsteadOfClippingTheWholeFarField() {
        // 前提：这个平面不属于掠射（|C| = 0.7709 > 0.30），否则根本走不到矩阵替换，工况就没复现
        assertNotNull(ObliqueProjection.ensureForwardHalfSpace(new Vector4f(PROBE_PLANE)),
                "探针平面 |C|=0.7709 不属于掠射，必须能通过 ensureForwardHalfSpace");
        assertTrue(Math.abs(PROBE_PLANE.z) >= ObliqueProjection.GRAZING_BEHIND_CAMERA_Z_EPSILON,
                "用例前提：|C| 必须越过次级掠射保护");

        assertNull(ObliqueProjection.applyValidatedOrNull(perspective(1.70f), new Vector4f(PROBE_PLANE)),
                "探针工况必须判定为退化并回退标准透视（远平面上界越界）");
        assertEquals(1.0f, ObliqueProjection.lastFarScale, 1e-6f,
                "回退时 lastFarScale 必须归 1.0，否则探针会把上一扇门的缩放当成这一扇的读数");

        // 同一平面在 16:9 下是另一条退化分支（plane·q < 0，前方被压到 z_ndc < -1），也必须 null
        assertNull(ObliqueProjection.applyValidatedOrNull(perspective(16.0f / 9.0f), new Vector4f(PROBE_PLANE)),
                "同一平面的近平面越界分支同样必须回退");
    }

    /**
     * 性质测试：<b>返回值非 null ⇒ 保留侧的采样点全部落在 [MIN, MAX]，且三个采样点单调递增</b>。
     *
     * <p>扫描覆盖 {@code |C| ∈ [0.18, 1]}、{@code D ∈ [-3, 3]}、偏航角 0~88°、俯仰角 ±40°，
     * 也就是"任意斜角 + 任意前推量"这个二维空间。修复前该网格有 703 组被接受、其中 41 组越界
     * （最坏 {@code z65 = 616.4}）；修复后 652 组被接受、越界 0 组。
     */
    @Test
    void acceptedProjectionKeepsEveryForwardSampleInsideDepthRange() {
        Matrix4f base = perspective(1.70f);
        int accepted = 0;
        for (double yawDeg = 0.0; yawDeg <= 88.0; yawDeg += 4.0) {
            for (double pitchDeg = -40.0; pitchDeg <= 40.0; pitchDeg += 8.0) {
                double yaw = Math.toRadians(yawDeg);
                double pitch = Math.toRadians(pitchDeg);
                double nx = Math.sin(yaw) * Math.cos(pitch);
                double ny = Math.sin(pitch);
                double nz = -Math.cos(yaw) * Math.cos(pitch);
                for (double d = -3.0; d <= 3.0001; d += 0.5) {
                    Vector4f plane = new Vector4f((float) nx, (float) ny, (float) nz, (float) d);
                    if (ObliqueProjection.ensureForwardHalfSpace(plane) == null) {
                        continue;
                    }
                    Matrix4f acceptedProjection = ObliqueProjection.applyValidatedOrNull(base, plane);
                    if (acceptedProjection == null) {
                        continue;
                    }
                    accepted++;
                    assertForwardSamplesInRange(acceptedProjection, plane,
                            String.format(java.util.Locale.ROOT,
                                    "yaw=%.0f pitch=%.0f D=%.2f", yawDeg, pitchDeg, d));
                }
            }
        }
        assertTrue(accepted > 200,
                "被接受的样本太少（" + accepted + "），说明退化成了一律回退，断言没有区分力");
    }

    /**
     * 远平面**极端角点**也必须留在深度范围内，而不只是视线上的三个点。
     *
     * <p>这是"压缩到下限 0.05 却依然越界"的直接判据：从输出矩阵反解出 {@code c}（第三行 = c - 第四行，
     * 第四行未被改动），再看视锥内 {@code (c·p)/w} 的极值。因为 {@code (c·p)/w = K + c.w/t} 对 t 单调，
     * 极值只可能在 {@code t→1}（{@code c.w > 0}）或 {@code t = far}（{@code c.w <= 0}）取到。
     *
     * <p>它同时守住 {@code MIN_FAR_SCALE} 这个下限：任何把它继续调低的改动都会在这里先红
     * （修复前该网格 703 组里有 41 组在这个判据下越界，最坏 {@code z65 = 616.4}）。
     */
    @Test
    void acceptedProjectionKeepsTheFrustumExtremeInsideTheDepthRange() {
        Matrix4f base = perspective(1.70f);
        int accepted = 0;
        for (double yawDeg = 0.0; yawDeg <= 88.0; yawDeg += 4.0) {
            for (double pitchDeg = -40.0; pitchDeg <= 40.0; pitchDeg += 8.0) {
                double yaw = Math.toRadians(yawDeg);
                double pitch = Math.toRadians(pitchDeg);
                Vector4f plane = new Vector4f(
                        (float) (Math.sin(yaw) * Math.cos(pitch)),
                        (float) Math.sin(pitch),
                        (float) (-Math.cos(yaw) * Math.cos(pitch)),
                        0.0f);
                for (double d = -3.0; d <= 3.0001; d += 0.5) {
                    plane.w = (float) d;
                    if (ObliqueProjection.ensureForwardHalfSpace(plane) == null) {
                        continue;
                    }
                    Matrix4f acceptedProjection = ObliqueProjection.applyValidatedOrNull(base, plane);
                    if (acceptedProjection == null) {
                        continue;
                    }
                    accepted++;
                    double ratio = extremeRatio(base, acceptedProjection);
                    assertTrue(Double.isFinite(ratio) && ratio <= 2.0 + 1.0e-2,
                            String.format(java.util.Locale.ROOT,
                                    "远平面极端角点越界：yaw=%.0f pitch=%.0f D=%.2f ratio=%.4f"
                                            + "（z_ndc 极值 = %.4f > 1）",
                                    yawDeg, pitchDeg, d, ratio, ratio - 1.0));
                }
            }
        }
        assertTrue(accepted > 200, "被接受的样本太少（" + accepted + "），断言没有区分力");
    }

    /** 视锥内 {@code (c·p)/w} 的极值（{@code z_ndc = 极值 - 1}，所以极值必须 ≤ 2）。 */
    private static double extremeRatio(Matrix4f base, Matrix4f oblique) {
        double tanX = 1.0 / base.m00();
        double tanY = 1.0 / base.m11();
        double far = base.m32() / (base.m22() + 1.0);
        // 第三行 = c - 第四行；第四行（m03/m13/m23/m33）未被替换 → c = row2 + row3
        double cx = oblique.m02() + base.m03();
        double cy = oblique.m12() + base.m13();
        double cz = oblique.m22() + base.m23();
        double cw = oblique.m32() + base.m33();
        double corner = Math.abs(cx) * tanX + Math.abs(cy) * tanY - cz;
        return corner + (cw <= 0.0 ? cw / far : cw);
    }

    /**
     * 不回归：常规正面门必须**继续**走斜裁剪，不能被"一律回退"这种退化修法掩盖。
     *
     * <p>三组工况都取自真机常见姿态：门平面在相机前方 1 / 2 / 4 格（前推 0.02 与 0.56 两种），
     * 其中 1 格那一组的 {@code zNdc20 ≈ 0.9}，正是既有无障碍工况的代表值。
     */
    @Test
    void frontalDoorAtCommonDistancesStillApplies() {
        Matrix4f base = perspective(1.70f);

        Matrix4f oneBlock = ObliqueProjection.applyValidatedOrNull(base, new Vector4f(0.0f, 0.0f, -1.0f, -1.0f));
        assertNotNull(oneBlock, "门在相机前方 1 格（zNdc20≈0.9）必须仍然走斜裁剪");
        double z20 = zAt(oneBlock, 20.0);
        assertTrue(z20 >= 0.8 && z20 <= ObliqueProjection.FORWARD_SAMPLE_MAX_Z_NDC,
                "该工况的 zNdc20 应仍在 0.9 附近，实测 " + z20);
        assertForwardSamplesInRange(oneBlock, new Vector4f(0.0f, 0.0f, -1.0f, -1.0f), "frontal 1 block");

        Matrix4f twoBlocks = ObliqueProjection.applyValidatedOrNull(base, new Vector4f(0.0f, 0.0f, -1.0f, -2.0f));
        assertNotNull(twoBlocks, "门在相机前方 2 格必须仍然走斜裁剪");
        assertForwardSamplesInRange(twoBlocks, new Vector4f(0.0f, 0.0f, -1.0f, -2.0f), "frontal 2 blocks");

        // 走真实入口 destinationClipPlane：出口门在原点、法向 +Z，虚拟相机在其背面 4 格、微俯视
        PortalGeometry dst = new PortalGeometry(new Vector3d(0, 0, 0),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2.0, 3.0);
        Vector3d eye = new Vector3d(0.4, 1.5, -4.0);
        Quaternionf viewRotation = new Quaternionf()
                .rotationY((float) Math.PI).rotateX((float) Math.toRadians(-3.0)).conjugate();
        Vector4f plane = ObliqueProjection.destinationClipPlane(dst, eye, viewRotation, 0.56);
        assertNotNull(plane, "非退化几何必须给出裁剪平面");
        Matrix4f real = ObliqueProjection.applyValidatedOrNull(base, plane);
        assertNotNull(real, "常规门内前向视角（4 格外、微俯视）必须仍然走斜裁剪");
        assertForwardSamplesInRange(real, plane, "destinationClipPlane 4 blocks");

        // 相机在出口门后方 8 格：视线 5 格处的点还在门平面**背后**，被斜近平面裁掉是正确的。
        // 这条用例钉住"下界只对保留侧生效"这个语义——若有人把下界改成对三个采样点无条件生效，
        // 这类完全正常的姿态会被误判成退化（实测 420 组常规姿态里 168 组会中招，等于 40% 的门内
        // 画面退回标准透视、重新露出目标门框的黑曜石）。
        Vector3d farEye = new Vector3d(0.0, 1.5, -8.0);
        Vector4f farPlane = ObliqueProjection.destinationClipPlane(dst, farEye, viewRotation, 0.02);
        assertNotNull(farPlane, "8 格外同样必须给出裁剪平面");
        assertTrue(!onKeepSide(farPlane, 5.0), "用例前提：8 格外时视线 5 格处位于门平面背后");
        Matrix4f farReal = ObliqueProjection.applyValidatedOrNull(base, farPlane);
        assertNotNull(farReal, "相机在门后 8 格时 5m 采样点被裁是正确的，不得因此判定退化");
        assertForwardSamplesInRange(farReal, farPlane, "destinationClipPlane 8 blocks");
    }

    /**
     * 常量契约：上界必须与下界对偶、且落在 (0.9, 1.0) 这个"贴近 1 但不等于 1"的区间里；
     * 缩放下限不许低于 0.05（再低就是把深度范围压成一条线，代价比回退标准透视更大）。
     */
    @Test
    void depthRangeConstantsStayConsistent() {
        assertEquals(-0.95, ObliqueProjection.FORWARD_SAMPLE_MIN_Z_NDC, 1e-9,
                "下界是既有回归断言的一部分，不得改动");
        assertEquals(0.98, ObliqueProjection.FORWARD_SAMPLE_MAX_Z_NDC, 1e-9,
                "上界必须留 0.02 余量：z_ndc=1 就是 GPU 远裁剪面本身，贴着它没有浮点余量");
        assertTrue(ObliqueProjection.FORWARD_SAMPLE_MAX_Z_NDC < 1.0,
                "上界必须严格小于 1，否则等于没查");
        assertTrue(ObliqueProjection.MIN_FAR_SCALE >= 0.05f,
                "缩放下限不得低于 0.05：低于它时深度分辨率已经压到不可用，应回退标准透视");
        assertTrue(ObliqueProjection.MIN_FAR_SCALE < 1.0f, "缩放下限必须小于 1");
    }
}
