package com.aeroportal.portal;

import java.util.Locale;
import java.util.Optional;
import org.joml.Vector3d;

/**
 * 由玩家在空间里点出来的位置推出门面基底：<b>纯函数，不碰世界、不碰玩家实体</b>。
 *
 * <h2>为什么必须有这一层</h2>
 * <p>旧实现（{@code PortalFrameBlock#deriveDoor}）把「竖直平面 + 世界 X/Z 轴」硬编码在交互代码里：
 * {@code axisH = (0,1,0)}、{@code axisW = ±X 或 ±Z}、还显式拒绝 {@code dx>0 && dz>0}。
 * 于是「任意平面」在几何上根本表达不出来，哪怕数据层（{@link PortalEndpoint} 的 axisW/axisH）
 * 和渲染层（完整四元数相机）早就支持。把推导抽成纯函数之后，交互只负责"给两个/三个点"，
 * 平面由数学决定，斜门与竖直门走同一条路径。
 *
 * <h2>为什么是「两点定宽 + 视线定平面 + 第三点定高」</h2>
 * <p>参考实现在 {@code docs/IP-PORTAL-CREATION.md}（第 2、3 节）：它用三个自由点
 * （左下 → 右下 → 左上）直接张成矩形，全程没有"上方向"参考，因此天然支持任意平面。
 * 这里采用同样的三点手势，但把平面确定的时机放在<b>第二次点击</b>：
 * <ul>
 *   <li>第 1、2 点给出宽向量 {@code w} 与宽度；</li>
 *   <li>平面法向取玩家<b>当时的视线</b>在"垂直于 w"方向上的投影——也就是"最正对你"的那个平面。
 *       这正是玩家的直觉：你面向一堵墙点两个点，得到的就是那面墙；你低头朝地板点两个点，得到的就是地板；</li>
 *   <li>第 3 点只提供高度（沿 {@code axisH} 的投影），不再改变平面。</li>
 * </ul>
 * <p><b>为什么平面必须在第二次点击时定，而不是第三次</b>：玩家要去点第三个点（门的上沿）时
 * 一定会抬头看那个点；若在那一刻才取视线定平面，一堵墙就会被算成一块地板。这不是理论风险，
 * 是把"视线定平面"和"三点手势"直接拼起来必然踩的坑。
 *
 * <h2>为什么视线不能替代"上方向"</h2>
 * <p>本类刻意不引用世界竖直方向来决定 {@code axisH}：斜门本来就不需要"向上"。
 * 唯一的例外是符号归一（见 {@link #fromTwoPointsDetailed}）：当两条轴里有一条明显偏竖直时，
 * 让它朝上，免得玩家点出来的门整体倒挂在连线下方。这不引入"必须竖直"的约束，
 * 只是把一个本来就任意的正负号定死。
 */
public final class PortalPlaneMath {

    /** 门面最小边长（格）。小于半格的门连实体都挤不过去，而且对齐到半格后只可能是 0。 */
    public static final double MIN_SPAN = 0.5;

    /**
     * 门面最大边长（格）。
     *
     * <p>不是渲染层的硬限制（几何本身多大都能算），而是交互层的安全阀：一次误点可能给出
     * 几十甚至几百格的矩形，那既不是玩家想要的，也会让跨维度地形按它取区块时炸开。
     * 参考实现取了 64，这里更保守。
     */
    public static final double MAX_SPAN = 32.0;

    /**
     * 只有两个点时用的临时高度。
     *
     * <p>两个点只能定一条边，高度在数学上无从推导。这里给一个「标准门高」而不是 0：
     * 0 会让 {@link DoorPlane} 的构造器直接抛异常，而门面在第三点到来之前仍是一个合法的预览/中间态。
     * 交互路径上第三点一定会覆盖它（{@link #withTopPointDetailed}），所以这个值只出现在
     * "只点了两个点"的中间状态与单元测试里。
     */
    public static final double DEFAULT_HEIGHT = 2.0;

    /** 选点对齐粒度：半格。与参考实现的默认对齐一致（1/2 格），让玩家能点到整数/半格坐标。 */
    public static final double ALIGNMENT = 0.5;

    private static final double MIN_SEGMENT = 1.0e-6;

    /**
     * 视线与连线"接近平行"的判据（单位向量下垂直分量的长度）。
     *
     * <p>取 1e-3 而不是 0：垂直分量越小，平面法向越不稳定（1e-3 对应约 0.06°），
     * 数值上已经没法保证 {@code axisW ⟂ axisH} 的浮点精度，服务端的正交校验会随机挂。
     */
    private static final double MIN_GAZE_PERP = 1.0e-3;

    private PortalPlaneMath() {
    }

    /** 推导失败的具体原因。给玩家看的提示从这里选，不再让调用方猜"为什么是 empty"。 */
    public enum Reason {
        /** 成功。 */
        OK,
        /** 两点重合（或近到没有方向）。 */
        POINTS_TOO_CLOSE,
        /** 视线与连线平行：只看得到一条线，没有"面"可言。 */
        GAZE_PARALLEL_TO_LINE,
        /** 宽度超出 {@link #MIN_SPAN}..{@link #MAX_SPAN}。 */
        WIDTH_OUT_OF_RANGE,
        /** 高度超出 {@link #MIN_SPAN}..{@link #MAX_SPAN}。 */
        HEIGHT_OUT_OF_RANGE,
        /** 第三点落在连线的另一侧：那样算出来的门会在连线下方，通常意味着点错了顺序。 */
        TOP_NOT_ABOVE_LINE
    }

    /**
     * 一次推导的结果：成功时 {@code plane} 非空、{@code reason == OK}；失败时反之。
     *
     * <p>为什么不直接用 {@link Optional}：调用方需要告诉玩家"失败在哪儿"（视线平行和两点重合
     * 是完全不同的操作错误），而 Optional 把原因丢掉之后，交互层只能回一句含糊的"几何不合法"。
     */
    public record Attempt(DoorPlane plane, Reason reason) {

        public boolean ok() {
            return plane != null;
        }

        public Optional<DoorPlane> optional() {
            return Optional.ofNullable(plane);
        }

        private static Attempt success(DoorPlane plane) {
            return new Attempt(plane, Reason.OK);
        }

        private static Attempt failure(Reason reason) {
            return new Attempt(null, reason);
        }
    }

    /**
     * 由两个空间点 + 玩家视线方向推出门面基底；无法确定平面时返回 empty。
     *
     * <p>规则：
     * <ol>
     *   <li>{@code w = normalize(b - a)}，宽度 = {@code |b - a|}；</li>
     *   <li>平面法向 {@code n} = 视线在垂直于 {@code w} 的平面上的正交化分量并归一化
     *       （所以这个平面同时包含连线、且最"正对"玩家）；</li>
     *   <li>{@code h = w × n}（单位、且与 w 正交）；</li>
     *   <li>若 {@code h} 朝下，把 {@code h} 与 {@code w} 一起取反、原点换成另一个点——
     *       矩形不动，但 {@code w×h} 依然指向玩家，同时 {@code h} 朝上。</li>
     * </ol>
     *
     * <p>返回的 {@code origin} 是 {@code a}（发生符号归一时是 {@code b}）。
     * 这条约定让"原点到另一端"的向量正好等于 {@code width * axisW}。
     */
    public static Optional<DoorPlane> fromTwoPoints(Vector3d a, Vector3d b, Vector3d lookDir) {
        return fromTwoPointsDetailed(a, b, lookDir).optional();
    }

    /** 同 {@link #fromTwoPoints}，但把失败原因一起带出来（交互层要按原因给提示）。 */
    public static Attempt fromTwoPointsDetailed(Vector3d a, Vector3d b, Vector3d lookDir) {
        if (a == null || b == null || lookDir == null) {
            return Attempt.failure(Reason.POINTS_TOO_CLOSE);
        }

        Vector3d w = new Vector3d(b).sub(a);
        double width = w.length();
        // 先判退化再判范围：两个点重合时长度是 0，落进 WIDTH_OUT_OF_RANGE 会让提示变成
        // "宽度不合法"，而玩家的实际操作错误是"点在了同一个位置"。
        if (!(width > MIN_SEGMENT)) {
            return Attempt.failure(Reason.POINTS_TOO_CLOSE);
        }
        if (!(width >= MIN_SPAN && width <= MAX_SPAN)) {
            return Attempt.failure(Reason.WIDTH_OUT_OF_RANGE);
        }
        w.div(width);

        Vector3d gaze = new Vector3d(lookDir);
        double gazeLength = gaze.length();
        if (!(gazeLength > MIN_SEGMENT)) {
            // 零视线在语义上等价于"看不出方向"，归到同一条原因里
            return Attempt.failure(Reason.GAZE_PARALLEL_TO_LINE);
        }
        gaze.div(gazeLength);

        // 视线对 w 的正交化：这就是"包含 w 且最正对玩家的那个平面"的法向
        Vector3d normal = new Vector3d(gaze).fma(-gaze.dot(w), w);
        double perpendicular = normal.length();
        if (!(perpendicular > MIN_GAZE_PERP)) {
            return Attempt.failure(Reason.GAZE_PARALLEL_TO_LINE);
        }
        normal.div(perpendicular);

        // h = w × n：两个单位向量且互相垂直，所以结果天然是单位向量
        Vector3d h = new Vector3d(w).cross(normal);

        Vector3d origin = new Vector3d(a);
        if (h.y < 0.0) {
            // 符号归一：h 朝下时把 h 与 w 同时取反，并把原点换到另一端。
            // 只反 h 不反 w 会让 w×h 掉头——法向是派生量，它必须始终指向玩家，
            // 否则渲染端按法向选"进入侧"会把门内的景象裁到背面去。
            h.negate();
            w.negate();
            origin.set(b);
        }

        return Attempt.success(new DoorPlane(origin, w, h, width, DEFAULT_HEIGHT));
    }

    /**
     * 用第三个点定高度；平面与宽度保持第一次推导的结果。
     *
     * <p>为什么只沿 {@code axisH} 投影，而不是让第三点把平面"掰"过去：平面是在第二次点击时
     * 按玩家的视线定下的，如果第三点还能改平面，玩家在点第三个点时稍微偏一下视角就会
     * 悄悄换掉整扇门的朝向——他看到的（点第二下时的画面）和建出来的就不是同一扇门了。
     * 投影的代价是"第三点可能不精确落在门角上"，但这比"整扇门莫名其妙转了个角度"轻得多。
     */
    public static Optional<DoorPlane> withTopPoint(DoorPlane plane, Vector3d top) {
        return withTopPointDetailed(plane, top).optional();
    }

    /** 同 {@link #withTopPoint}，带失败原因。 */
    public static Attempt withTopPointDetailed(DoorPlane plane, Vector3d top) {
        if (plane == null || top == null) {
            return Attempt.failure(Reason.TOP_NOT_ABOVE_LINE);
        }
        double height = new Vector3d(top).sub(plane.origin()).dot(plane.axisH());
        // 负数不是"反过来建"：那样整扇门会挂在连线下方，而玩家心里的"上"是 axisH 那一侧。
        // 这通常意味着两点与第三点的点击顺序反了，直接拒绝并给提示。
        if (!(height > MIN_SEGMENT)) {
            return Attempt.failure(Reason.TOP_NOT_ABOVE_LINE);
        }
        if (!(height >= MIN_SPAN && height <= MAX_SPAN)) {
            return Attempt.failure(Reason.HEIGHT_OUT_OF_RANGE);
        }
        return Attempt.success(new DoorPlane(plane.origin(), plane.axisW(), plane.axisH(), plane.width(), height));
    }

    /**
     * 把一个世界点对齐到半格。
     *
     * <p>为什么需要对齐：自由点的坐标来自准星射线，落点是任意的双精度值（例如 3.417）。
     * 不对齐的话，玩家永远得不到"正好 2.0 宽 / 3.0 高"的门，而且两个点几乎不可能落在
     * 同一平面上——对齐到半格让常见操作产生整/半格尺寸，与门框路径的整数尺寸观感一致。
     *
     * <p>为什么逐轴取整就够了（参考实现还要把点投影回平面）：我们的平面由前两点 + 视线决定，
     * 第三点只贡献沿 axisH 的投影长度，没有任何"必须共面"的约束，
     * 所以对齐把点挪离平面不会破坏几何。
     */
    public static Vector3d align(Vector3d point) {
        return new Vector3d(
                Math.round(point.x / ALIGNMENT) * ALIGNMENT,
                Math.round(point.y / ALIGNMENT) * ALIGNMENT,
                Math.round(point.z / ALIGNMENT) * ALIGNMENT);
    }

    /** 宽高是否都在 {@link #MIN_SPAN}..{@link #MAX_SPAN} 之内（两条推导路径都过这一关）。 */
    public static boolean fitsLimits(double width, double height) {
        return width >= MIN_SPAN && width <= MAX_SPAN && height >= MIN_SPAN && height <= MAX_SPAN;
    }

    /** 给聊天提示用的尺寸格式：固定两位小数 + Locale.ROOT，避免某些语言环境下出现逗号小数点。 */
    public static String format(double value) {
        return String.format(Locale.ROOT, "%.2f", value);
    }

    /**
     * 将方块表面命中点按给定步长吸附到网格，同时保持所在方块表面深度坐标不变。
     */
    public static Vector3d snapToBlockSurfaceGrid(Vector3d hitLocation, Vector3d faceNormal, double gridStep) {
        if (hitLocation == null) {
            return new Vector3d();
        }
        double step = gridStep > 0.0 ? gridStep : ALIGNMENT;
        if (faceNormal == null || faceNormal.lengthSquared() < MIN_SEGMENT) {
            return new Vector3d(
                    Math.round(hitLocation.x / step) * step,
                    Math.round(hitLocation.y / step) * step,
                    Math.round(hitLocation.z / step) * step);
        }
        Vector3d n = new Vector3d(faceNormal).normalize();
        // 轴对齐方块表面：锁定法向那一轴的精确坐标，仅吸附面内两轴，确保顶点严丝合缝贴合墙面
        if (Math.abs(n.x) > 0.99) {
            return new Vector3d(
                    hitLocation.x,
                    Math.round(hitLocation.y / step) * step,
                    Math.round(hitLocation.z / step) * step);
        }
        if (Math.abs(n.y) > 0.99) {
            return new Vector3d(
                    Math.round(hitLocation.x / step) * step,
                    hitLocation.y,
                    Math.round(hitLocation.z / step) * step);
        }
        if (Math.abs(n.z) > 0.99) {
            return new Vector3d(
                    Math.round(hitLocation.x / step) * step,
                    Math.round(hitLocation.y / step) * step,
                    hitLocation.z);
        }
        Vector3d snapped = new Vector3d(
                Math.round(hitLocation.x / step) * step,
                Math.round(hitLocation.y / step) * step,
                Math.round(hitLocation.z / step) * step);
        double offset = new Vector3d(snapped).sub(hitLocation).dot(n);
        return snapped.fma(-offset, n);
    }

    /**
     * 计算射线与锁定平面的前向交点；几乎平行、在相机背后或超出最大拉框距离时返回 {@code null}。
     */
    public static Vector3d projectRayOntoPlane(Vector3d rayOrigin, Vector3d rayDir,
                                               Vector3d planePoint, Vector3d planeNormal) {
        if (rayOrigin == null || rayDir == null || planePoint == null || planeNormal == null) {
            return null;
        }
        if (rayDir.lengthSquared() < MIN_SEGMENT || planeNormal.lengthSquared() < MIN_SEGMENT) {
            return null;
        }
        Vector3d dir = new Vector3d(rayDir).normalize();
        Vector3d n = new Vector3d(planeNormal).normalize();
        double denom = dir.dot(n);
        if (Math.abs(denom) < 1.0e-5) {
            return null;
        }
        double t = new Vector3d(planePoint).sub(rayOrigin).dot(n) / denom;
        if (!(t > 0.05 && t <= 64.0)) {
            return null;
        }
        return new Vector3d(rayOrigin).fma(t, dir);
    }

    /**
     * 根据单位法向量构造正交面内切向量 {@code outU}、{@code outV}，满足 {@code outU × outV == unitNormal}。
     * 当平面偏竖直墙面时固定 {@code outV} 朝上，保证拉框与水平/垂直方向直觉一致。
     */
    public static void tangentBasis(Vector3d unitNormal, Vector3d outU, Vector3d outV) {
        Vector3d n = new Vector3d(unitNormal).normalize();
        if (Math.abs(n.y) < 0.70710678) {
            Vector3d worldUp = new Vector3d(0.0, 1.0, 0.0);
            outV.set(worldUp).fma(-worldUp.dot(n), n).normalize();
            outU.set(outV).cross(n).normalize();
        } else {
            Vector3d refX = Math.abs(n.x) < 0.9 ? new Vector3d(1.0, 0.0, 0.0) : new Vector3d(0.0, 0.0, 1.0);
            outU.set(refX).fma(-refX.dot(n), n).normalize();
            outV.set(n).cross(outU).normalize();
        }
    }

    /**
     * 将平面上的投影点按面内正交基底吸附到 {@code gridStep} 网格（绝不偏离锁定平面）。
     */
    public static Vector3d snapOnLockedPlane(Vector3d pointOnPlane, Vector3d anchor,
                                             Vector3d unitNormal, double gridStep) {
        if (pointOnPlane == null || anchor == null || unitNormal == null) {
            return anchor == null ? new Vector3d() : new Vector3d(anchor);
        }
        double step = gridStep > 0.0 ? gridStep : ALIGNMENT;
        Vector3d uAxis = new Vector3d();
        Vector3d vAxis = new Vector3d();
        tangentBasis(unitNormal, uAxis, vAxis);
        Vector3d delta = new Vector3d(pointOnPlane).sub(anchor);
        double u = clampSpan(Math.round(delta.dot(uAxis) / step) * step);
        double v = clampSpan(Math.round(delta.dot(vAxis) / step) * step);
        return new Vector3d(anchor).fma(u, uAxis).fma(v, vAxis);
    }

    private static double clampSpan(double val) {
        return Math.max(-MAX_SPAN, Math.min(MAX_SPAN, val));
    }

    /**
     * 由锁定平面上的对角两点与锁定法向量生成严格共面的矩形门面（防止拉框歪斜）。
     */
    public static Attempt fromDiagonalOnPlane(Vector3d firstPoint, Vector3d secondPoint, Vector3d lockedNormal) {
        if (firstPoint == null || secondPoint == null || lockedNormal == null
                || lockedNormal.lengthSquared() < MIN_SEGMENT) {
            return Attempt.failure(Reason.POINTS_TOO_CLOSE);
        }
        Vector3d uAxis = new Vector3d();
        Vector3d vAxis = new Vector3d();
        tangentBasis(lockedNormal, uAxis, vAxis);

        Vector3d delta = new Vector3d(secondPoint).sub(firstPoint);
        double du = delta.dot(uAxis);
        double dv = delta.dot(vAxis);
        double width = Math.abs(du);
        double height = Math.abs(dv);

        if (!(width > MIN_SEGMENT) && !(height > MIN_SEGMENT)) {
            return Attempt.failure(Reason.POINTS_TOO_CLOSE);
        }
        if (!(width >= MIN_SPAN && width <= MAX_SPAN)) {
            return Attempt.failure(Reason.WIDTH_OUT_OF_RANGE);
        }
        if (!(height >= MIN_SPAN && height <= MAX_SPAN)) {
            return Attempt.failure(Reason.HEIGHT_OUT_OF_RANGE);
        }

        double minU = Math.min(0.0, du);
        double minV = Math.min(0.0, dv);
        Vector3d origin = new Vector3d(firstPoint).fma(minU, uAxis).fma(minV, vAxis);
        return Attempt.success(new DoorPlane(origin, uAxis, vAxis, width, height));
    }
}
