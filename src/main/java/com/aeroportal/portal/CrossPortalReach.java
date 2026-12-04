package com.aeroportal.portal;

import org.joml.Vector3d;

/**
 * 穿门交互的触及预算：两段距离各自的局部上界 + 两段之和的全局上界。
 *
 * <h2>为什么不是"总距离不超过 4.5"</h2>
 * <p>穿门交互天然被门切成两段：眼睛到门面（{@code entryDistance}）与出口到目标方块
 * （{@code exitDistance}）。只卡总距离会放行"在门这边贴着门、过门后伸到 8 格外的方块"，
 * 只卡单段又会放行"每段 4.4、合计 8.8"的绕行。两者都必须卡：
 * <ul>
 *   <li>单段上界：一段就超限意味着玩家手已经伸出门框或伸进了墙里；</li>
 *   <li>和上界：这是玩家真正感受到的"手臂长度"，两段都合法但加起来离谱同样不成立。</li>
 * </ul>
 *
 * <p>纯函数、不碰客户端类：服务端要独立复核客户端报上来的目标，两侧必须用同一套判据。
 */
public final class CrossPortalReach {

    /** 原版方块交互距离（格）。穿门预算缺省向它对齐，避免"同一个方块隔门就能挖更远"。 */
    public static final double MAX_BLOCK_REACH = 4.5;

    /** 触及上限的下界（格）：低于它连"隔门点一下门内的方块"都不成立，配置写错时兜底。 */
    public static final double MIN_LIMIT = 0.5;

    /** 触及上限的上界（格）：比 {@link PortalTargeting#DEFAULT_REACH} 的 8 格再大就不再是"触及"。 */
    public static final double MAX_LIMIT = 8.0;

    /**
     * 一次触及的结算结果。
     *
     * @param entryDistance 眼睛到源门面命中点的距离（格）
     * @param exitDistance  出口门面到目标方块中心的距离（格）
     * @param limit         实际生效的上限（已夹到 {@code [MIN_LIMIT, MAX_LIMIT]}）
     * @param ok            是否允许这次交互
     */
    public record Budget(double entryDistance, double exitDistance, double limit, boolean ok) {

        /** 两段之和，供日志与调参用；判定本身不只看它（见类注释）。 */
        public double total() {
            return entryDistance + exitDistance;
        }
    }

    private CrossPortalReach() {
    }

    /**
     * 把配置来的上限夹进 {@code [MIN_LIMIT, MAX_LIMIT]}。
     *
     * <p>为什么夹而不报错：上限来自配置/属性，写错一个数量级（{@code 45} 或 {@code 0.05}）
     * 不该让交互整个失效或变成"隔墙取物"。{@code ±Infinity} 会被夹到两端；
     * {@code NaN} 无法比较，退回原版方块距离——这是唯一有依据的中性取值。
     */
    public static double clampLimit(double requested) {
        if (Double.isNaN(requested)) {
            return MAX_BLOCK_REACH;
        }
        return Math.min(MAX_LIMIT, Math.max(MIN_LIMIT, requested));
    }

    /**
     * 结算一次穿门触及。
     *
     * <p>距离一律用 {@code Vector3d.distance}（真实欧氏距离），不用分轴差值：
     * 斜向伸手在轴上看着"都在范围内"，实际早就超了。
     *
     * <p>任一端点缺失或含 NaN/Inf 时 {@code ok=false} 且距离原样保留（NaN）：
     * 把非法输入当成 0 会让"坏输入"通过校验，而这是唯一能绕过触及上限的路径。
     */
    public static Budget evaluate(Vector3d eye, Vector3d entryPoint, Vector3d exitPoint,
                                  Vector3d targetCenter, double limit) {
        double clamped = clampLimit(limit);
        if (eye == null || entryPoint == null || exitPoint == null || targetCenter == null) {
            return new Budget(Double.NaN, Double.NaN, clamped, false);
        }
        double entryDistance = eye.distance(entryPoint);
        double exitDistance = exitPoint.distance(targetCenter);
        boolean ok = Double.isFinite(entryDistance) && Double.isFinite(exitDistance)
                && entryDistance <= clamped
                && exitDistance <= clamped
                && entryDistance + exitDistance <= clamped;
        return new Budget(entryDistance, exitDistance, clamped, ok);
    }
}
