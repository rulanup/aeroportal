package com.aeroportal.client;

import org.junit.jupiter.api.Test;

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
}
