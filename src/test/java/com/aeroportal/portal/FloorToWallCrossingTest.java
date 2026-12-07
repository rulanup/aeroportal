package com.aeroportal.portal;

import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 水平地板门 → 竖直墙门：出口必须在墙门<b>正面</b>，视角必须面向出口前方。
 *
 * <p><b>实机 bug（两个现象同源）</b>：
 * <ol>
 *   <li>落点：穿门用的是"眼位锚定"映射（眼位严格刚性、脚位沿世界竖直下移）。对水平↔竖直门对
 *       {@code R(up)} 与世界 up 不共线，脚位因此被推到目标门<b>背面</b>约 2·eyeHeight，
 *       实机就是"落在墙门背面一格、随即穿草方块掉下去"。</li>
 *   <li>视角：{@code exitSign} 按"当前点在源门哪一侧"取符号，而地板门的穿越是脚位锚定的——
 *       检测那一 tick 脚位还在门面上方，于是被判成"从背面进"，出口符号取反。</li>
 * </ol>
 */
class FloorToWallCrossingTest {

    private static final double EYE_HEIGHT = 1.62;
    private static final double WALL_Z = 10.0;

    /** 地板门：y=64 平面，法向 +Y（axisW × axisH = (0,1,0)）。 */
    private static PortalGeometry floorGate() {
        return new PortalGeometry(new Vector3d(0, 64, 0),
                new Vector3d(1, 0, 0), new Vector3d(0, 0, -1), 2, 3);
    }

    /** 竖直墙门：法向 +Z（正面 = z 更大的一侧）。 */
    private static PortalGeometry wallGate() {
        return new PortalGeometry(new Vector3d(10, 64, WALL_Z),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
    }

    @Test
    void gatesHaveTheExpectedOrientations() {
        assertEquals(1.0, floorGate().normal().y, 1.0e-9, "floor gate must face up");
        assertEquals(1.0, wallGate().normal().z, 1.0e-9, "wall gate must face +Z");
        assertTrue(PortalCrossingDetector.isHorizontalDoor(floorGate()));
        assertFalse(PortalCrossingDetector.isHorizontalDoor(wallGate()));
    }

    /** 从地板门正面（上方）落下 → 出口侧必须是墙门正面（+1）。 */
    @Test
    void fallingIntoTheFloorGateExitsOnTheWallFrontSide() {
        PortalGeometry floor = floorGate();
        PortalGeometry wall = wallGate();
        Vector3d feet = new Vector3d(1.0, 64.3, 1.0);          // 门面上方 0.3：仍在正面
        Vector3d falling = new Vector3d(0, -0.5, 0);
        Vector3d mappedVelocity = PortalTransform.mapRelativeVelocity(floor, wall, falling);

        assertEquals(1.0, PortalTransform.exitSignForCrossing(floor, wall, feet, mappedVelocity), 1.0e-9,
                "crossing direction must pick the wall's front side");
        // 旧的"点判定"在这里给出 -1：脚位还在门面上方，被误判成"从背面进"。
        assertEquals(-1.0, PortalTransform.exitSign(floor, wall, feet, mappedVelocity), 1.0e-9,
                "this is the old, direction-blind rule that produced the back-side exit");
    }

    /** 眼位锚定的脚位落在墙门背面（bug 的几何来源），落点修正后必须回到正面。 */
    @Test
    void eyeAnchoredFeetFallBehindTheWallAndAreBroughtBackToTheFront() {
        PortalGeometry floor = floorGate();
        PortalGeometry wall = wallGate();
        Vector3d feet = new Vector3d(1.0, 64.3, 1.0);

        Vector3d eyeAnchored = PortalTransform.mapPlayerFeetViaEye(floor, wall, feet, EYE_HEIGHT);
        assertTrue(wall.signedDistance(eyeAnchored) < -1.0,
                "eye-anchored feet are expected to land well behind the wall, got depth "
                        + wall.signedDistance(eyeAnchored));

        var landing = PortalExitPlacement.resolveCrossing(floor, wall, eyeAnchored, 1.0, 0.6, 1.8, point -> true);
        assertTrue(landing.isPresent(), "a clear exit must be placeable");
        double depth = wall.signedDistance(landing.get());
        assertTrue(depth >= 0.25, "exit must sit in front of the wall, got depth " + depth);
        assertTrue(depth <= 1.0, "exit must not be pushed far away from the wall, got depth " + depth);
    }

    /** 墙↔墙的落点语义不能被我这次的"混合门对"兜底改动影响。 */
    @Test
    void wallToWallLandingKeepsTheRigidPointWhenClear() {
        PortalGeometry a = new PortalGeometry(new Vector3d(0, 64, 0),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        PortalGeometry b = wallGate();
        Vector3d feet = new Vector3d(1.0, 64.5, 0.2);
        Vector3d mapped = PortalTransform.mapPosition(a, b, feet);
        var landing = PortalExitPlacement.resolveCrossing(a, b, mapped, 1.0, 0.6, 1.8, point -> true);
        assertTrue(landing.isPresent());
        assertEquals(mapped.z, landing.get().z, 1.0e-9, "wall-to-wall exits keep the rigid mapping");
    }

    /** 低头跳进地板门：穿门后应面向墙门出口前方，且俯仰被钳在温和范围内。 */
    @Test
    void viewFacesOutOfTheWallWithAGentlePitch() {
        PortalTransform.YawPitch view = PortalTransform.mapViewAcross(floorGate(), wallGate(), 0.0F, -90.0F, 0.0F);
        assertEquals(0.0F, view.yaw(), 1.0F, "wall faces +Z, so the exit heading is yaw 0");
        assertTrue(Math.abs(view.pitch()) <= PortalTransform.MIXED_DOOR_MAX_PITCH + 1.0e-3,
                "pitch must stay gentle, got " + view.pitch());
    }

    /** 俯仰接近 ±90° 也不允许出现 180° 甩头：朝向由出口法向决定，与传入 yaw 无关。 */
    @Test
    void noYawFlipWhenTheMappedHeadingPointsBackwards() {
        PortalTransform.YawPitch view = PortalTransform.mapViewAcross(floorGate(), wallGate(), 180.0F, 90.0F, 180.0F);
        float delta = Math.abs(PortalTransform.unwrapYawNear(180.0F, view.yaw()) - 180.0F);
        assertTrue(delta <= 180.0F, "yaw must not wrap past half a turn");
        assertEquals(0.0F, view.yaw(), 1.0F, "the exit heading is the wall's outward normal");
    }

    /** 墙↔墙的视角映射必须与旧实现逐位一致（回归护栏）。 */
    @Test
    void wallToWallViewMappingIsUnchanged() {
        PortalGeometry a = new PortalGeometry(new Vector3d(0, 64, 0),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        PortalGeometry b = wallGate();
        PortalTransform.YawPitch rigid = PortalTransform.mapYawPitch(a, b, 30.0F, 20.0F, 30.0F);
        PortalTransform.YawPitch across = PortalTransform.mapViewAcross(a, b, 30.0F, 20.0F, 30.0F);
        assertEquals(rigid.yaw(), across.yaw(), 1.0e-6);
        assertEquals(rigid.pitch(), across.pitch(), 1.0e-6);
    }

    // ================================================== 混合门对的速度阻尼 / 限速 / 出口净距

    /**
     * 地板门 → 墙门：下落速度按刚体旋转 1:1 变成出口水平速度，<b>不做阻尼衰减</b>。
     *
     * <p>实机要求：抛物线穿过水平门时入射速度矢量按门对旋转矩阵<b>完整保留</b>。地板门 → 墙门的
     * {@code R} 把世界 {@code -Y} 映到世界 {@code +Z}，{@code (0,-0.9,0)} 映射后必须是
     * {@code (0,0,0.9)}——这份 0.9 格/tick 的横向初速就是"跳进地板门被抛出去"的动量本身。
     * 历史上的 0.35 阻尼把它削成 {@code 0.315}（只剩 35%），实测表现正是"出口冲量丢失"。
     * 安全阀 {@link PortalTransform#MIXED_DOOR_MAX_HORIZONTAL_SPEED} 只挡终端速度那类极端输入，
     * 由 {@link #horizontalSpeedIsCappedAtTheSafetyValve()} 单独钉住。
     *
     * <p>同时钉住反向契约：墙↔墙（{@code R(up) == up}）必须与
     * {@link PortalTransform#mapRelativeVelocity} <b>逐位</b>相同——否则既有的墙↔墙手感回归。
     */
    @Test
    void floorToWallFallingSpeedIsFullyPreserved() {
        PortalGeometry floor = floorGate();
        PortalGeometry wall = wallGate();
        Vector3d relative = new Vector3d(0, -0.9, 0);

        Vector3d undamped = PortalTransform.mapRelativeVelocity(floor, wall, relative);
        assertEquals(0.9, Math.hypot(undamped.x, undamped.z), 1.0e-9,
                "前提：不加阻尼时下落速度被整根搬成水平速度，实际 " + undamped);

        Vector3d out = PortalTransform.mapRelativeVelocityForCrossing(floor, wall, relative);
        double horizontal = Math.hypot(out.x, out.z);
        assertEquals(0.9, horizontal, 1.0e-9,
                "入射动量必须完整保留（不做阻尼衰减），实际 " + out);
        assertEquals(0.9, out.z, 1.0e-9, "下落速度必须原样转成出口 +Z 水平速度，实际 " + out);
        assertEquals(0.0, out.x, 1.0e-9, "纯竖直输入不得凭空造出 X 分量，实际 " + out);
        assertEquals(0.0, out.y, 1.0e-9, "映射后竖直分量必须为 0，实际 " + out);

        PortalGeometry wallA = new PortalGeometry(new Vector3d(0, 64, 0),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        Vector3d rigid = PortalTransform.mapRelativeVelocity(wallA, wall, relative);
        Vector3d unchanged = PortalTransform.mapRelativeVelocityForCrossing(wallA, wall, relative);
        assertBitwiseEquals("墙↔墙不得进入阻尼分支（x）", rigid.x, unchanged.x);
        assertBitwiseEquals("墙↔墙不得进入阻尼分支（y）", rigid.y, unchanged.y);
        assertBitwiseEquals("墙↔墙不得进入阻尼分支（z）", rigid.z, unchanged.z);
        assertEquals(-0.9, unchanged.y, 1.0e-9,
                "墙↔墙的竖直分量仍竖直、模长不变，实际 " + unchanged);
    }

    /**
     * 高空砸落（终端速度）：必须还有一道等比硬顶，且方向不变。
     *
     * <p>{@code (0,-3.0,0)} 映射成 {@code (0,0,3.0)}，超过安全阀
     * {@link PortalTransform#MIXED_DOOR_MAX_HORIZONTAL_SPEED}（1.5 格/tick ≈ 30 m/s），
     * 等比缩放把它压到该上限，方向（+Z）不变。正常跳跃/小跳的竖直速度远低于阈值
     * （1 格高约 0.6、3 格高约 1.5 以内），因此"完整保留"与"极端输入有闸"两条可以同时成立。
     */
    @Test
    void horizontalSpeedIsCappedAtTheSafetyValve() {
        Vector3d relative = new Vector3d(0, -3.0, 0);
        Vector3d out = PortalTransform.mapRelativeVelocityForCrossing(floorGate(), wallGate(), relative);
        double horizontal = Math.hypot(out.x, out.z);

        assertEquals(1.5, horizontal, 1.0e-9,
                "混合门对出口水平速度必须被硬顶在安全阀 1.5 格/tick，实际 " + out);
        assertEquals(PortalTransform.MIXED_DOOR_MAX_HORIZONTAL_SPEED, horizontal, 1.0e-9,
                "硬顶必须与常量同源，实际 " + horizontal);
        assertTrue(horizontal < Math.abs(relative.y),
                "硬顶必须显著低于未限速的映射结果 " + Math.abs(relative.y) + "，实际 " + horizontal);
        assertTrue(out.z > 0.0, "等比缩必须保留方向（映射后沿 +Z），实际 " + out);
        assertEquals(0.0, out.x, 1.0e-9, "纯竖直输入不得凭空造出 X 分量，实际 " + out);
    }

    /**
     * 混合门对的速度映射必须与刚体旋转<b>逐位一致</b>（三个分量都是），不做任何分量级缩放。
     *
     * <p>若连 y 一起缩，从地板门出来的玩家会"掉不动"（重力被凭空吃掉一部分）；
     * 若水平分量另乘系数，抛物线穿门就会丢动量（正是本轮修掉的实机缺陷）。
     * 末一条断言（水平模长与刚体映射同值）同时证明这一路真的走了混合分支——
     * 否则"y 逐位相等"在方法退化成原样返回时也会通过。
     */
    @Test
    void mixedDoorVelocityMatchesTheRigidRotationExactly() {
        PortalGeometry floor = floorGate();
        PortalGeometry wall = wallGate();
        Vector3d relative = new Vector3d(0.3, -0.5, 0.2);

        Vector3d mapped = PortalTransform.mapRelativeVelocity(floor, wall, relative);
        Vector3d out = PortalTransform.mapRelativeVelocityForCrossing(floor, wall, relative);
        assertTrue(Math.abs(mapped.y) > 1.0e-6,
                "夹具前提：该输入映射后 y 必须非零，实际 " + mapped);
        assertBitwiseEquals("混合门对的 y 必须逐位取自 mapRelativeVelocity", mapped.y, out.y);

        double horizontal = Math.hypot(out.x, out.z);
        assertEquals(Math.hypot(mapped.x, mapped.z), horizontal, 1.0e-9,
                "水平分量必须与刚体映射同值（阻尼已恒等，证明走的是混合分支），实际 " + out);
    }

    /**
     * 出口水平速度顶到硬顶后，正面净距只保留"贴住 AABB"的量。
     *
     * <p>玩家尺寸（0.6×1.8）下 {@code support + skin = 0.32} 恰好等于历史兜底
     * {@code max(0.28, support + skin)}，所以该重载对玩家是 no-op——真正的差异只有窄实体才暴露：
     * 0.25 宽时低速保留 0.28 的贴门兜底，高速收紧到 0.145。
     * 两条都钉住，才能同时拦住"对所有尺寸都收紧"和"根本没收紧"这两种错误实现。
     */
    @Test
    void fastExitTightensTheClearance() {
        PortalGeometry wall = wallGate();
        double support = PortalTransform.verticalAabbSupport(wall.normal(), 0.6, 1.8);
        double slow = PortalExitPlacement.minDepthFor(wall, 0.6, 1.8, 0.0);
        double fast = PortalExitPlacement.minDepthFor(wall, 0.6, 1.8,
                PortalExitPlacement.MIXED_DOOR_FAST_EXIT_SPEED);

        assertTrue(slow >= fast,
                "高速分支的净距不得大于低速分支，slow=" + slow + ", fast=" + fast);
        assertEquals(support + PortalTransform.ENTITY_COLLISION_SKIN, fast, 1.0e-9,
                "高速分支必须恰好等于 AABB 支撑 + 碰撞余量，实际 " + fast);

        double narrowSupport = PortalTransform.verticalAabbSupport(wall.normal(), 0.25, 1.8);
        double narrowSlow = PortalExitPlacement.minDepthFor(wall, 0.25, 1.8, 0.0);
        double narrowFast = PortalExitPlacement.minDepthFor(wall, 0.25, 1.8,
                PortalExitPlacement.MIXED_DOOR_FAST_EXIT_SPEED);
        assertEquals(PortalTransform.DEFAULT_EXIT_CLEARANCE, narrowSlow, 1.0e-9,
                "窄实体低速必须保留贴门兜底净距，实际 " + narrowSlow);
        assertEquals(narrowSupport + PortalTransform.ENTITY_COLLISION_SKIN, narrowFast, 1.0e-9,
                "窄实体高速必须收紧到 AABB 支撑 + 余量，实际 " + narrowFast);
        assertTrue(narrowFast < narrowSlow,
                "窄实体下收紧必须真实发生，slow=" + narrowSlow + ", fast=" + narrowFast);
        assertEquals(narrowSlow, PortalExitPlacement.minDepthFor(wall, 0.25, 1.8,
                        PortalExitPlacement.MIXED_DOOR_FAST_EXIT_SPEED - 1.0e-6), 1.0e-9,
                "未达到 MIXED_DOOR_FAST_EXIT_SPEED 时必须仍走低速分支");
    }

    /**
     * 带速度的落点重载：眼位锚定脚位落在墙门背面（夹具前提），两种速度都必须被拉回正面，
     * 且高速那份不得比低速那份更靠外。
     *
     * <p>落点深度必须<b>恰好</b>等于该速度下的 {@link PortalExitPlacement#minDepthFor}：
     * 净空判定恒真时 {@code resolveMapped} 不再外推，所以这一条把"净距就是落点深度"钉死；
     * 一旦净距被重复叠加（净距 + 碰撞外推两段同向），深度就会大于 minDepth，实机就是"被推到门外好几格"。
     */
    @Test
    void resolveCrossingWithSpeedKeepsTheLandingInFront() {
        PortalGeometry floor = floorGate();
        PortalGeometry wall = wallGate();
        Vector3d feet = new Vector3d(1.0, 64.3, 1.0);
        Vector3d eyeAnchored = PortalTransform.mapPlayerFeetViaEye(floor, wall, feet, EYE_HEIGHT);
        assertTrue(wall.signedDistance(eyeAnchored) < -1.0,
                "夹具前提：眼位锚定脚位落在墙门背面，实际 depth " + wall.signedDistance(eyeAnchored));

        var slow = PortalExitPlacement.resolveCrossing(floor, wall, eyeAnchored, 1.0, 0.6, 1.8, 0.0,
                point -> true);
        var fast = PortalExitPlacement.resolveCrossing(floor, wall, eyeAnchored, 1.0, 0.6, 1.8, 0.5,
                point -> true);
        assertTrue(slow.isPresent(), "低速必须有可放置的落点");
        assertTrue(fast.isPresent(), "高速必须有可放置的落点");

        double slowDepth = wall.signedDistance(slow.get());
        double fastDepth = wall.signedDistance(fast.get());
        assertTrue(slowDepth > 0.25, "低速落点必须在墙门正面，实际 depth " + slowDepth);
        assertTrue(fastDepth > 0.25, "高速落点必须在墙门正面，实际 depth " + fastDepth);
        assertTrue(fastDepth <= slowDepth,
                "高速不得把落点推得比低速更远，slow=" + slowDepth + ", fast=" + fastDepth);
        assertEquals(PortalExitPlacement.minDepthFor(wall, 0.6, 1.8, 0.0), slowDepth, 1.0e-9,
                "低速落点深度必须等于低速净距，实际 " + slowDepth);
        assertEquals(PortalExitPlacement.minDepthFor(wall, 0.6, 1.8, 0.5), fastDepth, 1.0e-9,
                "高速落点深度必须等于高速净距（不得再叠一段外推），实际 " + fastDepth);
    }

    /** 逐位相等（同一 double 位模式）：比容差比较更严格，用来钉住"非混合门对不做任何重算"的契约。 */
    private static void assertBitwiseEquals(String message, double expected, double actual) {
        assertEquals(Double.doubleToLongBits(expected), Double.doubleToLongBits(actual),
                message + "：expected=" + expected + ", actual=" + actual);
    }
}
