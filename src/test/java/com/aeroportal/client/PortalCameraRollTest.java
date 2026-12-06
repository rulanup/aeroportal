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
import static org.junit.jupiter.api.Assertions.assertFalse;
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

    // ------------------------------------------------------------------
    // 穿门侧倾包络（PortalCameraRollController）
    //
    // 这个类是纯静态标量状态：用例之间会串味，所以每条用例开头都先 reset() 再 setEnabled(true)。
    // 断言分两类——一类钉曲线形状（起点幅值 / 半程衰减 / 收尾时机），一类钉"越界与坏输入
    // 永远不会变成歪掉的相机"，后者才是这个功能真正的风险面。
    // ------------------------------------------------------------------

    @Test
    void rollStartsAtTheInjectedAngle() {
        PortalCameraRollController.reset();
        PortalCameraRollController.setEnabled(true);
        long t0 = 1_000_000_000L;
        float injected = (float) Math.toRadians(10.0);

        PortalCameraRollController.begin(injected, t0);

        float atStart = PortalCameraRollController.roll(t0);
        assertEquals(injected, atStart, 1e-4f,
                "包络起点必须等于注入角度，实测 " + atStart + " 弧度（期望 " + injected + "）");
    }

    @Test
    void rollDecaysExponentiallyWithinTheWindow() {
        PortalCameraRollController.reset();
        PortalCameraRollController.setEnabled(true);
        long t0 = 5_000_000_000L;
        PortalCameraRollController.begin((float) Math.toRadians(10.0), t0);

        // 半程 t = 0.5：幅值 = 起始 * exp(-DECAY_RATE * 0.5) = 10 * exp(-2.3) ≈ 1.0026 度
        float half = PortalCameraRollController.roll(t0 + PortalCameraRollController.DURATION_NANOS / 2);
        double expectedHalfDegrees = 10.0 * Math.exp(-2.3);
        assertEquals(expectedHalfDegrees, Math.toDegrees(half), 0.01,
                "半程必须落在指数衰减上（t=0.5 时为起始的 e^-2.3 ≈ 10%），实测 "
                        + Math.toDegrees(half) + " 度");

        // 同一时刻线性衰减会给出 5 度：这一条把"指数"与"线性"分开，衰减律改错必红
        assertTrue(Math.toDegrees(half) < 2.0,
                "半程残余必须远小于线性衰减的 5 度，实测 " + Math.toDegrees(half) + " 度");

        assertEquals(0.0f, PortalCameraRollController.roll(t0 + PortalCameraRollController.DURATION_NANOS), 0.0f,
                "包络到 DURATION 必须正好收干净（返回 0，而不是 e^-4.6 的 1% 残量）");

        // 收尾时状态要自己清掉：调用方不需要额外的"结束判定"
        assertEquals(0.0f, PortalCameraRollController.roll(t0 + PortalCameraRollController.DURATION_NANOS / 2), 0.0f,
                "越过 DURATION 之后必须持续为 0（内部已 reset，而不是靠时间差碰巧很小）");
    }

    @Test
    void rollIsClampedToTheMaximum() {
        PortalCameraRollController.reset();
        PortalCameraRollController.setEnabled(true);
        long t0 = 9_000_000_000L;

        PortalCameraRollController.begin((float) Math.toRadians(90.0), t0);
        assertEquals(PortalCameraRollController.MAX_ROLL, PortalCameraRollController.roll(t0), 1e-4f,
                "超过上限的注入角度必须在起点就被钳到 MAX_ROLL");

        // 钳制不是"起点钳一次"：整段窗口逐点采样，任何时刻都不许越界
        for (int step = 0; step <= 10; step++) {
            float current = PortalCameraRollController.roll(
                    t0 + PortalCameraRollController.DURATION_NANOS * step / 10L);
            assertTrue(Math.abs(current) <= PortalCameraRollController.MAX_ROLL,
                    "t = " + (step / 10.0) + " 时侧倾越界：" + current + " 弧度");
        }

        // 反向注入同样要钳：|roll| 的契约不区分符号
        PortalCameraRollController.begin((float) Math.toRadians(-90.0), t0);
        assertEquals(-PortalCameraRollController.MAX_ROLL, PortalCameraRollController.roll(t0), 1e-4f,
                "反向超限同样钳到 -MAX_ROLL");
        assertTrue(Math.abs(PortalCameraRollController.roll(t0 + PortalCameraRollController.DURATION_NANOS / 4))
                        <= PortalCameraRollController.MAX_ROLL,
                "反向包络在中途也不得越界");
    }

    @Test
    void disabledControllerNeverRolls() {
        PortalCameraRollController.reset();
        PortalCameraRollController.setEnabled(true);
        long t0 = 42_000_000_000L;

        PortalCameraRollController.setEnabled(false);
        assertFalse(PortalCameraRollController.enabled(), "setEnabled(false) 之后 enabled() 必须为 false");

        PortalCameraRollController.begin((float) Math.toRadians(10.0), t0);
        assertEquals(0.0f, PortalCameraRollController.roll(t0), 0.0f,
                "总开关关闭时，即使包络被 arm 了也不许输出侧倾");

        PortalCameraRollController.setEnabled(true);
        assertTrue(PortalCameraRollController.enabled(), "setEnabled(true) 之后 enabled() 必须为 true");
        // 重新启用后的第一帧也必须是 0：禁用期间不得遗留一段"可复活"的包络，
        // 否则玩家一打开开关就先吃一记来路不明的侧倾。
        assertEquals(0.0f, PortalCameraRollController.roll(t0), 0.0f,
                "重新启用后不得把禁用期间遗留的包络放出来（禁用必须把状态清干净）");
    }

    @Test
    void rollForCrossingUsesLateralRatioAndSign() {
        PortalCameraRollController.reset();
        PortalCameraRollController.setEnabled(true);

        // 速度全在横向：等于"斜着擦过门面"，侧倾取到上限
        assertEquals(PortalCameraRollController.MAX_ROLL,
                PortalCameraRollController.rollForCrossing(5.0, 0.0, 1.0), 1e-4f,
                "纯横向穿越必须给满 MAX_ROLL");

        // 正对门穿过：没有横向分量就不该歪
        assertEquals(0.0f, PortalCameraRollController.rollForCrossing(0.0, 5.0, 1.0), 1e-6f,
                "纯法向穿越不得侧倾");

        // 符号只由 sideSign 决定，幅值不受它影响
        assertEquals(-PortalCameraRollController.MAX_ROLL,
                PortalCameraRollController.rollForCrossing(5.0, 0.0, -1.0), 1e-4f,
                "sideSign 取负时幅值相同、方向相反");

        // 坏输入不许变成歪相机：NaN 必须退化成 0，而不是把 NaN 传进相机姿态
        assertEquals(0.0f, PortalCameraRollController.rollForCrossing(Double.NaN, 1.0, 1.0), 0.0f,
                "NaN 横向速度必须退化为 0");

        // 顺带钉住"返回值恒在 ±MAX_ROLL 内"这个显式契约
        double[] laterals = {0.1, 1.0, 3.0, 7.0, 1.0e6};
        double[] normals = {0.0, 0.5, 2.0, 1.0e6};
        double[] signs = {-1.0, 0.0, 1.0};
        for (double lateral : laterals) {
            for (double normal : normals) {
                for (double sign : signs) {
                    float value = PortalCameraRollController.rollForCrossing(lateral, normal, sign);
                    assertTrue(Math.abs(value) <= PortalCameraRollController.MAX_ROLL,
                            "lateral=" + lateral + " normal=" + normal + " sign=" + sign
                                    + " 时越界：" + value + " 弧度");
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // 混合朝向门对（水平 ↔ 竖直 90° 旋转）基准脉冲（rollForMixedOrientationCrossing）
    // ------------------------------------------------------------------

    @Test
    void mixedOrientationZeroLateralSpeedStillGetsBaselinePulse() {
        PortalCameraRollController.reset();
        PortalCameraRollController.setEnabled(true);

        // 对零横向速度调用“普通”换算：没有混合朝向补偿时必须是 0（对照组）。
        assertEquals(0.0f, PortalCameraRollController.rollForCrossing(0.0, 5.0, 1.0), 1e-6f,
                "普通换算下纯法向穿越不得侧倾（对照组）");

        // 混合朝向门对：同样零横向速度，但门对本身做了 90° 旋转，必须拿到保底基准脉冲。
        float mixed = PortalCameraRollController.rollForMixedOrientationCrossing(0.0, 5.0, 1.0);
        assertEquals(PortalCameraRollController.MIXED_ORIENTATION_BASELINE_ROLL, mixed, 1e-4f,
                "垂直自由落体穿地板门（横向速度≈0）必须拿到混合门对的保底基准脉冲，而不是 0");
        assertTrue(Math.toDegrees(mixed) >= 12.0 && Math.toDegrees(mixed) <= 15.0,
                "保底基准脉冲必须落在需求的 12°~15° 区间，实测 " + Math.toDegrees(mixed) + " 度");
    }

    @Test
    void mixedOrientationBaselineRollNeverExceedsMaxRoll() {
        PortalCameraRollController.reset();
        PortalCameraRollController.setEnabled(true);

        // 速度分量已经顶到 MAX_ROLL，叠加基准脉冲后仍必须被钳制在上限内，不得突破 18°。
        float value = PortalCameraRollController.rollForMixedOrientationCrossing(1.0e6, 0.0, 1.0);
        assertEquals(PortalCameraRollController.MAX_ROLL, value, 1e-4f,
                "速度分量已顶满上限时，叠加基准脉冲后仍必须钳在 MAX_ROLL，不得突破 18°");
    }

    @Test
    void mixedOrientationBaselineRollSignFollowsSideSignNotSpeedSign() {
        PortalCameraRollController.reset();
        PortalCameraRollController.setEnabled(true);

        // sideSign 取负时，即使横向速度分量是正的幅值输入，结果符号仍必须跟 sideSign 走。
        float negative = PortalCameraRollController.rollForMixedOrientationCrossing(0.0, 5.0, -1.0);
        assertEquals(-PortalCameraRollController.MIXED_ORIENTATION_BASELINE_ROLL, negative, 1e-4f,
                "sideSign 为负时，保底基准脉冲必须取负");

        float positive = PortalCameraRollController.rollForMixedOrientationCrossing(0.0, 5.0, 1.0);
        assertEquals(PortalCameraRollController.MIXED_ORIENTATION_BASELINE_ROLL, positive, 1e-4f,
                "sideSign 为正时，保底基准脉冲必须取正");
    }

    @Test
    void mixedOrientationNonFiniteSideSignDegradesToSpeedOnlyComponent() {
        PortalCameraRollController.reset();
        PortalCameraRollController.setEnabled(true);

        // sideSign 非有限：rollForCrossing 自身也会退化为 0（见 NaN 校验），
        // 混合朝向版本不得因此意外产生一个非零的基准脉冲。
        float value = PortalCameraRollController.rollForMixedOrientationCrossing(5.0, 0.0, Double.NaN);
        assertEquals(0.0f, value, 0.0f,
                "sideSign 非有限时不得叠加基准脉冲，必须退化为纯速度分量的结果（此处为 0）");
    }

    @Test
    void resetClearsTheState() {
        PortalCameraRollController.reset();
        PortalCameraRollController.setEnabled(true);
        long t0 = 123_000_000L;

        PortalCameraRollController.begin((float) Math.toRadians(10.0), t0);
        assertTrue(Math.abs(PortalCameraRollController.roll(t0)) > 1e-3f,
                "前置条件：reset 之前必须真的有一段包络在跑");

        PortalCameraRollController.reset();
        assertEquals(0.0f, PortalCameraRollController.roll(t0), 0.0f,
                "reset 之后必须立刻回到 0，而不是「下一帧才 0」");
        assertEquals(0.0f, PortalCameraRollController.roll(t0 + PortalCameraRollController.DURATION_NANOS / 2), 0.0f,
                "reset 也必须清掉起始时刻，否则残留的时间差会算出别人的衰减");
        assertTrue(PortalCameraRollController.enabled(), "reset 只清动画状态，不得顺手关掉总开关");
    }
}
