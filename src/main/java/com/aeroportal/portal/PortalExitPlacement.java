package com.aeroportal.portal;

import java.util.Optional;
import java.util.function.Predicate;
import org.joml.Vector3d;

/** Collision correction is exceptional: a clear aperture preserves the exact rigid transform. */
public final class PortalExitPlacement {
    public static final double DEFAULT_BOTTOM_SNAP_TOLERANCE = 1.0;

    /** 横向归属判定容差（格）：与 {@link PortalGeometry#containsLocal} 同一量级，只吸收浮点误差。 */
    private static final double WIDTH_BOUNDS = 1.0e-6;

    /**
     * 混合朝向门对的"高速出口"阈值（格/tick）：超过它就不再追加保守正面净距，只保留贴住 AABB 的量。
     *
     * <p><b>为什么需要这个阈值：</b>{@link #resolveCrossing} 的正面净距与 {@link #resolveMapped} 的
     * 碰撞外推是<b>沿同一法向的两段</b>。低速时玩家自己一个 tick 走不出净距覆盖的范围，多给一点是安全的；
     * 速度越大，玩家自身位移越能把他带离门面，这时再叠一段固定净距就纯粹是外推量，
     * 表现为"被推到门外好几格"。
     *
     * <p>取值 0.6 格/tick（≈ 12 格/秒）：普通步行/疾跑只有 0.216/0.28 格/tick，仍走保守净距；
     * 只有鞘翅、弹射、速度叠加这类"单 tick 位移本身就能脱离门面"的情形才进入收紧分支。
     *
     * <p><b>与 {@link PortalTransform#MIXED_DOOR_MAX_HORIZONTAL_SPEED} 的区别</b>：那个是阻尼器的
     * <b>输出上限</b>（混合门对出口水平速度最多 0.32 格/tick），这里是"超过就收紧净距"的
     * <b>触发阈值</b>。两者取同一数值，含义是"一旦速度已经顶到阻尼上限，就别再额外外推"。
     */
    public static final double MIXED_DOOR_FAST_EXIT_SPEED = PortalTransform.MIXED_DOOR_MAX_HORIZONTAL_SPEED;

    private PortalExitPlacement() { }

    /** 混合朝向门对（水平 ↔ 竖直）：落点侧向需要兜底的唯一一类门对。 */
    private static boolean isMixedDoorPair(PortalGeometry src, PortalGeometry dst) {
        return PortalCrossingDetector.isHorizontalDoor(src) != PortalCrossingDetector.isHorizontalDoor(dst);
    }
    /** Maps a player by eye, requires its projected upright box to fit, then applies collision correction. */
    public static Optional<Vector3d> resolvePlayer(PortalGeometry src, PortalGeometry dst, Vector3d sourceFeet,
            double eyeHeight, double exitSign, double width, double height, Predicate<Vector3d> collisionFree) {
        Vector3d raw = PortalTransform.mapPlayerFeetViaEye(src, dst, sourceFeet, eyeHeight);
        double safeWidth = width > 0.0 && Double.isFinite(width) ? width : 0.0;
        double safeHeight = height > 0.0 && Double.isFinite(height) ? height : 0.0;
        return resolveMapped(dst, raw, exitSign, safeWidth, safeHeight, collisionFree);
    }

    /**
     * 出口孔径归属：竖直墙门要求整只 AABB 装得进去；水平门只要 AABB 与孔径<b>有重叠</b>。
     *
     * <p>水平门的语义是"开口"而不是"洞"。要求整只装进去会把从坑边迈步、AABB 边缘擦框的玩家
     * 判成门外：源侧检测明明命中了，却在出口孔径校验这一步被静默拒绝
     * （sweep 走 {@code rejectSweep(GEOMETRY)} → 源侧恢复，实机表现仍是"没传送"）。
     *
     * <p>判定与 {@link PortalCrossingDetector#isLocalFeetOverAperture} 共用同一份实现，避免两处漂移。
     */
    /**
     * Accepts an otherwise-valid vertical-door landing that overhangs its world-lower edge by at most the
     * supplied tolerance, returning the same feet point translated to that edge (local v=0 for upward axisH).
     * The caller must still check the snapped AABB against world collision before teleporting.
     */
    public static Optional<Vector3d> fitOrSnapPlayerFeetToAperture(PortalGeometry door, Vector3d feet,
            double width, double height, double bottomOverhangTolerance) {
        if (isPlayerApertureFit(door, feet, width, height)) return Optional.of(new Vector3d(feet));
        Optional<Vector3d> snapped=snapPlayerFeetToBottomEdge(door,feet,width,height,bottomOverhangTolerance);
        return snapped.filter(value->isPlayerApertureFit(door,value,width,height));
    }

    /**
     * Snaps only the bottom AABB edge of a mapped endpoint to the corresponding local v edge. It intentionally does not
     * re-run the crossing aperture fit: a swept crossing point may fit while the current endpoint
     * has diagonally overshot the rectangle; final world collision remains mandatory.
     */
    public static Optional<Vector3d> snapPlayerFeetToBottomEdge(PortalGeometry door, Vector3d feet,
            double width, double height, double bottomOverhangTolerance) {
        if (PortalCrossingDetector.isHorizontalDoor(door) || !(bottomOverhangTolerance >= 0.0)
                || !Double.isFinite(bottomOverhangTolerance)) return Optional.of(new Vector3d(feet));
        double safeWidth = width > 0.0 && Double.isFinite(width) ? width : 0.0;
        double safeHeight = height > 0.0 && Double.isFinite(height) ? height : 0.0;
        double supportV = PortalTransform.verticalAabbSupport(door.axisH(), safeWidth, safeHeight);
        Vector3d local = door.toLocal(feet);
        double centerV = local.y + safeHeight * 0.5 * door.axisH().y;
        double lowerV = centerV - supportV;
        double upperV = centerV + supportV;
        double correction;
        if (door.axisH().y >= 0.0) {
            if (lowerV >= -1.0e-9) return Optional.of(new Vector3d(feet));
            correction=-lowerV;
            if(upperV+correction>door.height()+1.0e-9)return Optional.empty();
        } else {
            if (upperV <= door.height()+1.0e-9) return Optional.of(new Vector3d(feet));
            correction=door.height()-upperV;
            if(lowerV+correction < -1.0e-9)return Optional.empty();
        }
        if(Math.abs(correction)>bottomOverhangTolerance+1.0e-9)return Optional.empty();
        return Optional.of(new Vector3d(feet).fma(correction,door.axisH()));
    }

    /**
     * 把落点脚位<b>横向</b>夹进目标门洞（只动 {@code axisW} 方向，纵向交给
     * {@link #snapPlayerFeetToBottomEdge}）。
     *
     * <p><b>为什么必须有这一层：</b>孔径归属是"实体投影与孔径<b>有重叠</b>"语义
     * （{@link PortalCrossingDetector#isLocalFeetOverAperture}），所以从门洞边缘擦进来的穿越是合法的；
     * 而落点放置原本只做纵向底缘吸附，横向偏出就直接返回 {@code empty} —— 结果是
     * "检测说过了、放置说没地方站"，玩家跨过门面却什么都没发生，下一 tick 再判一次，永久卡住。
     * 实机 {@code f485a5f} 后复现的正是这一条：脚位落在孔径 {@code u == width} 的角上
     * （门面 {@code y=-59.5}、框底 {@code y=-60.0} 的坑底静止姿势）。
     *
     * <p><b>只在"落点本身还在开口跨度内"时收拢。</b>斜向高速穿过门洞时，映射后的当前脚位会整段
     * 冲到开口之外（例如 {@code u = -1.2}），那是"人已经飞过这扇门"，孔径归属应当由<b>穿越点</b>
     * 决定而不是把落点硬拽回门洞——硬拽会改变落点、并把合法的斜向过门判成落点不符。
     * 本条边界由 {@code portalteleportgametest.testdetecteddiagonalpayloadreachesrealserveradmission} 钉住。
     *
     * <p>口径与非玩家实体的 {@link PortalTransform#mapExitPosition} 一致：内缩量取
     * {@code max(0.32, bbWidth/2 + 0.02)}，门洞窄于两倍内缩量时居中。最终能否站人仍由世界碰撞校验
     * （{@link #resolveMapped}）裁决，这里只回答"横向该站在哪儿"。
     */
    public static Vector3d fitPlayerFeetIntoApertureWidth(PortalGeometry door, Vector3d feet,
            double width, double height) {
        double safeWidth = width > 0.0 && Double.isFinite(width) ? width : 0.0;
        double safeHeight = height > 0.0 && Double.isFinite(height) ? height : 0.0;
        double marginU = PortalTransform.safeHorizontalMargin(safeWidth);
        double halfHeight = safeHeight * 0.5;
        double supportU = PortalTransform.verticalAabbSupport(door.axisW(), safeWidth, safeHeight);
        Vector3d local = door.toLocal(feet);
        if (!(local.x >= -WIDTH_BOUNDS && local.x <= door.width() + WIDTH_BOUNDS)) {
            // 落点本身已经在开口跨度之外（斜向冲过门洞）：不动它，交给世界碰撞与落点比对裁决。
            return new Vector3d(feet);
        }
        double centerU = local.x + halfHeight * door.axisW().y;
        double target;
        if (marginU * 2.0 >= door.width()) {
            target = door.width() * 0.5;
        } else {
            target = Math.max(marginU, Math.min(door.width() - marginU, centerU));
        }
        double lowest = Math.min(supportU, door.width() - supportU);
        double highest = Math.max(supportU, door.width() - supportU);
        target = Math.max(lowest, Math.min(highest, target));
        if (!Double.isFinite(target) || Math.abs(target - centerU) <= 1.0e-9) {
            return new Vector3d(feet);
        }
        return new Vector3d(feet).fma(target - centerU, door.axisW());
    }

    public static boolean isPlayerApertureFit(PortalGeometry door, Vector3d feet, double width, double height) {
        if (PortalCrossingDetector.isHorizontalDoor(door)) {
            return PortalCrossingDetector.isFeetOverAperture(door, feet, width, height);
        }
        double safeWidth = width > 0.0 && Double.isFinite(width) ? width : 0.0;
        double safeHeight = height > 0.0 && Double.isFinite(height) ? height : 0.0;
        double halfHeight = safeHeight * 0.5;
        double supportU = PortalTransform.verticalAabbSupport(door.axisW(), safeWidth, safeHeight);
        double supportV = PortalTransform.verticalAabbSupport(door.axisH(), safeWidth, safeHeight);
        if (supportU * 2.0 > door.width() || supportV * 2.0 > door.height()) {
            return false;
        }
        Vector3d local = door.toLocal(feet);
        double centerU = local.x + halfHeight * door.axisW().y;
        double centerV = local.y + halfHeight * door.axisH().y;
        return centerU - supportU >= -1.0e-9 && centerU + supportU <= door.width() + 1.0e-9
                && centerV - supportV >= -1.0e-9 && centerV + supportV <= door.height() + 1.0e-9;
    }

    /**
     * 穿门落点（按门对朝向选择严格程度）。
     *
     * <p><b>为什么需要这一层：</b>水平↔竖直门对的眼位锚定映射会把脚位推到目标门<b>背面</b>
     * （{@code R(up)} 与世界 up 不共线，竖直偏移 ≈ 2·eyeHeight ≈ 3.24 格）。实机表现就是
     * "跳进地板门后被送到墙门背面一格、随即穿草方块掉下去"。
     *
     * <p>这里只对<b>混合朝向</b>的门对强制"落点在请求侧、离门平面至少一个安全净距"，
     * 墙↔墙与地板↔地板仍走 {@link #resolveMapped} 的原语义（净空时保持严格刚体落点），
     * 既有行为与断言因此不变。
     *
     * <p>本重载等价于 {@code resolveCrossing(..., 0.0, collisionFree)}：净距恒取历史值
     * {@code max(0.28, support + 0.02)}，不随出口速度变化——旧调用点与旧断言的逐位语义因此不动。
     */
    public static Optional<Vector3d> resolveCrossing(PortalGeometry src, PortalGeometry dst, Vector3d mappedFeet,
            double exitSign, double width, double height, Predicate<Vector3d> collisionFree) {
        return resolveCrossing(src, dst, mappedFeet, exitSign, width, height, 0.0, collisionFree);
    }

    /**
     * 穿门落点（带出口水平速度的重载）：混合门对的正面净距随出口速度自适应。
     *
     * <p><b>为什么净距要看速度：</b>{@code minDepth} 与 {@link #resolveMapped} 的碰撞外推是
     * <b>沿同一法向的两段</b>——前者先把落点推到门外至少一个 AABB 支撑量，后者在落点仍嵌进方块时
     * 继续沿同方向最多再推 2.0 格。出口初速度此刻尚未限幅，两段同向叠加再加上玩家自身的位移，
     * 实机表现就是"被推到门外好几格"。速度越大，玩家一个 tick 的位移越能自己带离门面，
     * 此时只该保留"刚好贴住 AABB、不额外外推"的量（{@code support + ENTITY_COLLISION_SKIN}），
     * 把"离开门面"交给速度本身；低速时仍保留保守净距，避免贴门落点嵌进门框柱体后立刻反弹重穿。
     *
     * <p>{@code exitHorizontalSpeed} 未达到 {@link #MIXED_DOOR_FAST_EXIT_SPEED}（含 0、负数与 NaN）
     * 时与 6 参版本逐位相同：走同一个表达式、同一个求值顺序。
     */
    public static Optional<Vector3d> resolveCrossing(PortalGeometry src, PortalGeometry dst, Vector3d mappedFeet,
            double exitSign, double width, double height, double exitHorizontalSpeed,
            Predicate<Vector3d> collisionFree) {
        boolean mixed = PortalCrossingDetector.isHorizontalDoor(src)
                != PortalCrossingDetector.isHorizontalDoor(dst);
        Vector3d raw = new Vector3d(mappedFeet);
        if (mixed) {
            double sign = exitSign < 0.0 ? -1.0 : 1.0;
            double minDepth = minDepthFor(dst, width, height, exitHorizontalSpeed);
            double depth = dst.signedDistance(raw);
            if (sign > 0.0 ? depth < minDepth : depth > -minDepth) {
                raw.fma(sign * minDepth - depth, dst.normal());
            }
        }
        return resolveMapped(dst, raw, exitSign, width, height, collisionFree);
    }

    /**
     * 落点的<b>两侧兜底</b>版本：先按约定侧（{@code exitSign}）放置，放不下再试对侧。
     *
     * <p><b>为什么必须有这一层：</b>{@link #resolveCrossing} 只沿<b>一个</b>法向找位置，最多外推
     * {@code support + ENTITY_COLLISION_SKIN}（≈0.32 格）。目标门某一侧被方块挡住（门框、背面地形、
     * 刚穿过来的那扇门自己的框体）时它返回 {@code empty}，而上层把 {@code empty} 直接当成
     * 「这次穿越不成立」：权威传送什么都不做、客户端发 preflight abort 并让服务端取消 witness，
     * 实机表现就是「人已经穿过门面，却完全没有传送」。
     *
     * <p><b>只对混合朝向门对（水平 ↔ 竖直）开放。</b>墙↔墙的映射是精确刚体，落点被方块占住就是
     * 真的"没地方站"，既有契约要求此时<b>不传送</b>并原地恢复（{@code testBlockedSweepWitnessRecovers...}
     * 钉住这条安全语义）；而混合门对的眼位锚定本来就会把落点甩到门另一侧 1.6~1.9 格深处，
     * 约定侧不可站时对侧才是"同一扇门的另一个出口"，退过去比什么都不做更符合玩家预期。
     *
     * <p>约定侧能放下时逐位返回它的结果，因此既有行为不变。
     */
    public static Optional<Vector3d> resolveCrossingEitherSide(PortalGeometry src, PortalGeometry dst,
            Vector3d mappedFeet, double exitSign, double width, double height, double exitHorizontalSpeed,
            Predicate<Vector3d> collisionFree) {
        Optional<Vector3d> preferred = resolveCrossing(src, dst, mappedFeet, exitSign, width, height,
                exitHorizontalSpeed, collisionFree);
        if (preferred.isPresent() || !isMixedDoorPair(src, dst)) {
            return preferred;
        }
        return resolveCrossing(src, dst, mappedFeet, -exitSign, width, height, exitHorizontalSpeed, collisionFree);
    }

    /**
     * {@link #resolveCrossingEitherSide} 的"已映射脚位"版本（witness 超时恢复用）。
     *
     * <p><b>对侧重试必须先跨过门面。</b>{@link #resolveMapped} 只从给定点沿法向最多外推
     * {@code support + ENTITY_COLLISION_SKIN}（≈0.32 格）。眼位锚定映射在混合门对下会把落点甩到门
     * 另一侧 1.6~1.9 格深处，直接拿 {@code -exitSign} 再调一次 {@code resolveMapped} 只能挪 0.32 格，
     * 永远回不到对侧可站区域——这正是"从下往上飞穿、背面是地形时什么都不发生"的成因。
     * 所以这里先按对侧把落点归一化到最小净距（与 {@link #resolveCrossing} 同一口径），再外推。
     */
    public static Optional<Vector3d> resolveMappedEitherSide(PortalGeometry src, PortalGeometry dst,
            Vector3d mappedFeet, double exitSign, double width, double height,
            Predicate<Vector3d> collisionFree) {
        Optional<Vector3d> preferred = resolveMapped(dst, mappedFeet, exitSign, width, height, collisionFree);
        if (preferred.isPresent() || !isMixedDoorPair(src, dst)) {
            return preferred;
        }
        double opposite = exitSign < 0.0 ? 1.0 : -1.0;
        double minDepth = minDepthFor(dst, width, height, 0.0);
        Vector3d flipped = new Vector3d(mappedFeet);
        double depth = dst.signedDistance(flipped);
        if (opposite > 0.0 ? depth < minDepth : depth > -minDepth) {
            flipped.fma(opposite * minDepth - depth, dst.normal());
        }
        return resolveMapped(dst, flipped, opposite, width, height, collisionFree);
    }

    /**
     * 只读诊断：返回混合门对在当前出口水平速度下应取的正面净距（不修改任何状态），供测试与日志核对。
     *
     * <p>高速分支返回的仍是<b>正</b>量（{@code ENTITY_COLLISION_SKIN} = 0.02 起步），
     * 因此落点不会精确落在 {@code d = 0} 的门面上——"贴住"指的是贴住 AABB 支撑面，不是贴住门平面。
     * 低速分支与 6 参 {@link #resolveCrossing} 的历史表达式完全一致。
     */
    static double minDepthFor(PortalGeometry dst, double width, double height, double exitHorizontalSpeed) {
        double support = PortalTransform.verticalAabbSupport(dst.normal(), width, height);
        // NaN 比较恒为 false → 落回保守分支：不确定速度时宁可多留净距，也不要把落点放进方块里。
        if (exitHorizontalSpeed >= MIXED_DOOR_FAST_EXIT_SPEED) {
            return support + PortalTransform.ENTITY_COLLISION_SKIN;
        }
        return Math.max(PortalTransform.DEFAULT_EXIT_CLEARANCE,
                support + PortalTransform.ENTITY_COLLISION_SKIN);
    }

    public static Optional<Vector3d> resolve(PortalGeometry src, PortalGeometry dst, Vector3d feet,
            double width, double height, Predicate<Vector3d> collisionFree) {
        Vector3d raw = PortalTransform.mapPosition(src,dst,feet);
        double sign = src.signedDistance(feet) > 0.0 ? -1.0 : 1.0;
        return resolveMapped(dst,raw,sign,width,height,collisionFree);
    }
    public static Optional<Vector3d> resolveMapped(PortalGeometry dst, Vector3d mappedFeet, double exitSign,
            double width, double height, Predicate<Vector3d> collisionFree) {
        Vector3d raw=new Vector3d(mappedFeet);
        if (collisionFree.test(new Vector3d(raw))) return Optional.of(raw);
        double sign=exitSign<0.0?-1.0:1.0;
        Vector3d direction = new Vector3d(dst.normal()).mul(sign);
        double support = PortalTransform.verticalAabbSupport(dst.normal(), width, height);
        double limit = Math.min(2.0, Math.max(0.02, support + PortalTransform.ENTITY_COLLISION_SKIN));
        for (int i=1;i<=32;i++) {
            double hi=limit*i/32.0;
            if (!collisionFree.test(new Vector3d(raw).fma(hi,direction))) continue;
            double lo=limit*(i-1)/32.0;
            for(int n=0;n<16;n++) {
                double mid=(lo+hi)*0.5;
                if(collisionFree.test(new Vector3d(raw).fma(mid,direction)))hi=mid;else lo=mid;
            }
            return Optional.of(new Vector3d(raw).fma(hi,direction));
        }
        return Optional.empty();
    }
}
