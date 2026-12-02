package com.aeroportal.client;

import org.joml.FrustumIntersection;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector4f;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 回归测试：阻断斜投影 / 近距离 / 退化视锥触发的
 * {@code Frustum#offsetToFullyIncludeCameraCube} 无限循环。
 */
class PortalFrustumGuardTest {

    private static Matrix4f perspective() {
        return new Matrix4f().perspective((float) Math.toRadians(70.0), 16.0f / 9.0f, 0.05f, 256.0f);
    }

    @Test
    void testValidPerspectiveConvergesWithinPortalLimit() {
        Matrix4f proj = perspective();
        Matrix4f view = new Matrix4f().rotate(new Quaternionf().rotationXYZ(0.1f, 0.6f, 0.25f));
        Matrix4f vp = new Matrix4f(proj).mul(view);
        FrustumIntersection intersection = new FrustumIntersection(vp);
        Vector4f viewVector = vp.transformTranspose(new Vector4f(0.0f, 0.0f, 1.0f, 0.0f));

        PortalFrustumGuard.Result result = PortalFrustumGuard.offsetBounded(
                intersection, -251.5, -57.38, -203.2, viewVector,
                8, PortalFrustumGuard.MAX_PORTAL_OFFSET_STEPS);

        assertTrue(result.converged(), "valid perspective frustum should converge cleanly");
        assertTrue(result.iterations() <= PortalFrustumGuard.MAX_PORTAL_OFFSET_STEPS);
        assertTrue(Double.isFinite(result.camX()) && Double.isFinite(result.camY()) && Double.isFinite(result.camZ()));
    }

    @Test
    void testObliqueProjectionBoundedAndRestoresOnDivergence() {
        // 复现同维近距离斜门视锥：近裁剪面极端贴近相机且斜向截断视锥，导致原版 while 循环永远无法 == -2
        Matrix4f proj = ObliqueProjection.apply(
                perspective(), new Vector4f(0.85f, 0.1f, -0.52f, -0.02f));
        Matrix4f view = new Matrix4f().rotate(new Quaternionf().rotationY((float) Math.toRadians(55.0)));
        Matrix4f vp = new Matrix4f(proj).mul(view);
        FrustumIntersection intersection = new FrustumIntersection(vp);
        Vector4f viewVector = vp.transformTranspose(new Vector4f(0.0f, 0.0f, 1.0f, 0.0f));

        double origX = -252.0;
        double origY = -58.2;
        double origZ = -204.0;
        PortalFrustumGuard.Result result = PortalFrustumGuard.offsetBounded(
                intersection, origX, origY, origZ, viewVector,
                8, PortalFrustumGuard.MAX_PORTAL_OFFSET_STEPS);

        assertTrue(result.iterations() <= PortalFrustumGuard.MAX_PORTAL_OFFSET_STEPS,
                "iterations must be strictly capped at MAX_PORTAL_OFFSET_STEPS");
        if (!result.converged()) {
            assertEquals(origX, result.camX());
            assertEquals(origY, result.camY());
            assertEquals(origZ, result.camZ());
        }
    }

    @Test
    void testZeroAndDegenerateViewVectorsAbortImmediately() {
        FrustumIntersection intersection = new FrustumIntersection(perspective());

        PortalFrustumGuard.Result zero = PortalFrustumGuard.offsetBounded(
                intersection, 10.5, 64.5, -3.5, new Vector4f(0f, 0f, 0f, 1f),
                8, PortalFrustumGuard.MAX_DEFAULT_OFFSET_STEPS);
        assertFalse(zero.converged());
        assertEquals(0, zero.iterations());
        assertEquals(10.5, zero.camX());

        PortalFrustumGuard.Result nanVec = PortalFrustumGuard.offsetBounded(
                intersection, 10.5, 64.5, -3.5, new Vector4f(Float.NaN, 0f, 1f, 0f),
                8, PortalFrustumGuard.MAX_DEFAULT_OFFSET_STEPS);
        assertFalse(nanVec.converged());
        assertEquals(0, nanVec.iterations());

        PortalFrustumGuard.Result nanCoord = PortalFrustumGuard.offsetBounded(
                intersection, Double.NaN, 64.5, -3.5, new Vector4f(0f, 0f, 1f, 0f),
                8, PortalFrustumGuard.MAX_DEFAULT_OFFSET_STEPS);
        assertFalse(nanCoord.converged());
        assertEquals(0, nanCoord.iterations());
        assertTrue(Double.isNaN(nanCoord.camX()));

        PortalFrustumGuard.Result badStep = PortalFrustumGuard.offsetBounded(
                intersection, 10.5, 64.5, -3.5, new Vector4f(0f, 0f, 1f, 0f),
                0, PortalFrustumGuard.MAX_DEFAULT_OFFSET_STEPS);
        assertFalse(badStep.converged());
        assertEquals(0, badStep.iterations());
    }

    @Test
    void testObliqueProjectionIgnoresNonFiniteInputsAndZeroDiagonal() {
        Matrix4f base = perspective();
        Matrix4f untouched = ObliqueProjection.apply(new Matrix4f(base), new Vector4f(Float.NaN, 0f, -1f, -1f));
        assertEquals(base, untouched);

        Matrix4f zeroDiag = new Matrix4f().zero();
        Matrix4f unchangedZero = ObliqueProjection.apply(new Matrix4f(zeroDiag), new Vector4f(0f, 0f, -1f, -1f));
        assertEquals(zeroDiag, unchangedZero);

        assertFalse(PortalFrustumGuard.isFiniteMatrix(null));
        assertFalse(PortalFrustumGuard.isFiniteMatrix(new Matrix4f().m00(Float.POSITIVE_INFINITY)));
        assertTrue(PortalFrustumGuard.isFiniteMatrix(base));
    }

    @Test
    void testPortalRenderFlagDefaultsFalse() {
        assertFalse(PortalRenderHook.isRenderingPortalView());
    }
}
