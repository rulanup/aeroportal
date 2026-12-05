package com.aeroportal.client;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RemoteEntitySyncPolicyTest {
    private static final int EXPIRE_TICKS = 100;

    @Test
    void pauseFreezesLivenessClockUntilClientResumes() {
        long lastUpdateTick = 37L;
        long now = lastUpdateTick;
        for (int i = 0; i < EXPIRE_TICKS + 25; i++) {
            now = RemoteEntitySyncPolicy.advanceTick(now, true);
        }
        assertEquals(lastUpdateTick, now, "客户端暂停期间即使经过超过 100 个事件回调，过期 tick 也必须冻结");
        assertFalse(RemoteEntitySyncPolicy.isStale(lastUpdateTick, now, EXPIRE_TICKS),
                "没有服务端心跳的暂停期间仍保留远端实体");

        for (int i = 0; i < 40; i++) {
            now = RemoteEntitySyncPolicy.advanceTick(now, false);
        }
        assertFalse(RemoteEntitySyncPolicy.isStale(lastUpdateTick, now, EXPIRE_TICKS),
                "恢复游戏后的前 40 个非暂停 tick 内远端实体仍处于存活窗口");
        for (int i = 0; i < 61; i++) {
            now = RemoteEntitySyncPolicy.advanceTick(now, false);
        }
        assertTrue(RemoteEntitySyncPolicy.isStale(lastUpdateTick, now, EXPIRE_TICKS),
                "恢复游戏后只按真实非暂停 tick 计时，超过阈值才清理");
    }

    @Test
    void twoTickHeadUpdatesProduceMonotonicRenderInterpolation() {
        float current = 10.0F;
        float target = 70.0F;
        float previous = current;
        current = RemoteEntitySyncPolicy.advanceAngle(current, target, 2);
        assertMonotonicPartialTicks(previous, current, 10.0F, 70.0F);
        previous = current;
        current = RemoteEntitySyncPolicy.advanceAngle(current, target, 1);
        assertEquals(target, current, 0.001F, "第二个客户端 tick 应到达该次服务端目标角度");
        assertMonotonicPartialTicks(previous, current, 10.0F, 70.0F);

        // 模拟下一个不同目标恰好在两 tick 后到达，方向改变时插值不得先回弹。
        target = 130.0F;
        previous = current;
        current = RemoteEntitySyncPolicy.advanceAngle(current, target, 2);
        assertMonotonicPartialTicks(previous, current, 70.0F, 130.0F);
        previous = current;
        current = RemoteEntitySyncPolicy.advanceAngle(current, target, 1);
        assertMonotonicPartialTicks(previous, current, 70.0F, 130.0F);
        assertEquals(target, current, 0.001F);
    }

    @Test
    void headAngleUsesShortestPathAcrossWraparound() {
        float current = 359.0F;
        float target = 1.0F;
        current = RemoteEntitySyncPolicy.advanceAngle(current, target, 2);
        assertEquals(360.0F, current, 0.001F, "359°→1° 应沿最短方向经过 360°，不能反向绕行");
        assertEquals(359.25F, RemoteEntitySyncPolicy.lerpAngle(current - 1.0F, current, 0.25F), 0.001F);
        current = RemoteEntitySyncPolicy.advanceAngle(current, target, 1);
        assertEquals(361.0F, current, 0.001F);
    }

    @Test
    void midIntervalSnapshotUsesElapsedClientTicksAndPitchDoesNotWrap() {
        assertEquals(1, RemoteEntitySyncPolicy.interpolationSteps(11L, 10L),
                "相邻客户端 tick 间收到的新目标应只保留一 tick 插值");
        assertEquals(2, RemoteEntitySyncPolicy.interpolationSteps(12L, 10L),
                "标准两 tick 快照间隔应使用两个客户端步进");
        assertEquals(1, RemoteEntitySyncPolicy.interpolationSteps(10L, 10L),
                "同一个客户端 tick 内合并到达的包必须在下一 tick 收敛");
        assertEquals(2, RemoteEntitySyncPolicy.interpolationSteps(30L, 10L),
                "长间隔不能无限拉长插值窗口");
        assertEquals(0.0F, RemoteEntitySyncPolicy.advanceLinearAngle(-89.0F, 89.0F, 2), 0.001F,
                "俯仰角是有界值，应线性过 0°，不是按 yaw 环绕到 -180°");
    }

    private static void assertMonotonicPartialTicks(float from, float to, float low, float high) {
        float previous = RemoteEntitySyncPolicy.lerpAngle(from, to, 0.0F);
        assertTrue(previous >= low - 0.001F && previous <= high + 0.001F,
                "partialTick=0 必须从上一客户端 tick 姿态开始");
        for (int i = 1; i <= 4; i++) {
            float sample = RemoteEntitySyncPolicy.lerpAngle(from, to, i / 4.0F);
            assertTrue(sample >= previous - 0.001F,
                    "渲染 partialTick 采样不得反向回跳：from=" + from + " to=" + to + " sample=" + sample);
            previous = sample;
        }
    }
}
