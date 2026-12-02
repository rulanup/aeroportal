package com.aeroportal.client;

import com.aeroportal.portal.PortalGeometry;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AdaptiveRecursionControllerTest {

    @Test
    void keepsFullRecursionInNormalAndIntegratedGpuFpsRangeAndOnlyDegradesBelowEightFps() {
        AdaptiveRecursionController controller = new AdaptiveRecursionController();

        // 24~60 FPS（含 Intel UHD Graphics 典型 24~30 FPS 区间）在 minFps=8 下始终维持满层 4 级递归
        for (int fps : new int[]{60, 30, 27, 24, 15, 8}) {
            for (int i = 0; i < AdaptiveRecursionController.STEP_DOWN_SAMPLES * 2; i++) {
                assertEquals(4, controller.sample(4, fps, 8),
                        fps + " FPS 不得触发降级");
            }
        }

        // 仅低于 8 FPS（例如 5 FPS）时逐级降至 3 -> 2 -> 1，并在最低 1 层止步
        int afterDrop1 = 4;
        for (int i = 0; i < AdaptiveRecursionController.STEP_DOWN_SAMPLES; i++) {
            afterDrop1 = controller.sample(4, 5, 8);
        }
        assertEquals(3, afterDrop1, "持续低于 8 FPS 应先从 4 降至 3");

        int afterDrop2 = afterDrop1;
        for (int i = 0; i < AdaptiveRecursionController.STEP_DOWN_SAMPLES * 3; i++) {
            afterDrop2 = controller.sample(4, 4, 8);
        }
        assertEquals(1, afterDrop2, "最低应降至 1 层，绝不降成 0 关闭最外层主门");

        // 滞回区间 [8, 11) 内保持稳定，不频繁跳变
        for (int i = 0; i < AdaptiveRecursionController.STEP_UP_SAMPLES * 2; i++) {
            assertEquals(1, controller.sample(4, 9, 8));
        }

        // 恢复 >= 11 FPS 后逐步回升至 2 -> 3 -> 4
        int recovered = 1;
        for (int i = 0; i < AdaptiveRecursionController.STEP_UP_SAMPLES; i++) {
            recovered = controller.sample(4, 24, 8);
        }
        assertEquals(2, recovered);

        for (int i = 0; i < AdaptiveRecursionController.STEP_UP_SAMPLES * 2; i++) {
            recovered = controller.sample(4, 24, 8);
        }
        assertEquals(4, recovered);
    }

    @Test
    void handlesZeroConfiguredDepthAndDisabledAdaptiveThreshold() {
        AdaptiveRecursionController controller = new AdaptiveRecursionController();
        assertEquals(0, controller.sample(0, 5, 8));

        controller.reset();
        // minFps == 0 表示禁用自适应限制，即使极低 FPS 也保持配置上限
        for (int i = 0; i < 30; i++) {
            assertEquals(4, controller.sample(4, 3, 0));
        }
        // fps == 0（启动首帧尚未采集 FPS）维持配置上限
        controller.reset();
        assertEquals(3, controller.sample(3, 0, 8));
    }

    @Test
    void outermostMainPortalNeverTurnsBlackUnderLowFpsDegradationOnlyNestedDepthTwoPlusUsesVoid() {
        // 降至最低档 allowedMaxDepth = 1 时：
        // targetDepth == 1（最外层主门 renderDepth == 1）必须正常渲染目标世界，绝不绘纯黑；
        // targetDepth >= 2（门内看到的第二层子门）停止重入并绘制纯黑虚空兜底。
        assertTrue(PortalRenderHook.shouldRenderPortalPass(1, 1));
        assertFalse(PortalRenderHook.shouldDrawVoidFallback(1, 1));
        assertFalse(PortalRenderHook.shouldDrawVoidFallback(1, 0), "即使配置为 0，主门也绝不能绘成纯黑");

        assertFalse(PortalRenderHook.shouldRenderPortalPass(2, 1));
        assertTrue(PortalRenderHook.shouldDrawVoidFallback(2, 1));
        assertTrue(PortalRenderHook.shouldDrawVoidFallback(3, 1));

        // 正常 allowedMaxDepth = 4 时：1/2/3/4 层均正常递归渲染，第 5 层及以上转入纯黑虚空兜底
        assertTrue(PortalRenderHook.shouldRenderPortalPass(1, 4));
        assertTrue(PortalRenderHook.shouldRenderPortalPass(2, 4));
        assertTrue(PortalRenderHook.shouldRenderPortalPass(3, 4));
        assertTrue(PortalRenderHook.shouldRenderPortalPass(4, 4));
        assertFalse(PortalRenderHook.shouldDrawVoidFallback(1, 4));
        assertFalse(PortalRenderHook.shouldDrawVoidFallback(2, 4));
        assertFalse(PortalRenderHook.shouldDrawVoidFallback(3, 4));
        assertFalse(PortalRenderHook.shouldDrawVoidFallback(4, 4));
        assertFalse(PortalRenderHook.shouldRenderPortalPass(5, 4));
        assertTrue(PortalRenderHook.shouldDrawVoidFallback(5, 4));
    }

    @Test
    void coplanarReversePortalOnCurrentExitApertureIsHiddenSoItNeverBlacksOutOuterPortal() {
        PortalGeometry exitB = new PortalGeometry(
                new Vector3d(10.0, 64.0, 15.5),
                new Vector3d(1.0, 0.0, 0.0),
                new Vector3d(0.0, 1.0, 0.0),
                2.0, 3.0);
        // 双向门反向连接 B->A 与当前出口门 B 完全共面：必须在离屏通道内跳过
        assertTrue(PortalRenderHook.isPortalHiddenByCurrentExit(exitB, exitB));
        assertTrue(PortalRenderHook.isPortalHiddenByCurrentExit(exitB.flipped(), exitB));

        // 完全位于出口 B 背后的门：不可见，同样跳过
        PortalGeometry behindB = new PortalGeometry(
                new Vector3d(10.0, 64.0, 12.5),
                new Vector3d(1.0, 0.0, 0.0),
                new Vector3d(0.0, 1.0, 0.0),
                2.0, 3.0);
        assertTrue(PortalRenderHook.isPortalHiddenByCurrentExit(behindB, exitB));

        // 真正位于出口 B 前方视野内的子门 C：必须保留（允许递归或在超深时绘制纯黑虚空）
        PortalGeometry childInFront = new PortalGeometry(
                new Vector3d(10.0, 64.0, 22.5),
                new Vector3d(1.0, 0.0, 0.0),
                new Vector3d(0.0, 1.0, 0.0),
                2.0, 3.0);
        assertFalse(PortalRenderHook.isPortalHiddenByCurrentExit(childInFront, exitB));
    }
}
