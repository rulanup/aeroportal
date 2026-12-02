package com.aeroportal.portal;

import java.util.Random;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 自由点门面推导（{@link PortalPlaneMath}）的纯函数测试。
 *
 * <h2>这一层为什么必须单测</h2>
 * <p>它是"斜着放门"的全部几何：交互层只负责给点，渲染与传送只负责用轴。
 * 一旦这里算错，症状会出现在很远的地方（门里的画面歪、从门里出来落在门框外），
 * 靠进游戏里看几乎不可能定位。所以这里把每条规则都钉住：两个点能推什么、
 * 什么时候必须拒绝、拒绝的原因对不对、以及<b>随机基底往返</b>。
 *
 * <h2>为什么要有"随机基底往返"这条</h2>
 * <p>手写的轴对齐/45° 用例只覆盖了我能想到的角度。任意平面意味着输入空间是连续的，
 * 用一个固定种子的随机基底扫 500 组（含负坐标、任意朝向、任意宽），
 * 才能把"某类角度下 axisH 的符号或原点锚点错了"这种只在特定象限出现的问题逼出来。
 */
class PortalPlaneMathTest {

    private static final double EPS = 1.0e-9;

    private static void assertVec(String label, Vector3d expected, Vector3d actual, double eps) {
        assertEquals(expected.x, actual.x, eps, label + " x");
        assertEquals(expected.y, actual.y, eps, label + " y");
        assertEquals(expected.z, actual.z, eps, label + " z");
    }

    /** 断言两条轴是单位正交基底，并且派生法向 {@code w×h} 与给定方向一致。 */
    private static void assertOrthonormalFacing(String label, DoorPlane plane, Vector3d facing) {
        assertEquals(1.0, plane.axisW().length(), 1e-9, label + " axisW 必须是单位向量");
        assertEquals(1.0, plane.axisH().length(), 1e-9, label + " axisH 必须是单位向量");
        assertEquals(0.0, plane.axisW().dot(plane.axisH()), 1e-9, label + " 两轴必须正交");
        // 法向按本仓库约定派生：axisW × axisH 指向"进入侧"（玩家站的那一侧）
        assertEquals(1.0, plane.normal().dot(facing), 1e-6, label + " 法向必须朝向玩家");
    }

    // ------------------------------------------------------------ 回归：竖直门

    /**
     * 两点水平 + 平视 → 竖直门。
     *
     * <p>这条是<b>回归保护</b>：新路径在玩家手里最常复现的就是旧门框路径的行为
     * （axisH = +Y、axisW 沿世界水平轴）。它一旦变了，所有"正常建门"的玩家都会立刻觉察。
     */
    @Test
    void horizontalTwoPointsGiveVerticalDoor() {
        Vector3d a = new Vector3d(0.0, 64.0, 0.0);
        Vector3d b = new Vector3d(3.0, 64.0, 0.0);

        DoorPlane plane = PortalPlaneMath.fromTwoPoints(a, b, new Vector3d(0.0, 0.0, -1.0)).orElseThrow();

        assertVec("axisW", new Vector3d(1.0, 0.0, 0.0), plane.axisW(), EPS);
        assertVec("axisH", new Vector3d(0.0, 1.0, 0.0), plane.axisH(), EPS);
        assertEquals(3.0, plane.width(), EPS, "宽度 = 两点距离");
        assertEquals(PortalPlaneMath.DEFAULT_HEIGHT, plane.height(), EPS, "两点只定宽，高度是约定的临时值");
        assertVec("origin", a, plane.origin(), EPS);
        // 玩家在 +Z 侧朝 -Z 看 → 门面法向必须朝 +Z（否则渲染端会按反侧选边）
        assertVec("normal", new Vector3d(0.0, 0.0, 1.0), plane.normal(), EPS);
        assertOrthonormalFacing("水平两点", plane, new Vector3d(0.0, 0.0, 1.0));
    }

    /**
     * 两个点反过来点（先右后左）时，门仍然朝上、仍然对着玩家。
     *
     * <p>为什么必须覆盖：{@code h = w × n} 的符号取决于 w 的方向，而玩家点两个点的先后顺序
     * 完全随意。若不归一，一半的操作会把门算到连线下方（倒挂），另一半则正常——极难复现。
     */
    @Test
    void reversedCornerOrderStillPointsUprightAndFacesPlayer() {
        Vector3d a = new Vector3d(0.0, 64.0, 0.0);
        Vector3d b = new Vector3d(-3.0, 64.0, 0.0);

        DoorPlane plane = PortalPlaneMath.fromTwoPoints(a, b, new Vector3d(0.0, 0.0, -1.0)).orElseThrow();

        assertVec("axisH", new Vector3d(0.0, 1.0, 0.0), plane.axisH(), EPS);
        // 符号归一时会把原点换到另一端，所以 axisW 指向"原点 → 另一个点"
        assertVec("axisW", new Vector3d(1.0, 0.0, 0.0), plane.axisW(), EPS);
        assertVec("origin", b, plane.origin(), EPS);
        // 门面仍然盖住两个输入点。
        // 注意先把 axisH 复制出来再乘：DoorPlane 的 accessor 直接返回内部向量
        // （与 PortalDoorGeometry 同一约定），就地 mul 会把被断言的那个平面改掉。
        assertVec("另一个点", a,
                plane.cornerMax().sub(new Vector3d(plane.axisH()).mul(plane.height())), 1e-9);
        assertOrthonormalFacing("反向两点", plane, new Vector3d(0.0, 0.0, 1.0));
    }

    // ------------------------------------------------------------ 斜平面

    /** 两点斜向：得到斜平面，两轴正交归一，法向 = w × h，且指向玩家。 */
    @Test
    void obliqueTwoPointsGiveObliquePlane() {
        // 一面朝 45° 的墙：法向 N = (1,0,1)/√2，宽向量 w = (1,0,-1)/√2（与 N 正交且水平）
        Vector3d normal = new Vector3d(1.0, 0.0, 1.0).normalize();
        Vector3d w = new Vector3d(1.0, 0.0, -1.0).normalize();
        Vector3d a = new Vector3d(12.0, 64.0, -7.0);
        Vector3d b = new Vector3d(a).fma(4.0, w);
        // 玩家站在 +N 侧、朝 -N 看
        Vector3d gaze = new Vector3d(normal).negate();

        DoorPlane plane = PortalPlaneMath.fromTwoPoints(a, b, gaze).orElseThrow();

        assertEquals(4.0, plane.width(), 1e-9, "宽度 = 两点距离");
        assertOrthonormalFacing("45° 墙", plane, normal);
        // axisH 应当落在竖直方向上：这是"斜着放的门"最容易算错的一条
        assertVec("axisH", new Vector3d(0.0, 1.0, 0.0), plane.axisH(), 1e-9);
        // 门面必须真的经过两个输入点（同样先复制 origin 再 fma，别改到被断言的平面）
        assertVec("另一个点", b, new Vector3d(plane.origin()).fma(plane.width(), plane.axisW()), 1e-9);
    }

    /** 低头点两个点 → 地板门（axisH 水平、法向朝上）。 */
    @Test
    void lookingDownGivesFloorPortal() {
        Vector3d a = new Vector3d(0.0, 70.0, 0.0);
        Vector3d b = new Vector3d(2.0, 70.0, 0.0);

        DoorPlane plane = PortalPlaneMath.fromTwoPoints(a, b, new Vector3d(0.0, -1.0, 0.0)).orElseThrow();

        assertVec("axisH", new Vector3d(0.0, 0.0, -1.0), plane.axisH(), EPS);
        assertVec("normal", new Vector3d(0.0, 1.0, 0.0), plane.normal(), EPS);
        assertEquals(0.0, plane.axisH().y, EPS, "地板门的高度方向不该有竖直分量");
        assertOrthonormalFacing("地板门", plane, new Vector3d(0.0, 1.0, 0.0));
    }

    // ------------------------------------------------------------ 退化与越界

    /** 视线与连线平行：只看得到一条线，没有唯一平面 → empty，且原因可区分。 */
    @Test
    void gazeParallelToLineIsRejected() {
        Vector3d a = new Vector3d(0.0, 64.0, 0.0);
        Vector3d b = new Vector3d(3.0, 64.0, 0.0);

        // 完全平行（正反两个方向都要拒）
        assertTrue(PortalPlaneMath.fromTwoPoints(a, b, new Vector3d(1.0, 0.0, 0.0)).isEmpty());
        assertTrue(PortalPlaneMath.fromTwoPoints(a, b, new Vector3d(-1.0, 0.0, 0.0)).isEmpty());
        assertEquals(PortalPlaneMath.Reason.GAZE_PARALLEL_TO_LINE,
                PortalPlaneMath.fromTwoPointsDetailed(a, b, new Vector3d(1.0, 0.0, 0.0)).reason(),
                "原因必须能区分'视线平行'与'两点重合'：玩家要做的事完全不同");
    }

    /** 两点重合（或近到没有方向）→ empty。 */
    @Test
    void coincidentPointsIsRejected() {
        Vector3d a = new Vector3d(5.0, 64.0, 5.0);
        Vector3d same = new Vector3d(5.0, 64.0, 5.0);
        Vector3d almost = new Vector3d(5.0 + 1.0e-9, 64.0, 5.0);

        assertTrue(PortalPlaneMath.fromTwoPoints(a, same, new Vector3d(0.0, 0.0, -1.0)).isEmpty());
        assertTrue(PortalPlaneMath.fromTwoPoints(a, almost, new Vector3d(0.0, 0.0, -1.0)).isEmpty());
        assertEquals(PortalPlaneMath.Reason.POINTS_TOO_CLOSE,
                PortalPlaneMath.fromTwoPointsDetailed(a, same, new Vector3d(0.0, 0.0, -1.0)).reason());
    }

    /** 宽度超出允许区间 → 明确报宽度越界（而不是被当成退化点）。 */
    @Test
    void widthOutOfRangeIsRejected() {
        Vector3d a = new Vector3d(0.0, 64.0, 0.0);
        Vector3d tooShort = new Vector3d(0.1, 64.0, 0.0);
        Vector3d tooLong = new Vector3d(PortalPlaneMath.MAX_SPAN + 1.0, 64.0, 0.0);

        assertEquals(PortalPlaneMath.Reason.WIDTH_OUT_OF_RANGE,
                PortalPlaneMath.fromTwoPointsDetailed(a, tooShort, new Vector3d(0.0, 0.0, -1.0)).reason());
        assertEquals(PortalPlaneMath.Reason.WIDTH_OUT_OF_RANGE,
                PortalPlaneMath.fromTwoPointsDetailed(a, tooLong, new Vector3d(0.0, 0.0, -1.0)).reason());
        // 边界值本身是允许的（闭区间），否则"刚好 0.5 宽"会被莫名其妙拒绝
        assertTrue(PortalPlaneMath.fromTwoPoints(a,
                new Vector3d(PortalPlaneMath.MIN_SPAN, 64.0, 0.0), new Vector3d(0.0, 0.0, -1.0)).isPresent());
        assertTrue(PortalPlaneMath.fromTwoPoints(a,
                new Vector3d(PortalPlaneMath.MAX_SPAN, 64.0, 0.0), new Vector3d(0.0, 0.0, -1.0)).isPresent());
    }

    /** 第三点定高度：只改高度，不动平面与宽度。 */
    @Test
    void topPointSetsHeightWithoutMovingThePlane() {
        Vector3d a = new Vector3d(2.0, 64.0, 0.0);
        Vector3d b = new Vector3d(5.0, 64.0, 0.0);
        DoorPlane plane = PortalPlaneMath.fromTwoPoints(a, b, new Vector3d(0.0, 0.0, -1.0)).orElseThrow();

        Vector3d top = new Vector3d(plane.origin()).fma(3.5, plane.axisH());
        DoorPlane withHeight = PortalPlaneMath.withTopPoint(plane, top).orElseThrow();

        assertEquals(3.5, withHeight.height(), 1e-9, "高度 = 第三点沿 axisH 的投影");
        assertEquals(plane.width(), withHeight.width(), 0.0, "宽度不该被第三点改动");
        assertVec("axisW", plane.axisW(), withHeight.axisW(), 0.0);
        assertVec("axisH", plane.axisH(), withHeight.axisH(), 0.0);
        assertVec("origin", plane.origin(), withHeight.origin(), 0.0);
    }

    /** 第三点落在连线下方 → empty（通常意味着点击顺序反了）。 */
    @Test
    void topPointBelowLineIsRejected() {
        DoorPlane plane = PortalPlaneMath.fromTwoPoints(new Vector3d(0.0, 64.0, 0.0),
                new Vector3d(3.0, 64.0, 0.0), new Vector3d(0.0, 0.0, -1.0)).orElseThrow();
        Vector3d below = new Vector3d(plane.origin()).fma(-2.0, plane.axisH());

        assertTrue(PortalPlaneMath.withTopPoint(plane, below).isEmpty());
        assertEquals(PortalPlaneMath.Reason.TOP_NOT_ABOVE_LINE,
                PortalPlaneMath.withTopPointDetailed(plane, below).reason());
    }

    /** 第三点给出的高度越界 → 报高度越界（与"点错方向"区分开）。 */
    @Test
    void topPointOutOfRangeIsRejected() {
        DoorPlane plane = PortalPlaneMath.fromTwoPoints(new Vector3d(0.0, 64.0, 0.0),
                new Vector3d(3.0, 64.0, 0.0), new Vector3d(0.0, 0.0, -1.0)).orElseThrow();

        Vector3d tooTall = new Vector3d(plane.origin()).fma(PortalPlaneMath.MAX_SPAN + 1.0, plane.axisH());
        Vector3d tooShort = new Vector3d(plane.origin()).fma(0.1, plane.axisH());

        assertEquals(PortalPlaneMath.Reason.HEIGHT_OUT_OF_RANGE,
                PortalPlaneMath.withTopPointDetailed(plane, tooTall).reason());
        assertEquals(PortalPlaneMath.Reason.HEIGHT_OUT_OF_RANGE,
                PortalPlaneMath.withTopPointDetailed(plane, tooShort).reason());
    }

    // ------------------------------------------------------------ 交互辅助

    /** 选点对齐到半格：玩家点出来的任意双精度会被吸到 0.5 的网格上。 */
    @Test
    void alignSnapsToHalfBlocks() {
        assertVec("四舍五入", new Vector3d(1.0, 64.0, -3.5),
                PortalPlaneMath.align(new Vector3d(1.24, 64.0, -3.74)), EPS);
        assertVec("半格保持", new Vector3d(2.5, 70.5, 0.5),
                PortalPlaneMath.align(new Vector3d(2.5, 70.5, 0.5)), EPS);
        assertVec("负数", new Vector3d(-1.0, -64.5, -2.0),
                PortalPlaneMath.align(new Vector3d(-1.01, -64.49, -1.76)), EPS);
    }

    /** 尺寸上下限的判定（两条推导路径共用同一个口径）。 */
    @Test
    void fitsLimitsUsesTheSameBounds() {
        assertTrue(PortalPlaneMath.fitsLimits(PortalPlaneMath.MIN_SPAN, PortalPlaneMath.MAX_SPAN));
        assertFalse(PortalPlaneMath.fitsLimits(PortalPlaneMath.MIN_SPAN - 0.01, 2.0));
        assertFalse(PortalPlaneMath.fitsLimits(2.0, PortalPlaneMath.MAX_SPAN + 0.01));
        // NaN 必须被拒：肯定式比较才能挡住它（NaN 与任何数比较都是 false）
        assertFalse(PortalPlaneMath.fitsLimits(Double.NaN, 2.0));
    }

    /** {@link DoorPlane} 自身拒绝坏几何：非单位轴、非正交轴、非正尺寸。 */
    @Test
    void doorPlaneRejectsBrokenGeometry() {
        Vector3d unit = new Vector3d(1.0, 0.0, 0.0);
        Vector3d up = new Vector3d(0.0, 1.0, 0.0);
        Vector3d zero = new Vector3d(0.0, 0.0, 0.0);

        assertThrows(IllegalArgumentException.class,
                () -> new DoorPlane(zero, new Vector3d(2.0, 0.0, 0.0), up, 1.0, 1.0));
        assertThrows(IllegalArgumentException.class,
                () -> new DoorPlane(zero, unit, new Vector3d(1.0, 0.0, 0.0), 1.0, 1.0));
        assertThrows(IllegalArgumentException.class,
                () -> new DoorPlane(zero, unit, up, 0.0, 1.0));
        assertThrows(IllegalArgumentException.class,
                () -> new DoorPlane(zero, unit, up, Double.NaN, 1.0));
    }

    /** {@link DoorPlane} NBT 往返：这份数据会跟着物品进存档，字段一个都不能丢。 */
    @Test
    void doorPlaneRoundTripsThroughNbt() {
        DoorPlane plane = PortalPlaneMath.fromTwoPoints(new Vector3d(1.5, 64.0, -3.25),
                new Vector3d(4.0, 64.5, -1.0), new Vector3d(0.0, 0.0, -1.0)).orElseThrow();

        DoorPlane decoded = DoorPlane.fromTag(plane.toTag());

        assertEquals(plane, decoded, "整条记录相等（含两条轴的每一位 double）");
    }

    // ------------------------------------------------------------ 随机基底往返

    /**
     * 任意随机基底往返：用得到的 (w, h) 重建门面，必须覆盖两个输入点。
     *
     * <p>这是整个类里最有价值的一条：任意平面意味着输入空间是连续的，
     * 手写用例只覆盖我想到的角度。固定种子扫 500 组（含负坐标、任意朝向、任意宽），
     * 才能把"某个象限下符号或锚点算错"这类问题逼出来。
     */
    @Test
    void randomBasesRoundTripCoversBothPoints() {
        Random random = new Random(20261201L);

        for (int i = 0; i < 500; i++) {
            Vector3d w = randomUnit(random);
            Vector3d h = randomPerpendicular(random, w);
            Vector3d normal = new Vector3d(w).cross(h).normalize(); // 门面法向 = w × h
            Vector3d origin = new Vector3d(
                    random.nextDouble() * 200.0 - 100.0,
                    random.nextDouble() * 200.0 - 100.0,
                    random.nextDouble() * 200.0 - 100.0);
            double width = PortalPlaneMath.MIN_SPAN + random.nextDouble() * 8.0;
            Vector3d a = new Vector3d(origin);
            Vector3d b = new Vector3d(origin).fma(width, w);
            // 玩家站在法向那一侧朝门看
            Vector3d gaze = new Vector3d(normal).negate();

            DoorPlane plane = PortalPlaneMath.fromTwoPoints(a, b, gaze).orElseThrow();

            String label = "第 " + i + " 组";
            assertEquals(width, plane.width(), 1e-9, label + " 宽度");
            assertEquals(PortalPlaneMath.DEFAULT_HEIGHT, plane.height(), 0.0, label + " 临时高度");
            assertOrthonormalFacing(label, plane, normal);
            // 轴与原基底只可能相等或同时反向（符号归一会把 w 与 h 一起反）
            assertEquals(1.0, Math.abs(plane.axisW().dot(w)), 1e-9, label + " axisW 必须与原宽向量共线");
            assertEquals(1.0, Math.abs(plane.axisH().dot(h)), 1e-9, label + " axisH 必须与原高向量共线");

            // 重建门面：两端（origin 与 origin+width*axisW）必须正好是两个输入点
            Vector3d far = new Vector3d(plane.origin()).fma(plane.width(), plane.axisW());
            boolean forward = near(plane.origin(), a) && near(far, b);
            boolean reversed = near(plane.origin(), b) && near(far, a);
            assertTrue(forward || reversed,
                    label + " 门面没有覆盖两个输入点：origin=" + plane.origin() + " far=" + far
                            + " a=" + a + " b=" + b);
        }
    }

    private static boolean near(Vector3d left, Vector3d right) {
        return left.distanceSquared(right) < 1e-18;
    }

    private static Vector3d randomUnit(Random random) {
        return new Vector3d(random.nextGaussian(), random.nextGaussian(), random.nextGaussian()).normalize();
    }

    /** 与 {@code w} 正交的随机单位向量（用一个随机向量叉乘 w，避免构造出一堆平行退化）。 */
    private static Vector3d randomPerpendicular(Random random, Vector3d w) {
        Vector3d candidate = randomUnit(random);
        Vector3d result = new Vector3d(w).cross(candidate);
        // normalize 之后才与 w 正交且单位；若随机方向恰好与 w 平行则重抽
        while (result.lengthSquared() < 1.0e-6) {
            candidate = randomUnit(random);
            result = new Vector3d(w).cross(candidate);
        }
        return result.normalize();
    }

    /** {@link PortalDoorGeometry#fromPlane} 只填空的方块坐标，几何必须原样搬运。 */
    @Test
    void doorGeometryFromPlaneKeepsAxesAndSize() {
        DoorPlane plane = PortalPlaneMath.fromTwoPoints(new Vector3d(0.0, 64.0, 0.0),
                new Vector3d(2.0, 64.0, 0.0), new Vector3d(0.0, 0.0, -1.0))
                .flatMap(p -> PortalPlaneMath.withTopPoint(p,
                        new Vector3d(p.origin()).fma(3.0, p.axisH())))
                .orElseThrow();
        PortalDoorGeometry door = PortalDoorGeometry.fromPlane(dimension(), plane);

        assertEquals(plane.width(), door.width(), 0.0, "宽度");
        assertEquals(plane.height(), door.height(), 0.0, "高度");
        assertVec("origin", plane.origin(), door.origin(), 0.0);
        assertVec("axisW", plane.axisW(), door.axisW(), 0.0);
        assertVec("axisH", plane.axisH(), door.axisH(), 0.0);
        // a/b 只是日志用的方块坐标，取矩形两个角（半格对齐后可能是同一格，这里只要求不崩）
        assertEquals(0, door.a().getY() - 64, "a 落在门的下沿那一层");
    }

    @Test
    void lockedPlaneDragNeverTiltsOutOfBlockFacePlane() {
        // 锁定 Z=10.0 竖直墙面，玩家从低头视角向远处斜看投影点，落点仍必须在 Z=10.0 平面内且对齐 0.5 网格
        Vector3d faceNormal = new Vector3d(0.0, 0.0, 1.0);
        Vector3d first = PortalPlaneMath.snapToBlockSurfaceGrid(
                new Vector3d(1.24, 64.26, 10.0), faceNormal, 0.5);
        assertEquals(1.0, first.x, 1e-9);
        assertEquals(64.5, first.y, 1e-9);
        assertEquals(10.0, first.z, 1e-9, "Z 墙面表面坐标必须锁定不动");

        Vector3d rayOrigin = new Vector3d(0.0, 66.2, 15.0);
        Vector3d rayDir = new Vector3d(3.4, -0.7, -5.0).normalize();
        Vector3d hitOnPlane = PortalPlaneMath.projectRayOntoPlane(rayOrigin, rayDir, first, faceNormal);
        assertTrue(hitOnPlane != null);
        assertEquals(10.0, hitOnPlane.z, 1e-9);

        Vector3d second = PortalPlaneMath.snapOnLockedPlane(hitOnPlane, first, faceNormal, 0.5);
        assertEquals(10.0, second.z, 1e-9, "网格吸附后仍必须严格共面");
        assertEquals(0.0, second.x % 0.5, 1e-9);
        assertEquals(0.0, second.y % 0.5, 1e-9);

        PortalPlaneMath.Attempt attempt = PortalPlaneMath.fromDiagonalOnPlane(first, second, faceNormal);
        assertTrue(attempt.ok(), "两点拉框应合法: " + attempt.reason());
        DoorPlane plane = attempt.plane();
        assertVec("锁定墙面法向", faceNormal, plane.normal(), 1e-9);
        assertEquals(0.0, plane.axisH().x, 1e-9);
        assertEquals(1.0, plane.axisH().y, 1e-9);
        assertEquals(0.0, plane.axisH().z, 1e-9);
    }

    /** 纯 JUnit 里不能用 {@code Level.OVERWORLD}（会触发 Bootstrap），现造一个维度键。 */
    private static ResourceKey<Level> dimension() {
        return ResourceKey.create(Registries.DIMENSION, ResourceLocation.withDefaultNamespace("overworld"));
    }
}
