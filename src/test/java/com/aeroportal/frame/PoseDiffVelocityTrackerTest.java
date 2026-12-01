package com.aeroportal.frame;

import com.aeroportal.portal.FrameVelocity;
import com.aeroportal.portal.Pose;
import java.util.UUID;
import org.joml.Quaterniond;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@link PoseDiffVelocityTracker} 的纯单测：全部用具体数值断言。
 *
 * <p>不用"只断言不抛异常"这种写法——差分的三个经典错误（符号、四元数顺序、dt 单位）
 * 都不会抛异常，只会给出错误的速度，所以每个用例都必须钉住具体分量。
 */
class PoseDiffVelocityTrackerTest {

    private static Pose pose(double x, double y, double z) {
        return new Pose(new Vector3d(x, y, z), new Quaterniond());
    }

    private static Pose pose(double x, double y, double z, Quaterniond rotation) {
        return new Pose(new Vector3d(x, y, z), rotation);
    }

    /** 绕 Y 轴旋转 angle 弧度的四元数。JOML 的四元数分量顺序是 (x, y, z, w)。 */
    private static Quaterniond rotationAboutY(double angle) {
        return new Quaterniond(0.0, Math.sin(angle / 2.0), 0.0, Math.cos(angle / 2.0));
    }

    @Test
    void firstObservationIsZero() {
        PoseDiffVelocityTracker tracker = new PoseDiffVelocityTracker();
        UUID ship = UUID.randomUUID();

        FrameVelocity first = tracker.observe(ship, pose(10, 64, -3), 100L);
        assertEquals(0.0, first.linear().length(), 0.0);
        assertEquals(0.0, first.angular().length(), 0.0);

        // 第二次才给出速度：证明第一次是被记为基准，而不是被丢弃
        FrameVelocity second = tracker.observe(ship, pose(13, 64, -3), 101L);
        assertEquals(3.0, second.linear().x(), 1e-12);
    }

    @Test
    void stationaryFrameIsExactlyZero() {
        PoseDiffVelocityTracker tracker = new PoseDiffVelocityTracker();
        UUID ship = UUID.randomUUID();

        tracker.observe(ship, pose(5, 70, 5), 0L);
        FrameVelocity v = tracker.observe(ship, pose(5, 70, 5), 3L);

        assertEquals(0.0, v.linear().length(), 0.0);
        assertEquals(0.0, v.angular().length(), 0.0);
        // 速度场里任何一点都应为零（不只是 center）
        assertEquals(0.0, v.at(new Vector3d(5, 70, 5)).length(), 0.0);
    }

    @Test
    void straightLineVelocityIsDeltaPerTick() {
        PoseDiffVelocityTracker tracker = new PoseDiffVelocityTracker();
        UUID ship = UUID.randomUUID();

        tracker.observe(ship, pose(0, 0, 0), 40L);
        FrameVelocity v = tracker.observe(ship, pose(6, 0, -3), 42L); // dt = 2 tick

        assertEquals(3.0, v.linear().x(), 1e-12);
        assertEquals(0.0, v.linear().y(), 1e-12);
        assertEquals(-1.5, v.linear().z(), 1e-12);
        assertEquals(0.0, v.angular().length(), 0.0);

        // center 取本次采样位置：在 center 处求速度场就是线速度本身
        assertEquals(6.0, v.center().x(), 1e-12);
        assertEquals(0.0, v.center().y(), 1e-12);
        assertEquals(-3.0, v.center().z(), 1e-12);
        assertEquals(3.0, v.at(new Vector3d(6, 0, -3)).x(), 1e-12);
    }

    @Test
    void pureRotationGivesAngularVelocityWithDirection() {
        PoseDiffVelocityTracker tracker = new PoseDiffVelocityTracker();
        UUID ship = UUID.randomUUID();

        // 位置不变，绕 +Y 旋转 90°，跨 2 tick → ω = (π/2)/2 = π/4 rad/tick
        tracker.observe(ship, pose(2, 10, 2), 0L);
        FrameVelocity v = tracker.observe(ship, pose(2, 10, 2, rotationAboutY(Math.PI / 2.0)), 2L);

        assertEquals(0.0, v.linear().length(), 0.0);
        assertEquals(0.0, v.angular().x(), 1e-12);
        assertEquals(Math.PI / 4.0, v.angular().y(), 1e-12);
        assertEquals(0.0, v.angular().z(), 1e-12);

        // 距旋转中心 +2 格的点：ω x r = (0, π/4, 0) x (2, 0, 0) = (0, 0, -π/2)
        Vector3d tangential = v.at(new Vector3d(4, 10, 2));
        assertEquals(0.0, tangential.x(), 1e-12);
        assertEquals(0.0, tangential.y(), 1e-12);
        assertEquals(-Math.PI / 2.0, tangential.z(), 1e-12);
    }

    @Test
    void rotationDirectionFollowsSignOfAngle() {
        PoseDiffVelocityTracker tracker = new PoseDiffVelocityTracker();
        UUID ship = UUID.randomUUID();

        // 反向旋转 90°：角速度应当整体取反，不能只靠模长断言（方向错了模长照样对）
        tracker.observe(ship, pose(0, 0, 0), 0L);
        FrameVelocity v = tracker.observe(ship, pose(0, 0, 0, rotationAboutY(-Math.PI / 2.0)), 2L);

        assertEquals(-Math.PI / 4.0, v.angular().y(), 1e-12);
        assertEquals(0.0, v.angular().x(), 1e-12);
        assertEquals(0.0, v.angular().z(), 1e-12);
    }

    @Test
    void nonPositiveDtReturnsZeroAndKeepsBaseline() {
        PoseDiffVelocityTracker tracker = new PoseDiffVelocityTracker();
        UUID ship = UUID.randomUUID();

        tracker.observe(ship, pose(0, 0, 0), 10L);

        // dt == 0：同一 tick 被重复采样
        FrameVelocity sameTick = tracker.observe(ship, pose(100, 0, 0), 10L);
        assertEquals(0.0, sameTick.linear().length(), 0.0);

        // dt < 0：乱序采样（例如渲染线程写回更早的 tick）
        FrameVelocity outOfOrder = tracker.observe(ship, pose(50, 0, 0), 9L);
        assertEquals(0.0, outOfOrder.linear().length(), 0.0);

        // 基准样本必须仍是 t=10 的 (0,0,0)：若被乱序采样覆盖，这里会得到 5/1 之外的值
        FrameVelocity after = tracker.observe(ship, pose(5, 0, 0), 11L);
        assertEquals(5.0, after.linear().x(), 1e-12);
    }

    @Test
    void forgetRestartsFromZero() {
        PoseDiffVelocityTracker tracker = new PoseDiffVelocityTracker();
        UUID ship = UUID.randomUUID();

        tracker.observe(ship, pose(0, 0, 0), 0L);
        FrameVelocity moving = tracker.observe(ship, pose(1, 0, 0), 1L);
        assertEquals(1.0, moving.linear().x(), 1e-12);

        tracker.forget(ship);

        // forget 之后必须重新当"首次采样"，否则会把历史位移当成一次巨大速度
        FrameVelocity afterForget = tracker.observe(ship, pose(9, 0, 0), 2L);
        assertEquals(0.0, afterForget.linear().length(), 0.0);

        assertEquals(1.0, tracker.observe(ship, pose(10, 0, 0), 3L).linear().x(), 1e-12);

        // null 不应抛异常
        tracker.forget(null);
    }

    @Test
    void pruneEvictsLeastRecentlyObserved() {
        PoseDiffVelocityTracker tracker = new PoseDiffVelocityTracker();
        UUID oldest = UUID.randomUUID();
        UUID middle = UUID.randomUUID();
        UUID newest = UUID.randomUUID();

        tracker.observe(oldest, pose(0, 0, 0), 1L);
        tracker.observe(middle, pose(0, 0, 0), 1L);
        tracker.observe(newest, pose(0, 0, 0), 1L);

        tracker.prune(2); // 容量 2 → 淘汰最久未被采样的 oldest

        // middle 仍在：位移 1 格 / 1 tick
        FrameVelocity kept = tracker.observe(middle, pose(1, 0, 0), 2L);
        assertEquals(1.0, kept.linear().x(), 1e-12);

        // oldest 已被淘汰：重新当首次采样，不能给出 (7 格 / 1 tick) 这种假速度
        FrameVelocity evicted = tracker.observe(oldest, pose(7, 0, 0), 2L);
        assertEquals(0.0, evicted.linear().length(), 0.0);

        // prune(0) 清空：之后任何 id 都重新从 ZERO 开始
        tracker.prune(0);
        assertEquals(0.0, tracker.observe(middle, pose(2, 0, 0), 3L).linear().length(), 0.0);
    }

    @Test
    void lastKnownReturnsTheMostRecentComputedVelocity() {
        PoseDiffVelocityTracker tracker = new PoseDiffVelocityTracker();
        UUID id = UUID.randomUUID();

        // 首次采样：算不出速度，lastKnown 必须是"已知为零"
        assertEquals(FrameVelocity.ZERO.linear().x, tracker.lastKnown(id).linear().x, 0.0,
                "从未采样过应当是零速度而不是未定义");

        tracker.observe(id, new Pose(new Vector3d(0, 0, 0), new Quaterniond()), 0);
        tracker.observe(id, new Pose(new Vector3d(6, 0, 0), new Quaterniond()), 2);
        // (6,0,0) / 2 tick = (3,0,0)
        assertEquals(3.0, tracker.lastKnown(id).linear().x, 1e-12);
        // 同一 tick 再次 observe：dt=0 → 返回零，且**不能**覆盖掉 lastKnown
        assertEquals(0.0, tracker.observe(id, new Pose(new Vector3d(6, 0, 0), new Quaterniond()), 2).linear().x,
                1e-12, "dt=0 时 observe 返回零速度");
        assertEquals(3.0, tracker.lastKnown(id).linear().x, 1e-12, "dt=0 不能污染最近一次的有效速度");

        tracker.forget(id);
        assertEquals(0.0, tracker.lastKnown(id).linear().x, 0.0, "forget 之后回到零速度");
    }
}