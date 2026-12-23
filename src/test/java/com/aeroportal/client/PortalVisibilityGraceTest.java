package com.aeroportal.client;

import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalGeometry;
import java.util.UUID;
import org.joml.Vector3d;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PortalVisibilityGraceTest {
    private final Object world = new Object();
    private final PortalVisibilityGrace grace = new PortalVisibilityGrace();
    private final UUID pair = new UUID(1, 2);
    private final PortalEndpoint door = PortalEndpoint.onSubLevel(new UUID(3, 4), new Vector3d(),
            new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 4, 5);
    private final PortalGeometry plane = new PortalGeometry(new Vector3d(-2, -54, 32),
            door.axisW(), door.axisH(), door.width(), door.height());

    private PortalVisibilityGrace.MovingExit crossing(double sign) {
        grace.begin(world, 180, 0);
        grace.recordExit(pair, door, sign);
        return grace.movingExit(world, 180, 1);
    }

    @Test
    void firstPersonLookingOutDoesNotSeeTheReverseViewOfALaggingShip() {
        // Dedicated Sable 1.2.2, first outgoing frame. Distances in the interpolated exit basis.
        var exit = crossing(1);
        var eye = plane.fromLocal(new Vector3d(1.762705, 2.717833, -0.08569338));
        var forward = new Vector3f(0.2528f, 0, 0.96751f);
        assertTrue(exit.occludes(pair, door, plane, eye, forward));
        assertFalse(exit.occludes(pair, door, plane, eye, new Vector3f(forward).negate()));
        assertFalse(exit.occludes(pair, door, plane, new Vector3d(eye).add(0, 0, 0.1), forward));
        assertFalse(exit.occludes(pair, door, plane, new Vector3d(eye).add(3, 0, 0), forward));
    }

    @Test
    void reverseApproachAndTiltedExitsUseTheirOwnNormal() {
        var exit = crossing(-1);
        var tilted = new PortalGeometry(new Vector3d(-32, 5, 18), new Vector3d(1, 0, 0),
                new Vector3d(0, 0.6, 0.8), 4, 5);
        var eye = tilted.fromLocal(new Vector3d(2, 2, .07));
        var normal = new Vector3f(0, -.8f, .6f);
        assertTrue(exit.occludes(pair, door, tilted, eye, new Vector3f(normal).negate()));
        assertFalse(exit.occludes(pair, door, tilted, eye, normal));
        assertFalse(exit.occludes(pair, door, tilted, tilted.fromLocal(new Vector3d(2, 2, -.07)), normal.negate()));
    }

    @Test
    void anotherShipOrPairCannotInheritTheExit() {
        var exit = crossing(1);
        var eye = new Vector3d(0, -52, 31.94);
        var view = new Vector3f(0, 0, 1);
        var nearby = PortalEndpoint.onSubLevel(new UUID(5, 6), door.localOrigin(), door.axisW(), door.axisH(), 4, 5);
        assertFalse(exit.occludes(new UUID(7, 8), door, plane, eye, view));
        assertFalse(exit.occludes(pair, nearby, plane, eye, view));
        grace.begin(world, 181, 1);
        grace.recordExit(pair, PortalEndpoint.world(new Vector3d(), door.axisW(), door.axisH(), 4, 5), 1);
        assertNull(grace.movingExit(world, 181, 2));
    }

    @Test
    void movingExitExpiresOnClockLimitsCorrectionAndWorldChange() {
        crossing(1);
        assertNull(grace.movingExit(world, 182, 1));
        crossing(1);
        assertNull(grace.movingExit(world, 181, 150_000_000));
        crossing(1);
        assertNull(grace.movingExit(new Object(), 180, 1));
        crossing(1);
        grace.clearExit();
        assertNull(grace.movingExit(world, 180, 1));
        assertTrue(grace.isActive(world, 180, 1));
        crossing(1);
        grace.begin(world, 180, 1);
        assertNull(grace.movingExit(world, 180, 2));
    }

    @Test
    void bypassingInsideTheSameCameraBucketStillRequiresOneRestoration() {
        var graph = new PortalVisibilityGrace.GraphState();
        assertEquals(PortalVisibilityGrace.Update.GRACE, graph.onUpdate(false, true));
        assertEquals(PortalVisibilityGrace.Update.RESTORE, graph.onUpdate(false, false));
        assertEquals(PortalVisibilityGrace.Update.VANILLA, graph.onUpdate(false, false));
    }

    @Test
    void deferredInvalidationIsReplayedEvenWhenNoGraceFrameWasDrawn() {
        var graph = new PortalVisibilityGrace.GraphState();
        assertTrue(graph.onInvalidation(false, true));
        assertEquals(PortalVisibilityGrace.Update.RESTORE, graph.onUpdate(false, false));
    }

    @Test
    void nestedPortalUpdatesCannotConsumeMainViewRestoration() {
        var graph = new PortalVisibilityGrace.GraphState();
        assertEquals(PortalVisibilityGrace.Update.GRACE, graph.onUpdate(false, true));
        assertEquals(PortalVisibilityGrace.Update.PORTAL, graph.onUpdate(true, false));
        assertEquals(PortalVisibilityGrace.Update.RESTORE, graph.onUpdate(false, false));
    }

    @Test
    void ordinaryPortalRenderingDoesNotInvalidateTheMainGraph() {
        var graph = new PortalVisibilityGrace.GraphState();
        assertTrue(graph.onInvalidation(true, false));
        assertEquals(PortalVisibilityGrace.Update.PORTAL, graph.onUpdate(true, false));
        assertEquals(PortalVisibilityGrace.Update.VANILLA, graph.onUpdate(false, false));
        assertFalse(graph.onInvalidation(false, false));
    }

    @Test
    void ordinaryCameraMovementDoesNotDeferVisibility() {
        assertFalse(grace.isActive(world, 100L, 1_000L));
    }

    @Test
    void crossingDefersOnlyTheFirstTwoTicks() {
        grace.begin(world, 100L, 1_000L);
        assertTrue(grace.isActive(world, 100L, 1_000L));
        assertTrue(grace.isActive(world, 101L, 20_001_000L));
        assertFalse(grace.isActive(world, 102L, 40_001_000L));
    }

    @Test
    void stalledTicksCannotKeepTheOldGraphIndefinitely() {
        grace.begin(world, 100L, 1_000L);
        assertTrue(grace.isActive(world, 100L, 149_001_000L));
        assertFalse(grace.isActive(world, 100L, 150_001_000L));
    }

    @Test
    void replacingTheWorldEndsTheWindowEvenInTheSameDimension() {
        grace.begin(world, 100L, 1_000L);
        assertFalse(grace.isActive(new Object(), 100L, 2_000L));
        assertFalse(grace.isActive(world, 100L, 3_000L));
    }

    @Test
    void disconnectCannotCarryTheWindowToTheNextSession() {
        grace.begin(world, 100L, 1_000L);
        grace.reset();
        assertFalse(grace.isActive(world, 100L, 2_000L));
    }

    @Test
    void rewoundWorldTimeInvalidatesTheWindow() {
        grace.begin(world, 100L, 1_000L);
        assertFalse(grace.isActive(world, 99L, 2_000L));
        assertFalse(grace.isActive(world, 100L, 3_000L));
    }

    @Test
    void anExpiredWindowCannotBeRevivedByAnOlderClockSample() {
        grace.begin(world, 100L, 1_000L);
        assertFalse(grace.isActive(world, 102L, 2_000L));
        assertFalse(grace.isActive(world, 100L, 3_000L));
    }

    @Test
    void aLaterLegitimateCrossingStartsANewBoundedWindow() {
        grace.begin(world, 100L, 1_000L);
        assertFalse(grace.isActive(world, 102L, 2_000L));
        grace.begin(world, 110L, 1_000_000_000L);
        assertTrue(grace.isActive(world, 110L, 1_000_001_000L));
        assertFalse(grace.isActive(world, 110L, 1_150_000_000L));
    }
}
