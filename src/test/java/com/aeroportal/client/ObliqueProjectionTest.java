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
