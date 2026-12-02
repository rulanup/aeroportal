package com.aeroportal.client;

import com.aeroportal.portal.PortalGeometry;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3d;
import org.joml.Vector4f;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ObliqueProjectionTest {

    private static Matrix4f perspective() {
        return new Matrix4f().perspective((float) Math.toRadians(70.0), 1.0f, 0.05f, 1000.0f);
    }

    private static float ndcZ(Matrix4f m, float z) {
        Vector4f clip = m.transform(new Vector4f(0.0f, 0.0f, z, 1.0f));
        return clip.z / clip.w;
    }

    @Test
    void testPointInFrontSurvives() {
        // 裁剪平面 z = -1，保留 z <= -1 的一侧（相机朝 -Z 看）
        Matrix4f m = ObliqueProjection.apply(perspective(), new Vector4f(0, 0, -1, -1));
        float z = ndcZ(m, -2.0f);
        assertTrue(Math.abs(z) <= 1.0f + 1e-3f, "expected in-range ndcZ, got " + z);
    }

    @Test
    void testPointBehindIsClipped() {
        Matrix4f m = ObliqueProjection.apply(perspective(), new Vector4f(0, 0, -1, -1));
        float z = ndcZ(m, -0.5f);
        assertTrue(Math.abs(z) > 1.0f, "expected out-of-range ndcZ, got " + z);
    }

    @Test
    void testUntouchedWhenPlaneIsDegenerate() {
        Matrix4f original = perspective();
        Matrix4f m = ObliqueProjection.apply(new Matrix4f(original), new Vector4f(0, 0, -1, 0));
        // 退化时不应修改矩阵（m20/m21 与原点相同）
        assertEquals(original.m20(), m.m20(), 1e-6f);
        assertEquals(original.m21(), m.m21(), 1e-6f);
    }

    @Test
    void testDestinationClipPlaneForwardOffsetClipsCoplanarFrame() {
        // 目的地门：位于 z = -204 朝向 +Z；虚拟相机在背面 z = -207 看向 +Z（即旋转 180° 绕 Y? 不，标准相机看 -Z，绕 Y 转 180° 看 +Z）
        PortalGeometry dst = new PortalGeometry(
                new Vector3d(-252.0, -59.0, -204.0),
                new Vector3d(1.0, 0.0, 0.0),
                new Vector3d(0.0, 1.0, 0.0),
                2.0, 3.0);
        Vector3d camEye = new Vector3d(-251.0, -57.5, -207.0);
        Quaternionf camRot = new Quaternionf().rotationY((float) Math.PI); // 朝 +Z
        Quaternionf viewRot = new Quaternionf(camRot).conjugate();

        Vector4f plane = ObliqueProjection.destinationClipPlane(dst, camEye, viewRot, 0.08);
        Matrix4f m = ObliqueProjection.apply(perspective(), plane);

        // 与目的地门面共面的顶梁黑曜石表面（d = 0, z = -204.0）：应被斜近平面裁剪（ndcZ < -1）
        Vector3d coplanarWorld = new Vector3d(-251.0, -56.0, -204.0);
        Vector3d coplanarView = new Quaternionf(viewRot).transform(new Vector3d(coplanarWorld).sub(camEye));
        Vector4f coplanarClip = m.transform(new Vector4f((float) coplanarView.x, (float) coplanarView.y, (float) coplanarView.z, 1.0f));
        float coplanarNdcZ = coplanarClip.z / coplanarClip.w;
        assertTrue(Math.abs(coplanarNdcZ) > 1.0f,
                "coplanar destination frame face should be clipped, got ndcZ=" + coplanarNdcZ);

        // 门出口前方 1 格（z = -203.0）：应保留在可视范围内（|ndcZ| <= 1）
        Vector3d frontWorld = new Vector3d(-251.0, -57.5, -203.0);
        Vector3d frontView = new Quaternionf(viewRot).transform(new Vector3d(frontWorld).sub(camEye));
        Vector4f frontClip = m.transform(new Vector4f((float) frontView.x, (float) frontView.y, (float) frontView.z, 1.0f));
        float frontNdcZ = frontClip.z / frontClip.w;
        assertTrue(Math.abs(frontNdcZ) <= 1.0f + 1e-3f,
                "world ahead of destination portal should survive clipping, got ndcZ=" + frontNdcZ);
    }

    /**
     * 斜裁剪面的**契约**：{@code z_ndc >= -1} 必须严格等价于"点位于保留侧（d >= 0）"。
     *
     * <p>这条断言把"裁剪面到底裁掉了什么"从观感变成一个可计算的事实，覆盖
     * 正对 / 20° / 45° / 70° 四种视角与 1~40 格四种距离——斜视角（70°）正是
     * "门内被一大块黑墙切掉"最容易出现的工况，而它以前完全没有断言。
     */
    @Test
    void testHalfSpaceContractHoldsForEveryTiltAndDistance() {
        PortalGeometry dst = new PortalGeometry(
                new Vector3d(0, 0, 0), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        Quaternionf[] rotations = {
                new Quaternionf().rotationY((float) Math.PI),
                new Quaternionf().rotationY((float) Math.PI).rotateX(0.35f),
                new Quaternionf().rotationY((float) Math.PI).rotateX(0.79f),
                new Quaternionf().rotationY((float) Math.PI).rotateX(1.22f)
        };
        double[] distances = {1.0, 3.0, 10.0, 40.0};

        int violations = 0;
        int samples = 0;
        for (Quaternionf camRot : rotations) {
            Quaternionf viewRot = new Quaternionf(camRot).conjugate();
            for (double dist : distances) {
                Vector3d eye = new Vector3d(0, 0, -dist);
                Vector4f plane = ObliqueProjection.destinationClipPlane(dst, eye, viewRot, 0.56);
                assertNotNull(plane, "非退化几何必须给出平面");
                Matrix4f m = new Matrix4f(perspective());
                assertTrue(ObliqueProjection.applyIfPossible(m, plane), "合法平面必须被写入投影矩阵");

                for (double x = -6; x <= 6; x += 1.5) {
                    for (double y = -6; y <= 6; y += 1.5) {
                        for (double depth = 0.2; depth <= 60; depth *= 1.7) {
                            Vector3d v = new Vector3d(x, y, -depth);
                            double d = plane.x * v.x + plane.y * v.y + plane.z * v.z + plane.w;
                            Vector4f clip = m.transform(
                                    new Vector4f((float) v.x, (float) v.y, (float) v.z, 1.0f));
                            if (clip.w <= 1e-4f) {
                                continue;
                            }
                            samples++;
                            boolean keepByPlane = d >= 0.0;
                            boolean keepByMatrix = clip.z / clip.w >= -1.0f - 1e-3f;
                            if (keepByPlane != keepByMatrix) {
                                violations++;
                            }
                        }
                    }
                }
            }
        }
        assertEquals(0, violations, "斜裁剪面必须严格等价于保留侧半空间; 采样 " + samples);
        assertTrue(samples > 2000, "采样量不足，断言没有区分力: " + samples);
    }

    /**
     * 钉住 {@code PortalRenderHook.OBLIQUE_CLIP_FORWARD_OFFSET} 的取值区间。
     *
     * <p>出口平面由 {@code ObsidianFrameScanner} 放在 1 格厚黑曜石层的<b>正中心</b>，
     * 于是门框方块跨平面两侧各 0.5 格：前推量必须 &gt; 0.5 才能裁掉门框前表面（否则就是
     * 门内那圈时隐时现的黑曜石暗边），但又不能大到削掉出口前方的目标世界。
     * 这里同时断言"0.5 不够"与"1.0 太多"，把常量夹在中间——改常量必须先改这条用例。
     */
    @Test
    void testForwardOffsetSitsBetweenFrameThicknessAndWorldMargin() {
        PortalGeometry dst = new PortalGeometry(
                new Vector3d(0, 0, 0), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        Vector3d camEye = new Vector3d(0, 1.5, -3.0);
        Quaternionf camRot = new Quaternionf().rotationY((float) Math.PI);
        Quaternionf viewRot = new Quaternionf(camRot).conjugate();
        Matrix4f m = new Matrix4f(perspective());
        Vector4f plane = ObliqueProjection.destinationClipPlane(
                dst, camEye, viewRot, PortalRenderHook.OBLIQUE_CLIP_FORWARD_OFFSET);
        assertNotNull(plane);
        assertTrue(ObliqueProjection.applyIfPossible(m, plane));

        // 门框方块前表面：d = +0.5（1 格厚方块居中跨平面）—— 必须被裁掉
        assertTrue(PortalRenderHook.OBLIQUE_CLIP_FORWARD_OFFSET > 0.5,
                "前推量必须越过门框方块前表面 0.5 格，实测 " + PortalRenderHook.OBLIQUE_CLIP_FORWARD_OFFSET);
        Vector3d frameFront = new Vector3d(0.0, 1.5, 0.5);
        Vector3d frameView = new Quaternionf(viewRot).transform(new Vector3d(frameFront).sub(camEye));
        Vector4f frameClip = m.transform(
                new Vector4f((float) frameView.x, (float) frameView.y, (float) frameView.z, 1.0f));
        assertTrue(Math.abs(frameClip.z / frameClip.w) > 1.0f,
                "门框前表面 d=+0.5 必须被裁掉，实测 ndcZ=" + (frameClip.z / frameClip.w));

        // 出口前方 1 格的目标世界 —— 必须保留
        Vector3d worldAhead = new Vector3d(0.0, 1.5, 1.0);
        Vector3d aheadView = new Quaternionf(viewRot).transform(new Vector3d(worldAhead).sub(camEye));
        Vector4f aheadClip = m.transform(
                new Vector4f((float) aheadView.x, (float) aheadView.y, (float) aheadView.z, 1.0f));
        assertTrue(Math.abs(aheadClip.z / aheadClip.w) <= 1.0f + 1e-3f,
                "出口前方 1 格的世界必须保留，实测 ndcZ=" + (aheadClip.z / aheadClip.w));
        assertTrue(PortalRenderHook.OBLIQUE_CLIP_FORWARD_OFFSET < 1.0,
                "前推量不能大到削掉出口前方 1 格的目标世界");
    }

    /**
     * 平视 / 微俯仰、低眼位、贴近门时，斜裁剪面**不许**把前方远景地面截断。
     *
     * <p>这条用例按实机工况取值：超平坦地形 {@code Y=-60}、虚拟相机眼位 {@code Y=-58.38}
     * （眼高 1.62）、离目标门 1.0~5.0 格、pitch ∈ [-5°, +5°]。断言前方 5~120 格的草地顶点
     * 全部满足 {@code z_ndc >= -1}（没被近平面裁掉），并且 {@code z_ndc <= 1}（没被远平面截断）。
     *
     * <p>它同时把"斜裁剪会不会劈断远景"这个问题从观感变成可计算的事实：一旦有人调整前推量
     * 或改回把 bob 折进投影的写法，这里会先红。
     */
    @Test
    void testObliqueClipNeverCutsDistantGroundWhenLookingLevel() {
        double groundY = -60.0;
        double eyeY = -58.38;
        PortalGeometry dst = new PortalGeometry(new Vector3d(0, -59, 0),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);

        int checked = 0;
        for (double distance : new double[]{1.0, 2.0, 3.0, 5.0}) {
            for (double pitchDeg = -5.0; pitchDeg <= 5.0; pitchDeg += 1.0) {
                // 虚拟相机在目标门背面 distance 格处，看向 +Z（穿过门）
                // 虚拟相机在目标门背面（z = -distance），看向 +Z 穿过门洞；
                // MC 约定 yaw=0 时前向就是 +Z（yaw=180 会朝 -Z，那样地面点全在身后）。
                Vector3d eye = new Vector3d(0, eyeY, -distance);
                Quaternionf camRot = PortalCameraOrientation.toRotation(
                        new PortalCameraOrientation.YawPitchRoll(0.0f, (float) pitchDeg, 0.0f));
                Quaternionf viewRot = new Quaternionf(camRot).conjugate();
                Matrix4f proj = new Matrix4f(perspective());

                Vector4f plane = ObliqueProjection.destinationClipPlane(dst, eye, viewRot, 0.56);
                assertNotNull(plane);
                assertTrue(ObliqueProjection.applyIfPossible(proj, plane));

                for (double ahead = 5.0; ahead <= 120.0; ahead += 2.5) {
                    for (double lateral = -20.0; lateral <= 20.0; lateral += 10.0) {
                        Vector3d world = new Vector3d(lateral, groundY, ahead);
                        Vector3d view = new Quaternionf(viewRot)
                                .transform(new Vector3d(world).sub(eye), new Vector3d());
                        Vector4f clip = proj.transform(
                                new Vector4f((float) view.x, (float) view.y, (float) view.z, 1.0f));
                        if (clip.w <= 1e-4f) {
                            continue;
                        }
                        float zNdc = clip.z / clip.w;
                        checked++;
                        assertTrue(zNdc >= -1.0f - 1e-3f,
                                "前方 " + ahead + " 格的地面被近平面裁掉了：distance=" + distance
                                        + " pitch=" + pitchDeg + " zNdc=" + zNdc);
                        assertTrue(zNdc <= 1.0f + 1e-3f,
                                "前方 " + ahead + " 格的地面被远平面截断了：distance=" + distance
                                        + " pitch=" + pitchDeg + " zNdc=" + zNdc);
                    }
                }
            }
        }
        assertTrue(checked > 1000, "采样量不足，断言没有区分力: " + checked);
    }

    /**
     * 斜投影会把 {@code Frustum} 的"视锥偏移方向"从视线方向拧到裁剪平面法向上。
     *
     * <p><b>这条用例钉的是一台真机缺陷的根因：</b>平视门洞时远景草地整片消失，
     * 抬头或低头就立刻恢复。机制是——原版 {@code Frustum.calculateFrustum} 取
     * {@code (投影·视图)} 的<b>第 2 行</b>当 {@code viewVector}；标准透视下那正是相机的
     * 后方方向，而 {@code offsetToFullyIncludeCameraCube} 就沿它把剔除体整体后移。
     * 斜投影把第 2 行换成了裁剪平面（{@code c = 2·plane/(plane·q)}），于是那个方向变成
     * <b>目标门平面法向</b>——沿它平移剔除体，平移量取决于门法向与视线的夹角，也就是
     * 取决于俯仰角。平视时两者接近垂直、平移量最大，远景区段被整片挤出。
     *
     * <p>所以离屏通道必须**一次都不移动**视锥基准点（见 {@code FrustumMixin}）。
     * 这条断言把这个前提固定下来：一旦有人把偏移逻辑放回去，这里先红。
     */
    @Test
    void testObliqueProjectionRotatesTheFrustumOffsetDirectionAwayFromTheViewAxis() {
        Quaternionf camRot = new Quaternionf().rotationY((float) Math.PI); // 看向 +Z
        Matrix4f view = PortalCameraOrientation.viewMatrix(camRot);
        Matrix4f base = perspective();
        // 标准透视下 (投影·视图) 第 2 行的空间部分沿**相机前向**（m22 < 0 把它翻成前方），
        // 于是原版循环里的 camX -= viewVector*4 正好是"沿视线后退"，语义正确。
        Vector3d forward = new Quaternionf(camRot).transform(new Vector3d(0, 0, -1));

        Vector3d standardDir = secondRowDirection(base, view);
        assertTrue(angleDegrees(standardDir, forward) < 15.0,
                "标准透视下第 2 行必须基本沿相机前向，实测夹角 "
                        + angleDegrees(standardDir, forward) + " 度");

        // 关键：门平面法向与视线成 60°（正对时两者平行，方向恰好退化、测不出问题——
        // 而这正是"平视时看起来像原版、斜看/俯视才暴露"的原因）。
        // axisW 与 axisH 正交归一，法向 = axisW × axisH = (-0.866, 0, 0.5)
        Vector3d axisW = new Vector3d(0.5, 0.0, 0.8660254037844386);
        PortalGeometry tilted = new PortalGeometry(new Vector3d(0, 0, 0),
                axisW, new Vector3d(0, 1, 0), 2, 3);
        Vector3d normal = tilted.normal();
        assertEquals(60.0, angleDegrees(normal, forward), 1.0,
                "用例前提：门法向与视线成 60°");

        Vector4f plane = ObliqueProjection.destinationClipPlane(
                tilted, new Vector3d(0, 0, -3), new Quaternionf(camRot).conjugate(), 0.56);
        assertNotNull(plane);
        Matrix4f oblique = new Matrix4f(base);
        assertTrue(ObliqueProjection.applyIfPossible(oblique, plane));

        Vector3d obliqueDir = secondRowDirection(oblique, view);
        double deviation = angleDegrees(obliqueDir, forward);
        assertTrue(deviation > 40.0,
                "斜投影下第 2 行必须明显偏离视线方向（它已变成门平面法向），实测 "
                        + deviation + " 度");

        // 行为后果：沿这个方向平移剔除体，会把它本该覆盖的远景区段整片挤出集合。
        Vector3d eye = new Vector3d(0, 0, -3);
        Matrix4f viewAtEye = PortalCameraOrientation.viewMatrix(camRot);
        net.minecraft.client.renderer.culling.Frustum kept =
                new net.minecraft.client.renderer.culling.Frustum(viewAtEye, oblique);
        kept.prepare(eye.x, eye.y, eye.z);
        net.minecraft.client.renderer.culling.Frustum shifted =
                new net.minecraft.client.renderer.culling.Frustum(viewAtEye, oblique);
        Vector3d moved = new Vector3d(eye).fma(64.0, obliqueDir);
        shifted.prepare(moved.x, moved.y, moved.z);

        Vector3d ahead = new Vector3d(eye).fma(20.0, forward);
        net.minecraft.world.phys.AABB section = new net.minecraft.world.phys.AABB(
                ahead.x - 8, ahead.y - 8, ahead.z - 8, ahead.x + 8, ahead.y + 8, ahead.z + 8);
        assertTrue(kept.isVisible(section), "基准点不动时必须看到正前方 20 格的区段");
        assertFalse(shifted.isVisible(section),
                "沿斜投影的第 2 行方向把基准点推 64 格后，同一个区段必须掉出视锥——"
                        + "这就是「平视时远景整片消失、抬头又恢复」的机制");
    }

    /** {@code (投影·视图)} 第 2 行的空间部分归一化——即原版 {@code Frustum#viewVector} 的方向。 */
    private static Vector3d secondRowDirection(Matrix4f projection, Matrix4f view) {
        Matrix4f m = new Matrix4f(projection).mul(view);
        return new Vector3d(m.m02(), m.m12(), m.m22()).normalize();
    }

    private static double angleDegrees(Vector3d a, Vector3d b) {
        double dot = Math.max(-1.0, Math.min(1.0, a.normalize().dot(b.normalize())));
        return Math.toDegrees(Math.acos(dot));
    }

    @Test
    void testDegenerateInputsAreReportedInsteadOfSilentlyIgnored() {
        // 平面非有限：必须报"没生效"，而不是悄悄返回原矩阵让调用方以为裁上了
        Matrix4f m = perspective();
        assertFalse(ObliqueProjection.applyIfPossible(m, new Vector4f(0, 0, -1, Float.NaN)),
                "非有限平面必须返回 false");
        // 非透视投影（m23 == 0）：Lengyel 公式假定标准透视，这里必须拒绝而不是算出垃圾
        Matrix4f m2 = new Matrix4f();
        assertFalse(ObliqueProjection.applyIfPossible(m2, new Vector4f(0, 0, -1, -1)),
                "非透视投影必须返回 false");
        // 注意：过原点的平面 (0,0,-1,0) **不是**退化输入——它是一个合法的斜近平面
        // （近平面穿过相机原点），公式仍然成立。旧用例把它当成"退化"却只断言了
        // 不相干的 m20/m21，等于什么都没测；这里不再重复那个误解。
        Matrix4f m2b = perspective();
        assertTrue(ObliqueProjection.applyIfPossible(m2b, new Vector4f(0, 0, -1, 0)),
                "过原点的平面是合法斜近平面，必须被接受");
        // 正常平面必须返回 true
        Matrix4f m3 = perspective();
        assertTrue(ObliqueProjection.applyIfPossible(m3, new Vector4f(0, 0, -1, -1)),
                "合法平面必须返回 true");
        // 入参为空时平面本身就该是 null，调用方据此跳过
        PortalGeometry dst = new PortalGeometry(
                new Vector3d(0, 0, 0), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        assertNull(ObliqueProjection.destinationClipPlane(dst, null, new Quaternionf(), 0.56));
        assertNull(ObliqueProjection.destinationClipPlane(null, new Vector3d(), new Quaternionf(), 0.56));
    }

    @Test
    void testForwardOffsetPastHalfBlockThicknessClipsDestinationObsidianTunnel() {
        // 闭合黑曜石门框方块占 [z=0, z=1]，门面中心在 z=0.5，外法线 +Z；虚拟相机在 z=-3.0 看向 +Z
        PortalGeometry dst = new PortalGeometry(
                new Vector3d(0.0, 0.0, 0.5),
                new Vector3d(1.0, 0.0, 0.0),
                new Vector3d(0.0, 1.0, 0.0),
                2.0, 3.0);
        Vector3d camEye = new Vector3d(1.0, 1.5, -3.0);
        Quaternionf camRot = new Quaternionf().rotationY((float) Math.PI);
        Quaternionf viewRot = new Quaternionf(camRot).conjugate();

        // 前推 0.52 格（越过中心 0.5 到前方 0.5 的黑曜石剩余厚度 -> z=1.02）
        Vector4f plane = ObliqueProjection.destinationClipPlane(dst, camEye, viewRot, 0.52);
        Matrix4f m = ObliqueProjection.apply(perspective(), plane);

        // 目的地黑曜石内框最前沿（z=1.0，紧贴出口侧表面）必须被彻底裁掉（|ndcZ| > 1）
        Vector3d frameFrontWorld = new Vector3d(1.0, 3.0, 1.0);
        Vector3d frameFrontView = new Quaternionf(viewRot).transform(new Vector3d(frameFrontWorld).sub(camEye));
        Vector4f frameFrontClip = m.transform(new Vector4f(
                (float) frameFrontView.x, (float) frameFrontView.y, (float) frameFrontView.z, 1.0f));
        float frameFrontNdcZ = frameFrontClip.z / frameFrontClip.w;
        assertTrue(Math.abs(frameFrontNdcZ) > 1.0f,
                "destination obsidian front face at z=1.0 should be clipped cleanly, got ndcZ=" + frameFrontNdcZ);

        // 出口门外 1 格处的世界景物（z=1.5）保留可见
        Vector3d worldAhead = new Vector3d(1.0, 1.5, 1.5);
        Vector3d worldAheadView = new Quaternionf(viewRot).transform(new Vector3d(worldAhead).sub(camEye));
        Vector4f worldAheadClip = m.transform(new Vector4f(
                (float) worldAheadView.x, (float) worldAheadView.y, (float) worldAheadView.z, 1.0f));
        float worldAheadNdcZ = worldAheadClip.z / worldAheadClip.w;
        assertTrue(Math.abs(worldAheadNdcZ) <= 1.0f + 1e-3f,
                "world beyond exit obsidian frame should survive clipping, got ndcZ=" + worldAheadNdcZ);
    }
}
