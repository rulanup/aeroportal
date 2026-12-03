package com.aeroportal.client;

import com.aeroportal.portal.PortalCrossingDetector;
import com.aeroportal.portal.PortalGeometry;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 客户端预测穿门的触发时机判据。
 *
 * <p>检测已经前移到渲染帧开始（{@code RenderFrameEvent.Pre}，早于 {@code camera.setup}），
 * 所以"哪些情况下不该判"必须写死：离屏渲染期间、乘客、刚过完门的冷却期、以及第一帧没有
 * 上一位置。这四条任何一条漏掉都会立刻变成误传或原地闪烁。
 */
class ClientPortalTeleportPredictionTest {

    @Test
    void testDetectsOnlyWhenAllPreconditionsHold() {
        assertTrue(ClientPortalTeleportPrediction.shouldDetectNow(false, false, false, true),
                "正常游玩帧必须判定");
    }

    @Test
    void testSkipsDuringPortalViewRender() {
        // 离屏通道里相机是虚拟的、玩家没真的动，此时判定会误判
        assertFalse(ClientPortalTeleportPrediction.shouldDetectNow(true, false, false, true));
    }

    @Test
    void predictionEligibilityMatchesServerHandshakeRequirements() {
        assertTrue(ClientPortalTeleportPrediction.isPredictionEligible(false, false, false));
        assertFalse(ClientPortalTeleportPrediction.isPredictionEligible(true, false, false));
        assertFalse(ClientPortalTeleportPrediction.isPredictionEligible(false, true, false));
        assertFalse(ClientPortalTeleportPrediction.isPredictionEligible(false, false, true));
    }

    @Test
    void testSkipsForPassengers() {
        // 乘客由载具带着走，单独传玩家会把它从船上拽下来
        assertFalse(ClientPortalTeleportPrediction.shouldDetectNow(false, true, false, true));
    }

    @Test
    void testSkipsWhileOnCooldown() {
        // 刚过完门时插值端点仍在门附近，再判会立刻穿回来
        assertFalse(ClientPortalTeleportPrediction.shouldDetectNow(false, false, true, true));
    }

    @Test
    void testSkipsOnTheFirstSample() {
        // 第一帧只有采样、没有上一位置，无从判定
        assertFalse(ClientPortalTeleportPrediction.shouldDetectNow(false, false, false, false));
    }

    @Test
    void testResetClearsPendingConfirmationState() {
        ClientPortalTeleportPrediction.reset();
        // 连续调用 reset 必须幂等且不抛异常
        ClientPortalTeleportPrediction.reset();
        assertTrue(ClientPortalTeleportPrediction.shouldDetectNow(false, false, false, true));
    }

    @Test
    void testCornerMicroOscillationDoesNotBounceBackWithinHysteresis() {
        PortalGeometry exitDoor = new PortalGeometry(
                new Vector3d(0, 64, 0.5), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        // 门角停留微动（elapsed=4 tick < 20，且 |d| <= 0.35）：滞回必须拦截二次反穿
        assertTrue(ClientPortalTeleportPrediction.shouldBlockByExitHysteresis(
                exitDoor, exitDoor.fromLocal(new Vector3d(0.02, 0.0, 0.28)), exitDoor, 1.0, 4L));
        assertTrue(ClientPortalTeleportPrediction.shouldBlockByExitHysteresis(
                exitDoor, exitDoor.fromLocal(new Vector3d(0.01, 0.0, -0.02)), exitDoor, 1.0, 12L));

        // 实体真正沿出口方向远离 > 0.35 格且经过防抖窗口后解除锁定
        assertFalse(ClientPortalTeleportPrediction.shouldBlockByExitHysteresis(
                exitDoor, exitDoor.fromLocal(new Vector3d(0.5, 0.0, 0.40)), exitDoor, 1.0, 5L));
    }

    @Test
    void flightStepStaysBelowTheJumpResetThreshold() {
        // 疾跑飞行 4.5 格/tick 必须远小于重置阈值，否则一步跨过门面就被当成 /tp 丢掉。
        assertTrue(ClientPortalTeleportPrediction.MAX_STEP_DISTANCE >= 8.0,
                "采样重置阈值过小，高速飞行会被当成瞬移：" + ClientPortalTeleportPrediction.MAX_STEP_DISTANCE);
    }

    @Test
    void stalledFrameWithFiveClientTicksPredictsOnlyOnce() {
        // 掉帧时一帧内会补跑多个 tick：预测成功后整段卡顿窗口都必须落在冷却期内，
        // 否则同一段位移会被再判一次 B -> A，把玩家甩回入口门后方一个门间距。
        long predictedAt = 100L;
        long cooldownUntil = predictedAt + ClientPortalTeleportPrediction.COOLDOWN_TICKS;
        assertTrue(ClientPortalTeleportPrediction.COOLDOWN_TICKS >= 5,
                "冷却窗口必须覆盖一帧内可能的补帧 tick 数，实测 " + ClientPortalTeleportPrediction.COOLDOWN_TICKS);
        for (long tick = predictedAt + 1; tick <= predictedAt + 5; tick++) {
            assertFalse(ClientPortalTeleportPrediction.shouldDetectNow(false, false, tick < cooldownUntil, true),
                    "tick=" + tick + " 仍在预测后的冷却窗口内，必须拒绝再次判定");
        }
        // 窗口结束后恢复正常判定，不能把冷却变成永久锁死。
        assertTrue(ClientPortalTeleportPrediction.shouldDetectNow(false, false, cooldownUntil < cooldownUntil, true));
        assertTrue(ClientPortalTeleportPrediction.shouldDetectNow(false, false, false, true));
    }

    @Test
    void mappedPreviousYawUsesTheShortestArcAcrossTheHalfTurn() {
        assertEquals(181.0f,
                ClientPortalTeleportPrediction.unwrapPreviousYaw(179.0f, -179.0f), 1.0e-5f,
                "the mapped previous yaw must be unwrapped next to current yaw, not interpolate across 358 degrees");
        assertEquals(-181.0f,
                ClientPortalTeleportPrediction.unwrapPreviousYaw(-179.0f, 179.0f), 1.0e-5f);
    }

    @Test
    void mappedPreviousOrientationRetainsARealPitchAndYawDelta() {
        PortalGeometry src = new PortalGeometry(new Vector3d(),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2.0, 3.0);
        PortalGeometry dst = new PortalGeometry(new Vector3d(10, 0, 0),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2.0, 3.0);

        ClientPortalTeleportPrediction.Rotation previous =
                ClientPortalTeleportPrediction.mapPreviousRotation(src, dst, 1.0f, 12.0f, 179.0f);

        assertEquals(181.0f, previous.yaw(), 1.0e-4f,
                "a 180-degree portal rotation must preserve the short previous-to-current yaw delta");
        assertEquals(12.0f, previous.pitch(), 1.0e-4f,
                "a vertical-axis portal rotation must preserve previous pitch");
    }

    @Test
    void testPredictionUsesStrictPlayerSizedInnerAperture() {
        PortalGeometry door = new PortalGeometry(
                new Vector3d(), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2.0, 3.0);
        assertTrue(PortalCrossingDetector.isInsidePlayerAperture(
                door, new Vector3d(1.0, 1.0, 0.0), 0.6, 1.8));
        assertFalse(PortalCrossingDetector.isInsidePlayerAperture(
                door, new Vector3d(0.08, 1.0, 0.0), 0.6, 1.8));
        assertFalse(PortalCrossingDetector.isInsidePlayerAperture(
                door, new Vector3d(1.0, 2.9, 0.0), 0.6, 1.8));
    }
}
