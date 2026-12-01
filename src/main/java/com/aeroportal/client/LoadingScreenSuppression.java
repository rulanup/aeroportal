package com.aeroportal.client;

/**
 * 客户端跨维度加载屏抑制窗口状态机（纯状态逻辑，不依赖客户端 GUI 类）。
 *
 * <p>为什么把状态机与 {@code ScreenEvent.Opening} 监听拆开：
 * <ul>
 *   <li>{@code AeroPortalsNetwork} 在双端加载，直接调用本类激活窗口不会把
 *       {@code Screen}/{@code Minecraft} 等客户端类带进专用服务端加载路径；</li>
 *   <li>可在纯 JUnit 5 中独立验证激活、单次消费、非加载屏不误消费、超时自动清零等语义。</li>
 * </ul>
 */
public final class LoadingScreenSuppression {

    /** 默认抑制窗口时长（tick）：40 tick = 2 秒，足够覆盖单次跨维切屏并及时失效。 */
    public static final int DEFAULT_DURATION_TICKS = 40;

    /** 运行时全局实例（由网络收包激活、客户端 tick 递减、Opening 事件消费）。 */
    public static final LoadingScreenSuppression GLOBAL = new LoadingScreenSuppression();

    private int remainingTicks;

    public LoadingScreenSuppression() {
    }

    /** 激活抑制窗口；非正数不激活，若已有更长剩余窗口则保留较大值。 */
    public synchronized void activate(int durationTicks) {
        int clamped = Math.max(0, durationTicks);
        this.remainingTicks = Math.max(this.remainingTicks, clamped);
    }

    /** 每个客户端 tick 递减一次；归零后自动失效，避免误伤后续原版传送门。 */
    public synchronized void tick() {
        if (remainingTicks > 0) {
            remainingTicks--;
        }
    }

    /**
     * 尝试消费一次加载屏抑制。
     *
     * @param isLoadingScreen 当前正要打开的界面是否为目标加载屏（{@code ReceivingLevelScreen}/{@code LevelLoadingScreen}）
     * @return {@code true} 表示应当取消本次界面打开；同时立即清零窗口（单次触发语义）
     */
    public synchronized boolean tryConsume(boolean isLoadingScreen) {
        if (!isLoadingScreen || remainingTicks <= 0) {
            return false;
        }
        remainingTicks = 0;
        return true;
    }

    /** 断线/退回标题界面时清零，避免窗口状态残留到下一次进世界。 */
    public synchronized void reset() {
        remainingTicks = 0;
    }

    public synchronized boolean isActive() {
        return remainingTicks > 0;
    }

    public synchronized int remainingTicks() {
        return remainingTicks;
    }
}
