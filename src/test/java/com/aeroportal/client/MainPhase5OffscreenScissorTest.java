package com.aeroportal.client;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pure headless checks for offscreen non-Iris FBO scissor math: never exceeds FBO viewport, never drops
 * the portal's own screen window (margin >= 0), and respects parent clipping window.
 */
class MainPhase5OffscreenScissorTest {

    @Test
    void windowExpandsWithinParentAndFboBounds() {
        var parent = new PortalScreenBounds.Bounds(100, 100, 300, 300);
        var self = new PortalScreenBounds.Bounds(140, 150, 60, 80);
        var out = PortalRenderHook.offscreenScissorBounds(parent, self, 960, 540, 8);
        assertNotNull(out);
        assertEquals(132, out.x());
        assertEquals(142, out.y());
        assertEquals(76, out.width());
        assertEquals(96, out.height());
        // Covers original self rectangle entirely.
        assertTrue(out.x() <= self.x() && out.y() <= self.y());
        assertTrue(out.x() + out.width() >= self.x() + self.width());
        assertTrue(out.y() + out.height() >= self.y() + self.height());
    }

    @Test
    void disjointParentWindowProducesNullScissor() {
        var parent = new PortalScreenBounds.Bounds(0, 0, 20, 20);
        var self = new PortalScreenBounds.Bounds(500, 500, 30, 30);
        assertNull(PortalRenderHook.offscreenScissorBounds(parent, self, 960, 540, 8));
    }

    @Test
    void clampedToFramebufferEdges() {
        var self = new PortalScreenBounds.Bounds(-20, 470, 100, 100);
        var out = PortalRenderHook.offscreenScissorBounds(null, self, 960, 540, 8);
        assertNotNull(out);
        assertTrue(out.x() >= 0 && out.y() >= 0);
        assertTrue(out.x() + out.width() <= 960);
        assertTrue(out.y() + out.height() <= 540);
    }

    @Test
    void degenerateOrNullInputsFallBackSafely() {
        assertNull(PortalRenderHook.offscreenScissorBounds(null, null, 960, 540, 8));
        assertNull(PortalRenderHook.offscreenScissorBounds(null, new PortalScreenBounds.Bounds(10, 10, 0, 5), 960, 540, 8));
        assertNull(PortalRenderHook.offscreenScissorBounds(null, new PortalScreenBounds.Bounds(10, 10, 5, 5), 0, 540, 8));
        var selfOnly = PortalRenderHook.offscreenScissorBounds(null, new PortalScreenBounds.Bounds(10, 10, 50, 50), 960, 540, 0);
        assertEquals(new PortalScreenBounds.Bounds(10, 10, 50, 50), selfOnly);
    }
}
