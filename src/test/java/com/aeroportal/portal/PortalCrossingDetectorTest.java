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
    void sideFrameMicroWobbleDoesNotCountAsAnApertureCrossing() {
        // 轨迹只在左门柱安全带内横向微晃；中心线虽过面，实体碰撞箱仍会擦柱，必须拒绝。
        assertTrue(PortalCrossingDetector.detectApertureCrossing(
                unit(), new Vector3d(0.10, 1.0, 0.20), new Vector3d(0.05, 1.0, -0.20)).isEmpty());
    }
}
