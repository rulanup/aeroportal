package com.aeroportal.client;

/**
 * 基于客户端 FPS 的传送门递归深度自适应控制器。
 *
 * <p>默认保持配置的最大递归深度（例如 3 层门中门套娃）；当客户端平滑 FPS 持续低于阈值
 * （默认 8 FPS，与原版 Immersive Portals 对齐）时，逐级降低当帧允许的最大递归层数
 * （最低保底为 1 层：最外层主门始终正常渲染，仅第二层及更深嵌套子门绘制纯黑虚空兜底）；
 * FPS 回升至阈值以上并越过滞回带后，逐级恢复至配置上限。
 */
public final class AdaptiveRecursionController {

    /** 低于阈值触发逐级降档所需的连续样本数，避免单帧偶发抖动闪烁。 */
    public static final int STEP_DOWN_SAMPLES = 10;

    /** 恢复升档所需的连续高帧率样本数与滞回余量（FPS），防止临界帧率来回跳变。 */
    public static final int STEP_UP_SAMPLES = 45;
    public static final int RECOVERY_HYSTERESIS_FPS = 3;

    private int currentDepth = -1;
    private int lowFpsSamples;
    private int highFpsSamples;

    /**
     * 按配置上限、实测 FPS 与最低 FPS 阈值更新并返回当帧允许的最大递归深度。
     *
     * @param configuredMax 配置的 {@code nestedRenderDepth}（0 表示关闭透视，1..4 表示允许重入层数）
     * @param measuredFps   客户端当前 FPS（<= 0 视为启动尚未采样，维持配置上限）
     * @param minFps        自适应降级阈值（<= 0 表示关闭自适应限制）
     */
    public int sample(int configuredMax, int measuredFps, int minFps) {
        if (configuredMax <= 0) {
            currentDepth = 0;
            lowFpsSamples = 0;
            highFpsSamples = 0;
            return 0;
        }
        int minAllowed = 1;
        if (currentDepth < 0 || currentDepth > configuredMax) {
            currentDepth = configuredMax;
        } else if (currentDepth < minAllowed) {
            currentDepth = minAllowed;
        }

        if (minFps <= 0 || measuredFps <= 0) {
            lowFpsSamples = 0;
            highFpsSamples = 0;
            currentDepth = configuredMax;
            return currentDepth;
        }

        if (measuredFps < minFps) {
            highFpsSamples = 0;
            lowFpsSamples++;
            if (lowFpsSamples >= STEP_DOWN_SAMPLES) {
                lowFpsSamples = 0;
                if (currentDepth > minAllowed) {
                    currentDepth--;
                }
            }
        } else if (measuredFps >= minFps + RECOVERY_HYSTERESIS_FPS) {
            lowFpsSamples = 0;
            highFpsSamples++;
            if (highFpsSamples >= STEP_UP_SAMPLES) {
                highFpsSamples = 0;
                if (currentDepth < configuredMax) {
                    currentDepth++;
                }
            }
        } else {
            // 滞回区间 [minFps, minFps + RECOVERY_HYSTERESIS_FPS) 内保持当前深度不动
            lowFpsSamples = 0;
            highFpsSamples = 0;
        }
        return currentDepth;
    }

    /** 当前有效深度（未采样过或重置后返回 -1）。 */
    public int currentDepth() {
        return currentDepth;
    }

    /** 重置状态，下一帧从配置上限重新开始。 */
    public void reset() {
        currentDepth = -1;
        lowFpsSamples = 0;
        highFpsSamples = 0;
    }
}
