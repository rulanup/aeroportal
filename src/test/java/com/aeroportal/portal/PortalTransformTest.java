package com.aeroportal.portal;

import org.joml.Matrix3d;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PortalTransformTest {

    private static PortalGeometry unit() {
        return new PortalGeometry(new Vector3d(0, 0, 0), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
    }

    @Test
    void testRoundTripIsIdentity() {
        PortalGeometry a = unit();
        PortalGeometry b = new PortalGeometry(new Vector3d(100, 50, 0), new Vector3d(0, 0, 1), new Vector3d(0, 1, 0), 2, 3);
        Vector3d p = new Vector3d(1.0, 2.0, -3.0);
        Vector3d there = PortalTransform.mapPosition(a, b, p);
        Vector3d back = PortalTransform.mapPosition(b, a, there);
        assertEquals(0.0, back.distance(p), 1e-9);
    }

    @Test
    void testRotationIsProper() {
        // 必须是刚体旋转（det == +1），不能是镜像（det == -1）
        PortalGeometry a = unit();
        PortalGeometry b = new PortalGeometry(new Vector3d(10, 0, 0), new Vector3d(-1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        Matrix3d m = new Matrix3d().rotation(PortalTransform.rotationBetween(a, b));
        assertEquals(1.0, m.determinant(), 1e-9);
    }

    @Test
    void testWidthMirrorSemantics() {
        // 从 A 正面进、从 B 正面出：u' = width - u，v' = v，d' = -d
        PortalGeometry a = unit();
        PortalGeometry b = new PortalGeometry(new Vector3d(10, 0, 0), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        Vector3d local = new Vector3d(0.25, 1.0, 0.5);
        Vector3d mapped = b.toLocal(PortalTransform.mapPosition(a, b, a.fromLocal(local)));
        assertEquals(1.75, mapped.x, 1e-9);
        assertEquals(1.0, mapped.y, 1e-9);
        assertEquals(-0.5, mapped.z, 1e-9);
    }

    @Test
    void testStaticFrameVelocityUnchanged() {
        PortalGeometry a = unit();
        PortalGeometry b = new PortalGeometry(new Vector3d(), new Vector3d(0, 0, 1), new Vector3d(0, 1, 0), 2, 3);
        Vector3d v = new Vector3d(0, 0, -10);
        Vector3d out = PortalTransform.mapVelocity(a, b, new Vector3d(), v, FrameVelocity.ZERO, FrameVelocity.ZERO);
        assertEquals(10.0, out.length(), 1e-9);
    }

    @Test
    void testFrameVelocityIsAdded() {
        PortalGeometry a = unit();
        PortalGeometry b = unit();
        FrameVelocity frame = new FrameVelocity(new Vector3d(0, 0, -30), new Vector3d(), new Vector3d());
        Vector3d out = PortalTransform.mapVelocity(a, b, new Vector3d(), new Vector3d(), FrameVelocity.ZERO, frame);
        assertEquals(-30.0, out.z(), 1e-9);
    }

    @Test
    void testSourceFrameVelocityIsSubtracted() {
        // 实体随船运动（v == 船速）时，相对速度为零，过门后应静止
        PortalGeometry a = unit();
        PortalGeometry b = unit();
        FrameVelocity ship = new FrameVelocity(new Vector3d(0, 0, -30), new Vector3d(), new Vector3d());
        Vector3d out = PortalTransform.mapVelocity(a, b, new Vector3d(), new Vector3d(0, 0, -30), ship, FrameVelocity.ZERO);
        assertEquals(0.0, out.length(), 1e-9);
    }

    @Test
    void testMapExitPositionClampsCornerOvershootAndAppliesClearance() {
        PortalGeometry a = unit();
        PortalGeometry b = new PortalGeometry(new Vector3d(10, 0, 0), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);

        // 1) 正向斜擦角点：线段虽从门内穿过，但终点 u=-0.15 略冲出左边框且仅越过平面 0.01 格
        // 若直接 mapPosition 会被甩到 u'=2.15（“里→外”且仅 d'=0.01），必须钳制回门洞内并推离安全净距
        Vector3d overshoot = a.fromLocal(new Vector3d(-0.15, 1.0, -0.01));
        Vector3d safeExit = PortalTransform.mapExitPosition(a, b, overshoot, 1.0, PortalTransform.DEFAULT_EXIT_CLEARANCE);
        Vector3d dstLocal = b.toLocal(safeExit);
        assertEquals(2.0, dstLocal.x, 1e-9, "冲出门角一侧的 u 必须钳回 [0, width] 内");
        assertEquals(1.0, dstLocal.y, 1e-9);
        assertEquals(PortalTransform.DEFAULT_EXIT_CLEARANCE, dstLocal.z, 1e-9,
                "贴面穿越必须推离出口平面至少 DEFAULT_EXIT_CLEARANCE");

        // 2) 反向（从 -d 穿向 +d）穿过门面：出口位于 -normal 侧，推离方向同步取反
        Vector3d reverseOvershoot = a.fromLocal(new Vector3d(2.20, -0.05, 0.02));
        Vector3d reverseExit = PortalTransform.mapExitPosition(
                a, b, reverseOvershoot, -1.0, PortalTransform.DEFAULT_EXIT_CLEARANCE);
        Vector3d reverseLocal = b.toLocal(reverseExit);
        assertEquals(0.0, reverseLocal.x, 1e-9);
        assertEquals(0.0, reverseLocal.y, 1e-9);
        assertEquals(-PortalTransform.DEFAULT_EXIT_CLEARANCE, reverseLocal.z, 1e-9);

        // 3) 速度本来就大（|d| > DEFAULT_EXIT_CLEARANCE）时保留实际越过深度，不倒退
        Vector3d deep = a.fromLocal(new Vector3d(1.0, 1.0, -0.6));
        Vector3d deepLocal = b.toLocal(PortalTransform.mapExitPosition(a, b, deep));
        assertEquals(1.0, deepLocal.x, 1e-9);
        assertEquals(0.6, deepLocal.z, 1e-9);
    }

    @Test
    void testMapExitPositionKeepsPlayerCollisionBoxClearOfExitPlane() {
        PortalGeometry a = unit();
        PortalGeometry b = unit();
        Vector3d source = a.fromLocal(new Vector3d(1.0, 1.0, -0.01));

        Vector3d exit = PortalTransform.mapExitPosition(
                a, b, source, 1.0, PortalTransform.DEFAULT_EXIT_CLEARANCE, 0.6, 1.8);
        Vector3d local = b.toLocal(exit);

        // 出口法向净距必须覆盖实体碰撞箱半宽 + skin（0.30 + 0.02），否则碰撞回推可把实体送回门面。
        assertEquals(0.32, local.z, 1e-9);
    }

    @Test
    void testMapExitPositionInsetsPlayerCollisionBoxInsidePortalBounds() {
        PortalGeometry a = unit();
        PortalGeometry b = new PortalGeometry(
                new Vector3d(10, 0, 0), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2.0, 2.0);
        double playerWidth = 0.6;
        double playerHeight = 1.8;

        // 1) 从 A 门靠近右框穿过，原始镜像在 B 门落在 u'=0.08（距离左柱体仅 0.08 < 玩家半宽 0.30）：
        // 若直接落地会半嵌进左柱体被原版碰撞挤出门外；传实体尺寸后必须安全内缩至 u' >= 0.32
        Vector3d nearRimSource = a.fromLocal(new Vector3d(1.92, 0.0, -0.05));
        Vector3d insetLeftLocal = b.toLocal(PortalTransform.mapExitPosition(
                a, b, nearRimSource, 1.0, PortalTransform.DEFAULT_EXIT_CLEARANCE, playerWidth, playerHeight));
        assertTrue(insetLeftLocal.x >= PortalTransform.DEFAULT_EXIT_HORIZONTAL_MARGIN - 1e-9,
                "左侧边缘穿门中心必须安全内缩至 >= 0.32，实测 " + insetLeftLocal.x);
        assertEquals(0.32, insetLeftLocal.x, 1e-9);
        assertTrue(insetLeftLocal.x - playerWidth * 0.5 > 0.0, "玩家碰撞箱左边界必须完全在门洞内");

        // 2) 对称侧 u'=1.92 同样必须内缩到 <= width - 0.32 = 1.68，且竖直方向受 height - 1.8 = 0.20 保护
        Vector3d highNearRightSource = a.fromLocal(new Vector3d(0.08, 0.9, -0.05));
        Vector3d insetRightLocal = b.toLocal(PortalTransform.mapExitPosition(
                a, b, highNearRightSource, 1.0, PortalTransform.DEFAULT_EXIT_CLEARANCE, playerWidth, playerHeight));
        assertEquals(1.68, insetRightLocal.x, 1e-9);
        assertTrue(insetRightLocal.x + playerWidth * 0.5 < b.width(), "玩家碰撞箱右边界必须完全在门洞内");
        assertEquals(0.20, insetRightLocal.y, 1e-9, "顶部门楣安全内缩后头顶不超过高度");

        // 3) 门洞窄于 2 * marginU（例如宽 0.50 < 0.64）时退回居中到 width * 0.5
        PortalGeometry narrow = new PortalGeometry(
                new Vector3d(20, 0, 0), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 0.5, 2.5);
        Vector3d centeredLocal = narrow.toLocal(PortalTransform.mapExitPosition(
                a, narrow, nearRimSource, 1.0, PortalTransform.DEFAULT_EXIT_CLEARANCE, playerWidth, playerHeight));
        assertEquals(0.25, centeredLocal.x, 1e-9);
    }
}
