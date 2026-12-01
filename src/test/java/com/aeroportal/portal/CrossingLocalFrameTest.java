package com.aeroportal.portal;

import java.util.Optional;
import java.util.UUID;
import org.joml.Quaterniond;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 「门所在参考系里的局部坐标判定」的纯数学测试：不碰 Minecraft 世界，只喂姿态与坐标。
 *
 * <p>本文件钉住三件事：
 * <ol>
 *   <li><b>向后兼容</b>：{@link FrameSpace.World} 的门结果与旧的世界坐标入口逐位相同；</li>
 *   <li><b>假阳性被消除</b>：门平移/旋转而实体相对门静止时，不判跨越（旧入口会误判）；</li>
 *   <li><b>假阴性被消除</b>：门带着实体一起平移、实体相对门穿过门面时，仍然判跨越（旧入口会漏判）。</li>
 * </ol>
 *
 * <p>每一条都给出具体数值，而不是"不抛异常"。门的局部矩形统一取 2×3、轴 {@code (1,0,0)}/{@code (0,1,0)}，
 * 于是局部法向是 {@code +Z}、进入侧为正。
 *
 * <p>关于"为什么每个采样点用自己的姿态"：见 {@link PortalCrossingDetector} 类注释，
 * 以及本文件的 {@code usingOnlyTheCurrentPoseWouldStillReportTheFalsePositive}。
 */
class CrossingLocalFrameTest {

    /** 子层级 id 随便取一个固定值：本文件不查表，姿态由测试自己给。 */
    private static final UUID SHIP = UUID.fromString("00000000-0000-0000-0000-0000000005a1");

    private static final Vector3d AXIS_W = new Vector3d(1, 0, 0);
    private static final Vector3d AXIS_H = new Vector3d(0, 1, 0);

    private static final double S45 = Math.sqrt(0.5);

    /** 只有平移的帧姿态。 */
    private static Pose shift(double x, double y, double z) {
        return new Pose(new Vector3d(x, y, z), new Quaterniond());
    }

    /** 绕 +Y 轴旋转 {@code angle} 弧度的帧姿态（JOML 右手系：θ=90° 把 +X 转到 -Z）。 */
    private static Pose yaw(double angle, double x, double y, double z) {
        return new Pose(new Vector3d(x, y, z), new Quaterniond().rotationY(angle));
    }

    /** 固定姿态的 provider：本文件只需要"当前姿态"，不需要真实 Sable 查表。 */
    private static PortalFrameProvider frames(Pose pose) {
        return space -> Optional.of(pose);
    }

    private static PortalEndpoint shipDoor() {
        return PortalEndpoint.onSubLevel(SHIP, new Vector3d(), AXIS_W, AXIS_H, 2, 3);
    }

    // ------------------------------------------------------------------ 向后兼容

    @Test
    void worldPortalCrossesExactlyLikeTheOldWorldPath() {
        PortalEndpoint door = PortalEndpoint.world(new Vector3d(10, 64, 0), AXIS_W, AXIS_H, 2, 3);
        Vector3d previous = new Vector3d(11, 65, 2);
        Vector3d current = new Vector3d(11, 65, -2);

        Optional<PortalCrossingDetector.Crossing> oldPath =
                PortalCrossingDetector.detect(door.resolve(frames(Pose.IDENTITY)), previous, current);
        Optional<PortalCrossingDetector.Crossing> newPath =
                PortalCrossingDetector.detect(door, frames(Pose.IDENTITY), Pose.IDENTITY, previous, current);

        assertTrue(oldPath.isPresent(), "静止世界门 + 实体穿过，必须判为跨越（旧行为）");
        assertTrue(newPath.isPresent());

        // 世界坐标系分支直接转调旧实现，两条路径跑的是同一段代码、同一份入参，
        // 所以这里用 delta 0.0 断言"逐位相同"，而不是给一个容差。
        assertEquals(oldPath.get().point().x, newPath.get().point().x, 0.0);
        assertEquals(oldPath.get().point().y, newPath.get().point().y, 0.0);
        assertEquals(oldPath.get().point().z, newPath.get().point().z, 0.0);
        assertEquals(oldPath.get().local().x, newPath.get().local().x, 0.0);
        assertEquals(oldPath.get().local().y, newPath.get().local().y, 0.0);
        assertEquals(oldPath.get().local().z, newPath.get().local().z, 0.0);

        // 具体数值：门原点 (10,64,0)、u/v 各偏 1，线段在 z=0 处穿过
        assertEquals(11.0, newPath.get().point().x, 1e-12);
        assertEquals(65.0, newPath.get().point().y, 1e-12);
        assertEquals(0.0, newPath.get().point().z, 1e-12);
        assertEquals(1.0, newPath.get().local().x, 1e-12);
        assertEquals(1.0, newPath.get().local().y, 1e-12);
    }

    @Test
    void worldPortalIgnoresMissesAndSameSideSegmentsLikeBefore() {
        PortalEndpoint door = PortalEndpoint.world(new Vector3d(10, 64, 0), AXIS_W, AXIS_H, 2, 3);

        // 交点在门框外（u = 9，门宽只有 2）
        assertTrue(PortalCrossingDetector.detect(door, frames(Pose.IDENTITY), Pose.IDENTITY,
                new Vector3d(19, 65, 2), new Vector3d(19, 65, -2)).isEmpty());
        // 同侧
        assertTrue(PortalCrossingDetector.detect(door, frames(Pose.IDENTITY), Pose.IDENTITY,
                new Vector3d(11, 65, 2), new Vector3d(11, 65, 5)).isEmpty());
        // 两端都贴在平面上：留给下一 tick 用非零 d 判定
        assertTrue(PortalCrossingDetector.detect(door, frames(Pose.IDENTITY), Pose.IDENTITY,
                new Vector3d(11, 65, 0), new Vector3d(12, 65, 0)).isEmpty());
    }

    @Test
    void identityFrameMatchesTheOldWorldPathWhenThePoseIsIdentity() {
        // 端点是世界坐标系，但这次故意走"姿态版本"（不是世界分支的转调），
        // 验证恒等逆变换确实是恒等：结果必须与旧入口逐位相同。
        PortalEndpoint door = PortalEndpoint.world(new Vector3d(-3.5, 70, 2.25), AXIS_W, AXIS_H, 2, 3);
        Vector3d previous = new Vector3d(-2.0, 71.0, 4.0);
        Vector3d current = new Vector3d(-2.0, 71.0, 0.5);

        Optional<PortalCrossingDetector.Crossing> oldPath =
                PortalCrossingDetector.detect(door.resolve(frames(Pose.IDENTITY)), previous, current);
        Optional<PortalCrossingDetector.Crossing> posePath =
                PortalCrossingDetector.detect(door, Pose.IDENTITY, Pose.IDENTITY, previous, current);

        assertTrue(oldPath.isPresent());
        assertTrue(posePath.isPresent());
        assertEquals(oldPath.get().point().z, posePath.get().point().z, 1e-15);
        assertEquals(oldPath.get().local().x, posePath.get().local().x, 1e-15);
        // 门在 z=2.25，线段 4.0 → 0.5 穿过平面，u 落在 1.5（门宽 2 之内）
        assertEquals(1.5, posePath.get().local().x, 1e-12);
        assertEquals(2.25, posePath.get().point().z, 1e-12);
    }

    // ------------------------------------------------- 静止门 + 实体穿过 = 成立

    @Test
    void staticRotatedShipPortalCrossesAndReturnsAWorldPointOnTheRect() {
        // 门静止（上一 tick 与当前 tick 同一姿态），但姿态带旋转与平移：
        // 旧入口与新入口在这里必须给出同一个结论与同一个落点。
        Pose frame = yaw(Math.PI / 2.0, 100, 64, -20);
        PortalEndpoint door = shipDoor();

        // 自检 JOML rotationY 的约定（右手系：θ=90° 把 +X 转到 -Z、把 +Z 转到 +X）。
        // 这条失败 = 下面世界坐标的手算要按实际约定重算，而不是检测器判错了。
        Vector3d axisProbe = new Quaterniond().rotationY(Math.PI / 2.0).transform(new Vector3d(1, 0, 0));
        assertEquals(0.0, axisProbe.x, 1e-12);
        assertEquals(-1.0, axisProbe.z, 1e-12);

        // 实体在门局部坐标里从 (1,1,1) 走到 (1,1,-1)，穿过门面
        Vector3d previousWorld = frame.transform(new Vector3d(1, 1, 1));
        Vector3d currentWorld = frame.transform(new Vector3d(1, 1, -1));
        // 手算：yaw90 把 (x,y,z) 映射成 (z, y, -x)，再加平移 (100,64,-20)
        assertEquals(101.0, previousWorld.x, 1e-12);
        assertEquals(65.0, previousWorld.y, 1e-12);
        assertEquals(-21.0, previousWorld.z, 1e-12);
        assertEquals(99.0, currentWorld.x, 1e-12);

        Optional<PortalCrossingDetector.Crossing> hit =
                PortalCrossingDetector.detect(door, frames(frame), frame, previousWorld, currentWorld);

        assertTrue(hit.isPresent(), "静止的旋转门 + 实体穿过，必须判为跨越");
        // 局部交点 (1,1,0) 换回世界：(0,1,-1) + (100,64,-20)
        assertEquals(100.0, hit.get().point().x, 1e-12);
        assertEquals(65.0, hit.get().point().y, 1e-12);
        assertEquals(-21.0, hit.get().point().z, 1e-12);
        assertEquals(1.0, hit.get().local().x, 1e-12);
        assertEquals(1.0, hit.get().local().y, 1e-12);
        assertEquals(0.0, hit.get().local().z, 1e-12);

        // 同一个结论必须由旧的世界坐标入口得出（说明"门静止时两条路等价"）
        assertTrue(PortalCrossingDetector.detect(door.resolve(frames(frame)), previousWorld, currentWorld).isPresent());
    }

    // ------------------------------------------------ 假阳性：门动了，实体没动

    @Test
    void shipApproachingDoesNotTeleportDeckRider() {
        // 门朝实体扫过来：实体站在甲板上，相对门固定在局部 (1,1,1)（门前 1 格）。
        // 门这一 tick 沿法向平移了 3 格 —— 世界坐标里实体"被推着"走了 3 格。
        PortalEndpoint door = shipDoor();
        Pose previousFrame = shift(0, 0, -3);
        Pose currentFrame = shift(0, 0, 0);

        Vector3d previousWorld = previousFrame.transform(new Vector3d(1, 1, 1));   // (1,1,-2)
        Vector3d currentWorld = currentFrame.transform(new Vector3d(1, 1, 1));     // (1,1,1)
        assertEquals(-2.0, previousWorld.z, 1e-12);
        assertEquals(1.0, currentWorld.z, 1e-12);

        // 旧入口（世界线段 vs 门的世界矩形）：d 从 -2 翻到 +1，判成穿门 —— 这就是凭空传送
        Optional<PortalCrossingDetector.Crossing> oldPath = PortalCrossingDetector.detect(
                door.resolve(frames(currentFrame)), previousWorld, currentWorld);
        assertTrue(oldPath.isPresent(), "旧的世界坐标判定在这里会误判（本测试要证明它确实会）");
        assertEquals(0.0, oldPath.get().local().z, 1e-12);

        // 新入口：局部坐标 (1,1,1) → (1,1,1)，退化线段，不判跨越
        Optional<PortalCrossingDetector.Crossing> newPath =
                PortalCrossingDetector.detect(door, frames(currentFrame), previousFrame, previousWorld, currentWorld);
        assertTrue(newPath.isEmpty(), "门朝实体移动、实体相对门静止，绝不能判为跨越");
    }

    @Test
    void usingOnlyTheCurrentPoseWouldStillReportTheFalsePositive() {
        // 这条测试把"取舍"钉成数字：如果两个采样点都用**当前**姿态投影，
        // 门的位移 t0 - t1 = (0,0,-3) 仍留在差里，得到局部 (1,1,-2) → (1,1,1)，照样判跨越。
        // 所以正确做法必须是"每个点用它自己那一 tick 的姿态"。
        PortalEndpoint door = shipDoor();
        Pose previousFrame = shift(0, 0, -3);
        Pose currentFrame = shift(0, 0, 0);
        Vector3d previousWorld = previousFrame.transform(new Vector3d(1, 1, 1));
        Vector3d currentWorld = currentFrame.transform(new Vector3d(1, 1, 1));

        Optional<PortalCrossingDetector.Crossing> singlePose = PortalCrossingDetector.detect(
                door, currentFrame, currentFrame, previousWorld, currentWorld);
        assertTrue(singlePose.isPresent(), "两个点都用当前姿态 = 旧行为，假阳性仍在（本测试记录这个反例）");
        // 反例的具体形态：局部 d 从 -2 翻到 +1
        assertEquals(1.0, singlePose.get().local().y, 1e-12);
        assertEquals(0.0, singlePose.get().local().z, 1e-12);
    }

    @Test
    void shipCarryingTheRiderSidewaysDoesNotTeleport() {
        // 门带着实体横向平移 4 格：相对门完全没动。
        PortalEndpoint door = shipDoor();
        Pose previousFrame = shift(0, 0, 0);
        Pose currentFrame = shift(4, 0, 0);

        Vector3d previousWorld = previousFrame.transform(new Vector3d(1, 1, 0.5));  // (1,1,0.5)
        Vector3d currentWorld = currentFrame.transform(new Vector3d(1, 1, 0.5));    // (5,1,0.5)
        assertEquals(4.0, currentWorld.x - previousWorld.x, 1e-15);

        assertTrue(PortalCrossingDetector.detect(door, frames(currentFrame), previousFrame,
                previousWorld, currentWorld).isEmpty(), "门带着实体平移、实体相对门静止，不判跨越");

        // 横向平移不改变法向距离，所以这里"两个点都用当前姿态"也同样是空 ——
        // 两种投影只在"沿法向的位移"上分道扬镳（见上一个测试）。
        assertTrue(PortalCrossingDetector.detect(door, currentFrame, currentFrame,
                previousWorld, currentWorld).isEmpty());
        // 旧入口同样是空：这条用例证明的是"局部坐标不会因为横向拖动而多出跨越"
        assertTrue(PortalCrossingDetector.detect(door.resolve(frames(currentFrame)),
                previousWorld, currentWorld).isEmpty());
    }

    @Test
    void shipRotatingInPlaceDoesNotTeleportRider() {
        // 门原地掉头 180°：实体相对门固定在局部 (1,1,2)（门前 2 格）。
        PortalEndpoint door = shipDoor();
        Pose previousFrame = yaw(Math.PI, 0, 0, 0);
        Pose currentFrame = shift(0, 0, 0);

        Vector3d previousWorld = previousFrame.transform(new Vector3d(1, 1, 2));  // (-1,1,-2)
        Vector3d currentWorld = currentFrame.transform(new Vector3d(1, 1, 2));    // (1,1,2)
        assertEquals(-1.0, previousWorld.x, 1e-12);
        assertEquals(-2.0, previousWorld.z, 1e-12);

        // 旧入口：d 从 -2 翻到 +2，交点 (0,1,0) 正好落在门框左下边上 → 判成跨越
        Optional<PortalCrossingDetector.Crossing> oldPath = PortalCrossingDetector.detect(
                door.resolve(frames(currentFrame)), previousWorld, currentWorld);
        assertTrue(oldPath.isPresent(), "旧的世界坐标判定在这里会误判");
        assertEquals(0.0, oldPath.get().local().x, 1e-12);
        assertEquals(1.0, oldPath.get().local().y, 1e-12);

        // 新入口：局部坐标恒为 (1,1,2)，没有跨越
        assertTrue(PortalCrossingDetector.detect(door, frames(currentFrame), previousFrame,
                previousWorld, currentWorld).isEmpty(), "门旋转、实体相对门静止，绝不能判为跨越");
    }

    // ------------------------------------------------ 假阴性：门带着实体一起动

    @Test
    void riderWalkingThroughATranslatingShipStillCrosses() {
        // 门沿法向平移 5 格，同时实体相对门从 (1,1,1) 走到 (1,1,-1)（真的穿过了门面）。
        // 世界坐标里两端都在门的负侧（d=-4 与 d=-1），旧入口会漏判。
        PortalEndpoint door = shipDoor();
        Pose previousFrame = shift(0, 0, 0);
        Pose currentFrame = shift(0, 0, 5);

        Vector3d previousWorld = previousFrame.transform(new Vector3d(1, 1, 1));   // (1,1,1)
        Vector3d currentWorld = currentFrame.transform(new Vector3d(1, 1, -1));    // (1,1,4)
        assertEquals(1.0, previousWorld.z, 1e-12);
        assertEquals(4.0, currentWorld.z, 1e-12);

        // 旧入口：门现在在 z=5，两个世界点分别在 z=1 与 z=4，都在负侧 → 漏判
        assertTrue(PortalCrossingDetector.detect(door.resolve(frames(currentFrame)),
                previousWorld, currentWorld).isEmpty(), "旧的世界坐标判定在这里会漏判");

        Optional<PortalCrossingDetector.Crossing> hit =
                PortalCrossingDetector.detect(door, frames(currentFrame), previousFrame, previousWorld, currentWorld);
        assertTrue(hit.isPresent(), "实体相对门确实穿过了门面，必须判为跨越");
        // 局部交点 (1,1,0) 在当前帧的世界位置：(1,1,0) + (0,0,5)
        assertEquals(1.0, hit.get().point().x, 1e-12);
        assertEquals(1.0, hit.get().point().y, 1e-12);
        assertEquals(5.0, hit.get().point().z, 1e-12);
        assertEquals(1.0, hit.get().local().x, 1e-12);
        assertEquals(0.0, hit.get().local().z, 1e-12);
    }

    // ------------------------------------- 局部判定成立 → 世界落点落在门的世界矩形上

    @Test
    void localHitIsMappedBackOntoTheWorldRect() {
        // 带旋转与平移的门，交点刻意取在矩形内部偏一点（u=1.3, v=1.95），
        // 且轨迹不是沿法向直穿（u/v 同时在变），避免"轴对齐才能对上"的假通过。
        Pose frame = yaw(Math.PI / 4.0, 7.5, 70.25, -3.5);
        PortalEndpoint door = shipDoor();

        Vector3d previousLocal = new Vector3d(0.4, 0.6, 1.5);
        Vector3d currentLocal = new Vector3d(1.6, 2.4, -0.5);
        Vector3d previousWorld = frame.transform(previousLocal);
        Vector3d currentWorld = frame.transform(currentLocal);

        Optional<PortalCrossingDetector.Crossing> hit =
                PortalCrossingDetector.detect(door, frames(frame), frame, previousWorld, currentWorld);
        assertTrue(hit.isPresent());

        // 手算：d 从 +1.5 到 -0.5，t = 0.75，局部交点 = (1.3, 1.95, 0)
        assertEquals(1.3, hit.get().local().x, 1e-12);
        assertEquals(1.95, hit.get().local().y, 1e-12);
        assertEquals(0.0, hit.get().local().z, 1e-12);

        // 落点必须落在门的世界矩形上：用**世界几何**（另一条独立的解析路径）去核对
        PortalGeometry worldRect = door.resolve(frames(frame));
        assertEquals(0.0, worldRect.signedDistance(hit.get().point()), 1e-12);
        Vector3d inWorld = worldRect.toLocal(hit.get().point());
        assertEquals(1.3, inWorld.x, 1e-12);
        assertEquals(1.95, inWorld.y, 1e-12);
        assertTrue(worldRect.containsLocal(inWorld.x, inWorld.y));
        // 同一个点也该被局部矩形接受（两条路径的 u/v 是同一个量）
        assertTrue(worldRect.containsLocal(hit.get().local().x, hit.get().local().y));

        // 门在 (7.5,70.25,-3.5)，yaw45 之后局部 (1.3,1.95,0) 的世界坐标手算：
        //   x = 1.3*S45 + 0*S45 = 0.9192388155425117
        //   z = -1.3*S45 + 0*S45 = -0.9192388155425117
        assertEquals(7.5 + 1.3 * S45, hit.get().point().x, 1e-12);
        assertEquals(70.25 + 1.95, hit.get().point().y, 1e-12);
        assertEquals(-3.5 - 1.3 * S45, hit.get().point().z, 1e-12);
    }

    @Test
    void missingFrameDegradesToIdentityInsteadOfThrowing() {
        // 没装 Sable（provider 返回 empty）时按恒等姿态降级：不崩、不抛，只是不跟着船动。
        PortalEndpoint door = shipDoor();
        PortalFrameProvider absent = space -> Optional.empty();
        Vector3d previous = new Vector3d(1, 1, 1);
        Vector3d current = new Vector3d(1, 1, -1);

        Optional<PortalCrossingDetector.Crossing> hit =
                PortalCrossingDetector.detect(door, absent, Pose.IDENTITY, previous, current);
        assertTrue(hit.isPresent(), "缺姿态时按恒等降级，端点局部坐标直接当世界坐标用");
        assertEquals(0.0, hit.get().point().z, 1e-12);
        assertEquals(1.0, hit.get().local().x, 1e-12);
    }
}
