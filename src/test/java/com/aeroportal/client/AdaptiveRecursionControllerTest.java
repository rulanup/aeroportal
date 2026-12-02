package com.aeroportal.client;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AdaptiveRecursionControllerTest {

    @Test
    void keepsConfiguredMultiLayerDepthAtHealthyFpsAndDegradesToOneUnderLowFps() {
        AdaptiveRecursionController controller = new AdaptiveRecursionController();

        // 正常帧率（>= 45 FPS）：保持配置默认 3 层套娃递归
        assertEquals(3, controller.sample(3, 60, 45));
        assertEquals(3, controller.sample(3, 48, 45));

        // 持续低 FPS（30 < 45）：逐级降至 2 -> 1，并在最低 1 层止步（子门走纯黑虚空兜底）
        int afterDrop1 = 3;
        for (int i = 0; i < AdaptiveRecursionController.STEP_DOWN_SAMPLES; i++) {
            afterDrop1 = controller.sample(3, 30, 45);
        }
        assertEquals(2, afterDrop1, "达到降级样本数后应先从 3 降至 2");

        int afterDrop2 = afterDrop1;
        for (int i = 0; i < AdaptiveRecursionController.STEP_DOWN_SAMPLES * 2; i++) {
            afterDrop2 = controller.sample(3, 25, 45);
        }
        assertEquals(1, afterDrop2, "持续低帧率下最低应降至 1 层而不关闭最外层门透视");

        // 滞回区间 [45, 48) 内保持稳定，不抖动升档
        for (int i = 0; i < AdaptiveRecursionController.STEP_UP_SAMPLES * 2; i++) {
            assertEquals(1, controller.sample(3, 46, 45));
        }

        // 帧率稳定回升 >= 48 FPS：逐步恢复至 2 -> 3
        int recovered = 1;
        for (int i = 0; i < AdaptiveRecursionController.STEP_UP_SAMPLES; i++) {
            recovered = controller.sample(3, 60, 45);
        }
        assertEquals(2, recovered);

        for (int i = 0; i < AdaptiveRecursionController.STEP_UP_SAMPLES; i++) {
            recovered = controller.sample(3, 60, 45);
        }
        assertEquals(3, recovered);
    }

    @Test
    void handlesZeroConfiguredDepthAndDisabledAdaptiveThreshold() {
        AdaptiveRecursionController controller = new AdaptiveRecursionController();
        assertEquals(0, controller.sample(0, 20, 45));

        controller.reset();
        // minFps == 0 表示禁用自适应限制，即使低 FPS 也保持配置上限
        for (int i = 0; i < 30; i++) {
            assertEquals(4, controller.sample(4, 15, 0));
        }
        // fps == 0（启动首帧尚未采集 FPS）维持配置上限
        controller.reset();
        assertEquals(3, controller.sample(3, 0, 45));
    }
}
