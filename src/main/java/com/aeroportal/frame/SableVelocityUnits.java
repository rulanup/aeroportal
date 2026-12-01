package com.aeroportal.frame;

import com.aeroportal.portal.FrameVelocity;
import org.joml.Vector3d;

/**
 * Sable 直供速度 → 本模组 {@link FrameVelocity} 的<b>单位换算与语义适配</b>。
 *
 * <p>把换算单独抽成一个只依赖 JOML 的纯类，是为了让"20 倍"这个最容易出、也最难看出来的错
 * 能被 JUnit 钉死（{@code SableVelocityUnitsTest}）。本类<b>刻意不引用任何 Minecraft 或 Sable 类型</b>：
 * 一旦掺进 {@code Level}/{@code SubLevelAccess}，单位换算就只能靠 GameTest 验证，
 * 而 GameTest 在冷世界下连目标维度区块都不一定加载得起来。
 *
 * <h2>一、Sable 的 {@code getVelocity} 返回的是「每秒」，不是「每 tick」</h2>
 *
 * <p>这是本类存在的唯一理由，所以把证据完整写在这里（全部来自对
 * {@code sable-companion-common-1.21.1-1.6.0.jar} 与 Sable 2.0.6 的 {@code javap -c -p}）。
 * <b>四条证据互相独立，指向同一个结论</b>：
 *
 * <ol>
 *   <li><b>Sable 自己的消费者乘了 0.05。</b>
 *       {@code dev/ryanhcode/sable/api/entity/EntitySubLevelUtil}（把船速施加到实体上的地方）
 *       在拿到 {@code getVelocity(Level, Vector3dc, Vector3d)} 的返回值后，紧接着就是
 *       {@code ldc2_w 0.05d} + {@code Vector3d.mul(D)}。实体 {@code deltaMovement} 的单位是
 *       "每 tick 格"，所以只有"getVelocity 给每秒、乘 0.05 才变成每 tick"这一种自洽解释。</li>
 *   <li><b>物理步长就是 0.05 秒。</b>
 *       {@code SubLevelPhysicsSystem#tickPipelinePhysics} 里
 *       {@code dt = 0.05 / config.substepsPerTick}。Rapier 是 SI 单位（米/秒），
 *       每 tick 只推进 1/20 秒。所以 {@code RigidBodyHandle#getLinearVelocity()} 返回的必然是每秒。</li>
 *   <li><b>Sable 自己把"每 tick 位移"乘 20 存成速度。</b>
 *       {@code SubLevelPhysicsSystem#updatePose} 先算
 *       {@code latestLinearVelocity = pose.position() - lastPose.position()}（每 tick 位移），
 *       随后 {@code ldc2_w 20.0d} + {@code mul}；角速度同样乘 20。
 *       若速度本来是每 tick，这两次乘法就是错的。</li>
 *   <li><b>getVelocity 的客户端分支同样乘 20。</b>
 *       {@code ActiveSableCompanion#getVelocity(Level, SubLevelAccess, Vector3dc, Vector3d)}
 *       在非 {@code ServerSubLevel} 时返回
 *       {@code (pose.transformPosition(pos) - lastPose.transformPosition(pos)) * 20.0}。
 *       两条分支（Rapier 直读 / 姿态差分×20）只有都按"每秒"才自洽。</li>
 * </ol>
 *
 * <p>而 {@link SubLevelVelocitySource} 的契约（第 25 行）是"每 tick 格 / 每 tick 弧度"，
 * 与 {@code Entity#getDeltaMovement()} 同一套单位。所以<b>直供值必须除以 20</b>。
 * 少除这一次，船速就是实际值的 20 倍：船载门会把玩家以 20 倍速度甩出去，
 * 而"静止的船"看起来完全正常——这就是为什么这条换算必须有独立的单测。
 *
 * <h2>二、Sable 给的是「查询点的速度」，不是「质心速度」</h2>
 *
 * <p>{@code getVelocity} 的服务端分支是
 * {@code linear + angular × (transformPosition(pos) - pose.position())}，
 * 即刚体运动学的 {@code v(p) = v_质心 + ω × (p - 质心)}——<b>它同时取了线速度与角速度再合成</b>，
 * 所以返回值已经包含"该点因为自转额外获得的速度"。客户端分支（两帧姿态差×20）同理，
 * 它是"这个物质点在两帧之间跑了多远"，也已经是点速度。
 *
 * <p>由此得到 {@link #pointVelocityToFrame} 的取舍：点速度直接当 {@code linear}，
 * {@code angular} 置零、{@code center} 取该点。因为点速度<b>已经</b>含了角速度贡献，
 * 再补一项 {@code ω × (p - center)} 就是重复计算。
 *
 * <p><b>代价必须写清楚：</b>这样构造出的速度场只在<b>采样点</b>精确。
 * 对另一个点 {@code p'}，{@code FrameVelocity#at(p')} 会退化成纯平移（丢掉 {@code ω × (p' - p)}）。
 * 这是"点速度"方案的固有代价，不是 bug。调用方要么就在采样点求值，
 * 要么对每个关心的点各调一次直供——不要指望一个采样点能外推到整条船。
 */
public final class SableVelocityUnits {

    /**
     * Minecraft 固定 tick 率。1 秒 = 20 tick。
     *
     * <p>写死成常量而不是读配置：Sable 的物理步长 {@code 0.05} 也是写死的（见类注释证据 2），
     * 两边的换算常数必须是同一个值，否则"物理步长改了但换算没改"会静默错。
     */
    public static final double TICKS_PER_SECOND = 20.0;

    /** {@link #TICKS_PER_SECOND} 的倒数，即 Sable 速度 → 本模组速度的乘数（0.05）。 */
    public static final double SECONDS_PER_TICK = 1.0 / TICKS_PER_SECOND;

    private SableVelocityUnits() {
    }

    /**
     * 把 Sable 的「每秒格」换算成 {@link SubLevelVelocitySource} 契约要求的「每 tick 格」。
     *
     * @param perSecond Sable 返回值；为 {@code null} 或含非有限值时返回零向量（不抛异常）
     * @return 新的向量（不改动入参）
     */
    public static Vector3d perSecondToPerTick(Vector3d perSecond) {
        if (perSecond == null) {
            return new Vector3d();
        }
        Vector3d converted = new Vector3d(perSecond).mul(SECONDS_PER_TICK);
        // NaN/Inf 会顺着 at() 一路进 entity.setDeltaMovement，把实体位置变成 NaN，
        // 而那种错误在日志里几乎看不出源头。宁可这一 tick 按静止处理。
        return converted.isFinite() ? converted : new Vector3d();
    }

    /**
     * 反向换算（「每 tick 格」→「每秒格」）。
     *
     * <p>当前没有生产调用方。留着是因为它让"换算方向"这件事在单测里可以被双向断言：
     * 只测一个方向时，把 {@code mul} 写成 {@code div} 也能通过。
     */
    public static Vector3d perTickToPerSecond(Vector3d perTick) {
        if (perTick == null) {
            return new Vector3d();
        }
        Vector3d converted = new Vector3d(perTick).mul(TICKS_PER_SECOND);
        return converted.isFinite() ? converted : new Vector3d();
    }

    /**
     * 把一个「点速度」（Sable 语义：每秒、世界轴）包装成本模组的速度场。
     *
     * <p>angular 置零、center 取该点：点速度已经含了角速度贡献，再补一项就是重复计算。
     * 代价见类注释第二节末尾——只在采样点精确。
     *
     * @param pointVelocityPerSecond Sable 在该点返回的速度（每秒、世界轴）
     * @param worldPoint             该点的<b>世界</b>坐标（不是子层级局部坐标）
     * @return 速度场；入参为 null 或含非有限值时返回 {@link FrameVelocity#ZERO}
     */
    public static FrameVelocity pointVelocityToFrame(Vector3d pointVelocityPerSecond, Vector3d worldPoint) {
        if (pointVelocityPerSecond == null || worldPoint == null) {
            return FrameVelocity.ZERO;
        }
        if (!pointVelocityPerSecond.isFinite() || !worldPoint.isFinite()) {
            return FrameVelocity.ZERO;
        }
        return new FrameVelocity(perSecondToPerTick(pointVelocityPerSecond), new Vector3d(), worldPoint);
    }
}
