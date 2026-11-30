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
}
