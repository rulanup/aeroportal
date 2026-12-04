package com.aeroportal.client;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PortalTerrainBridgeStateTest {
    private final Object world = new Object();
    private final PortalTerrainBridgeState bridge = new PortalTerrainBridgeState();

    @Test
    void cachedExitBelowTheDistanceThresholdStillBridgesMissingChunksOrAnUnavailableGrid() {
        // View distance 32 has a 448-block safety reach, but this 240-block exit still needs the cache.
        assertTrue(PortalTerrainBridgeState.canStart(true, false, true, 240, 32));
        assertTrue(PortalTerrainBridgeState.canStart(true, true, false, 240, 32));
        assertFalse(PortalTerrainBridgeState.canStart(false, false, false, 240, 32));
        assertFalse(PortalTerrainBridgeState.canStart(true, true, true, 32, 12));
        bridge.begin(world, 100, 1_000);
        assertTrue(bridge.nextFrame(world, 100, 2_000, false, false));
        assertFalse(bridge.nextFrame(world, 100, 3_000, false, true));
    }

    // Catch a missing main-view bridge during the queued-but-not-uploaded interval.
    @Test
    void onlyACrossingCanBridgeUncompiledMainTerrain() {
        assertFalse(bridge.nextFrame(world, 100, 1_000, false, false));
        bridge.begin(world, 100, 1_000);
        assertTrue(bridge.nextFrame(world, 100, 2_000, false, false));
        assertTrue(bridge.nextFrame(world, 100, 3_000, false, false));
    }

    @Test
    void uploadedNearTerrainEndsTheBridgeAndCannotRestartIt() {
        bridge.begin(world, 100, 1_000);
        assertTrue(bridge.nextFrame(world, 100, 2_000, false, false));
        assertFalse(bridge.nextFrame(world, 100, 3_000, false, true));
        assertFalse(bridge.nextFrame(world, 100, 4_000, false, false));
    }

    @Test
    void stalledTicksStillHaveBothAFrameLimitAndAWallClockLimit() {
        bridge.begin(world, 100, 1_000);
        int frames = 0;
        while (bridge.nextFrame(world, 100, 2_000 + frames, false, false)) {
            assertTrue(++frames <= 8, "bridge exceeded its safety frame limit");
        }
        assertTrue(frames >= 3, "must cover a three-frame upload gap");
        assertFalse(bridge.nextFrame(world, 100, 50_000, false, false));
        bridge.begin(world, 100, 1_000_000_000L);
        assertFalse(bridge.nextFrame(world, 100, 1_150_000_000L, false, false));
    }

    @Test
    void graceExpiryOrWorldReplacementInvalidatesTheSnapshot() {
        bridge.begin(world, 100, 1_000);
        assertFalse(bridge.nextFrame(world, 102, 2_000, false, false));
        bridge.begin(world, 100, 3_000);
        assertFalse(bridge.nextFrame(new Object(), 100, 4_000, false, false));
        assertFalse(bridge.nextFrame(world, 100, 5_000, false, false));
    }

    @Test
    void portalLayersDoNotConsumeTheMainFramesOrMarkThemReady() {
        bridge.begin(world, 100, 1_000);
        for (int i = 0; i < 20; i++) {
            assertFalse(bridge.nextFrame(world, 100, 2_000 + i, true, true));
        }
        assertTrue(bridge.nextFrame(world, 100, 3_000, false, false));
    }

    @Test
    void cleanButUncompiledIsNotReadyAndDirtyUploadedLayersNeverOverlap() {
        assertTrue(PortalTerrainBridgeState.needsFallback(false, false, true, false));
        assertTrue(PortalTerrainBridgeState.needsFallback(true, false, true, false));
        assertFalse(PortalTerrainBridgeState.needsFallback(true, true, false, true));
        assertFalse(PortalTerrainBridgeState.needsFallback(true, false, false, false));
        assertTrue(PortalTerrainBridgeState.needsFallback(true, true, false, false));
        assertFalse(PortalTerrainBridgeState.isReady(true, false, true));
        assertFalse(PortalTerrainBridgeState.isReady(true, true, false));
        assertTrue(PortalTerrainBridgeState.isReady(true, false, false));
    }

    @Test
    void explicitResetAndAnotherLegitimateCrossingHaveSeparateLifetimes() {
        bridge.begin(world, 100, 1_000);
        bridge.reset();
        assertFalse(bridge.nextFrame(world, 100, 2_000, false, false));
        bridge.begin(world, 110, 1_000_000_000L);
        assertTrue(bridge.nextFrame(world, 110, 1_000_001_000L, false, false));
        assertFalse(bridge.nextFrame(world, 109, 1_000_002_000L, false, false));
    }
}
