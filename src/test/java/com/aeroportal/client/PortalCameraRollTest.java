package com.aeroportal.client;

import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.Pose;
import net.minecraft.client.Camera;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Quaterniond;
import org.joml.Quaternionf;
import org.joml.Vector3d;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 斜门（任意平面）的虚拟相机必须带 roll —— 纯数学回归，不需要客户端。
 *
 * <p><b>这条测试补的是一个真实存在过的盲区</b>：旧实现把虚拟相机四元数压成 yaw/pitch
 * 两个标量（{@code atan2(-forward.x, forward.z)} / {@code -asin(forward.y)}），roll 恒为 0。
 * 轴对齐的门，虚拟相机恰好没有 roll，所以 {@code inside=577 / outside=0} 那套 xvfb 像素断言
 * 抓不到它；任意平面的门一定带 roll（两侧基底之间的相对旋转是任意旋转），
 * 门内画面会绕视线歪掉、斜裁剪面也跟着错位。
 *
 * <p><b>为什么这些断言有意义</b>：相机三元组是唯一能写进 {@code Camera} 的姿态通道，
 * 而 {@code Camera#setRotation} 的构造是 {@code rotationYXZ(π − yaw, −pitch, −roll)}。
 * 因此"四元数 → 三元组 → 四元数"必须是恒等映射，视图矩阵必须与直接用四元数构造的一致。
 * 这里断言的就是这条往返链，加上"压平路径在 roll ≠ 0 时确实不同"的回归锚点。
 */
class PortalCameraRollTest {

    /** 一个"带 roll 的相机四元数"：按 Minecraft 相机自己的约定造，避免两套约定互相对照。 */
    private static Quaternionf rolledCamera(float yaw, float pitch, float roll) {
        return PortalCameraOrientation.toRotation(new PortalCameraOrientation.YawPitchRoll(yaw, pitch, roll));
    }

    /** 两个视图矩阵在同一方向上的夹角（度）：用来衡量"画面歪了多少"。 */
    private static float angleBetween(Matrix4f first, Matrix4f second, float x, float y, float z) {
        Vector3f a = first.transformDirection(new Vector3f(x, y, z)).normalize();
        Vector3f b = second.transformDirection(new Vector3f(x, y, z)).normalize();
        return angleBetween(a, b);
    }

    private static float angleBetween(Vector3f a, Vector3f b) {
        Vector3f u = new Vector3f(a).normalize();
        Vector3f v = new Vector3f(b).normalize();
        return (float) Math.toDegrees(Math.acos(Math.max(-1.0, Math.min(1.0, u.dot(v)))));
    }

    /** 相机在世界的朝向（不是视图空间的方向）：前向与上方向。 */
    private static Vector3f worldDirection(Quaternionf rotation, float x, float y, float z) {
        return new Quaternionf(rotation).transform(new Vector3f(x, y, z));
    }

    @Test
    void testViewMatrixMapsCameraForwardToNegativeZ() {
        // 视图矩阵是相机旋转的共轭：世界坐标里的前向必须落到视图空间的 -Z
        Quaternionf camera = rolledCamera(37.0f, -22.0f, 41.0f);
        Vector3f worldForward = new Quaternionf(camera).transform(new Vector3f(0.0f, 0.0f, -1.0f));
        Vector3f inViewSpace = PortalCameraOrientation.viewMatrix(camera).transformDirection(worldForward);
        assertEquals(-1.0f, inViewSpace.z, 1e-5f, "相机前向必须映射到视图空间的 -Z");
        assertEquals(0.0f, inViewSpace.x, 1e-5f);
        assertEquals(0.0f, inViewSpace.y, 1e-5f);
    }

    @Test
    void testEulerTriplePreservesTheWholeRotation() {
        // 四元数 → 相机三元组 → 四元数：必须还原，roll 不能在中途蒸发
        Quaternionf camera = rolledCamera(37.0f, -22.0f, 41.0f);
        PortalCameraOrientation.YawPitchRoll angles = PortalCameraOrientation.fromRotation(camera);
        Quaternionf rebuilt = PortalCameraOrientation.toRotation(angles);

        assertEquals(1.0, Math.abs(camera.dot(rebuilt)), 1e-5,
                "三元组必须无损表达虚拟相机姿态，分解结果 = " + angles);
        assertTrue(Math.abs(angles.roll()) > 5.0f,
                "这条用例本身要带 roll，否则测不到东西；分解出的 roll = " + angles.roll());
    }

    @Test
    void testViewMatrixMatchesDirectQuaternionConstruction() {
        // 需求原话：新代码算出的视图矩阵，与直接用四元数构造的矩阵一致。
        // 中间那条"三元组"就是实际跑进 Camera 的路径，所以对拍必须穿过它。
        Quaternionf camera = rolledCamera(37.0f, -22.0f, 41.0f);
        Matrix4f viaCameraAngles = PortalCameraOrientation.viewMatrix(
                PortalCameraOrientation.toRotation(PortalCameraOrientation.fromRotation(camera)));
        Matrix4f direct = new Matrix4f().rotation(new Quaternionf(camera).conjugate());

        assertTrue(direct.equals(viaCameraAngles, 1e-5f),
                "经过相机三元组重建的视图矩阵必须与四元数直构的一致");
    }

    @Test
    void testLegacyYawPitchPathMatchesWhenThereIsNoRoll() {
        // 轴对齐的门：虚拟相机没有 roll，压平路径与完整路径等价 ——
        // 这解释了为什么当年只覆盖正对相机的像素断言发现不了这个 bug。
        Quaternionf camera = rolledCamera(37.0f, -22.0f, 0.0f);
        Matrix4f exact = PortalCameraOrientation.viewMatrix(
                PortalCameraOrientation.toRotation(PortalCameraOrientation.fromRotation(camera)));
        Matrix4f legacy = PortalCameraOrientation.viewMatrix(
                PortalCameraOrientation.toRotation(PortalCameraOrientation.yawPitchFromForward(camera)));

        assertTrue(exact.equals(legacy, 1e-4f), "roll = 0 时两条路径必须一致");
    }

    @Test
    void testLegacyYawPitchPathLosesRoll() {
        // 回归锚点：压平路径在 roll ≠ 0 时结果**必须不同**。
        // 如果哪天有人把 fromRotation 改回"只取朝向"，上面那条等价断言会过、
        // 这条会挂 —— 它就钉住了这个 bug 不会再被引进来。
        Quaternionf camera = rolledCamera(37.0f, -22.0f, 41.0f);
        Quaternionf exactRotation = PortalCameraOrientation.toRotation(
                PortalCameraOrientation.fromRotation(camera));
        Quaternionf legacyRotation = PortalCameraOrientation.toRotation(
                PortalCameraOrientation.yawPitchFromForward(camera));

        // 朝向一致：这正是它难以察觉的原因 —— 门内确实"看到对的地方"，只是画面是歪的。
        // 注意要比较**相机的世界朝向**，而不是视图空间里的某个世界方向：
        // 后者在两条路径之间本来就会差一个 roll，拿它做判据会得到错误的结论。
        float forwardAngle = angleBetween(
                worldDirection(camera, 0.0f, 0.0f, -1.0f),
                worldDirection(legacyRotation, 0.0f, 0.0f, -1.0f));
        assertTrue(forwardAngle < 0.5f,
                "两条路径的朝向应当一致，否则这条用例测的就不是 roll；实测偏差 " + forwardAngle + " 度");

        float tilt = angleBetween(
                worldDirection(camera, 0.0f, 1.0f, 0.0f),
                worldDirection(legacyRotation, 0.0f, 1.0f, 0.0f));
        assertTrue(tilt > 20.0f,
                "压平路径必须丢掉 roll：上方向应偏 41 度，实测只有 " + tilt + " 度");
    }

    @Test
    void testReflectivePoseWriteReachesTheCamera() {
        // 反射是这条实现里唯一"看不见"的环节：拿不到 protected 的 setPosition/setRotation，
        // 相机就只剩 yaw/pitch（且位置会叠上玩家眼高）。这里直接对真实的 Camera 断言，
        // 让这一环也变成可回归的，而不是只能靠人工验收。
        assertTrue(PortalCameraPose.available(), "Camera#setPosition/setRotation 必须能被解析到");

        Camera camera = new Camera();
        Quaternionf rotation = rolledCamera(37.0f, -22.0f, 41.0f);
        PortalCameraOrientation.YawPitchRoll angles = PortalCameraOrientation.fromRotation(rotation);
        assertTrue(PortalCameraPose.apply(camera, new Vec3(1.5, 2.5, -3.5), angles), "姿态必须被完整写入");

        assertEquals(1.5, camera.getPosition().x, 1e-6);
        assertEquals(2.5, camera.getPosition().y, 1e-6);
        assertEquals(-3.5, camera.getPosition().z, 1e-6);
        assertEquals(1.0, Math.abs(new Quaternionf(camera.rotation()).dot(rotation)), 1e-5,
                "写进相机的四元数必须等于虚拟相机的完整姿态（含 roll）");
        assertTrue(Math.abs(camera.getRoll()) > 5.0f,
                "相机的 roll 通道必须真的被用上，实测 " + camera.getRoll());
    }

    @Test
    void testTiltedPortalVirtualCameraIsReallyRolled() {
        // 走真实链路：斜着的目标门 → 镜像变换 → 虚拟相机四元数。
        // 这条用例证明"任意平面"场景下 roll 真的非零，前几条不是凭空造的数学。
        PortalGeometry source = new PortalGeometry(
                new Vector3d(0, 0, 0), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        // 目标门的高度轴不再是世界 Y：这就是"斜着放的门"
        Vector3d axisH = new Vector3d(0.35, 1.0, 0.20).normalize();
        Vector3d axisW = new Vector3d(1.0, 0.0, 0.0)
                .sub(new Vector3d(axisH).mul(axisH.dot(new Vector3d(1.0, 0.0, 0.0))))
                .normalize();
        PortalGeometry target = new PortalGeometry(new Vector3d(10, 2, 3), axisW, axisH, 2, 3);

        Pose camera = new Pose(new Vector3d(1, 1, 2), new Quaterniond());
        Pose virtual = PortalCameraMath.virtualCamera(source, target, camera);
        assertNotNull(virtual, "相机在门的进入侧，应当能算出虚拟相机");

        Quaternionf virtualRotation = new Quaternionf(virtual.rotation());
        Quaternionf rebuilt = PortalCameraOrientation.toRotation(
                PortalCameraOrientation.fromRotation(virtualRotation));
        assertEquals(1.0, Math.abs(virtualRotation.dot(rebuilt)), 1e-5,
                "斜门的虚拟相机姿态必须能被相机三元组完整表达");

        float tilt = angleBetween(
                PortalCameraOrientation.viewMatrix(virtualRotation),
                PortalCameraOrientation.viewMatrix(PortalCameraOrientation.toRotation(
                        PortalCameraOrientation.yawPitchFromForward(virtualRotation))),
                0.0f, 1.0f, 0.0f);
        assertTrue(tilt > 10.0f, "斜门的虚拟相机应当明显带 roll，实测倾角只有 " + tilt + " 度");
    }
}
