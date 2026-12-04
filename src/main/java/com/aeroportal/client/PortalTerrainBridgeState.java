package com.aeroportal.client;

/** Main-frame lifetime and section selection for the short post-crossing terrain handoff. */
final class PortalTerrainBridgeState {
    private static final int MAX_MAIN_FRAMES = 6;
    private final PortalVisibilityGrace grace = new PortalVisibilityGrace();
    private int frames;

    static boolean canStart(boolean cachedExit, boolean exitChunkLoaded, boolean insideMainGrid,
                            double distance, int renderDistance) {
        return cachedExit && RemoteTerrainRenderer.needsRemoteTerrain(
                exitChunkLoaded, insideMainGrid, distance, renderDistance);
    }

    void begin(Object world, long tick, long nanos) {
        grace.begin(world, tick, nanos);
        frames = 0;
    }

    boolean nextFrame(Object world, long tick, long nanos, boolean portalPass, boolean nearTerrainReady) {
        if (portalPass) return false;
        if (!grace.isActive(world, tick, nanos) || nearTerrainReady || frames >= MAX_MAIN_FRAMES) {
            reset();
            return false;
        }
        frames++;
        return true;
    }

    void reset() {
        grace.reset();
        frames = 0;
    }

    /** Dirty sections can still draw their previous uploaded layer: never duplicate it. */
    static boolean needsFallback(boolean present, boolean dirty, boolean uncompiled, boolean layerUploaded) {
        return !present || !layerUploaded && (dirty || uncompiled);
    }

    /** A clean UNCOMPILED section is merely queued; a clean EMPTY section is legitimately air. */
    static boolean isReady(boolean present, boolean dirty, boolean uncompiled) {
        return present && !dirty && !uncompiled;
    }
}
