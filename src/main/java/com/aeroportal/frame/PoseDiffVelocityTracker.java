package com.aeroportal.frame;

import com.aeroportal.portal.FrameVelocity;
import com.aeroportal.portal.Pose;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.joml.Quaterniond;
import org.joml.Vector3d;

/**
 * 由两次 {@link Pose} 采样差分出参考系速度场。
 *
 * <p><b>刻意不引用任何 Minecraft 类型</b>：只用 {@link Pose}、{@link FrameVelocity} 与 JOML。
 * 差分 + 四元数轴角这一套是最容易写错、也最值得被钉住的部分（符号、顺序、单位），
 * 一旦掺进 {@code ServerLevel}/{@code Entity}，就只能靠 GameTest 验证——而 GameTest 在冷世界下
 * 连目标维度区块都不一定加载得起来。做成纯类之后，{@code PoseDiffVelocityTrackerTest}
 * 可以用具体数值断言每一次速度、每一个轴。
 *
 * <p><b>这是路线 A（差分），不是首选方案。</b>如果 Sable 直接提供线速度/角速度/质心，应当优先用它的值：
 * 语义由作者保证、含物理子步、且不依赖"上一次采样"（差分的天然盲区是第一次过门）。
 * 见 {@code docs/FRAME-VELOCITY.md} 第 2 节。本类的价值是在拿不到直供速度时给出一个
 * 可测试、可替换的退化实现。
 *
 * <p><b>线程模型：实例级 {@code synchronized} 保护内部 Map。</b>公开实例方法（{@link #observe}、
 * {@link #forget}、{@link #clear}、{@link #lastKnown}、{@link #prune}）均在实例监视器上互斥执行，
 * 防止多线程并发采样与 {@code forget}/{@code prune} 造成 {@code HashMap}/{@code LinkedHashMap} 结构破坏或 CME。
 * 同一实例被不同侧共享时，{@code tick} 计数器仍应由调用方保证一致（不同侧独立计数时请各自持有实例，
 * 否则跨来源的乱序 tick 会按 {@code dt <= 0} 规则返回 ZERO 且不覆盖基准样本）。
 *
 * <p>行为约定（每一条都有对应测试）：
 * <ul>
 *   <li>首次采样返回 {@link FrameVelocity#ZERO}：没有参照，任何猜测都是错的。</li>
 *   <li>{@code dt <= 0} 返回 ZERO，<b>且不覆盖基准样本</b>：重复/乱序采样不应污染基准。</li>
 *   <li>角速度用四元数相对旋转 {@code q2 * conj(q1)} 再取轴角乘 dt，<b>不是分量相减</b>：
 *       q 与 -q 是同一姿态，分量相减会把"没动"变成差出 2q 的假旋转。</li>
 *   <li>单位由调用方保证一致：{@code tick} 是调用方自己的单调计数器，返回"每 tick 格 / 每 tick 弧度"。</li>
 * </ul>
 */
public final class PoseDiffVelocityTracker {

    /** 默认容量。每 tick 的采样对象是"几条船"量级，256 足够，上限的意义是防止陈旧 UUID 无界累积。 */
    public static final int DEFAULT_MAX_ENTRIES = 256;

    /** 四元数长度平方的下限：再小就是零四元数（或 NaN），归一化会得到 NaN。 */
    private static final double MIN_QUATERNION_LENGTH_SQUARED = 1e-12;

    /** sin(θ/2) 的下限：θ 接近 0 时轴没有定义，角速度按 0 处理，不拿浮点噪声当轴。 */
    private static final double MIN_SIN_HALF_ANGLE = 1e-12;

    /**
     * 一次采样。
     *
     * <p>{@link Pose} 在构造时已做防御性拷贝，这里直接持有引用即可，不需要再拷贝一遍。
     */
    private record Sample(Pose pose, long tick) {
    }

    /**
     * 用 {@code LinkedHashMap} 而不是 {@code HashMap}：每次采样都先 remove 再 put，
     * 于是迭代顺序恰好等于"最近采样顺序"，{@link #prune} 从头部淘汰即得 LRU 语义，
     * 不需要额外的访问计数器，也不需要排序。
     */
    private final LinkedHashMap<UUID, Sample> samples = new LinkedHashMap<>();

    /**
     * 最近一次算出的速度。
     *
     * <p>为什么要单独存一份而不是"需要时用两个样本现算"：调用方（传送服务）在一个 tick 内
     * 可能查多次同一个参考系，而样本已经被本次 observe 覆盖成当前姿态了，现算只能得到 dt=0。
     * 缓存结果既避免重算，也让"这个 tick 的速度"语义明确。
     */
    private final java.util.Map<UUID, FrameVelocity> lastVelocity = new java.util.HashMap<>();

    private int maxEntries;

    public PoseDiffVelocityTracker() {
        this(DEFAULT_MAX_ENTRIES);
    }

    /**
     * @param maxEntries 容量上限；负数按 0 处理（0 表示"不保留任何历史"，即每次采样都返回 ZERO）
     */
    public PoseDiffVelocityTracker(int maxEntries) {
        this.maxEntries = Math.max(0, maxEntries);
    }

    /**
     * 采样一次，返回该参考系在此刻的速度场。
     *
     * <p>{@code tick} 必须是调用方自己的<b>单调递增</b>计数器（例如 {@code ServerTickEvent} 里自增的
     * {@code long}），不要用 {@code level.getGameTime()}：不同维度/不同 {@code ServerLevel} 的
     * gameTime 起点不同，跨维度时差值可能变成负数（→ 这里返回 ZERO，静默丢速度）或巨大值
     * （→ 速度被除成接近 0）。
     *
     * <p>{@code dt <= 0} 时返回 ZERO 且<b>不覆盖</b>已存样本。这是刻意的：同一 tick 被重复采样
     * （多线程、传送后立即重采样）时，若把基准更新到"同一个 tick"，下一次采样仍然有 dt 可用；
     * 但若把基准更新到"更早的 tick"（乱序），下一次就会算出巨大 dt 并得到荒谬速度。
     * 保留旧样本的代价只是"这一次没继承速度"，远小于"速度变成天文数字"。
     *
     * @param id   参考系 id；为 {@code null} 时直接返回 ZERO
     * @param pose 本次姿态；为 {@code null} 时直接返回 ZERO
     * @param tick 调用方的单调 tick 计数
     * @return 速度场；首次采样、dt 非法、数据退化时均为 {@link FrameVelocity#ZERO}
     */
    public synchronized FrameVelocity observe(UUID id, Pose pose, long tick) {
        if (id == null || pose == null) {
            return FrameVelocity.ZERO;
        }
        Sample previous = samples.get(id);
        if (previous == null) {
            remember(id, pose, tick);
            return FrameVelocity.ZERO;
        }
        long dt = tick - previous.tick();
        if (dt <= 0L) {
            return FrameVelocity.ZERO;
        }
        remember(id, pose, tick);
        FrameVelocity velocity = difference(previous.pose(), pose, dt);
        lastVelocity.put(id, velocity);
        return velocity;
    }

    /** 丢弃某个参考系的历史。船被销毁/子层级卸载时调用，避免条目一直占着容量。 */
    public synchronized void forget(UUID id) {
        if (id != null) {
            samples.remove(id);
            lastVelocity.remove(id);
        }
    }

    public synchronized void clear() {
        samples.clear();
        lastVelocity.clear();
    }

    /**
     * 最近一次 {@link #observe} 算出的速度；从未采样过返回 {@link FrameVelocity#ZERO}。
     *
     * <p>语义是"已知为零"而不是"不知道"——调用方按零速度处理即可，不需要 Optional。
     */
    public synchronized FrameVelocity lastKnown(UUID id) {
        if (id == null) {
            return FrameVelocity.ZERO;
        }
        FrameVelocity velocity = lastVelocity.get(id);
        return velocity != null ? velocity : FrameVelocity.ZERO;
    }

    /**
     * 设定容量上限并立即裁剪：淘汰"最久未被采样"的条目。
     *
     * <p>{@code observe} 内部也会按当前上限自动裁剪，所以本方法不是必需的；
     * 它的用途是显式收紧（测试、或运维命令）以及 {@code prune(0)} 清空。
     *
     * @param maxEntries 新的上限；负数按 0 处理，0 表示清空
     */
    public synchronized void prune(int maxEntries) {
        this.maxEntries = Math.max(0, maxEntries);
        trim(true);
    }

    /** 记录样本并刷新它的"最近采样"位置。 */
    private void remember(UUID id, Pose pose, long tick) {
        samples.remove(id);
        samples.put(id, new Sample(pose, tick));
        trim(false);
    }

    /** 从头部（最久未采样）淘汰，直到不超过上限。forceClean 用于 prune，保证 lastVelocity 与 samples 键集严格同步。 */
    private void trim(boolean forceClean) {
        boolean evicted = false;
        if (samples.size() > maxEntries) {
            Iterator<Map.Entry<UUID, Sample>> it = samples.entrySet().iterator();
            while (samples.size() > maxEntries && it.hasNext()) {
                it.next();
                it.remove();
                evicted = true;
            }
        }
        // 仅在真的淘汰了样本或显式 prune 时才同步清理速度缓存（热路径平时 O(1) 跳过 retainAll）
        if (evicted || forceClean) {
            lastVelocity.keySet().retainAll(samples.keySet());
        }
    }

    /** 由两次采样与 tick 差算出速度场。 */
    private static FrameVelocity difference(Pose previous, Pose current, long dt) {
        Vector3d linear = new Vector3d(current.position()).sub(previous.position()).div(dt);
        Vector3d angular = angularVelocity(previous.rotation(), current.rotation(), dt);
        if (!linear.isFinite() || !angular.isFinite()) {
            // 损坏的位姿（NaN/Inf）在真实数据里出现过；宁可这一 tick 不继承速度，也不要把 NaN 写进
            // entity.setDeltaMovement —— 那会让实体位置变成 NaN，且很难从日志里看出源头。
            return FrameVelocity.ZERO;
        }
        // center 取本次采样的 position：linear 就是这一点的世界速度，于是 at(center) == linear 恒成立。
        // 换任何别的参考点（门原点、船体包围盒中心）都会让 at() 的角速度项多出一个常数偏移。
        return new FrameVelocity(linear, angular, current.position());
    }

    /**
     * 由两次姿态算出角速度（每 tick 弧度）。
     *
     * <p>相对旋转必须是 {@code q2 * conj(q1)}（世界系），不能是分量相减，也不能是 {@code conj(q1) * q2}
     * （体坐标系，轴向不同）。理由见 {@code docs/FRAME-VELOCITY.md} 2.4 节。
     */
    private static Vector3d angularVelocity(Quaterniond from, Quaterniond to, long dt) {
        Quaterniond q1 = unit(from);
        Quaterniond q2 = unit(to);
        if (q1 == null || q2 == null) {
            return new Vector3d();
        }
        Quaterniond delta = new Quaterniond(q2).mul(new Quaterniond(q1).conjugate());
        if (delta.w < 0.0) {
            // q 与 -q 表示同一姿态。取最短弧（θ ∈ [0, π]），否则 179° 会被解释成 181°，轴向翻转。
            delta = new Quaterniond(-delta.x, -delta.y, -delta.z, -delta.w);
        }
        double w = Math.max(-1.0, Math.min(1.0, delta.w));
        double sinHalf = Math.sqrt(Math.max(0.0, 1.0 - w * w));
        if (sinHalf < MIN_SIN_HALF_ANGLE) {
            // θ≈0：轴未定义，角速度就是 0。不要用 (x,y,z)/sinHalf，那会把浮点噪声放大成任意轴。
            return new Vector3d();
        }
        double angle = 2.0 * Math.acos(w);
        return new Vector3d(delta.x, delta.y, delta.z).div(sinHalf).mul(angle / dt);
    }

    /** 归一化四元数；零长度或非有限值返回 {@code null}（调用方按"没有旋转"处理）。 */
    private static Quaterniond unit(Quaterniond q) {
        if (q == null) {
            return null;
        }
        double lengthSquared = q.lengthSquared();
        // 用 "!(x > 下限)" 而不是 "x <= 下限"，是为了让 NaN 也落进这个分支
        if (!(lengthSquared > MIN_QUATERNION_LENGTH_SQUARED)) {
            return null;
        }
        return new Quaterniond(q).normalize();
    }
}
