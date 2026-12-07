package com.aeroportal.portal;

import com.aeroportal.teleport.PortalTeleportService;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 水平门（法向竖直）的两种「非静止」进入方式：抛物线带水平速度跳入、从背面（下方）向上飞穿。
 *
 * <p>几何逐位取自实机（latest.log）：门面 {@code y = -59.5}、{@code origin = (9095, -59.5, 101200)}、
 * {@code axisW = +X}、{@code axisH = -Z}、2×3；目标竖门 {@code origin = (9095, -59.0, 101200)}、
 * {@code axisH = +Y}、正面朝 {@code +Z}。
 *
 * <p>本类只钉「检测 + 落点吸附」这条纯几何链：只要脚位轨迹真的穿过孔径，检测必须给出穿越、
 * 吸附必须给出目标侧可站落点。实机链路（预测握手 / witness 恢复）由 GameTest 覆盖。
 */
class HorizontalGateTraversalTest {

    private static final double PLANE_Y = -59.5;
    private static final double WALL_SILL_Y = -59.0;
    private static final double WIDTH = 2.0;
    private static final double HEIGHT = 3.0;
    private static final double EYE_HEIGHT = 1.62;
    private static final double BB_WIDTH = 0.6;
    private static final double BB_HEIGHT = 1.8;

    private static PortalGeometry floorGate() {
        return new PortalGeometry(new Vector3d(9095.0, PLANE_Y, 101200.0),
                new Vector3d(1, 0, 0), new Vector3d(0, 0, -1), WIDTH, HEIGHT);
    }

    private static PortalGeometry wallGate() {
        return new PortalGeometry(new Vector3d(9095.0, WALL_SILL_Y, 101200.0),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), WIDTH, HEIGHT);
    }

    /**
     * 抛物线带水平速度跳入：一帧内横向移动 0.6 格、法向跌落 0.75 格。
     *
     * <p>这是「跳进去」的典型量级（步行 0.216、疾跑 0.28 格/tick 的横向位移，加上自由落体
     * 的 0.4~0.8 格/tick 竖直位移）。检测必须按轨迹插值取穿越点，不能因为横向分量大而放弃。
     */
    @Test
    void parabolicJumpWithHorizontalSpeedIsDetectedAndPlaced() {
        PortalGeometry floor = floorGate();
        PortalGeometry wall = wallGate();
        Vector3d previous = floor.fromLocal(new Vector3d(0.6, 1.5, 0.40));
        Vector3d current = floor.fromLocal(new Vector3d(1.2, 1.5, -0.35));

        var hit = PortalCrossingDetector.detectEyeApertureCrossing(floor, floor, previous, current,
                        EYE_HEIGHT, BB_WIDTH, BB_HEIGHT)
                .orElseThrow(() -> new AssertionError(
                        "带水平速度的抛物线跳入必须被检测到：prev=" + floor.toLocal(previous)
                                + " curr=" + floor.toLocal(current)));
        assertEquals(0.40 / 0.75, hit.t(), 1e-9, "穿越点必须按轨迹插值落在 d=0 上");
        assertTrue(hit.local().x > 0.6 && hit.local().x < 1.2,
                "穿越点横向坐标必须落在 prev/curr 之间，实际 " + hit.local().x);

        var snappedCross = PortalTeleportService.snapCrossFeetToDestination(
                floor, wall, hit.point(), EYE_HEIGHT, BB_WIDTH, BB_HEIGHT);
        assertTrue(snappedCross.isPresent(), "穿越点必须能在目标竖门内找到可站位置");
        assertTrue(PortalExitPlacement.isPlayerApertureFit(wall, snappedCross.get(), BB_WIDTH, BB_HEIGHT),
                "吸附后的穿越点必须整只装进目标门洞：" + snappedCross.get());

        var snappedExit = PortalTeleportService.snapMappedFeetToDestination(
                floor, wall, current, EYE_HEIGHT, BB_WIDTH, BB_HEIGHT);
        assertTrue(snappedExit.isPresent(), "当前脚位必须能映射出目标侧落点");

        double sign = PortalTransform.exitSignForCrossing(floor, wall, current,
                PortalTransform.mapRelativeVelocityForCrossing(floor, wall, new Vector3d(0.6, -0.75, 0)));
        assertEquals(1.0, sign, 1e-9, "从上往下进（正面进）必须取 +1");

        var exit = PortalExitPlacement.resolveCrossing(floor, wall, snappedExit.get(), sign,
                BB_WIDTH, BB_HEIGHT, point -> true);
        assertTrue(exit.isPresent(), "正面净距外推后必须给出落点");
        assertTrue(wall.signedDistance(exit.get()) > 0.2,
                "落点必须在竖门正面，实际深度=" + wall.signedDistance(exit.get()));
    }

    /**
     * 从背面（下方）向上飞穿：一帧内法向上升 1.15 格。
     *
     * <p>这是「从底下飞上来」的典型量级（鞘翅/创造飞行 0.5~1.5 格/tick）。双向检测必须接住，
     * 不能只认「从上往下」。
     */
    @Test
    void upwardCrossingFromBelowIsDetected() {
        PortalGeometry floor = floorGate();
        Vector3d previous = floor.fromLocal(new Vector3d(1.0, 1.5, -0.90));
        Vector3d current = floor.fromLocal(new Vector3d(1.0, 1.5, 0.25));

        var hit = PortalCrossingDetector.detectEyeApertureCrossing(floor, floor, previous, current,
                        EYE_HEIGHT, BB_WIDTH, BB_HEIGHT)
                .orElseThrow(() -> new AssertionError(
                        "从下方向上穿面必须被检测到：prev=" + floor.toLocal(previous)
                                + " curr=" + floor.toLocal(current)));
        assertEquals(0.90 / 1.15, hit.t(), 1e-9, "穿越点必须按轨迹插值落在 d=0 上");
        assertEquals(0.0, hit.local().z, 1e-9, "穿越点必须投影到门平面上");
    }

    /** 从下方穿出后，落点吸附同样必须给出目标竖门内的可站位置。 */
    @Test
    void upwardCrossingFromBelowHasALandingPoint() {
        PortalGeometry floor = floorGate();
        PortalGeometry wall = wallGate();
        Vector3d current = floor.fromLocal(new Vector3d(1.0, 1.5, 0.25));
        var sourceCrossFeet = floor.fromLocal(new Vector3d(1.0, 1.5, 0.0));

        var snappedCross = PortalTeleportService.snapCrossFeetToDestination(
                floor, wall, sourceCrossFeet, EYE_HEIGHT, BB_WIDTH, BB_HEIGHT);
        assertTrue(snappedCross.isPresent(), "向上穿越的穿越点必须能在目标竖门内找到可站位置");

        var snappedExit = PortalTeleportService.snapMappedFeetToDestination(
                floor, wall, current, EYE_HEIGHT, BB_WIDTH, BB_HEIGHT);
        assertTrue(snappedExit.isPresent(), "向上穿越后当前脚位必须能映射出目标侧落点");

        double sign = PortalTransform.exitSignForCrossing(floor, wall, current,
                PortalTransform.mapRelativeVelocityForCrossing(floor, wall, new Vector3d(0, 1.15, 0)));
        assertEquals(-1.0, sign, 1e-9,
                "从背面进（向上飞穿）按刚体约定应落在目标门背面，符号 -1");

        var exit = PortalExitPlacement.resolveCrossing(floor, wall, snappedExit.get(), sign,
                BB_WIDTH, BB_HEIGHT, point -> true);
        assertTrue(exit.isPresent(), "背面净距外推后必须给出落点");
        assertTrue(wall.signedDistance(exit.get()) < -0.2,
                "背面进的落点必须在竖门背面，实际深度=" + wall.signedDistance(exit.get()));
    }
}
