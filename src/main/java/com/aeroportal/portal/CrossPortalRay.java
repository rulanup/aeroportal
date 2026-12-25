package com.aeroportal.portal;

import java.util.Collection;
import java.util.Optional;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import org.joml.Vector3d;

/**
 * 穿门射线：从眼睛沿视线命中源门面，再把交点经刚体映射搬到对侧门面。
 *
 * <h2>为什么单独一个类、且必须是纯函数</h2>
 * <p>「玩家瞄准门后的那一格」这件事横跨两条链路：客户端要据此决定<b>这次交互该发给哪个维度</b>，
 * 服务端要据此<b>复核</b>同一个目标是否真的可达。两侧各写一份几何，就会出现
 * "客户端认为能挖、服务端认为够不着"的静默分歧——表现为右键毫无反应、方块反复回弹，
 * 而这种分歧在日志里没有任何痕迹。共用这里的同一份数学是唯一能让两侧说同一种话的办法。
 *
 * <p>因此本类不碰 {@code net.minecraft.client.*}：它会在服务端被调用，
 * 一旦引入客户端类，专用服务器上就是 {@code NoClassDefFoundError}。
 * 只允许 {@link ResourceKey} / {@link Level}（纯注册表键，双端安全）与 JOML。
 *
 * <h2>距离语义</h2>
 * <p>{@code entryDistance} 是<b>眼睛到源门面</b>的世界距离（沿视线，格），
 * {@code remainingReach} 是扣掉这一段后剩下的触及额度，供 {@link CrossPortalReach} 判第二段。
 * 两段必须分开记账：把总距离和单个上限混在一起，就会出现"在门这边 4.4 格、过门后 4.4 格"
 * 也能挖到 8.8 格外的方块。
 */
public final class CrossPortalRay {

    /** 与 {@link PortalTargeting} 一致的退化判定阈值：短于此长度的视线视为"没有方向"。 */
    private static final double EPS = 1e-9;

    /** 门面命中距离的下限（格）：小于它视为退化命中（眼位就在门平面上）。 */
    private static final double MIN_HIT_DISTANCE = 1.0e-6;

    /** 两条记录视为「等距」的容差；等距时由 fromSideA 决定胜者，保证结果与集合顺序无关。 */
    private static final double TIE_EPSILON = 1.0e-9;

    /**
     * 一次成功的穿门命中。
     *
     * @param link          命中的有向记录
     * @param fromSideA     {@code true} 表示从 {@code link.a()} 一侧看过去
     * @param entryDistance 眼睛到源门面的距离（格）
     * @param entryPoint    源门面上的命中点（世界坐标）
     * @param exitPoint     该点经 {@link PortalTransform#mapPosition} 映射到对侧门面的位置
     * @param exitDirection 视线经 {@link PortalTransform#rotateDirection} 旋转后的出口方向（<b>已归一化</b>）
     * @param remainingReach {@code maxReach - entryDistance}，下限 0
     */
    public record Hit(PortalLink link, boolean fromSideA, double entryDistance,
                      Vector3d entryPoint, Vector3d exitPoint, Vector3d exitDirection, double remainingReach) {

        public Hit {
            // 记录组件是可变对象：不拷贝的话，调用方改一下 exitPoint 就改掉了别人手里的结果，
            // 而这条结果会被客户端预测与服务端复核同时持有。
            entryPoint = entryPoint == null ? null : new Vector3d(entryPoint);
            exitPoint = exitPoint == null ? null : new Vector3d(exitPoint);
            exitDirection = exitDirection == null ? null : new Vector3d(exitDirection);
        }

        // 访问器同样必须返回副本：紧凑构造器只挡住「调用方传进来的那个对象」，
        // 挡不住 `hit.exitPoint().add(...)` 改掉记录内部状态——而这条结果会被
        // 客户端拾取与服务端复核同时持有，一侧就地改向量会让另一侧算出不同的门。
        @Override
        public Vector3d entryPoint() {
            return entryPoint == null ? null : new Vector3d(entryPoint);
        }

        @Override
        public Vector3d exitPoint() {
            return exitPoint == null ? null : new Vector3d(exitPoint);
        }

        @Override
        public Vector3d exitDirection() {
            return exitDirection == null ? null : new Vector3d(exitDirection);
        }
    }

    private CrossPortalRay() {
    }

    /**
     * 单条记录、单侧的单次求交。
     *
     * <p>先用 {@link PortalTargeting#rayHitDistance} 求源门面的命中距离（它内部已做
     * 平面求交 + {@code toLocal} + {@code containsLocal} 矩形判定，未命中返回 {@code -1}），
     * 再映射交点与方向。这里刻意不自己重算平面：准星判定与穿门判定必须是<b>同一条</b>数学，
     * 否则会出现"准星已经变红（能拆门）但穿门交互不触发"。
     */
    public static Optional<Hit> find(PortalLink link, boolean fromSideA,
                                     PortalGeometry src, PortalGeometry dst,
                                     Vector3d eye, Vector3d look, double maxReach) {
        if (link == null || src == null || dst == null || eye == null || look == null) {
            return Optional.empty();
        }
        // 写成肯定式取反（!(x > 0) 而不是 x <= 0）：NaN 参与比较恒为 false，
        // 用后者时 NaN 的 maxReach 会被当成合法额度放行。
        if (!(maxReach > 0.0) || !Double.isFinite(maxReach)) {
            return Optional.empty();
        }
        if (!isFinite(eye) || !isFinite(look)) {
            return Optional.empty();
        }
        double length = look.length();
        if (!(length > EPS) || !Double.isFinite(length)) {
            return Optional.empty();
        }
        double t = PortalTargeting.rayHitDistance(src, eye, look, maxReach);
        // 必须要求 t 严格为正，且留一个 epsilon：眼位恰好落在门面上时
        // （贴门站立、d=0 的零厚度薄片，数学上可达）`(origin - eye)·n == 0`，
        // 平面求交对**任何**视线方向都返回 t=0，连背对门都会判命中——
        // 那会让准星一进门口就锁死一个与朝向无关的目标。
        // 代价是 t=0 这一瞬准星判红而穿门不触发；两者都是退化情形，
        // 相比之下「背对门也能隔门交互」明显更糟。
        if (!(t > MIN_HIT_DISTANCE) || t > maxReach) {
            return Optional.empty();
        }
        // rayHitDistance 内部先把 look 归一化再求交，返回的 t 是**世界单位**距离；
        // 因此推进射线必须用归一化后的方向。直接用原始 look 会在 look 非单位长度时把交点推过头。
        Vector3d direction = new Vector3d(look).div(length);
        Vector3d entryPoint = new Vector3d(eye).fma(t, direction);
        Vector3d exitPoint = PortalTransform.mapPosition(src, dst, entryPoint);
        Vector3d exitDirection = PortalTransform.rotateDirection(src, dst, direction).normalize();
        if (!isFinite(exitPoint) || !isFinite(exitDirection)) {
            return Optional.empty();
        }
        return Optional.of(new Hit(link, fromSideA, t, entryPoint, exitPoint, exitDirection,
                Math.max(0.0, maxReach - t)));
    }

    /**
     * 在多条记录里挑"最先打到的那扇门"。
     *
     * <p>为什么必须按维度过滤而不是"打完再说"：不同维度的门常常落在相同坐标上
     * （同一套建筑在主世界与下界各有一份），不过滤就会出现"站在主世界门前面，
     * 命中的却是下界那扇门"——而且因为它更近，还会稳定胜出。
     *
     * <p>单侧解析失败（坏存档、缺子层级姿态）只跳过<b>这一侧</b>：另一侧仍是有效通道，
     * 把整条记录丢掉会让玩家明明站在门前面却交互不了，比"少一条候选"更难排查。
     */
    public static Optional<Hit> nearest(Collection<PortalLink> links, PortalFrameProvider frames,
                                        ResourceKey<Level> eyeDimension,
                                        Vector3d eye, Vector3d look, double maxReach) {
        if (links == null || eyeDimension == null || eye == null || look == null) {
            return Optional.empty();
        }
        if (!(maxReach > 0.0) || !Double.isFinite(maxReach)) {
            return Optional.empty();
        }
        if (!isFinite(eye) || !isFinite(look)) {
            return Optional.empty();
        }
        Hit best = null;
        for (PortalLink link : links) {
            if (link == null) {
                continue;
            }
            // 两侧维度都不等于眼所在维度：这条记录物理上不可能被看到
            if (!sideVisible(link.dimA(), eyeDimension) && !sideVisible(link.dimB(), eyeDimension)) {
                continue;
            }
            best = closer(best, attempt(link, true, frames, eyeDimension, eye, look, maxReach));
            best = closer(best, attempt(link, false, frames, eyeDimension, eye, look, maxReach));
        }
        return Optional.ofNullable(best);
    }

    /**
     * 尝试一条记录的某一侧。
     *
     * <p>除了维度过滤，{@link PortalEndpoint#resolve} 在姿态缺失/子层级已卸载时会抛异常，
     * 这里就地吞掉并返回 {@code null}：候选门列表是"尽力而为"的输入，
     * 一条坏记录不该让整次交互抛异常（那会让玩家连"先拆掉坏门"都做不到）。
     */
    private static Hit attempt(PortalLink link, boolean fromSideA, PortalFrameProvider frames,
                               ResourceKey<Level> eyeDimension,
                               Vector3d eye, Vector3d look, double maxReach) {
        PortalEndpoint source = fromSideA ? link.a() : link.b();
        PortalEndpoint target = fromSideA ? link.b() : link.a();
        if (source == null || target == null) {
            return null;
        }
        if (!sideVisible(fromSideA ? link.dimA() : link.dimB(), eyeDimension)) {
            return null;
        }
        try {
            // 热路径 World 端点在确认 provider 给的是 Pose.IDENTITY 单例时（WorldFrameProvider 恒如此），
            // 直接用端点本地坐标做零分配包围球预筛，省去远端未命中门每次 source.resolve 的 PortalGeometry/向量分配；
            // 若自定义 provider 对 World 返回非单例姿态或 empty，则回退到 resolve 后再做同样的预筛，语义不变。
            if (source.space() instanceof FrameSpace.World
                    && isIdentityWorldFrame(frames, source.space())
                    && !rayEndpointHitsApertureSphere(source, eye, look, maxReach)) {
                return null;
            }
            // 保留原 resolve 调用语义（含姿态缺失时的恒等降级与异常吞没边界），只调整未命中候选的解析顺序。
            PortalGeometry src = source.resolve(frames);
            if (!raySegmentHitsApertureSphere(src, eye, look, maxReach)) {
                return null;
            }
            // 先用与 find 内部完全相同的 rayHitDistance 判源面命中；未命中时不再解析目标侧 dst。
            double t = PortalTargeting.rayHitDistance(src, eye, look, maxReach);
            if (!(t > MIN_HIT_DISTANCE) || t > maxReach) {
                return null;
            }
            PortalGeometry dst = target.resolve(frames);
            return find(link, fromSideA, src, dst, eye, look, maxReach).orElse(null);
        } catch (RuntimeException broken) {
            return null;
        }
    }

    /** 仅当 provider 对 World 空间返回 {@link Pose#IDENTITY} 单例本身时返回 true（不抛异常由外层 try 兜底）。 */
    private static boolean isIdentityWorldFrame(PortalFrameProvider frames, FrameSpace space) {
        if (frames == null) {
            return false; // 不做本地预筛，落到后续 source.resolve(null) 走原 NPE→catch→null 路径
        }
        Optional<Pose> pose = frames.poseOf(space);
        return pose != null && pose.isPresent() && pose.get() == Pose.IDENTITY;
    }

    private static boolean rayEndpointHitsApertureSphere(PortalEndpoint ep, Vector3d eye, Vector3d look,
                                                         double maxReach) {
        Vector3d o = ep.localOrigin(), w = ep.axisW(), h = ep.axisH();
        return segmentNearAperture(o.x, o.y, o.z, w.x, w.y, w.z, h.x, h.y, h.z,
                ep.width(), ep.height(), eye, look, maxReach);
    }

    /**
     * 零分配包围球-视线段粗筛：判断 {@code eye} 起、长度 {@code maxReach} 的视线段是否可能碰到门面矩形。
     * 非有限或退化输入一律返回 {@code true} 交回原求交逻辑处理，保证退化行为逐位不变。
     */
    private static boolean raySegmentHitsApertureSphere(PortalGeometry src, Vector3d eye, Vector3d look,
                                                        double maxReach) {
        Vector3d o = src.origin(), w = src.axisW(), h = src.axisH();
        return segmentNearAperture(o.x, o.y, o.z, w.x, w.y, w.z, h.x, h.y, h.z,
                src.width(), src.height(), eye, look, maxReach);
    }

    private static boolean segmentNearAperture(double ox, double oy, double oz,
                                               double wx, double wy, double wz,
                                               double hx, double hy, double hz,
                                               double width, double height,
                                               Vector3d eye, Vector3d look, double maxReach) {
        double lenSq = look.lengthSquared();
        if (!(lenSq > 1.0e-12) || !Double.isFinite(lenSq) || !Double.isFinite(maxReach) || maxReach <= 0.0
                || !Double.isFinite(eye.x) || !Double.isFinite(eye.y) || !Double.isFinite(eye.z)) {
            return true;
        }
        double halfW = width * 0.5;
        double halfH = height * 0.5;
        double cx = ox + halfW * wx + halfH * hx;
        double cy = oy + halfW * wy + halfH * hy;
        double cz = oz + halfW * wz + halfH * hz;
        // 半对角线 + 1e-5 相对余量 + 1e-3 绝对余量：严格大于矩形最远角点到中心的距离
        // （额外覆盖 PortalGeometry 允许的 1e-6 基底非正交容差、BOUNDS_EPSILON 与浮点舍入差）。
        double radius = 0.5 * Math.hypot(width, height) * 1.00001 + 1.0e-3;
        if (!Double.isFinite(cx) || !Double.isFinite(cy) || !Double.isFinite(cz) || !Double.isFinite(radius)) {
            return true;
        }
        double invLen = 1.0 / Math.sqrt(lenSq);
        double lx = look.x * invLen, ly = look.y * invLen, lz = look.z * invLen;
        double dx = cx - eye.x, dy = cy - eye.y, dz = cz - eye.z;
        double tClosest = dx * lx + dy * ly + dz * lz;
        if (tClosest < 0.0) {
            tClosest = 0.0;
        } else if (tClosest > maxReach) {
            tClosest = maxReach;
        }
        double rx = dx - tClosest * lx, ry = dy - tClosest * ly, rz = dz - tClosest * lz;
        double distSq = rx * rx + ry * ry + rz * rz;
        return distSq <= radius * radius;
    }

    /** 保留距离更小的候选；距离相等时保留先到的那条（集合顺序即优先级，结果可复现）。 */
    private static Hit closer(Hit best, Hit candidate) {
        if (candidate == null) {
            return best;
        }
        if (best == null) {
            return candidate;
        }
        double diff = candidate.entryDistance() - best.entryDistance();
        if (diff < -TIE_EPSILON) {
            return candidate;
        }
        if (diff > TIE_EPSILON) {
            return best;
        }
        // 等距时按 fromSideA 定序，而不是按集合迭代顺序。
        // 双向门对的两条记录会以**同一个 t** 命中同一扇物理门，胜者若取决于
        // `PortalSavedData` 的插入顺序，那么新建/解链别的门就会让胜出的 portalId
        // 在 A↔B 之间翻转：客户端 `sameTarget` 判 false → 挖掘会话 ABORT 重开、进度归零，
        // 表现为「挖到一半忽然从头开始」，而且只在多门存档里复现。
        return best.fromSideA() ? best : candidate.fromSideA() ? candidate : best;
    }

    /**
     * 该侧是否可能被眼所在维度看到。
     *
     * <p>维度缺失（{@code null}）时放行：坏记录无法证明它不可见，而"证明不了就跳过"
     * 会让一条只剩几何的记录整条失效。
     */
    private static boolean sideVisible(ResourceKey<Level> side, ResourceKey<Level> eyeDimension) {
        return side == null || side.equals(eyeDimension);
    }

    private static boolean isFinite(Vector3d vector) {
        return Double.isFinite(vector.x) && Double.isFinite(vector.y) && Double.isFinite(vector.z);
    }
}
