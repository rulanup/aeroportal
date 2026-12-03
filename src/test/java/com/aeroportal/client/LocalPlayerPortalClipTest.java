package com.aeroportal.client;

import com.aeroportal.portal.PortalGeometry;
import com.mojang.blaze3d.vertex.VertexSorting;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3d;
import org.joml.Vector4f;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class LocalPlayerPortalClipTest {
    private static final PortalGeometry ENTRY = portal(0);
    private static final PortalGeometry EXIT = portal(10);
    private static final AABB CROSSING = new AABB(0.7, 0.0, -0.2, 1.3, 1.8, 0.4);
    private static final Vector3d PLAYER = new Vector3d(1.0, 0.0, 0.1);

    @Test
    void retreatRequiresActualPlaneCrossingAndStrictSignedDistanceBand() {
        assertTrue(LocalPlayerPortalClip.shouldRetreat(ENTRY, CROSSING, PLAYER));
        assertFalse(LocalPlayerPortalClip.shouldRetreat(ENTRY,
                new AABB(0.7, 0.0, 0.1, 1.3, 1.8, 0.4), PLAYER));
        assertFalse(LocalPlayerPortalClip.shouldRetreat(ENTRY,
                new AABB(0.7, 0.0, -0.4, 1.3, 1.8, -0.1), PLAYER));
        assertFalse(LocalPlayerPortalClip.shouldRetreat(ENTRY,
                new AABB(0.7, 0.0, 0.0, 1.3, 1.8, 0.4), PLAYER),
                "merely touching the plane has no body volume to recover");
        for (double d : new double[]{-0.55, 0.55, -0.56, 0.56}) {
            assertFalse(LocalPlayerPortalClip.shouldRetreat(ENTRY, CROSSING, new Vector3d(1, 0, d)),
                    "absolute signedDistance must be strictly less than 0.55: " + d);
        }
        for (double d : new double[]{-0.549, 0.0, 0.549}) {
            assertTrue(LocalPlayerPortalClip.shouldRetreat(ENTRY, CROSSING, new Vector3d(1, 0, d)));
        }
    }

    @Test
    void samePlaneOutsideApertureNeverRelaxesClipping() {
        for (AABB box : new AABB[]{
                new AABB(2.01, 0, -0.3, 2.61, 1.8, 0.3),
                new AABB(-0.61, 0, -0.3, -0.01, 1.8, 0.3),
                new AABB(0.7, 3.01, -0.3, 1.3, 4.81, 0.3),
                new AABB(0.7, -1.81, -0.3, 1.3, -0.01, 0.3)}) {
            assertFalse(LocalPlayerPortalClip.shouldRetreat(ENTRY, box, PLAYER));
            assertEquals(0.02, LocalPlayerPortalClip.forwardOffset(0.02, ENTRY, EXIT, box, PLAYER, new Vector3d(1, 1.5, 7)), 1e-12);
        }
    }

    @Test
    void rotatedPortalRejectsBoxWhosePlaneSliceMissesTheApertureCorner() {
        double c = Math.sqrt(0.5);
        PortalGeometry rotated = new PortalGeometry(new Vector3d(),
                new Vector3d(c, 0, -c), new Vector3d(0, 1, 0), 2, 3);
        Vector3d center = rotated.fromLocal(new Vector3d(2.1, 0.9, 0.2));
        AABB box = new AABB(center.x - 0.2, 0, center.z - 0.2,
                center.x + 0.2, 1.8, center.z + 0.2);
        assertTrue(box.minX > Math.sqrt(2.0), "fixture is entirely beyond the aperture's world X edge");
        assertFalse(LocalPlayerPortalClip.shouldRetreat(rotated, box, center),
                "independent u/v projection overlap is insufficient for a rotated finite aperture");
    }

    @Test
    void reversingEntryNormalPreservesCrossingAndApertureTests() {
        assertTrue(LocalPlayerPortalClip.shouldRetreat(ENTRY.flipped(), CROSSING, PLAYER));
        assertEquals(-0.53, LocalPlayerPortalClip.forwardOffset(
                0.02, ENTRY.flipped(), EXIT.flipped(), CROSSING, PLAYER, new Vector3d(1, 1.5, 13)), 1e-12);
        assertFalse(LocalPlayerPortalClip.shouldRetreat(ENTRY.flipped(),
                new AABB(2.1, 0, -0.2, 2.7, 1.8, 0.4), PLAYER));
    }

    @Test
    void nullAndNonFiniteInputsKeepExistingPlane() {
        assertFalse(LocalPlayerPortalClip.shouldRetreat(null, CROSSING, PLAYER));
        assertFalse(LocalPlayerPortalClip.shouldRetreat(ENTRY, null, PLAYER));
        assertFalse(LocalPlayerPortalClip.shouldRetreat(ENTRY, CROSSING, null));
        assertFalse(LocalPlayerPortalClip.shouldRetreat(ENTRY, CROSSING, new Vector3d(Double.NaN, 0, 0)));
        assertEquals(0.02, LocalPlayerPortalClip.forwardOffset(0.02, ENTRY, null, CROSSING, PLAYER, new Vector3d(1, 1.5, 7)), 1e-12);
        assertEquals(0.02, LocalPlayerPortalClip.forwardOffset(0.02, ENTRY, EXIT, null, PLAYER, new Vector3d(1, 1.5, 7)), 1e-12);
    }

    @Test
    void retreatSubtractsFromExistingBiasAndDoesNotAccumulate() {
        assertEquals(-0.53, LocalPlayerPortalClip.forwardOffset(0.02, ENTRY, EXIT, CROSSING, PLAYER, new Vector3d(1, 1.5, 7)), 1e-12);
        assertEquals(-0.55, LocalPlayerPortalClip.forwardOffset(0.0, ENTRY, EXIT, CROSSING, PLAYER, new Vector3d(1, 1.5, 7)), 1e-12);
        assertEquals(-0.53, LocalPlayerPortalClip.forwardOffset(0.02, ENTRY, EXIT, CROSSING, PLAYER, new Vector3d(1, 1.5, 7)), 1e-12);
        assertEquals(0.02, LocalPlayerPortalClip.forwardOffset(0.02, ENTRY, EXIT, CROSSING,
                new Vector3d(1, 0, 0.8), new Vector3d(1, 1.5, 7)), 1e-12, "moving away must immediately restore the old plane");
    }

    @Test
    void realLayerProjectionKeepsRetreatSliverButStillClipsBeyondItForBothExitNormals() {
        for (PortalGeometry exit : new PortalGeometry[]{EXIT, EXIT.flipped()}) {
            Vector3d eye = exit.fromLocal(new Vector3d(1, 1.5, -3));
            Quaternionf viewRotation = viewRotation(exit);
            Matrix4f base = perspective();
            Matrix4f actual = PortalRenderHook.obliqueProjection(base, ENTRY, exit, eye, viewRotation,
                    CROSSING, PLAYER, false);
            assertFalse(base.equals(actual), "valid crossing must keep an oblique matrix");
            assertTrue(zNdc(actual, viewRotation, eye, exit.fromLocal(new Vector3d(1, 1.5, -0.4))) >= -1.0,
                    "body in the 0.55 retreat sliver should survive");
            assertTrue(zNdc(actual, viewRotation, eye, exit.fromLocal(new Vector3d(1, 1.5, -0.6))) < -1.0,
                    "geometry beyond the local retreat must remain clipped");
            assertEquals(-1.0, zNdc(actual, viewRotation, eye,
                    exit.fromLocal(new Vector3d(1, 1.5, -0.53))), 2e-5,
                    "near plane must be existing +0.02 bias minus 0.55 along the oriented exit normal");
            Matrix4f ordinary = PortalRenderHook.obliqueProjection(base, ENTRY, exit, eye, viewRotation,
                    null, null, false);
            assertTrue(zNdc(ordinary, viewRotation, eye,
                    exit.fromLocal(new Vector3d(1, 1.5, -0.4))) < -1.0);
            assertTrue(zNdc(actual, viewRotation, eye,
                    exit.fromLocal(new Vector3d(1, 1.5, 1))) < zNdc(actual, viewRotation, eye,
                    exit.fromLocal(new Vector3d(1, 1.5, 2))), "the unified depth order must remain monotonic");
        }
    }

    @Test
    void currentLayerUsesItsOwnEntryInsteadOfParentContextAndRestoresExactProjectionOnFailure() {
        PortalGeometry unrelatedEntry = portal(30);
        Vector3d eye = new Vector3d(1, 1.5, 7);
        Quaternionf rotation = viewRotation(EXIT);
        Matrix4f base = perspective();
        Matrix4f outer = PortalRenderHook.obliqueProjection(base, ENTRY, EXIT, eye, rotation, CROSSING, PLAYER, false);
        Matrix4f normal = PortalRenderHook.obliqueProjection(base, unrelatedEntry, EXIT, eye, rotation,
                CROSSING, PLAYER, false);
        assertFalse(outer.equals(normal));
        final PortalRenderHook.ProjectionState[] current = {
                PortalRenderHook.ProjectionState.capture(base, VertexSorting.ORTHOGRAPHIC_Z)};
        PortalRenderContext.clear();
        try {
            PortalRenderContext.push(ENTRY, EXIT, new Vec3(1, 1.5, 7), null, base, null);
            Matrix4f child = PortalRenderHook.obliqueProjection(base, unrelatedEntry, EXIT, eye, rotation,
                    CROSSING, PLAYER, false);
            assertEquals(normal, child, "parent crossing must not leak into this child layer");
            try (PortalRenderHook.ProjectionScope outerScope = new PortalRenderHook.ProjectionScope(
                    () -> current[0], state -> current[0] = state,
                    PortalRenderHook.ProjectionState.capture(outer, VertexSorting.DISTANCE_TO_ORIGIN))) {
                try (PortalRenderHook.ProjectionScope childScope = new PortalRenderHook.ProjectionScope(
                        () -> current[0], state -> current[0] = state,
                        PortalRenderHook.ProjectionState.capture(child, VertexSorting.DISTANCE_TO_ORIGIN))) {
                    assertEquals(child, current[0].projection());
                    throw new IllegalStateException("child draw failure");
                } catch (IllegalStateException expected) {
                    assertEquals("child draw failure", expected.getMessage());
                    assertEquals(outer, current[0].projection());
                }
                assertEquals(outer, current[0].projection(), "entity draw and flush retain the same outer matrix");
            }
            assertEquals(base, current[0].projection());
            assertSame(VertexSorting.ORTHOGRAPHIC_Z, current[0].sorting());
        } finally {
            PortalRenderContext.clear();
        }
    }

    @Test
    void closeFirstPersonEyeKeepsRetreatOnAnObliqueDepthPipeline() {
        // Hand-derived signed exit offsets: 1 cm eye clearance, half the eye gap below 2 cm,
        // full 0.55 retreat once the virtual eye is far enough behind the exit.
        double[][] cases = {{0.006, -0.003}, {0.01, -0.005}, {0.1, -0.09},
                {0.3, -0.29}, {0.5, -0.49}, {0.6, -0.55}, {3.0, -0.53}};
        for (PortalGeometry exit : new PortalGeometry[]{EXIT, EXIT.flipped()}) {
            for (double[] fixture : cases) {
                double distance = fixture[0];
                Vector3d eye = exit.fromLocal(new Vector3d(1, 1.5, -distance));
                Quaternionf rotation = viewRotation(exit);
                Matrix4f base = perspective();
                Matrix4f actual = PortalRenderHook.obliqueProjection(base, ENTRY, exit, eye, rotation,
                        CROSSING, PLAYER, false);
                assertFalse(base.equals(actual),
                        "local retreat must not turn into a standard projection at eye distance=" + distance);
                assertEquals(-1.0, zNdc(actual, rotation, eye,
                        exit.fromLocal(new Vector3d(1, 1.5, fixture[1]))), 1e-4,
                        "near-eye safety must still produce this oriented oblique near plane");
                assertTrue(zNdc(actual, rotation, eye,
                        exit.fromLocal(new Vector3d(1, 1.5, fixture[1] - 0.001))) < -1.0,
                        "the limited retreat must still clip geometry behind its plane");
                double nearDepth = zNdc(actual, rotation, eye, exit.fromLocal(new Vector3d(1, 1.5, 1)));
                double farDepth = zNdc(actual, rotation, eye, exit.fromLocal(new Vector3d(1, 1.5, 2)));
                assertTrue(nearDepth < farDepth,
                        "near-first depth order must survive at eye distance=" + distance);
            }
        }
    }

    private static PortalGeometry portal(double z) {
        return new PortalGeometry(new Vector3d(0, 0, z), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
    }

    private static Matrix4f perspective() {
        return new Matrix4f().perspective((float) Math.toRadians(70), 16f / 9f, 0.05f, 256f);
    }

    private static Quaternionf viewRotation(PortalGeometry portal) {
        Vector3d normal = portal.normal();
        return new Quaternionf().rotationTo((float) normal.x, (float) normal.y, (float) normal.z, 0, 0, -1);
    }

    private static double zNdc(Matrix4f projection, Quaternionf viewRotation, Vector3d eye, Vector3d point) {
        Vector3d view = new Quaternionf(viewRotation).transform(new Vector3d(point).sub(eye));
        Vector4f clip = projection.transform(new Vector4f((float) view.x, (float) view.y, (float) view.z, 1));
        assertTrue(clip.w > 0, "fixture point must be in front of the virtual eye");
        return clip.z / clip.w;
    }
}
