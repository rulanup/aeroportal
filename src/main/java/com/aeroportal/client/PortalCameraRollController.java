package com.aeroportal.client;

/**
 * 穿门瞬间的相机侧倾（roll）包络：纯数学 + 纯标量状态，无渲染调用、无事件、无配置依赖。
 *
 * <p>为什么是纯静态、且刻意不 import 任何事件/配置类型：这个类要回答的只有一个问题——
 * "给定开始时刻与当前时刻，这一帧该歪多少度"。一旦把事件订阅、配置读取或渲染调用卷进来，
 * 它就只能在真实的客户端里被观察，曲线形状（起始幅值、衰减率、收尾时机）就没法在无显示环境的
 * 单测里钉死。反过来，纯静态 + 只依赖 {@code java.lang.Math} 意味着服务端永不加载它
 * （没有 {@code @EventBusSubscriber}、没有 mixin 目标、没有类初始化入口），
 * 静态持有几个标量也不会产生跨端副作用。
 *
 * <p>为什么用指数阻尼而不是线性衰减：线性 {@code 1 - t} 在终点处导数为 {@code -1}，
 * 角度会以最大速度撞到 0 然后瞬间停住，视觉上是一次"顿挫"；指数衰减的角速度单调减小，
 * 到终点时速度已接近 0，收尾是"沉下去"而不是"被掰平"。这里取 {@code exp(-4.6 t)}，
 * 使 t=1 时残量约 1%（{@code e^-4.6 ≈ 0.0101}），再配合 {@link #SETTLE_EPS} 判定，
 * 剩余角度不会被人眼察觉。
 *
 * <p>为什么是 0.4s：穿门本身是瞬态事件（位移通常 1~3 个 tick 就完成），侧倾必须在这之前
 * 或同时收尾，否则玩家在门另一侧已经站稳、画面还在歪。0.3s 以下在 20Hz 客户端只有 6 帧，
 * 容易被当成掉帧抖动；0.5s 以上又开始与"我已经站好了"的体感脱节。0.4s（约 8 帧）
 * 是能看清又不滞留的长度，同时落在需求给定的 0.3~0.5s 区间内。
 */
public final class PortalCameraRollController {

    /** 侧倾包络总时长：0.4s，落在需求的 0.3~0.5s 区间内（20Hz 客户端约 8 帧）。 */
    public static final long DURATION_NANOS = 400_000_000L;

    /** 侧倾幅值上限 18°：再大就不是"穿门的失重感"而是画面故障，也接近晕动症的阈值。 */
    public static final float MAX_ROLL = (float) Math.toRadians(18.0);

    /** 低于该弧度（约 0.0057°）的请求视为"不需要侧倾"：为不可见的角度起一个计时器纯属浪费。 */
    private static final float SETTLE_EPS = 1.0e-4f;

    /** 指数衰减系数：{@code e^-4.6 ≈ 0.0101}，使包络在 t=1 时只剩约 1%。 */
    private static final double DECAY_RATE = 4.6;

    /** 比率分母的极小量：两侧速度都为 0 时避免 0/0，并让"几乎垂直穿门"仍收敛到 0 而不是 NaN。 */
    private static final double RATIO_EPS = 1.0e-6;

    /** 总开关，默认开。关掉后 {@link #roll(long)} 恒为 0，用于排查"画面歪了是不是这个功能的锅"。 */
    private static boolean enabled = true;

    /** 是否有一段包络正在跑。为 false 时 {@link #roll(long)} 直接返回 0，不做任何时间运算。 */
    private static boolean active;

    /** 包络起始时刻（调用方给的时间戳，单位纳秒，与 {@link System#nanoTime()} 同一时基）。 */
    private static long startNanos;

    /** 包络起始幅值（已钳到 ±{@link #MAX_ROLL}）。 */
    private static float initialRoll;

    private PortalCameraRollController() {
    }

    /** 关闭时立即 {@link #reset()}：否则下次读到的会是上一次穿越的残余角度。 */
    public static void setEnabled(boolean on) {
        enabled = on;
        if (!on) {
            reset();
        }
    }

    /** 当前总开关状态。 */
    public static boolean enabled() {
        return enabled;
    }

    /**
     * 开始一段侧倾包络。
     *
     * <p>入参先钳到 ±{@link #MAX_ROLL}；钳制后若绝对值仍小于 {@link #SETTLE_EPS}，
     * 说明这次穿越几乎不需要侧倾，直接 {@link #reset()} 而不是跑一段不可见的动画。
     */
    public static void begin(float rollRadians, long nowNanos) {
        // 关闭期间不允许武装包络：否则关着开关穿一次门、再打开，第一帧就会吃到一记来路不明的侧倾。
        if (!enabled) {
            return;
        }
        if (!Float.isFinite(rollRadians)) {
            // NaN/Inf 说明上游算出了坏值：宁可不歪，也不要把 NaN 传进相机姿态。
            reset();
            return;
        }
        float clamped = clampRoll(rollRadians);
        if (Math.abs(clamped) < SETTLE_EPS) {
            reset();
            return;
        }
        initialRoll = clamped;
        startNanos = nowNanos;
        active = true;
    }

    /**
     * 当前帧的侧倾弧度。
     *
     * <p>{@code t = (now - start) / DURATION} 钳到 [0,1]（时钟回拨或调用方给了更早的时间戳时，
     * 按"刚开始"处理，返回起始幅值而不是负数指数）。未激活或总开关关闭时返回 0。
     * {@code t >= 1} 时视为包络结束：先 {@link #reset()} 再返回 0，让状态自己收干净，
     * 调用方不需要额外的"结束判定"。
     */
    public static float roll(long nowNanos) {
        if (!enabled || !active) {
            return 0.0f;
        }
        double t = (double) (nowNanos - startNanos) / (double) DURATION_NANOS;
        if (t <= 0.0) {
            return initialRoll;
        }
        if (t >= 1.0) {
            reset();
            return 0.0f;
        }
        return (float) (initialRoll * Math.exp(-DECAY_RATE * t));
    }

    /** 清空包络状态。不碰 {@link #enabled}：开关是配置语义，状态是动画语义，两者分开。 */
    public static void reset() {
        active = false;
        startNanos = 0L;
        initialRoll = 0.0f;
    }

    /**
     * 由穿越速度推导该给多少侧倾。
     *
     * <p>横向速度占比越大，说明玩家是"斜着擦进门"的，侧倾越明显；正对着门穿过
     * （横向速度 ≈ 0）则完全不歪。分母加 {@link #RATIO_EPS} 保证两者都为 0 时比率是 0
     * 而不是 NaN。符号只由 {@code sideSign} 决定：{@code >= 0} 取正、其余取负，
     * 幅值恒非负，因此返回值的绝对值不会超过 {@link #MAX_ROLL}。
     *
     * <p>任何非有限输入（NaN/Inf）一律返回 0：坏输入不该变成歪掉的相机。
     */
    public static float rollForCrossing(double lateralSpeed, double normalSpeed, double sideSign) {
        if (!Double.isFinite(lateralSpeed) || !Double.isFinite(normalSpeed) || !Double.isFinite(sideSign)) {
            return 0.0f;
        }
        double lateral = Math.abs(lateralSpeed);
        double normal = Math.abs(normalSpeed);
        double ratio = lateral / (lateral + normal + RATIO_EPS);
        double magnitude = MAX_ROLL * clamp01(ratio);
        double signed = sideSign >= 0.0 ? magnitude : -magnitude;
        // 幅值本身已 <= MAX_ROLL，这里再钳一次是为了让"返回值恒在 ±MAX_ROLL 内"成为显式契约，
        // 而不是依赖上面几行都不出错。
        return clampRoll((float) signed);
    }

    /**
     * 混合朝向门对（水平 ↔ 竖直 90° 旋转）穿门时的保底基准横滚幅值（弧度）。
     *
     * <p>垂直自由落体穿过水平地板门时，速度几乎全在法向上，{@link #rollForCrossing} 算出的
     * 横向占比趋近 0，穿越后画面没有任何倾斜脉冲。但门对本身做了 90° 旋转——出口是竖直墙门，
     * 这段朝向突变理应有感。于是给混合门对一份与速度无关的保底基准脉冲，量级落在需求的
     * 12°~15° 区间（取 13°，居中偏下，给速度分量留出余量再钳到 18° 上限）。
     */
    public static final float MIXED_ORIENTATION_BASELINE_ROLL = (float) Math.toRadians(13.0);

    /**
     * 混合朝向门对的横滚：{@link #rollForCrossing} 的速度分量与保底基准脉冲叠加。
     *
     * <p>两者是不同的物理原因，所以是加法而不是取大/取代：速度分量回答"是不是斜着擦过门"，
     * 基准脉冲回答"门对本身是否做了 90° 旋转"。叠加后仍整体钳到 ±{@link #MAX_ROLL}——
     * 基准脉冲不是额外配额，上限始终唯一。
     *
     * <p><b>{@code sideSign} 必须是几何符号，不是速度符号</b>：调用方应传入"玩家水平朝向
     * 与出口门横向轴"的点积符号，而不是横向速度的符号。原因是本方法存在的场景——
     * 垂直自由落体——横向速度本身趋近 0，其符号在浮点噪声里随正负抖动，若仍用速度符号，
     * 同一次近乎相同的穿越会在左右两个方向随机乱跳。两个分量共用这同一个 {@code sideSign}，
     * 不会互相矛盾。
     *
     * <p>非有限 {@code sideSign} 退化为只返回速度分量（此时 {@link #rollForCrossing} 本身
     * 也已经因同一校验退化为 0）：坏输入不叠加基准脉冲，不该把 NaN 污染成一个看似正常的角度。
     */
    public static float rollForMixedOrientationCrossing(double lateralSpeed, double normalSpeed, double sideSign) {
        float speedBased = rollForCrossing(lateralSpeed, normalSpeed, sideSign);
        if (!Double.isFinite(sideSign)) {
            return speedBased;
        }
        float baseline = sideSign >= 0.0 ? MIXED_ORIENTATION_BASELINE_ROLL : -MIXED_ORIENTATION_BASELINE_ROLL;
        return clampRoll(speedBased + baseline);
    }

    private static float clampRoll(float radians) {
        if (radians > MAX_ROLL) {
            return MAX_ROLL;
        }
        if (radians < -MAX_ROLL) {
            return -MAX_ROLL;
        }
        return radians;
    }

    private static double clamp01(double value) {
        if (value < 0.0) {
            return 0.0;
        }
        if (value > 1.0) {
            return 1.0;
        }
        return value;
    }
}
