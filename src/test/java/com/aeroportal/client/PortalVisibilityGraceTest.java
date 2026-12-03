package com.aeroportal.client;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PortalVisibilityGraceTest {
    private final Object world = new Object();
    private final PortalVisibilityGrace grace = new PortalVisibilityGrace();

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
