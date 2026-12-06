package com.aeroportal.portal;

import java.util.Optional;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PortalCrossingDetectorTest {

    private static PortalGeometry unit() {
        return new PortalGeometry(new Vector3d(), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
    }

    @Test
    void uprightPlayerAabbProjectsOntoFloorApertureRatherThanLocalHeight() {
        PortalGeometry floor = new PortalGeometry(new Vector3d(0, 64, 0),
                new Vector3d(1, 0, 0), new Vector3d(0, 0, 1), 2, 2);
        var centerCrossing = PortalCrossingDetector.detectEyeApertureCrossing(floor, floor,
                new Vector3d(1, 64.5, 1), new Vector3d(1, 61.5, 1), 1.62, 0.6, 1.8);
        assertTrue(centerCrossing.isPresent(), "falling through a horizontal aperture must use the projected width, not world height along local up");
        // 水平门的语义是"开口"不是"洞"（对齐 Immersive Portals）：AABB 与孔径只要有重叠就算进入。
        // 要求整只装进去会把"从坑边迈步、AABB 边缘擦框"的玩家判成门外——他掉进坑里却收不到传送。
        var grazeAtRim = PortalCrossingDetector.detectEyeApertureCrossing(floor, floor,
                new Vector3d(0.2, 65, 1), new Vector3d(0.2, 63, 1), 1.62, 0.6, 1.8);
        assertTrue(grazeAtRim.isPresent(), "an AABB overlapping the floor aperture must still cross");
        var fullyOutside = PortalCrossingDetector.detectEyeApertureCrossing(floor, floor,
                new Vector3d(9.0, 65, 1), new Vector3d(9.0, 63, 1), 1.62, 0.6, 1.8);
        assertTrue(fullyOutside.isEmpty(), "an AABB entirely outside the floor aperture must be rejected");
    }

    @Test
    void uprightPlayerAabbCanPassThroughCenteredOneByOneFloorGate() {
        PortalGeometry oneByOneFloor = new PortalGeometry(new Vector3d(0, 64, 0),
                new Vector3d(1, 0, 0), new Vector3d(0, 0, 1), 1, 1);
        assertTrue(PortalCrossingDetector.isInsidePlayerAperture(oneByOneFloor, new Vector3d(0.5, 0.5, 0.0), 0.6, 1.8),
                "direct projected box should fit centered 1x1 floor plane");
        assertTrue(PortalCrossingDetector.detectEyeApertureCrossing(oneByOneFloor, oneByOneFloor,
                new Vector3d(0.5, 64.5, 0.5), new Vector3d(0.5, 61.5, 0.5), 1.62, 0.6, 1.8).isPresent(),
                "the 0.3 half-width projections fit a centered 1x1 horizontal aperture");
    }

    /** 平地嵌入的水平地板门：法向 +Y（axisW=(1,0,0) × axisH=(0,0,-1)），孔径 2×2。 */
    private static PortalGeometry flatFloorGate() {
        return new PortalGeometry(new Vector3d(0, 64, 0),
                new Vector3d(1, 0, 0), new Vector3d(0, 0, -1), 2, 2);
    }

    /**
     * 踩上水平地板门即触发。
     *
     * <p>回归点：玩家/实体从孔径外沿走进孔径时，脚底一直压在门平面上（{@code d == 0}），
     * 眼位在平面上方 1.62 格且永不越过平面。旧实现只做眼位符号变化判定，
     * 对这类门结构性不触发——实机表现就是"踩在门面上不动、不传送"。
     */
    @Test
    void flatFloorGateTriggersWhenTheFeetReachTheAperturePlane() {
        PortalGeometry floor = flatFloorGate();
        Vector3d outsideFootprint = new Vector3d(1.0, 64.0, 1.0);   // 平面上，但在孔径外（v = -1）
        Vector3d insideFootprint = new Vector3d(1.0, 64.0, -0.5);   // 平面上，孔径内（v = 0.5）

        var hit = PortalCrossingDetector.detectEyeApertureCrossing(floor, floor,
                outsideFootprint, insideFootprint, 1.62, 0.6, 1.8);
        assertTrue(hit.isPresent(), "踩上水平地板门必须触发：眼位永远等不到符号变化，锚点必须是脚");
        assertEquals(1.0, hit.get().t(), 1e-9, "接触平面就是当前样本，t 必须为 1");
        assertEquals(0.0, hit.get().local().z, 1e-9, "交点的局部 d 必须落在门平面上");
    }

    /**
     * 贴面门面（平面 = 可行走面）上"踩在平面上再跌下去"必须触发。
     *
     * <p>实机：平面若贴齐地板顶面，玩家站立时 d0 == 0；迈入开口后 d1 < 0。
     * 旧判据要求 d0 > eps 才走轨迹分支，而 d0 == 0 又落入"上一 tick 已在孔径内"的
     * 幂等分支直接 return empty —— 于是"站在门口迈进去"永远不触发，表现为掉进坑底不传送。
     */
    @Test
    void horizontalDoorTriggersWhenFeetSinkFromContactOnTheWalkablePlane() {
        PortalGeometry floor = new PortalGeometry(new Vector3d(0, -59.0, 0),
                new Vector3d(1, 0, 0), new Vector3d(0, 0, -1), 2, 3);
        Vector3d standingOnPlane = new Vector3d(1, -59.0, -1);
        Vector3d insideOpeningBelow = new Vector3d(1, -59.5, -1);

        var hit = PortalCrossingDetector.detectEyeApertureCrossing(floor, floor,
                standingOnPlane, insideOpeningBelow, 1.62, 0.6, 1.8).orElseThrow(
                () -> new AssertionError("standing on the plane then sinking must trigger a horizontal crossing"));
        assertEquals(1.0, hit.t(), 1e-9);
        assertEquals(-59.0, hit.point().y, 1e-9);
    }

    @Test
    void standingStillOnTheWalkablePlaneDoesNotRetrigger() {
        PortalGeometry floor = new PortalGeometry(new Vector3d(0, -59.0, 0),
                new Vector3d(1, 0, 0), new Vector3d(0, 0, -1), 2, 3);
        Vector3d standing = new Vector3d(1, -59.0, -1);
        assertTrue(PortalCrossingDetector.detectEyeApertureCrossing(floor, floor,
                standing, standing, 1.62, 0.6, 1.8).isEmpty(), "站着不动不得每 tick 重触发");
    }

    @Test
    void horizontalDoorDoesNotFallBackToEyePlaneWhenFeetRemainBelowThePlane() {
        PortalGeometry floor = new PortalGeometry(new Vector3d(0, -59.5, 0),
                new Vector3d(1, 0, 0), new Vector3d(0, 0, -1), 2, 3);
        Vector3d belowA = new Vector3d(1, -61.25, -1);
        Vector3d belowB = new Vector3d(1, -61.0, -1);

        assertTrue(PortalCrossingDetector.detectEyeApertureCrossing(floor, floor,
                        belowA, belowB, 1.62, 0.6, 1.8).isEmpty(),
                "horizontal crossing must not be synthesized by the eye moving through the plane while feet stay below it");
    }

    @Test
    void horizontalDoorCrossesAtTheFeetPlaneInsteadOfTheEyePlane() {
        PortalGeometry floor = new PortalGeometry(new Vector3d(0, -59.5, 0),
                new Vector3d(1, 0, 0), new Vector3d(0, 0, -1), 2, 3);
        Vector3d above = new Vector3d(1, -59.4, -1);
        Vector3d below = new Vector3d(1, -59.6, -1);

        var hit = PortalCrossingDetector.detectEyeApertureCrossing(floor, floor,
                above, below, 1.62, 0.6, 1.8).orElseThrow();
        assertEquals(0.5, hit.t(), 1e-9);
        assertEquals(0.0, hit.point().y + 59.5, 1e-9, "crossing point must be the horizontal door plane");
    }

    @Test
    void standingOnTheFlatFloorGateTriggersOnlyOnce() {
        PortalGeometry floor = flatFloorGate();
        Vector3d insideFootprint = new Vector3d(1.0, 64.0, -0.5);
        assertTrue(PortalCrossingDetector.detectEyeApertureCrossing(floor, floor,
                        insideFootprint, insideFootprint, 1.62, 0.6, 1.8).isEmpty(),
                "站在门面上不动不能每 tick 重复触发（一次进入只触发一次）");

        // 脚还在平面上方（d = +0.5）时不触发：接触判据要求真的踩到平面。
        assertTrue(PortalCrossingDetector.detectEyeApertureCrossing(floor, floor,
                        new Vector3d(1.0, 64.5, 1.0), new Vector3d(1.0, 64.5, -0.5), 1.62, 0.6, 1.8).isEmpty(),
                "脚底未接触门平面时不应触发");

        // 孔径外的接触同样不触发。
        assertTrue(PortalCrossingDetector.detectEyeApertureCrossing(floor, floor,
                        new Vector3d(9.0, 64.0, 1.0), new Vector3d(9.0, 64.0, -0.5), 1.62, 0.6, 1.8).isEmpty(),
                "孔径外的接触不应触发");
    }

    /**
     * 门下挖坑：玩家自由落体，{@code d_feet} 一帧从 {@code +0.15} 掉到 {@code -0.12}。
     *
     * <p>回归点：旧判据只认 {@code |d| <= 1e-4} 的静态窄缝，两端都不在窄缝里 → 漏判 →
     * 玩家穿过门面继续掉到坑底。IP 用的是轨迹扫掠，这里补上同一条语义。
     */
    @Test
    void freeFallThroughAPitGateCrossesByTrajectoryNotByNarrowContact() {
        PortalGeometry floor = flatFloorGate();
        Vector3d above = new Vector3d(1.0, 64.15, -0.5);    // d = +0.15
        Vector3d below = new Vector3d(1.0, 63.88, -0.5);    // d = -0.12

        var hit = PortalCrossingDetector.detectEyeApertureCrossing(floor, floor,
                above, below, 1.62, 0.6, 1.8);
        assertTrue(hit.isPresent(), "一帧跌穿水平门必须按轨迹扫掠命中，不能因为两端都不在窄缝里而漏判");
        assertTrue(hit.get().t() > 0.4 && hit.get().t() < 0.7,
                "穿越点应落在两个采样之间（实测 t=" + hit.get().t() + "）");
        assertEquals(0.0, hit.get().local().z, 1e-9, "交点必须落在门平面上");

        // 同样一帧位移，但横向落在孔径外：不能触发。
        assertTrue(PortalCrossingDetector.detectEyeApertureCrossing(floor, floor,
                        new Vector3d(9.0, 64.15, -0.5), new Vector3d(9.0, 63.88, -0.5), 1.62, 0.6, 1.8).isEmpty(),
                "孔径外的自由落体不得触发");
    }

    @Test
    void wallDoorStillRequiresARealSignChange() {
        PortalGeometry wall = unit();
        // 竖直门的锚点是眼，脚贴在平面上不等于眼越过平面：贴面不得触发。
        assertTrue(PortalCrossingDetector.detectEyeApertureCrossing(wall, wall,
                        new Vector3d(1.0, 1.0, 0.0), new Vector3d(1.0, 1.0, -0.2), 1.62, 0.6, 1.8).isEmpty(),
                "竖直门不能因为贴面而触发；水平门的新判据不得外溢到竖直门");
        assertTrue(PortalCrossingDetector.detectEyeApertureCrossing(wall, wall,
                        new Vector3d(1.0, 1.0, 0.5), new Vector3d(1.0, 1.0, -0.5), 1.62, 0.6, 1.8).isPresent(),
                "竖直门真正跨面时必须仍然触发");
    }

    @Test
    void testSimpleCrossing() {
        Optional<PortalCrossingDetector.Crossing> hit =
                PortalCrossingDetector.detect(unit(), new Vector3d(1, 1, 2), new Vector3d(1, 1, -2));
        assertTrue(hit.isPresent());
        assertEquals(0.0, hit.get().point().z, 1e-9);
    }

    @Test
    void testCoincidentPointDoesNotCross() {
        PortalGeometry g = unit();
        assertTrue(PortalCrossingDetector.detect(g, new Vector3d(1, 1, 0), new Vector3d(1, 1, 0)).isEmpty());
        // 一端正好贴在平面上也不触发，留给下一 tick 用非零距离判定
        assertTrue(PortalCrossingDetector.detect(g, new Vector3d(1, 1, 0), new Vector3d(1, 1, -1)).isEmpty());
    }

    @Test
    void testFastProjectileCrossing() {
        assertTrue(PortalCrossingDetector.detect(unit(), new Vector3d(1, 1, 500), new Vector3d(1, 1, -500)).isPresent());
    }

    @Test
    void testSameSideDoesNotCross() {
        assertTrue(PortalCrossingDetector.detect(unit(), new Vector3d(1, 1, 2), new Vector3d(1, 1, 5)).isEmpty());
    }

    @Test
    void testCrossingOutsideRectIsIgnored() {
        assertTrue(PortalCrossingDetector.detect(unit(), new Vector3d(9, 1, 2), new Vector3d(9, 1, -2)).isEmpty());
    }

    @Test
    void sizedProviderOverloadPreservesCentralCrossingAndRejectsBothRims() {
        PortalEndpoint portal = PortalEndpoint.onSubLevel(java.util.UUID.randomUUID(),
                new Vector3d(), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        PortalFrameProvider frames = space -> Optional.of(Pose.IDENTITY);
        for (double u : new double[]{0.08, 1.0, 1.92}) {
            var hit = PortalCrossingDetector.detectApertureCrossing(portal, frames, Pose.IDENTITY,
                    new Vector3d(u, 0, 0.25), new Vector3d(u, 0, -0.05), 0.6, 1.8);
            assertEquals(u == 1.0, hit.isPresent());
        }
        assertTrue(PortalCrossingDetector.detectApertureCrossing(portal, frames, Pose.IDENTITY,
                new Vector3d(1.92, 0, 0.25), new Vector3d(1.92, 0, -0.05)).isPresent());
        assertTrue(PortalCrossingDetector.detectApertureCrossing(portal, frames, Pose.IDENTITY,
                new Vector3d(1, 0, 0.25), new Vector3d(1, 0, -0.05), 0.6, 4.0).isEmpty());
    }

    @Test
    void exactPlaneSampleDoesNotLoseTheFollowingReverseCrossing() {
        PortalGeometry g = new PortalGeometry(new Vector3d(6_491_500, -59, -10_756_986),
                new Vector3d(-1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        Vector3d onPlane = g.fromLocal(new Vector3d(1.0, 1.0, 0.0));
        Vector3d backSide = g.fromLocal(new Vector3d(1.0, 1.0, -0.5));
        assertTrue(PortalCrossingDetector.detectApertureCrossing(g, onPlane, backSide).isEmpty());
        assertTrue(PortalCrossingDetector.detectApertureCrossing(g,
                g.fromLocal(new Vector3d(1.0, 1.0, 0.5)), backSide).isPresent());
        assertTrue(PortalCrossingDetector.detectApertureCrossing(g,
                g.fromLocal(new Vector3d(1.0, 1.0, -0.4)),
                g.fromLocal(new Vector3d(1.0, 1.0, 0.1)), 0.6, 1.95).isPresent());
    }

    @Test
    void longChordThroughBothDoorsPicksTheEntryDoorByRayParameter() {
        // 掉帧补帧时的采样线段：从入口门 A 前一直拉到出口门 B 之后，同时穿过两扇门。
        PortalGeometry a = new PortalGeometry(new Vector3d(0, 64, 0),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        PortalGeometry b = new PortalGeometry(new Vector3d(0, 64, 10),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        // 线段从 A 背后（z=-0.5）一路拉到 B 前方（z=+10.5）：先穿 A，再穿 B。
        Vector3d previous = new Vector3d(1, 65, -0.5);
        Vector3d current = new Vector3d(1, 65, 10.5);

        var hitA = PortalCrossingDetector.detectApertureCrossing(a, previous, current);
        var hitB = PortalCrossingDetector.detectApertureCrossing(b, previous, current);
        assertTrue(hitA.isPresent(), "长弦必须先与入口门 A 相交");
        assertTrue(hitB.isPresent(), "长弦同时会与出口门 B 相交（这正是要排序的原因）");

        // A 在前（t=0.5/11），B 在后（t=10.5/11）
        assertEquals(0.5 / 11.0, hitA.get().t(), 1e-9);
        assertEquals(10.5 / 11.0, hitB.get().t(), 1e-9);

        // 刻意把 B 排在集合最前面：只按遍历顺序取第一个就会误选 B 并执行 B -> A 的逆向变换。
        java.util.List<PortalCrossingDetector.Candidate<String>> candidates = java.util.List.of(
                new PortalCrossingDetector.Candidate<>(hitB.get().t(), "B"),
                new PortalCrossingDetector.Candidate<>(hitA.get().t(), "A"));
        assertEquals("A", PortalCrossingDetector.firstByRayOrder(candidates).orElseThrow(),
                "必须按 t 取最先碰到的入口门 A，而不是集合里排在前面的 B");

        // 落点校验：从 A 进、B 出，应落在 B 的出口内侧（局部 d>0），而不是被甩到 A 后方一个门间距。
        Vector3d exit = PortalTransform.mapExitPosition(a, b, previous, 1.0,
                PortalTransform.DEFAULT_EXIT_CLEARANCE, 0.6, 1.95);
        Vector3d exitLocalB = b.toLocal(exit);
        assertTrue(exitLocalB.z > 0.0, "出口必须落在门 B 的出口侧，实测 d=" + exitLocalB.z);
        assertTrue(exit.z > b.origin().z - 1.0, "落点应贴近门 B，而不是回到门 A 附近");
    }

    @Test
    void highSpeedFlightCrossingsStillHitTheAperture() {
        PortalGeometry door = new PortalGeometry(new Vector3d(0, 64, 0),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);

        // 创造模式疾跑飞行常见步长：1.8 格/tick
        assertTrue(PortalCrossingDetector.detectApertureCrossing(door,
                        new Vector3d(1.0, 65, -0.9), new Vector3d(1.0, 65, 0.9), 0.6, 1.8).isPresent(),
                "1.8 格/tick 必须正常触发");
        // 3.2 格/tick（速度药水 / 飞行加速）
        assertTrue(PortalCrossingDetector.detectApertureCrossing(door,
                        new Vector3d(1.0, 65, -1.6), new Vector3d(1.0, 65, 1.6), 0.6, 1.8).isPresent(),
                "3.2 格/tick 必须正常触发");

        // 斜向高速：横向与法向同时大幅变化，不能被"高横向比蹭框"过滤误拦
        assertTrue(PortalCrossingDetector.detectApertureCrossing(door,
                        new Vector3d(0.8, 65, -1.6), new Vector3d(1.2, 65, 1.6), 0.6, 1.8).isPresent(),
                "斜向高速穿门必须正常触发");

        // 反向对照：真正贴着侧柱且几乎无法向位移的慢速蹭边仍要拦住
        assertTrue(PortalCrossingDetector.detectApertureCrossing(door,
                        new Vector3d(0.10, 65, 0.02), new Vector3d(0.12, 65, -0.02), 0.6, 1.8).isEmpty(),
                "贴框慢速蹭边仍须拒绝");
    }

    @Test
    void fullUprightBoxMustFitVerticalAperture() {
        PortalGeometry door = new PortalGeometry(new Vector3d(0, 64, 0),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        assertTrue(PortalCrossingDetector.isInsidePlayerAperture(
                door, new Vector3d(1.0, 0.2, 0.0), 0.6, 1.8));
        assertFalse(PortalCrossingDetector.isInsidePlayerAperture(
                door, new Vector3d(1.0, -0.01, 0.0), 0.6, 1.8),
                "feet below the sill means the full vertical box does not fit, even if its torso center is in the aperture");
        assertFalse(PortalCrossingDetector.isInsidePlayerAperture(
                door, new Vector3d(1.0, 1.3, 0.0), 0.6, 1.8),
                "head extending above the lintel must be rejected");
        assertFalse(PortalCrossingDetector.isInsidePlayerAperture(
                door, new Vector3d(1.0, 0.0, 0.0), 0.6, 3.2));
    }

    @Test
    void crossingFeetAreInterpolatedInEachSamplesPortalFrame() {
        PortalGeometry previousDoor=new PortalGeometry(new Vector3d(0,0,0),
                new Vector3d(1,0,0),new Vector3d(0,1,0),2,3);
        PortalGeometry currentDoor=new PortalGeometry(new Vector3d(10,0,0),
                new Vector3d(0,0,1),new Vector3d(0,1,0),2,3);
        Vector3d previousFeet=previousDoor.fromLocal(new Vector3d(1,1,.5));
        Vector3d currentFeet=currentDoor.fromLocal(new Vector3d(1,1,-.5));

        Vector3d atCrossing=PortalCrossingDetector.feetAtCrossing(
                previousDoor,currentDoor,previousFeet,currentFeet,.5);
        assertEquals(0.0,currentDoor.toLocal(atCrossing).distance(new Vector3d(1,1,0)),1e-12);
        assertNotEquals(new Vector3d(previousFeet).lerp(currentFeet,.5).x,atCrossing.x,1e-6,
                "world-space interpolation is wrong when the portal frame translates and rotates");
    }

    @Test
    void sideFrameMicroWobbleDoesNotCountAsAnApertureCrossing() {
        // 轨迹只在左门柱安全带内横向微晃；中心线虽过面，实体碰撞箱仍会擦柱，必须拒绝。
        assertTrue(PortalCrossingDetector.detectApertureCrossing(
                unit(), new Vector3d(0.10, 1.0, 0.20), new Vector3d(0.05, 1.0, -0.20)).isEmpty());
    }

    // ---------------------------------------------------------------------------------------------
    // detectRestingCrossing：水平门的「静止贴面」补判。
    // 它不看法向位移，只回答"当前这个贴面姿势算不算站在门里"；幂等责任留在调用方。
    // ---------------------------------------------------------------------------------------------

    /**
     * 贴面正中心：{@code d == 0} 且脚位投影落在孔径正中 → 必须给出一枚 crossing。
     *
     * <p>这个姿势旧路径结构性答不出来：{@code detectHorizontalCrossing} 在
     * {@code |d0| <= eps} 且"上一 tick 已在孔径内"时必然 {@code return empty()}（幂等守卫），
     * 所以此处只能由新入口回答。同时钉住落点语义：{@code point} 是脚位在门面上的<b>投影</b>
     * （{@code d} 归零），不是脚位本身；{@code t == 0.5} 是"没有 prev→curr 线段"的约定值，
     * 取端点会污染 {@code feetAtCrossing} 的插值。
     */
    @Test
    void restingOnTheFloorPlaneInsideTheApertureIsACrossing() {
        PortalGeometry floor = flatFloorGate();
        Vector3d feet = floor.fromLocal(new Vector3d(1.0, 1.0, 0.0));   // 孔径正中、正好压在平面上
        assertEquals(0.0, floor.signedDistance(feet), 1e-12, "夹具必须真的贴在门面上");

        var hit = PortalCrossingDetector.detectRestingCrossing(floor, feet, 1.62, 0.6, 1.8).orElseThrow(
                () -> new AssertionError("踩在水平门面上且位于孔径正中必须判为一次穿越"));
        assertEquals(0.5, hit.t(), 1e-9, "静止贴面没有 prev→curr 线段，t 必须取 0.5");
        assertEquals(0.0, floor.signedDistance(hit.point()), 1e-9,
                "落点必须是脚位在门面上的投影，signedDistance 必须归零");
        assertEquals(0.0, hit.local().z, 1e-9, "局部 d 必须落在门平面上");
        assertEquals(0.0, hit.point().distance(feet), 1e-9,
                "脚位本来就在平面上时，投影点必须与脚位重合");
        assertEquals(64.0, hit.point().y, 1e-9, "落点不得被 eyeHeight 抬离门平面");
    }

    /**
     * 贴面容差内的下沉（0.05 &lt; 0.08）仍算贴面。
     *
     * <p>实机上"站在门面上"从来不是精确的 {@code d == 0}：碰撞修正、台阶吸附、浮点误差都会
     * 留下几百分之一格的偏移。若只认 0，补判在真实数据上永不命中——这正是"冷却解除了却
     * 永远不传、必须跳一下才生效"的复现条件。
     */
    @Test
    void restingSlightlyBelowThePlaneStillTriggers() {
        PortalGeometry floor = flatFloorGate();
        Vector3d feet = floor.fromLocal(new Vector3d(1.0, 1.0, -0.05));
        assertEquals(-0.05, floor.signedDistance(feet), 1e-12, "夹具必须真的把脚压在平面下方 0.05");

        assertTrue(PortalCrossingDetector.detectRestingCrossing(floor, feet, 1.62, 0.6, 1.8).isPresent(),
                "0.08 容差以内的下沉仍属贴面，必须触发");
    }

    /**
     * 坑底静止贴面（{@code signedDistance = -0.5}）必须触发：这正是仓库实机复现的场景——
     * 门面 {@code y = -59.5}、门框底面实体方块顶面 {@code y = -60.0}，玩家落入坑底后静止
     * 贴在框底上，超出原 0.08 容差、落在放宽后的负方向窗口 {@code [-0.65, 0.08]} 内。
     *
     * <p>先自检"仍在孔径内"，保证这条用例的 {@code present} 只能来自放宽后的深度窗口，
     * 而不是被孔径判据顺带放过。
     */
    @Test
    void restingAtTheFloorGateSillDepthTriggers() {
        PortalGeometry floor = flatFloorGate();
        Vector3d feet = floor.fromLocal(new Vector3d(1.0, 1.0, -0.5));
        assertEquals(-0.5, floor.signedDistance(feet), 1e-12, "夹具必须真的把脚压在平面下方 0.5");
        assertTrue(PortalCrossingDetector.isFeetOverAperture(floor, feet, 0.6, 1.8),
                "夹具必须仍落在孔径内，否则这条用例钉不住深度窗口");

        assertTrue(PortalCrossingDetector.detectRestingCrossing(floor, feet, 1.62, 0.6, 1.8).isPresent(),
                "坑底静止贴面（-0.5）落在放宽后的负方向窗口内，必须触发，否则落入坑底后不跳一下就永远不传");
    }

    /**
     * 超出放宽后负方向窗口的下沉（0.75，窗口上限 0.65）不得触发。
     *
     * <p>先自检"仍在孔径内"，保证这条用例的 {@code empty} 只能来自深度窗口边界，
     * 而不是被孔径判据顺带挡掉——否则窗口写多大都测不出来。
     */
    @Test
    void restingTooDeepDoesNotTrigger() {
        PortalGeometry floor = flatFloorGate();
        Vector3d feet = floor.fromLocal(new Vector3d(1.0, 1.0, -0.75));
        assertTrue(PortalCrossingDetector.isFeetOverAperture(floor, feet, 0.6, 1.8),
                "夹具必须仍落在孔径内，否则这条用例钉不住窗口边界");

        assertTrue(PortalCrossingDetector.detectRestingCrossing(floor, feet, 1.62, 0.6, 1.8).isEmpty(),
                "下沉 0.75 已超出放宽后的 0.65 负方向窗口，不得当成静止贴面");
    }

    /**
     * 正方向（脚位在门面上方）没有放宽：超出原 0.08 贴面容差（0.2）的上方悬空姿势不得触发。
     *
     * <p>负方向窗口已放宽到 0.65，若正方向也被意外放宽，这条用例会从 empty 变成 present，
     * 钉住"只放宽负方向"这个不变量。
     */
    @Test
    void restingAboveThePlaneKeepsTheOriginalTolerance() {
        PortalGeometry floor = flatFloorGate();
        Vector3d feet = floor.fromLocal(new Vector3d(1.0, 1.0, 0.2));
        assertTrue(PortalCrossingDetector.isFeetOverAperture(floor, feet, 0.6, 1.8),
                "夹具必须仍落在孔径内，否则这条用例钉不住容差边界");

        assertTrue(PortalCrossingDetector.detectRestingCrossing(floor, feet, 1.62, 0.6, 1.8).isEmpty(),
                "正方向悬空 0.2 已超出未放宽的 0.08 贴面容差，不得当成静止贴面");
    }

    /**
     * 贴在门面上、但横向偏出孔径 → 不得触发。
     *
     * <p>先自检 {@code signedDistance == 0}：若脚位没真的压在平面上，{@code empty} 会由容差
     * 分支给出，孔径判据就完全没被覆盖。
     */
    @Test
    void restingOutsideTheApertureDoesNotTrigger() {
        PortalGeometry floor = flatFloorGate();
        Vector3d feet = floor.fromLocal(new Vector3d(5.0, 1.0, 0.0));   // 平面上，但横向远在孔径外
        assertEquals(0.0, floor.signedDistance(feet), 1e-12, "夹具必须真的贴在门面上，否则钉不住孔径判据");

        assertTrue(PortalCrossingDetector.detectRestingCrossing(floor, feet, 1.62, 0.6, 1.8).isEmpty(),
                "贴面但横向偏出孔径不得判为穿越");
    }

    /**
     * 同样的贴面姿势，门是竖直墙门 → 永远不是 crossing。
     *
     * <p>竖直门的贴面本来就有非零 {@code d}（玩家中心距墙面约半宽），走不到"永远判不出"的困境；
     * 把 0.08 的贴面容差外溢到竖直门，会把"贴着墙面走动"误判成穿门。
     */
    @Test
    void verticalDoorRestingIsNeverACrossing() {
        PortalGeometry wall = unit();
        Vector3d feet = wall.fromLocal(new Vector3d(1.0, 1.0, 0.0));   // 同样贴面、同样在孔径正中
        assertEquals(0.0, wall.signedDistance(feet), 1e-12, "夹具必须真的贴在竖直门面上");

        assertTrue(PortalCrossingDetector.detectRestingCrossing(wall, feet, 1.62, 0.6, 1.8).isEmpty(),
                "竖直门不做静止贴面补判，贴面不得触发");
    }

    /**
     * 新入口不得放宽旧路径：上一 tick 已在孔径内的贴面姿势，{@code detectEyeApertureCrossing}
     * 必须继续返回 empty（幂等守卫原样保留），而同一姿势由新入口显式回答。
     *
     * <p>两条断言合起来才是"补判是新增入口、不是拆守卫"：只测 empty 的话，
     * 一个把新判据直接塞进 {@code detectHorizontalCrossing} 的实现也能过——那正是要防的退化。
     */
    @Test
    void restingCrossingKeepsTheExistingIdempotentBehaviour() {
        PortalGeometry floor = flatFloorGate();
        Vector3d insideFootprint = new Vector3d(1.0, 64.0, -0.5);   // 平面上，孔径内

        assertTrue(PortalCrossingDetector.detectEyeApertureCrossing(floor, floor,
                        insideFootprint, insideFootprint, 1.62, 0.6, 1.8).isEmpty(),
                "上一 tick 已在孔径内时，旧路径必须继续返回 empty（站着不动不得每 tick 重触发）");
        assertTrue(PortalCrossingDetector.detectRestingCrossing(floor, insideFootprint, 1.62, 0.6, 1.8).isPresent(),
                "同一贴面姿势必须由新入口给出穿越，说明守卫是被绕过而不是被放宽");
    }
}
