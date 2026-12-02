package com.aeroportal.item;

import com.aeroportal.portal.DoorPlane;
import com.aeroportal.portal.PortalPlaneMath;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 回归测试：自由点建门时对墙面水平点选的防斜切视线修正。
 */
class PortalPointSelectionTest {

    @Test
    void testHorizontalDoorEdgeWithModerateDownwardPitchStaysStrictlyVertical() {
        Vector3d p1 = new Vector3d(-252.0, -59.0, -203.0);
        Vector3d p2 = new Vector3d(-250.0, -59.0, -203.0);
        // 玩家站在地上低头约 27° 点击墙脚两点（y 俯角约 -0.45，小于 45°）
        Vector3d rawLook = new Vector3d(0.0, -0.45, -0.893).normalize();

        Vector3d adjusted = PortalPointSelection.resolveWallAwareLook(p1, p2, rawLook);
        DoorPlane plane = PortalPlaneMath.fromTwoPoints(p1, p2, adjusted).orElseThrow();

        assertEquals(0.0, adjusted.y, 1e-9);
        assertEquals(0.0, plane.axisH().x, 1e-9);
        assertEquals(1.0, plane.axisH().y, 1e-9);
        assertEquals(0.0, plane.axisH().z, 1e-9);
        assertEquals(0.0, plane.normal().y, 1e-9);
    }

    @Test
    void testSteepDownwardGazePreservesFloorPortalBehavior() {
        Vector3d p1 = new Vector3d(0.0, 70.0, 0.0);
        Vector3d p2 = new Vector3d(2.0, 70.0, 0.0);
        // 大角度俯视地面（|look.y| > cos(45°)）
        Vector3d steepDown = new Vector3d(0.0, -0.95, -0.312).normalize();

        Vector3d adjusted = PortalPointSelection.resolveWallAwareLook(p1, p2, steepDown);
        DoorPlane plane = PortalPlaneMath.fromTwoPoints(p1, p2, adjusted).orElseThrow();

        assertTrue(Math.abs(plane.normal().y) > 0.9, "steep downward look should still make a floor/sloped portal");
    }
}
