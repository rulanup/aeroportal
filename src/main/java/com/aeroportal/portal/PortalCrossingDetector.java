package com.aeroportal.portal;

import java.util.Objects;
import java.util.Optional;
import org.joml.Quaterniond;
import org.joml.Vector3d;

/**
 * 用线段与门面求交来判定跨越，避免只看两端符号而漏掉高速实体。
 *
 * <p><b>判定坐标系：门自己的参考系，不是世界</b>
 *
 * <p>船载门的门框每 tick 都在动。实体的世界位移 = 「实体相对门的位移」+「门自身的位移」，
 * 两者混在一起时，拿世界线段去和门的<b>当前世界矩形</b>求交，量到的就不是相对运动：
 *
 * <ul>
 *   <li><b>假阳性</b>：门朝实体扫过来（实体在甲板上、相对门静止）。门沿法向平移 3 格，
 *       实体世界位置也跟着平移 3 格；但平面已经跑到实体前面去了，于是「上一 tick 的世界点」
 *       落在平面负侧、「当前世界点」落在正侧 —— 世界线段被判为穿门，凭空传送。</li>
 *   <li><b>假阴性</b>：实体相对门确实穿过了门面，而门同时朝同一方向平移。
 *       世界线段两端落在平面同侧 —— 该传却不传。</li>
 * </ul>
 *
 * <p>解法：把两个采样点各自投影回「门在那一 tick 的参考系」里，在局部坐标中做线段与矩形求交。
 * 在门的参考系里门永远是静止的，于是局部坐标的变化量恰好就是「实体相对门怎么动」；
 * 判定成立后再把落点变换回世界坐标给上层用（上层只认世界坐标）。
 *
 * <p><b>每个采样点必须用它自己那一 tick 的姿态 —— 不要改成「两个点都用当前姿态」</b>
 *
 * <p>投影公式是 {@code q_k = R_k⁻¹ · (w_k - t_k)}：上一 tick 的世界点减去的是<b>上一 tick 的帧原点</b>。
 * 若两个点都用当前姿态，得到的是 {@code R₁⁻¹·(w₀ - t₁)}，门的位移 {@code t₀ - t₁} 仍留在差里，
 * 假阳性一点没消除。具体数字（{@code shipApproachingDoesNotTeleportDeckRider} 用的就是这组）：
 * 门局部原点 (0,0,0)、法向 +Z，实体相对门固定在局部 (1,1,1)，上一 tick 帧原点 (0,0,-3)、
 * 当前帧原点 (0,0,0)。正确做法得到局部 (1,1,1) → (1,1,1)，退化线段，不判跨越；
 * 若两个点都用当前姿态则得到 (1,1,-2) → (1,1,1)，跨过 d=0 —— 正是要消灭的那次假阳性。
 * 该取舍由 {@code usingOnlyTheCurrentPoseWouldStillReportTheFalsePositive} 显式钉住。
 *
 * <p>代价：调用方必须同时给出上一 tick 与当前 tick 的姿态。只有当前姿态时，
 * 「退化做法」就是把同一个姿态传两次 —— 那等价于改动前的行为，能编译能跑，
 * 但门的位移不会被扣掉。本类刻意不提供「只给当前姿态」的重载，就是为了不让那条路看起来是对的。
 *
 * <p><b>向后兼容</b>：{@link FrameSpace.World} 的逆变换是恒等，世界门必须与改动前完全一致。
 * 这一条不靠「用恒等姿态再算一遍」，而是靠世界坐标系直接转调旧的
 * {@link #detect(PortalGeometry, Vector3d, Vector3d)}：世界门根本走不到新代码，行为逐位不变。
 *
 * <p><b>线程模型：纯函数、无状态</b>，只读入参。服务端 tick 线程与 JUnit 都可直接调用。
 */
public final class PortalCrossingDetector {

    /**
     * 恒等姿态提供者。
     *
     * <p>世界坐标系的端点靠它解析成世界几何；与 {@link PortalEndpoint#resolve} 在
     * provider 返回 empty 时的降级路径（{@link Pose#IDENTITY}）完全等价。
     */
    private static final PortalFrameProvider IDENTITY_FRAMES = space -> Optional.of(Pose.IDENTITY);

    /** 横向贴框滑动防误判阈值：存在面内位移且法向位移过小/倾角过浅时视为贴框滑动，不触发穿门。 */
    public static final double MIN_LATERAL_GUARD_TRANSVERSE = 1.0e-3;
    public static final double MAX_GRAZE_NORMAL_DELTA = 0.05;
    public static final double MIN_CROSSING_NORMAL_RATIO = 0.10;
    public static final double APERTURE_SIDE_MARGIN = 1.0e-4;
    public static final double GRAZE_START_OUTSIDE_TOLERANCE = 0.02;
    /** 贴面碰撞微抖阈值（格）：起点和终点距门平面均不足 1mm 视作方块碰撞数值抖动而非主动跨面。 */
    public static final double MIN_SURFACE_JITTER_DEPTH = 1.0e-3;
    /** 贴框侧柱安全半宽（格）：距左右边框不足玩家半宽（0.30 格）时，纯/高横向比例蹭框滑动严禁触发穿门。 */
    public static final double RIM_GRAZE_HALF_WIDTH = 0.30;
    public static final double MIN_RIM_CROSSING_NORMAL_RATIO = 0.25;

    /** 法向竖直判据：{@code |normal.y|} 超过该阈值即视为水平门（地板门 / 天花板门）。 */
    public static final double HORIZONTAL_NORMAL_Y = 0.99;

    /**
     * 脚位与门平面重合判据（格）。
     *
     * <p>水平地板门嵌在平地里时，脚底就<b>压在</b>门平面上，永远不会出现负的 {@code d}——
     * 指望符号变化等于永远不触发。1e-4 格（0.1 毫米）远小于方块尺度，又足以吸收
     * {@code toLocal} 的浮点误差（门被旋转后约 1e-16 量级）。
     */
    public static final double HORIZONTAL_CONTACT_EPSILON = 1.0e-4;

    /**
     * 水平门"人正贴在门面上"的容差（格）。
     *
     * <p>为什么需要它、又为什么必须比 {@link #HORIZONTAL_CONTACT_EPSILON} 宽两个数量级：
     * 上一扇门把玩家抛到下方门面上之后，玩家是<b>静止贴面</b>的 —— 脚位被碰撞解算压在
     * 门面附近的 {@code d ≈ 0} 上，但这个 {@code d} 是"贴住"而不是"精确落在平面上"：
     * AABB 与方块面接触时的解算会把脚位留在零点两侧若干厘米处，再叠加 {@code toLocal}
     * 的浮点误差。1e-4 只够判"精确落在平面上"，判不出"人贴着面"，于是冷却解除那一刻
     * 拿不到任何可用的检测结果。0.08 格（8 厘米）远小于方块尺度，也小于玩家半宽 0.30 格，
     * 不会把"站在门面旁边"误算成贴面。
     */
    private static final double RESTING_SURFACE_EPS = 0.08;

    /**
     * 水平<b>地板</b>门向下沉陷方向的容差扩展（格），仅用于 {@code d} 为负（脚位落在门面下方/框内）的一侧。
     *
     * <p>地板门嵌在平地里时，门框底面实体方块顶面可以比门面低整整一格以内——仓库实机复现值正是
     * 门面 {@code y = -59.5}、门框底面 {@code y = -60.0}，即 {@code signedDistance = -0.5}：玩家落入
     * 坑底后静止贴在门框底面上，而不是贴在门面上。{@link #RESTING_SURFACE_EPS} 只覆盖 ±0.08 的贴面
     * 抖动，够不到这个坑；0.65 留出余量覆盖 -0.5 的坑底再加浮点误差，而不是正好卡在 -0.5 的边界上。
     *
     * <p>只放宽负方向：正方向（脚位在门面上方）没有"框底更低"这个物理原因，继续用
     * {@link #RESTING_SURFACE_EPS} 收紧，避免把"刚要往下探出门面"误判成贴面。
     *
     * <p><b>它同时是"坑底深度"的公开定义</b>：脚位落在 {@code [-RESTING_SURFACE_DEEP_EPS, 0)}
     * 区间内，意味着人已经站在门洞里（坑底），而不是"站在门面外侧"。出口方向判定
     * （{@link PortalTransform#exitSignForCrossing}）要按这条边界把这种姿势算作<b>正面进入</b>，
     * 否则玩家在坑底起跳时会被速度判据当成"从背面穿入"，出口符号取反送到目标门背面。
     * 两处共用同一个常量，避免"多深算坑底"出现两份互相漂移的数字。
     */
    public static final double RESTING_SURFACE_DEEP_EPS = 0.65;

    private PortalCrossingDetector() {
    }

    /**
     * 一次跨越。
     *
     * <p>{@code point} 是<b>当前帧</b>的世界坐标；{@code local} 是门面局部坐标 {@code (u, v, d)}，
     * 与坐标系无关（{@code u}/{@code v} 沿门的两个轴、{@code d} 沿法向，交点上恒为 0）。
     */
    public record Crossing(Vector3d point, Vector3d local, double t) {
    }

    /** 候选交点及其所属对象：{@code t} 是交点在 {@code prev -> curr} 线段上的归一化位置。 */
    public record Candidate<T>(double t, T value) {
    }

    /**
     * 在多个候选门中取**沿运动方向最先碰到**的那一个（{@code t} 最小）。
     *
     * <p><b>为什么必须按 {@code t} 排序、而不是按遍历顺序：</b>掉帧时客户端会一次补跑多个 tick，
     * 采样线段可能从入口门 A 前一直拉到出口门 B 附近（{@code prevPos≈A}、{@code currPos≈B}）。
     * 这条长弦会同时与 A（{@code t≈0}）和 B（{@code t≈1}）相交。若先遍历到 B，就会执行
     * {@code B -> A} 的逆向变换，把实体沿位移反向甩到 A 后方恰好一个门间距处——正是掉帧时
     * "被传到入口门后面"的成因。取最小 {@code t} 才等价于"实体真正先穿过哪一扇门"。
     *
     * <p>纯函数、无状态：服务端 tick 与客户端预测共用同一份顺序语义。
     */
    public static <T> java.util.Optional<T> firstByRayOrder(java.util.List<Candidate<T>> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            return java.util.Optional.empty();
        }
        Candidate<T> best = null;
        for (Candidate<T> candidate : candidates) {
            if (candidate == null || !Double.isFinite(candidate.t())) {
                continue;
            }
            if (best == null || candidate.t() < best.t()) {
                best = candidate;
            }
        }
        return best == null ? java.util.Optional.empty() : java.util.Optional.of(best.value());
    }

    /**
     * 世界坐标版本（旧入口，行为保持不变）。
     *
     * <p>门与两个端点必须已经在同一个坐标系里（通常是把 {@link PortalEndpoint} 用当前姿态
     * {@link PortalEndpoint#resolve} 解析出来的世界几何）。新代码应优先用带 {@link Pose} 的重载。
     */
    public static Optional<Crossing> detect(PortalGeometry portal, Vector3d previous, Vector3d current) {
        return intersect(portal, previous, current);
    }

    /**
     * 实体穿门专用的连续位移线段检测（相比 {@link #detect} 增加贴框横向滑动与外框擦边保护）：
     * <ul>
     *   <li>保留连续位移线段 {@code prev -> curr} 与门洞矩形 {@code [0, width] × [0, height]} 的精确求交；</li>
     *   <li>若法向位移为 0 或相对面内滑动过于掠射（横向 > 1mm 且法向 < 5cm 与 < 横向的 10%），
     *       判定为沿门框/柱体横向移动抖动，绝不触发传送；</li>
     *   <li>若法向步长 < 5cm 且从框体外侧横向擦入左右门框边缘（{@code u == 0} 或 {@code width}），拒绝触发，消除“里 ↔ 外”边缘误传。</li>
     * </ul>
     */
    public static Optional<Crossing> detectApertureCrossing(PortalGeometry portal, Vector3d previous, Vector3d current) {
        if (delegatedToImmersivePortals()) {
            return Optional.empty();
        }
        Objects.requireNonNull(portal, "portal");
        Objects.requireNonNull(previous, "previous");
        Objects.requireNonNull(current, "current");
        return intersectAperture(portal, previous, current);
    }

    /**
     * IP 全权托管期间，实体穿门判定整体让位。
     *
     * <p>为什么守在这里而不是只守在调用方：{@code detectApertureCrossing} 是「实体跨门」的
     * 唯一判定入口（服务端采样器与客户端预测都走它）。IP 的跨越语义是<b>眼部位置 + 每帧渲染前</b>，
     * 与本类的脚位线段求交不是同一套；两套同时生效会各判一次，产生二次触发。
     *
     * <p>刻意<b>不</b>守 {@link #detect} / {@link #intersect}：那两个是纯几何工具，
     * 还被斜裁剪、调试快照与单元测试直接使用，与「谁负责传送」无关。
     */
    private static boolean delegatedToImmersivePortals() {
        try {
            return com.aeroportal.compat.IpCompat.pipelineDelegated();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 严格按实体碰撞箱尺寸收窄门洞内孔；旧无尺寸入口保留点轨迹语义。 */
    public static Optional<Crossing> detectApertureCrossing(PortalGeometry portal, Vector3d previous,
                                                            Vector3d current, double entityWidth,
                                                            double entityHeight) {
        if (delegatedToImmersivePortals()) {
            return Optional.empty();
        }
        Optional<Crossing> hit = intersectAperture(portal, previous, current, entityHeight);
        if (hit.isEmpty() || !isInsidePlayerAperture(portal, hit.get().local(), entityWidth, entityHeight)) {
            return Optional.empty();
        }
        return hit;
    }

    /**
     * Tests whether the complete world-vertical entity AABB fits the portal rectangle.
     * The local point is the entity feet at the plane-crossing phase.
     */
    public static boolean isInsidePlayerAperture(PortalGeometry portal, Vector3d local,
                                                  double entityWidth, double entityHeight) {
        Objects.requireNonNull(portal, "portal");
        Objects.requireNonNull(local, "local");
        double width = entityWidth > 0.0 && Double.isFinite(entityWidth) ? entityWidth : 0.0;
        double height = entityHeight > 0.0 && Double.isFinite(entityHeight) ? entityHeight : 0.0;
        double centerU = local.x + height * 0.5 * portal.axisW().y;
        double centerV = local.y + height * 0.5 * portal.axisH().y;
        double supportU = PortalTransform.verticalAabbSupport(portal.axisW(), width, height);
        double supportV = PortalTransform.verticalAabbSupport(portal.axisH(), width, height);
        return centerU - supportU >= 0.0 && centerU + supportU <= portal.width()
                && centerV - supportV >= 0.0 && centerV + supportV <= portal.height();
    }

    public static Optional<Crossing> detectApertureCrossing(PortalEndpoint portal, PortalFrameProvider frames,
                                                            Pose previousFrame, Vector3d previousWorld,
                                                            Vector3d currentWorld) {
        Objects.requireNonNull(portal, "portal");
        if (portal.space() instanceof FrameSpace.World) {
            return detectApertureCrossing(portal.resolve(IDENTITY_FRAMES), previousWorld, currentWorld);
        }
        Objects.requireNonNull(frames, "frames");
        Pose currentFrame = frames.poseOf(portal.space()).orElse(Pose.IDENTITY);
        return detectApertureCrossing(portal, previousFrame, currentFrame, previousWorld, currentWorld);
    }

    public static Optional<Crossing> detectApertureCrossing(PortalEndpoint portal, PortalFrameProvider frames,
                                                            Pose previousFrame, Vector3d previousWorld,
                                                            Vector3d currentWorld, double entityWidth,
                                                            double entityHeight) {
        Objects.requireNonNull(portal, "portal");
        if (portal.space() instanceof FrameSpace.World) {
            return detectApertureCrossing(portal.resolve(IDENTITY_FRAMES), previousWorld, currentWorld,
                    entityWidth, entityHeight);
        }
        Objects.requireNonNull(frames, "frames");
        Pose currentFrame = frames.poseOf(portal.space()).orElse(Pose.IDENTITY);
        return detectApertureCrossing(portal, previousFrame, currentFrame, previousWorld, currentWorld,
                entityWidth, entityHeight);
    }

    public static Optional<Crossing> detectApertureCrossing(PortalEndpoint portal, Pose previousFrame, Pose currentFrame,
                                                            Vector3d previousWorld, Vector3d currentWorld) {
        return detectApertureCrossing(portal, previousFrame, currentFrame, previousWorld, currentWorld, 0.0, 0.0);
    }

    public static Optional<Crossing> detectApertureCrossing(PortalEndpoint portal, Pose previousFrame, Pose currentFrame,
                                                            Vector3d previousWorld, Vector3d currentWorld,
                                                            double entityWidth, double entityHeight) {
        Objects.requireNonNull(portal, "portal");
        Objects.requireNonNull(previousWorld, "previousWorld");
        Objects.requireNonNull(currentWorld, "currentWorld");
        if (portal.space() instanceof FrameSpace.World) {
            return detectApertureCrossing(portal.resolve(IDENTITY_FRAMES), previousWorld, currentWorld,
                    entityWidth, entityHeight);
        }
        Objects.requireNonNull(previousFrame, "previousFrame");
        Objects.requireNonNull(currentFrame, "currentFrame");
        PortalGeometry localPortal = new PortalGeometry(portal.localOrigin(), portal.axisW(), portal.axisH(),
                portal.width(), portal.height());
        Vector3d previousLocal = intoFrame(previousFrame, previousWorld);
        Vector3d currentLocal = intoFrame(currentFrame, currentWorld);
        Optional<Crossing> hit = detectApertureCrossing(localPortal, previousLocal, currentLocal,
                entityWidth, entityHeight);
        if (hit.isEmpty()) {
            return Optional.empty();
        }
        Crossing localCrossing = hit.get();
        return Optional.of(new Crossing(currentFrame.transform(localCrossing.point()), localCrossing.local(),
                localCrossing.t()));
    }

    /**
     * 端点版本：当前姿态从 {@code frames} 取，上一 tick 的姿态由调用方提供。
     *
     * <p>调用方每 tick 记住「每个 {@link FrameSpace} 上一次解析到的姿态」，下一 tick 传回来即可；
     * 没有历史时只能传当前姿态（退化，等价于旧行为，见类注释）。
     */
    public static Optional<Crossing> detect(PortalEndpoint portal, PortalFrameProvider frames, Pose previousFrame,
                                            Vector3d previousWorld, Vector3d currentWorld) {
        Objects.requireNonNull(portal, "portal");
        if (portal.space() instanceof FrameSpace.World) {
            // 世界门与姿态无关：在参数校验之前就分走，previousFrame 传 null 也不影响结果。
            return detect(portal, Pose.IDENTITY, Pose.IDENTITY, previousWorld, currentWorld);
        }
        Objects.requireNonNull(frames, "frames");
        // 坐标系缺失（没装 Sable）时按恒等姿态降级 —— 与 PortalEndpoint#resolve 的降级一致，
        // 于是「船载门」在缺依赖时不崩，只是不跟着船动。
        Pose currentFrame = frames.poseOf(portal.space()).orElse(Pose.IDENTITY);
        return detect(portal, previousFrame, currentFrame, previousWorld, currentWorld);
    }

    /**
     * 姿态版本（纯函数，测试直接打这里）：两个采样点各用自己那一 tick 的姿态投影。
     *
     * @param previousFrame 上一 tick 该门所在参考系的姿态
     * @param currentFrame  当前 tick 的姿态（也用来把落点变换回世界）
     */
    public static Optional<Crossing> detect(PortalEndpoint portal, Pose previousFrame, Pose currentFrame,
                                            Vector3d previousWorld, Vector3d currentWorld) {
        Objects.requireNonNull(portal, "portal");
        Objects.requireNonNull(previousWorld, "previousWorld");
        Objects.requireNonNull(currentWorld, "currentWorld");

        if (portal.space() instanceof FrameSpace.World) {
            // 恒等逆变换就是「什么都不做」：直接复用旧实现，世界门的行为因此与改动前逐位相同。
            return intersect(portal.resolve(IDENTITY_FRAMES), previousWorld, currentWorld);
        }

        Objects.requireNonNull(previousFrame, "previousFrame");
        Objects.requireNonNull(currentFrame, "currentFrame");

        // 端点自带的 localOrigin/axisW/axisH 本来就是「门在自己的参考系里」的数值，
        // 这里不需要再乘一遍姿态 —— 直接拿它们建局部几何，门在这个坐标系里永远静止。
        PortalGeometry localPortal = new PortalGeometry(portal.localOrigin(), portal.axisW(), portal.axisH(),
                portal.width(), portal.height());

        Vector3d previousLocal = intoFrame(previousFrame, previousWorld);
        Vector3d currentLocal = intoFrame(currentFrame, currentWorld);

        Optional<Crossing> hit = intersect(localPortal, previousLocal, currentLocal);
        if (hit.isEmpty()) {
            return Optional.empty();
        }
        Crossing localCrossing = hit.get();
        // 落点换回世界：上层（传送、粒子、音效）只认世界坐标。
        // 用**当前**帧变换而不是上一帧：门在动，「上一 tick 门在哪」已经不是「门现在在哪」，
        // 上层要的正是此刻的位置（PortalTeleportService 拿实体的当前坐标做映射，与这里一致）。
        return Optional.of(new Crossing(currentFrame.transform(localCrossing.point()), localCrossing.local(),
                localCrossing.t()));
    }

    /**
     * 线段与门面求交的核心，坐标系无关（门与两个端点必须在同一坐标系里）。
     *
     * <p>旧的世界坐标路径与新加的局部坐标路径都走这里，于是「平面分侧 + 矩形裁剪」这套语义
     * 只有一份实现，两条路径不可能判出不同结论（除了坐标系本身带来的差别）。
     */
    private static Optional<Crossing> intersect(PortalGeometry portal, Vector3d previous, Vector3d current) {
        return intersect(portal, previous, current, 0.0);
    }

    private static Optional<Crossing> intersect(PortalGeometry portal, Vector3d previous, Vector3d current,
                                                double bodyHeight) {
        double d0 = portal.signedDistance(previous);
        double d1 = portal.signedDistance(current);

        // 同侧、或任一端正好落在平面上（d == 0）都不算跨越：
        // 平面上那一点留给下一 tick 用非零的 d 判定，避免贴面时反复触发。
        if (d0 * d1 >= 0.0) {
            return Optional.empty();
        }

        double t = d0 / (d0 - d1);
        if (t < 0.0 || t > 1.0) {
            return Optional.empty();
        }

        Vector3d hit = new Vector3d(previous).lerp(current, t);
        Vector3d local = portal.toLocal(hit);
        // A point-only sweep retains the legacy rectangle check. A sized sweep defers the
        // aperture decision to isInsidePlayerAperture, which projects the full world-vertical AABB.
        if (!(Double.isFinite(bodyHeight) && bodyHeight > 0.0)
                && !portal.containsLocal(local.x, local.y)) {
            return Optional.empty();
        }
        return Optional.of(new Crossing(hit, local, t));
    }

    private static Optional<Crossing> intersectAperture(PortalGeometry portal, Vector3d previous, Vector3d current) {
        return intersectAperture(portal, previous, current, 0.0);
    }

    private static Optional<Crossing> intersectAperture(PortalGeometry portal, Vector3d previous, Vector3d current,
                                                       double bodyHeight) {
        return filterApertureMotion(portal,previous,current,intersect(portal,previous,current,bodyHeight));
    }

    private static Optional<Crossing> filterApertureMotion(PortalGeometry portal, Vector3d previous,
                                                            Vector3d current, Optional<Crossing> base) {
        if (base.isEmpty()) {
            return Optional.empty();
        }
        return filterApertureMotionLocal(portal.width(), portal.toLocal(previous), portal.toLocal(current), base);
    }

    /** Already-local coordinates overload: skips identity PortalGeometry construction and redundant toLocal copies. */
    private static Optional<Crossing> filterApertureMotionLocal(double portalWidth, Vector3d local0,
                                                               Vector3d local1, Optional<Crossing> base) {
        if (base.isEmpty()) {
            return Optional.empty();
        }
        double dd = Math.abs(local1.z - local0.z);
        double du = Math.abs(local1.x - local0.x);
        double transverse = Math.hypot(local1.x - local0.x, local1.y - local0.y);
        if (!(dd > 0.0)) {
            return Optional.empty();
        }
        if (Math.abs(local0.z) < MIN_SURFACE_JITTER_DEPTH
                && Math.abs(local1.z) < MIN_SURFACE_JITTER_DEPTH) {
            return Optional.empty();
        }
        if (transverse > MIN_LATERAL_GUARD_TRANSVERSE
                && dd < MAX_GRAZE_NORMAL_DELTA
                && dd < MIN_CROSSING_NORMAL_RATIO * transverse) {
            return Optional.empty();
        }
        double hitU = base.get().local().x;
        double rimDistance = Math.min(hitU, portalWidth - hitU);
        if (rimDistance < RIM_GRAZE_HALF_WIDTH
                && du > MIN_LATERAL_GUARD_TRANSVERSE) {
            // 实体中心线即使跨过门面，碰撞箱仍覆盖侧柱时，横向微晃不能伪造过面。
            return Optional.empty();
        }
        if (dd < MAX_GRAZE_NORMAL_DELTA) {
            if (hitU <= APERTURE_SIDE_MARGIN || hitU >= portalWidth - APERTURE_SIDE_MARGIN) {
                return Optional.empty();
            }
            if (local0.x < -GRAZE_START_OUTSIDE_TOLERANCE || local0.x > portalWidth + GRAZE_START_OUTSIDE_TOLERANCE) {
                return Optional.empty();
            }
        }
        return base;
    }

    /**
     * 世界点 → 参考系局部点，即 {@code p' = R·p + position} 的逆：{@code p = R⁻¹ · (p' - position)}。
     *
     * <p>共轭当逆用：{@link Pose} 的旋转按契约是单位四元数，此时 {@code conj(q) == q⁻¹}。
     * 这里<b>刻意不做归一化</b>：{@link Pose#rotate} 也不归一化，正反两条路径必须用同一套假设。
     * 真要容错非单位姿态，该在 {@link Pose} 那一层统一修，而不是在这里只修一半 ——
     * 单侧归一化会把「正变换放大 |q|²」变成「净放大 |q|²」，看起来像好了，实际只是换了个错法。
     */
    /** Interpolate feet in each sample's portal-local frame, then return them in the current frame. */
    public static Vector3d feetAtCrossing(PortalGeometry previousDoor,PortalGeometry currentDoor,
            Vector3d previousFeet,Vector3d currentFeet,double t) {
        Objects.requireNonNull(previousDoor,"previousDoor");
        Objects.requireNonNull(currentDoor,"currentDoor");
        Objects.requireNonNull(previousFeet,"previousFeet");
        Objects.requireNonNull(currentFeet,"currentFeet");
        if(!Double.isFinite(t)||t<0.0||t>1.0)throw new IllegalArgumentException("crossing t must be finite and in [0,1]");
        Vector3d previousLocal=previousDoor.toLocal(previousFeet);
        Vector3d currentLocal=currentDoor.toLocal(currentFeet);
        return currentDoor.fromLocal(previousLocal.lerp(currentLocal,t));
    }

    /**
     * 法向竖直的判据（地板门 / 天花板门）。
     *
     * <p>这类门的孔径平面是<b>水平</b>的，穿越锚点必须是脚而不是眼：玩家站在门面上时脚在平面上、
     * 眼在其上方 {@code eyeHeight} 处，眼永远等不到符号变化。竖直墙门不受影响（眼与脚的 {@code d} 相同）。
     */
    public static boolean isHorizontalDoor(PortalGeometry door) {
        return door != null && Math.abs(door.normalRef().y) > HORIZONTAL_NORMAL_Y;
    }

    /**
     * 水平门的脚位扫掠判据：<b>踩上</b>与<b>一帧跌穿</b>两种进入方式都要接住。
     *
     * <p>旧实现只认 {@code |d| <= 1e-4} 的静态窄缝，等于要求"脚恰好停在平面上"。
     * 平地嵌门时脚确实压在平面上，所以它能过；但<b>门下挖坑</b>时玩家是自由落体，
     * {@code d_feet} 一帧从 {@code +0.15} 掉到 {@code -0.12}，两端都不在窄缝里 →
     * 判据直接漏判，玩家穿过门面继续掉到坑底。这正是 IP 用"轨迹扫掠"而不是"点接触"的原因。
     *
     * <p>触发条件（{@code d0 = 上一 tick 脚位、d1 = 当前脚位}）：
     * <ol>
     *   <li>{@code d0 > eps}（上一 tick 还在平面上方，含"站在门面上"的 {@code d0 == 0} 之外的所有情形）；</li>
     *   <li>{@code d1 <= eps}（本 tick 踩到平面或已经跌到平面下方）；</li>
     *   <li>按 {@code t = d0 / (d0 - d1)} 插值出的<b>穿越点</b>落在孔径投影内
     *       （{@link #isLocalFeetOverAperture}，水平门按"AABB 与孔径有重叠"判，不是"整只装进去"）。</li>
     * </ol>
     *
     * <p>第 1 条同时承担幂等：{@code d0 <= eps} 说明上一 tick 就已经在平面上/下方（例如站着不动、
     * 或刚被传送进来），本 tick 不再重复触发——冷却只有 10 tick，靠它挡不住每 tick 重触发。
     */
    private static Optional<Crossing> detectHorizontalCrossing(PortalGeometry previousDoor,
            PortalGeometry currentDoor, Vector3d previousFeet, Vector3d currentFeet,
            double width, double height) {
        Vector3d previousLocal = previousDoor.toLocal(previousFeet);
        Vector3d currentLocal = currentDoor.toLocal(currentFeet);
        if (!Double.isFinite(previousLocal.z) || !Double.isFinite(currentLocal.z)) {
            return Optional.empty();
        }
        final double d0 = previousLocal.z;
        final double d1 = currentLocal.z;
        final double t;
        if (d0 > HORIZONTAL_CONTACT_EPSILON && d1 < -HORIZONTAL_CONTACT_EPSILON
                || d0 < -HORIZONTAL_CONTACT_EPSILON && d1 > HORIZONTAL_CONTACT_EPSILON) {
            // 一帧跌穿 / 一帧顶穿：两端各在平面一侧，按轨迹插值取真正的穿越点。
            // 自由落体每 tick 位移远大于 1e-4，只认"窄缝接触"的旧实现就是在这里漏判的。
            t = d0 / (d0 - d1);
            if (!(t >= 0.0 && t <= 1.0)) {
                return Optional.empty();
            }
        } else if (Math.abs(d1) <= HORIZONTAL_CONTACT_EPSILON
                && Math.abs(d0) > HORIZONTAL_CONTACT_EPSILON) {
            // 从任意一侧停在/踩到平面上。
            t = 1.0;
        } else if (d0 >= -HORIZONTAL_CONTACT_EPSILON && d1 < -HORIZONTAL_CONTACT_EPSILON) {
            // 门面贴齐可行走面时，玩家站立就是 d0 == 0；迈入开口后 d1 < 0。
            // 旧判据把这种情况交给下面的"已在孔径内"幂等分支而直接 return，
            // 于是"站在门口迈进去"永远不触发——实机表现为掉进坑底不传送。
            // 只有向下（进入门内）才补这一条：向上（站在门上起跳）不得触发反向传送。
            t = 1.0;
        } else if (Math.abs(d0) <= HORIZONTAL_CONTACT_EPSILON) {
            // 上一 tick 就压在平面上（平地嵌门）：只能靠"横向走进孔径"进入，
            // 且上一 tick 必须还在孔径外，否则站着不动会每 tick 重触发。
            if (isLocalFeetOverAperture(previousDoor, previousLocal, width, height)
                    || !isLocalFeetOverAperture(currentDoor, currentLocal, width, height)) {
                return Optional.empty();
            }
            t = 1.0;
        } else {
            return Optional.empty();                   // 已经在平面下方
        }
        Vector3d crossingLocal = new Vector3d(previousLocal).lerp(currentLocal, t);
        crossingLocal.z = 0.0;
        if (!isLocalFeetOverAperture(currentDoor, crossingLocal, width, height)) {
            return Optional.empty();
        }
        return Optional.of(new Crossing(currentDoor.fromLocal(crossingLocal),
                new Vector3d(crossingLocal), t));
    }

    /**
     * 水平门的<b>静止贴面</b>补判：人已经贴在门面上、只是这一 tick 没有任何法向位移时，给上层一个落点。
     *
     * <p><b>为什么不能靠 {@link #detectHorizontalCrossing} 解决</b>：那里的 {@code |d0| <= eps} 分支
     * 刻意做了幂等拒绝 —— 上一 tick 就压在平面上、且已经在孔径内，本 tick 一律 {@code return empty()}。
     * 这条守卫<b>必须保留</b>：站立不动、或刚被传送进门里时，{@code d0} 与 {@code d1} 都贴着平面，
     * 若去掉它，每一 tick 都会判出一次 crossing，冷却（10 tick）根本挡不住这种持续性重触发，
     * 玩家会在门里被反复传送。守卫的代价是另一个场景漏判：玩家被上一扇门抛到<b>下方</b>门面上、
     * 静止贴面（{@code d ≈ 0}）等冷却解除 —— 他既没有法向位移触发上面的扫掠分支，
     * 又正好落在幂等分支的拒绝条件里，于是"冷却解除了却永远不传，必须跳一下才生效"。
     *
     * <p><b>本入口的定位：由服务端在"冷却/迟滞刚解除、且人正贴面"那一刻显式调用</b>，
     * 而不是让 {@code detect*} 每 tick 自己判断。调用时机在上层手里，重复触发的责任也就留在上层：
     * 本方法只回答"现在这个贴面姿势算不算站在门里"，不做任何时间维度的幂等。
     *
     * <p>判据（三条全满足才返回 crossing）：
     * <ol>
     *   <li>门是水平门（{@link #isHorizontalDoor}）。竖直墙门<b>不做</b>：竖直门的贴面本来就有
     *       非零的 {@code d}（玩家中心距墙面半宽 0.3 格），走不到"永远判不出"的困境，
     *       放宽到 0.08 反而会把"贴着墙面走动"误判成穿门；</li>
     *   <li>{@code |door.signedDistance(feet)| <= }{@link #RESTING_SURFACE_EPS}；</li>
     *   <li>脚位 AABB 与孔径有重叠（{@link #isLocalFeetOverAperture}，水平门按重叠判而非整只装入）。</li>
     * </ol>
     *
     * <p>返回的 {@link Crossing}：{@code point} 是脚位在门面上的投影（局部 {@code z} 归零后
     * {@code fromLocal} 回世界），{@code local} 与 {@code point} 同源，{@code t = 0.5}。
     * {@code t} 取 0.5 而不是 0 或 1，是因为这次跨越没有 {@code prev -> curr} 线段可插值 ——
     * 它描述的是"落在门面正中"，取端点值会让 {@link #feetAtCrossing} 的插值偏向某一 tick，
     * 而 0.5 对退化线段（两端同点）是恒等的，不会引入偏移。
     *
     * <p>{@code eyeHeight} 只保留在签名里与 {@link #detectEyeApertureCrossing} 对齐：
     * 水平门的孔径判据是<b>脚位锚定</b>的（眼在平面上方 eyeHeight 处，永远等不到符号变化），
     * 这个参数不参与计算，也不做校验。
     *
     * <p>容差窗口对水平门是<b>非对称</b>的：{@code d} 落在
     * {@code [-}{@link #RESTING_SURFACE_DEEP_EPS}{@code , }{@link #RESTING_SURFACE_EPS}{@code ]} 内才算贴面。
     * 正方向（脚位在门面上方）没有理由放宽，仍收紧在 {@link #RESTING_SURFACE_EPS}；负方向（脚位落在
     * 门面下方，典型是地板门嵌在平地里、框底比门面低的坑）放宽到 {@link #RESTING_SURFACE_DEEP_EPS}，
     * 覆盖仓库实机复现的 {@code signedDistance = -0.5} 坑底静止不传的场景。
     */
    public static Optional<Crossing> detectRestingCrossing(PortalGeometry door, Vector3d feet,
            double eyeHeight, double width, double height) {
        Objects.requireNonNull(door, "door");
        Objects.requireNonNull(feet, "feet");
        // 竖直门不补：贴面本来就有非零 d，放宽容差只会把沿墙走动误判成穿门。
        if (!isHorizontalDoor(door)) {
            return Optional.empty();
        }
        double signedDistance = door.signedDistance(feet);
        if (!(signedDistance <= RESTING_SURFACE_EPS && signedDistance >= -RESTING_SURFACE_DEEP_EPS)) {
            return Optional.empty();
        }
        Vector3d local = door.toLocal(feet);
        if (!Double.isFinite(local.z)) {
            return Optional.empty();
        }
        // 投影到门面上：贴面容差内的 d 一律归零，落点才与真正穿面时（d == 0）完全一致。
        local.z = 0.0;
        if (!isLocalFeetOverAperture(door, local, width, height)) {
            return Optional.empty();
        }
        return Optional.of(new Crossing(door.fromLocal(local), new Vector3d(local), 0.5));
    }

    /**
     * 水平门的孔径归属判据：<b>实体投影与孔径有重叠</b>即算在内，而不是"整只装得进去"。
     *
     * <p>IP 的语义是"门是一个开口"：只要 AABB 与门面矩形相交、且确实跨过了门平面，就传送。
     * 要求整只装进去会把"从坑边迈步、AABB 边缘擦框"的玩家判成门外——他掉进坑里却收不到传送。
     *
     * <p>竖直墙门仍走 {@link #isInsidePlayerAperture} 的整只装进去判据：那是"能不能从这个洞挤过去"，
     * 放宽会让半个人卡在门框里的情形也被传送。
     */
    public static boolean isLocalFeetOverAperture(PortalGeometry door, Vector3d local,
                                                  double width, double height) {
        if (!isHorizontalDoor(door)) {
            return isInsidePlayerAperture(door, local, width, height);
        }
        double safeWidth = width > 0.0 && Double.isFinite(width) ? width : 0.0;
        double safeHeight = height > 0.0 && Double.isFinite(height) ? height : 0.0;
        double halfHeight = safeHeight * 0.5;
        double centerU = local.x + halfHeight * door.axisW().y;
        double centerV = local.y + halfHeight * door.axisH().y;
        double supportU = PortalTransform.verticalAabbSupport(door.axisW(), safeWidth, safeHeight);
        double supportV = PortalTransform.verticalAabbSupport(door.axisH(), safeWidth, safeHeight);
        // 开口本身必须装得下实体投影：比脚掌还窄的"洞"物理上踩不进去（玩家会站在沿上），
        // 只按重叠判会把这种门当成可穿越，和 {@code playerExitRejectsApertureTooNarrowForProjectedBox} 冲突。
        if (supportU * 2.0 > door.width() || supportV * 2.0 > door.height()) {
            return false;
        }
        return centerU + supportU > 0.0 && centerU - supportU < door.width()
                && centerV + supportV > 0.0 && centerV - supportV < door.height();
    }

    /** 世界坐标版本的 {@link #isLocalFeetOverAperture}。 */
    public static boolean isFeetOverAperture(PortalGeometry door, Vector3d feet,
                                             double width, double height) {
        return isLocalFeetOverAperture(door, door.toLocal(feet), width, height);
    }

    /** Visual swap uses interpolated eyes; body aperture uses the corresponding interpolated feet. */
    public static Optional<Crossing> detectEyeApertureCrossing(PortalGeometry previousDoor, PortalGeometry currentDoor,
            Vector3d previousFeet, Vector3d currentFeet, double eyeHeight, double width, double height) {
        // 水平门只允许脚位扫掠语义。若脚未跨面，不能再回退到后面的眼位轨迹：
        // 那会让玩家在已跌入门下方后，眼位上穿门面时产生一个迟到的假 crossing。
        if (isHorizontalDoor(currentDoor)) {
            return detectHorizontalCrossing(previousDoor, currentDoor, previousFeet, currentFeet, width, height);
        }
        Vector3d p0=previousDoor.toLocal(new Vector3d(previousFeet).add(0,eyeHeight,0));
        Vector3d p1=currentDoor.toLocal(new Vector3d(currentFeet).add(0,eyeHeight,0));
        if(!Double.isFinite(p0.z)||!Double.isFinite(p1.z)||p0.z*p1.z>=0.0)return Optional.empty();
        double t=p0.z/(p0.z-p1.z);
        Vector3d eye=new Vector3d(p0).lerp(p1,t);
        Vector3d feet=new Vector3d(previousDoor.toLocal(previousFeet)).lerp(currentDoor.toLocal(currentFeet),t);
        // feet is in the door's local coordinates, while support axes are from the resolved world door.
        if(!isInsidePlayerAperture(currentDoor,feet,width,height))return Optional.empty();
        // p0/p1 are already in local door coordinates; identity toLocal round-trip is exact without extra vectors.
        var hit=filterApertureMotionLocal(currentDoor.width(),p0,p1,Optional.of(new Crossing(new Vector3d(eye),new Vector3d(eye),t)));
        return hit.map(h->new Crossing(currentDoor.fromLocal(eye),new Vector3d(eye),t));
    }

    private static Vector3d intoFrame(Pose frame, Vector3d world) {
        Quaterniond inverse = new Quaterniond(frame.rotation()).conjugate();
        return inverse.transform(new Vector3d(world).sub(frame.position()));
    }
}
