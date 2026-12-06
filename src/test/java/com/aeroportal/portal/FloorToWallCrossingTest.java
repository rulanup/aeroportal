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
}
