package com.aeroportal.portal;

import com.aeroportal.teleport.PortalTeleportService;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 实机几何回归：地板门框底比门面低半格，玩家<b>静止</b>站在坑底，不跳跃也必须被传送到竖门正面。
 *
 * <p><b>坐标逐位取自实机日志</b>（{@code latest.log} 的 {@code [portal-traversal] client.v3_sample}）：
 * 门面 {@code y = -59.5}、门框底面实体方块顶面 {@code y = -60.0}，脚位停在 {@code (9097, -60, 101200)}
 * 即 {@code signedDistance = -0.5}；源门原点 {@code (9095, -59.5, 101200)}、{@code axisW = +X}、
 * {@code axisH = -Z}、2×3；目标竖门原点 {@code (9095, -59.0, 101200)}、{@code axisH = +Y}、正面朝 {@code +Z}。
 *
 * <p><b>注意脚位恰好落在孔径角上</b>（{@code u == width == 2}、{@code v == 0}）。孔径归属是"有重叠"语义，
 * 所以这仍然是一次合法穿越；而落点放置原本只做纵向底缘吸附，横向偏出就直接返回 {@code empty}，
 * 于是"检测说过了、放置说没地方站"，每 tick 重复同一次失败 —— 实机表现就是站在坑底一动不动、
 * 永远不传送，跳一下反而从竖门背面出去。
 *
 * <p>本类只用纯几何（{@link PortalGeometry} / {@link PortalTransform} / {@link PortalExitPlacement}
 * 与服务的落点吸附入口），不依赖服务端世界，因此能在 {@code gradlew test} 里秒级复现。
 */
class RestingPitCrossingTest {

    /** 门面高度（实机日志 localOrigin.y）。 */
    private static final double PLANE_Y = -59.5;
    /** 坑底：门框底面实体方块顶面，脚位就停在这里。 */
    private static final double PIT_FEET_Y = -60.0;
    /** 目标竖门底缘。 */
    private static final double WALL_SILL_Y = -59.0;

    private static final double WIDTH = 2.0;
    private static final double HEIGHT = 3.0;
    private static final double EYE_HEIGHT = 1.62;
    private static final double BB_WIDTH = 0.6;
    private static final double BB_HEIGHT = 1.8;

    /** 实机脚位：孔径 {@code u == width}、{@code v == 0} 的角上。 */
    private static final double FEET_U = 2.0;
    private static final double FEET_V = 0.0;

    private static PortalGeometry floorGate() {
        return new PortalGeometry(new Vector3d(9095.0, PLANE_Y, 101200.0),
                new Vector3d(1, 0, 0), new Vector3d(0, 0, -1), WIDTH, HEIGHT);
    }

    private static PortalGeometry wallGate() {
        return new PortalGeometry(new Vector3d(9095.0, WALL_SILL_Y, 101200.0),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), WIDTH, HEIGHT);
    }

    private static Vector3d pitFeet() {
        return new Vector3d(9097.0, PIT_FEET_Y, 101200.0);
    }

    @Test
    void restingAtThePitFloorIsStillACrossing() {
        PortalGeometry floor = floorGate();
        Vector3d feet = pitFeet();
        assertEquals(-0.5, floor.signedDistance(feet), 1e-9,
                "夹具必须复现实机的 signedDistance = -0.5（门面 -59.5、框底 -60.0）");
        assertEquals(FEET_U, floor.toLocal(feet).x, 1e-9, "实机脚位就在孔径 u == width 的角上");
        assertEquals(FEET_V, floor.toLocal(feet).y, 1e-9, "实机脚位就在孔径 v == 0 的角上");
        assertTrue(PortalCrossingDetector.isFeetOverAperture(floor, feet, BB_WIDTH, BB_HEIGHT),
                "孔径归属是'有重叠'语义，角上仍算在门洞里");

        var hit = PortalCrossingDetector.detectRestingCrossing(floor, feet, EYE_HEIGHT, BB_WIDTH, BB_HEIGHT)
                .orElseThrow(() -> new AssertionError(
                        "坑底静止贴面（-0.5）必须判为一次穿越，否则玩家落入坑底后不跳一下就永远不传"));
        assertEquals(0.5, hit.t(), 1e-9, "静置补判没有 prev->curr 线段，t 取 0.5");
        assertEquals(FEET_U, hit.local().x, 1e-9, "穿越点横向坐标必须原样保留");
        assertEquals(0.0, hit.local().z, 1e-9, "穿越点必须投影到门平面上");
    }

    /**
     * 落点必须存在，而且必须落在竖门<b>正面</b>。
     *
     * <p>这条用例同时钉住三件事：眼位锚定在混合门对下会把脚位压到门洞外（→ 需要刚体兜底）、
     * 横向擦边会让整只 AABB 装不进孔径（→ 需要横向内缩）、以及出口符号必须按"坑底 = 正面进入"取。
     */
    @Test
    void pitCrossingLandsInFrontOfTheWallGateWithoutJumping() {
        PortalGeometry floor = floorGate();
        PortalGeometry wall = wallGate();
        Vector3d feet = pitFeet();
        Vector3d sourceCrossFeet = floor.fromLocal(new Vector3d(FEET_U, FEET_V, 0.0));
        assertEquals(0.0, floor.signedDistance(sourceCrossFeet), 1e-9, "穿越点必须落在门平面上");

        var snappedCross = PortalTeleportService.snapCrossFeetToDestination(
                floor, wall, sourceCrossFeet, EYE_HEIGHT, BB_WIDTH, BB_HEIGHT);
        assertTrue(snappedCross.isPresent(),
                "穿越点必须能在目标门洞内找到可站位置；返回 empty 就等于'过了门却什么都没发生'");
        assertTrue(PortalExitPlacement.isPlayerApertureFit(wall, snappedCross.get(), BB_WIDTH, BB_HEIGHT),
                "吸附后的穿越点必须整只 AABB 装进目标门洞：" + snappedCross.get());

        var snappedExit = PortalTeleportService.snapMappedFeetToDestination(
                floor, wall, feet, EYE_HEIGHT, BB_WIDTH, BB_HEIGHT);
        assertTrue(snappedExit.isPresent(), "当前脚位必须能映射出目标侧落点");

        double exitSign = PortalTransform.exitSignForCrossing(floor, wall, feet,
                PortalTransform.mapRelativeVelocityForCrossing(floor, wall, new Vector3d(0, 0, 0)));
        assertEquals(1.0, exitSign, 1e-9,
                "坑底静止（速度为零）必须按点判定取'从正面进入'，出口符号 +1");

        var exit = PortalExitPlacement.resolveCrossing(floor, wall, snappedExit.get(), exitSign,
                BB_WIDTH, BB_HEIGHT, point -> true);
        assertTrue(exit.isPresent(), "正面净距外推后必须给出落点");
        assertTrue(wall.signedDistance(exit.get()) > 0.2,
                "落点必须在竖门正面（+Z 侧、草方块对面），实际深度=" + wall.signedDistance(exit.get()));
        assertEquals(WALL_SILL_Y, exit.get().y, 1e-9, "落点脚位必须停在竖门底缘上：" + exit.get());
        assertTrue(PortalExitPlacement.isPlayerApertureFit(wall, exit.get(), BB_WIDTH, BB_HEIGHT),
                "落点必须整只 AABB 装进竖门门洞：" + exit.get());
    }

    /**
     * 旧路径必须<b>真的</b>答不出来，这条用例才钉得住"横向内缩"是新增的必要条件。
     *
     * <p>眼位锚定把脚位压到竖门底缘下方 1.62 格（超过 1.0 格吸附容差），刚体映射把脚位留在
     * {@code u == 0} 的角上（整只 AABB 横向溢出）。两者都在 {@code fitOrSnapPlayerFeetToAperture}
     * 这一步返回 empty —— 这正是实机"检测通过、放置失败、永久卡住"的完整成因。
     */
    @Test
    void theOldVerticalOnlySnapCannotPlaceThePitCrossing() {
        PortalGeometry floor = floorGate();
        PortalGeometry wall = wallGate();
        Vector3d sourceCrossFeet = floor.fromLocal(new Vector3d(FEET_U, FEET_V, 0.0));

        Vector3d eyeAnchored = PortalTransform.mapPlayerFeetViaEye(floor, wall, sourceCrossFeet, EYE_HEIGHT);
        assertTrue(eyeAnchored.y < WALL_SILL_Y - 1.0,
                "眼位锚定在水平→竖直门对下必须把脚位压到竖门底缘下方一格以上，实际 y=" + eyeAnchored.y);
        assertTrue(PortalExitPlacement.fitOrSnapPlayerFeetToAperture(wall, eyeAnchored,
                        BB_WIDTH, BB_HEIGHT, PortalExitPlacement.DEFAULT_BOTTOM_SNAP_TOLERANCE).isEmpty(),
                "眼位锚定的穿越点超出底缘吸附容差，必须被判为不可放置");

        Vector3d rigid = PortalTransform.mapPosition(floor, wall, sourceCrossFeet);
        assertEquals(0.0, wall.toLocal(rigid).x, 1e-9, "刚体映射把 u=width 的穿越点映到 u=0 的角上");
        assertFalse(PortalExitPlacement.isPlayerApertureFit(wall, rigid, BB_WIDTH, BB_HEIGHT),
                "角上的刚体落点整只 AABB 横向溢出，旧判据必须拒绝");
        assertTrue(PortalExitPlacement.fitOrSnapPlayerFeetToAperture(wall, rigid,
                        BB_WIDTH, BB_HEIGHT, PortalExitPlacement.DEFAULT_BOTTOM_SNAP_TOLERANCE).isEmpty(),
                "旧路径只有纵向底缘吸附，横向溢出必须返回 empty（这就是实机永久卡住的那一步）");
    }

    /**
     * 坑底<b>起跳</b>（向上穿出源门面）也必须算"从正面进入"。
     *
     * <p>向上速度经 {@code R}（{@code N→-N′}）映射后 {@code v′·N′ < 0}，纯速度判据会给出 {@code -1}
     * → 出口取目标竖门的背面（草方块一侧）——正是实机复现的那次错误传送。坑底姿势下"人在门洞里"
     * 这个物理事实必须压过"这一 tick 往哪边动"。
     */
    @Test
    void jumpingOutOfThePitStillCountsAsAFrontEntry() {
        PortalGeometry floor = floorGate();
        PortalGeometry wall = wallGate();
        Vector3d feet = pitFeet();
        Vector3d jumpingUp = PortalTransform.mapRelativeVelocityForCrossing(floor, wall,
                new Vector3d(0, 0.42, 0));
        assertTrue(jumpingUp.dot(wall.normal()) < 0.0,
                "向上起跳经旋转后在出口法向上是负的，纯速度判据会给出背面进：" + jumpingUp);

        assertEquals(1.0, PortalTransform.exitSignForCrossing(floor, wall, feet, jumpingUp), 1e-9,
                "坑底起跳同样是从正面进入，出口必须落在竖门正面");
        assertEquals(1.0, PortalTransform.exitSignForCrossing(floor, wall, feet, null), 1e-9,
                "速度未知时也必须按坑底姿势取正面");
    }

    /** 坑底规则只对"脚位已落入门面下方"生效：门面<b>上方</b>的穿越仍由速度方向决定。 */
    @Test
    void aboveThePlaneTheVelocityStillDecidesTheExitSide() {
        PortalGeometry floor = floorGate();
        PortalGeometry wall = wallGate();
        Vector3d abovePlane = floor.fromLocal(new Vector3d(1.0, 1.0, 0.15));
        assertEquals(0.15, floor.signedDistance(abovePlane), 1e-9, "夹具必须在门面上方 0.15");

        Vector3d jumpingUp = PortalTransform.mapRelativeVelocityForCrossing(floor, wall,
                new Vector3d(0, 0.42, 0));
        assertEquals(-1.0, PortalTransform.exitSignForCrossing(floor, wall, abovePlane, jumpingUp), 1e-9,
                "门面上方的向上运动仍是背面进，坑底规则不得外溢到门面外侧");
    }

    /**
     * 水平门穿越与静置补判都不得进入"等客户端确认"的预测握手。
     *
     * <p><b>静置补判</b>：客户端那条链路只有扫掠语义，结构上产不出对应的确认包。
     *
     * <p><b>水平门（地板/天花板）扫掠</b>：它只有<b>一次</b>机会——跨过门平面那一 tick 之后
     * d0&lt;0 且 d1&lt;0，检测分支直接返回 empty；若这一 tick 交给客户端协商而客户端没接住
     * （眼位锚定把脚位压到目标竖门底缘下方，preflight 常直接 abort），这次穿越就永久丢失，
     * 而服务端还要白等 6 tick 的 witness 超时、那时玩家已掉到坑底。所以两者都服务端权威执行。
     */
    @Test
    void restingAndHorizontalCrossingsNeverNegotiateAClientConfirmation() {
        assertFalse(PortalTeleportService.negotiatesClientConfirmation(true, false, true),
                "静置补判的穿越必须服务端权威执行，不参与预测握手");
        assertFalse(PortalTeleportService.negotiatesClientConfirmation(false, true, true),
                "水平门扫掠穿越只有一次机会，必须服务端权威执行，不得等客户端确认");
        assertTrue(PortalTeleportService.negotiatesClientConfirmation(false, false, true),
                "竖直门的扫掠穿越（同维度）仍走既有预测握手，行为不得回归");
        assertFalse(PortalTeleportService.negotiatesClientConfirmation(false, false, false),
                "跨维度本来就无从预测，必须保持权威传送");
        assertFalse(PortalTeleportService.negotiatesClientConfirmation(true, true, false),
                "静置 + 跨维度同样不协商");
    }
}
