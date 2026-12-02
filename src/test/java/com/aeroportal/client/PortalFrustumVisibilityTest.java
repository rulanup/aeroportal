package com.aeroportal.client;

import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.Pose;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.world.phys.AABB;
import org.joml.Matrix4f;
import org.joml.Quaterniond;
import org.joml.Quaternionf;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 离屏通道的视锥必须按**虚拟相机**构建，且必须真的包含虚拟相机前方的目标区块。
 *
 * <p><b>这条用例钉的是什么：</b>实机上"透过门看对面只有目标点周围一小块草地、其余全被剔除成
 * 蓝天"，根因就是离屏通道沿用了主相机的视锥。这里用两个 AABB 做正反断言：
 * <ul>
 *   <li>把区块放在<b>虚拟相机前方</b>：用离屏视锥必须可见；</li>
 *   <li>同一个区块用<b>主相机</b>视锥必须不可见（否则这条用例没有区分力——它证明的正是
 *       "两套视锥确实不同"，也就证明"沿用主视锥会把它剔掉"）。</li>
 * </ul>
 *
 * <p>用的是原版 {@link Frustum} 本身（而不是自己再写一份矩阵乘法），所以这里断言的
 * "视锥可见性"与 {@code SectionOcclusionGraphMixin} 在运行时调用的
 * {@code frustum.isVisible(aabb)} 是同一条代码路径。
 */
class PortalFrustumVisibilityTest {

    private static final Matrix4f PROJECTION =
            new Matrix4f().perspective((float) Math.toRadians(70.0), 16.0f / 9.0f, 0.05f, 1000.0f);

    private static PortalGeometry source() {
        return new PortalGeometry(new Vector3d(0, 0, 0), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
    }

    private static PortalGeometry destination() {
        return new PortalGeometry(new Vector3d(10, 0, 0), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
    }

    private static float clamp(double v) {
        return (float) Math.max(-1.0, Math.min(1.0, v));
    }

    private static Quaternionf lookAt(Vector3d eye, Vector3d target) {
        Vector3d f = new Vector3d(target).sub(eye).normalize();
        float yaw = (float) Math.toDegrees(Math.atan2(-f.x, f.z));
        float pitch = (float) Math.toDegrees(-Math.asin(clamp(f.y)));
        return PortalCameraOrientation.toRotation(new PortalCameraOrientation.YawPitchRoll(yaw, pitch, 0.0f));
    }

    /** 按原版语义构建视锥：{@code new Frustum(modelView, projection)} + {@code prepare(eye)}。 */
    private static Frustum frustum(Quaternionf rotation, Vector3d eye) {
        Matrix4f view = PortalCameraOrientation.viewMatrix(rotation);
        Frustum frustum = new Frustum(view, PROJECTION);
        frustum.prepare(eye.x, eye.y, eye.z);
        return frustum;
    }

    @Test
    void testOffscreenFrustumSeesTheDestinationWhileMainFrustumDoesNot() {
        Vector3d mainEye = new Vector3d(1, 1.6, 4);
        Vector3d mainTarget = new Vector3d(1, 1.5, 0);
        Quaternionf mainRotation = lookAt(mainEye, mainTarget);

        Pose cam = new Pose(mainEye, new Quaterniond(mainRotation));
        Pose virt = PortalCameraMath.virtualCamera(source(), destination(), cam);
        assertNotNull(virt, "相机在进入侧，虚拟相机必须存在");
        Quaternionf virtRotation = new Quaternionf(virt.rotation());
        Vector3d virtEye = virt.position();

        // 目标世界里"虚拟相机正前方 20 格"的一块区块
        Vector3d forward = virt.rotate(new Vector3d(0, 0, -1));
        Vector3d boxCenter = new Vector3d(virtEye).fma(20.0, forward);
        AABB targetSection = new AABB(
                boxCenter.x - 8, boxCenter.y - 8, boxCenter.z - 8,
                boxCenter.x + 8, boxCenter.y + 8, boxCenter.z + 8);

        Frustum offscreen = frustum(virtRotation, virtEye);
        assertTrue(offscreen.isVisible(targetSection),
                "离屏视锥必须包含虚拟相机前方的目标区块（否则门内就是一片蓝天）");

        Frustum mainView = frustum(mainRotation, mainEye);
        assertFalse(mainView.isVisible(targetSection),
                "同一区块在主相机视锥里必须不可见——这正是「沿用主视锥会把它剔掉」的证据");

        // 虚拟相机背后 20 格：离屏视锥必须剔除，避免把不必要的区段也拉进来
        Vector3d behindCenter = new Vector3d(virtEye).fma(-20.0, forward);
        AABB behind = new AABB(
                behindCenter.x - 8, behindCenter.y - 8, behindCenter.z - 8,
                behindCenter.x + 8, behindCenter.y + 8, behindCenter.z + 8);
        assertFalse(offscreen.isVisible(behind), "虚拟相机背后的区块必须被离屏视锥剔除");
    }

    /**
     * 跨区域远距离门（两门相距 &gt; 64 格）的区段收集。
     *
     * <p><b>为什么必须单独钉这一条：</b>CI 里的源门与目标门只隔 8 格，落在主相机遮挡图的
     * 同一条连通链上，于是"沿用主相机那套收集"照样能收到目标区段——缺陷被掩盖了。真实存档里
     * 两扇门可以相距上百格，目标侧区段根本不在主相机的扩散链上，门内就只剩锚点周围一小块。
     *
     * <p>这里用<b>纯视锥收集</b>（也就是 {@code aeroportal$collectPortalSections} 的做法）在
     * 目标区域铺一张区段网格，断言：虚拟视锥能收到它，主相机视锥一个都收不到。
     * 两边的差值就是"必须放弃连通扩散、改用纯视锥"的理由本身。
     */
    @Test
    void testFarDestinationSectionsAreCollectedOnlyByTheVirtualFrustum() {
        PortalGeometry src = source();
        // 目标门挪到 +X 方向 80 格，法向 +X：与源门相距远超 64 格，且与主相机朝向完全错开
        PortalGeometry farDst = new PortalGeometry(new Vector3d(80, 0, 0),
                new Vector3d(0, 0, -1), new Vector3d(0, 1, 0), 2, 3);

        Vector3d mainEye = new Vector3d(1, 1.6, 3);
        Quaternionf mainRotation = lookAt(mainEye, new Vector3d(1, 1.5, 0));
        Pose virt = PortalCameraMath.virtualCamera(src, farDst,
                new Pose(mainEye, new Quaterniond(mainRotation)));
        assertNotNull(virt, "相机在源门进入侧，虚拟相机必须存在");
        Vector3d virtEye = virt.position();
        Quaternionf virtRotation = new Quaternionf(virt.rotation());
        assertTrue(virtEye.distance(mainEye) > 64.0,
                "用例前提：两门相距必须 > 64 格，实测 " + virtEye.distance(mainEye));

        Frustum offscreen = frustum(virtRotation, virtEye);
        Frustum mainView = frustum(mainRotation, mainEye);

        // 在目标门周围铺一张 5x5x5 的区段网格（每格 16³），模拟 ViewArea 里的 RenderSection
        int collectedByVirtual = 0;
        int collectedByMain = 0;
        for (int dx = -2; dx <= 2; dx++) {
            for (int dy = -2; dy <= 2; dy++) {
                for (int dz = -2; dz <= 2; dz++) {
                    double cx = farDst.origin().x + 8 + dx * 16;
                    double cy = farDst.origin().y + 8 + dy * 16;
                    double cz = farDst.origin().z + 8 + dz * 16;
                    AABB section = new AABB(cx - 8, cy - 8, cz - 8, cx + 8, cy + 8, cz + 8);
                    if (offscreen.isVisible(section)) {
                        collectedByVirtual++;
                    }
                    if (mainView.isVisible(section)) {
                        collectedByMain++;
                    }
                }
            }
        }
        assertTrue(collectedByVirtual > 0,
                "虚拟视锥必须收到目标区域的区段（否则门内就是孤岛蓝天）");
        assertEquals(0, collectedByMain,
                "主相机视锥不该收到目标区域任何区段——差值 " + collectedByVirtual
                        + " 就是必须放弃连通扩散、改用纯视锥收集的理由");
    }

    @Test
    void testOffscreenFrustumFollowsTheVirtualCameraNotThePlayer() {
        // 玩家站在源门前；虚拟相机在目标门后。把玩家位置当作视锥基准会看不到目标区块，
        // 把虚拟相机位置当基准才看得到——两者必须给出不同结论，否则上面那条断言没有区分力。
        Vector3d mainEye = new Vector3d(1, 1.6, 4);
        Quaternionf mainRotation = lookAt(mainEye, new Vector3d(1, 1.5, 0));
        Pose virt = PortalCameraMath.virtualCamera(source(), destination(),
                new Pose(mainEye, new Quaterniond(mainRotation)));
        assertNotNull(virt);
        Vector3d virtEye = virt.position();
        Quaternionf virtRotation = new Quaternionf(virt.rotation());

        // 用**小块**（0.5 格）而不是 16 格区块：大块会同时与两个视锥相交，
        // 那样就分不出"基准点不同"造成的差别，断言会退化成恒真。
        Vector3d forward = virt.rotate(new Vector3d(0, 0, -1));
        Vector3d boxCenter = new Vector3d(virtEye).fma(2.0, forward);
        AABB target = new AABB(boxCenter.x - 0.25, boxCenter.y - 0.25, boxCenter.z - 0.25,
                boxCenter.x + 0.25, boxCenter.y + 0.25, boxCenter.z + 0.25);

        assertTrue(frustum(virtRotation, virtEye).isVisible(target),
                "以虚拟相机为基准：虚拟相机正前方 2 格的块必须可见");
        // 旋转不变、只把基准点沿前向推远 200 格：同一个块必然落到视锥背后。
        // 这一步证明"可见性由基准点决定"，而不是被旋转或投影单独决定——
        // 也就证明离屏通道必须用虚拟相机眼位去 prepare，不能沿用主相机的。
        Vector3d farOrigin = new Vector3d(virtEye).fma(200.0, forward);
        assertFalse(frustum(virtRotation, farOrigin).isVisible(target),
                "基准点沿前向推远后，同一个块必须掉出视锥");
    }
}
