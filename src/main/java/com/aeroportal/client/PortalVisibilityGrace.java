package com.aeroportal.client;

/**
 * Short visibility grace after a predicted same-level crossing. The old graph is
 * temporarily bypassed, never kept indefinitely when ticks stall or worlds change.
 * All calls are made on the client thread; clocks are supplied by the caller.
 */
public final class PortalVisibilityGrace {
    public static final PortalVisibilityGrace GLOBAL = new PortalVisibilityGrace();
    private static final long DURATION_TICKS = 2L;
    private static final long DURATION_NANOS = 150_000_000L;

    /** Per-graph decisions keep recursive portal passes from consuming main-view recovery. */
    public enum Update { PORTAL, GRACE, RESTORE, VANILLA }

    public static final class GraphState {
        private boolean deferred;

        public boolean onInvalidation(boolean portalPass, boolean grace) {
            if (portalPass) {
                return true;
            }
            if (grace) {
                deferred = true;
            }
            return grace;
        }

        public Update onUpdate(boolean portalPass, boolean grace) {
            if (portalPass) {
                return Update.PORTAL;
            }
            if (grace) {
                deferred = true;
                return Update.GRACE;
            }
            if (deferred) {
                deferred = false;
                return Update.RESTORE;
            }
            return Update.VANILLA;
        }
    }

    private Object world;
    private long startedTick;
    private long startedNanos;

    public void begin(Object world, long gameTime, long nanoTime) {
        this.world = world;
        this.startedTick = gameTime;
        this.startedNanos = nanoTime;
    }

    public boolean isActive(Object world, long gameTime, long nanoTime) {
        long ticks = gameTime - startedTick;
        long nanos = nanoTime - startedNanos;
        if (this.world == null || this.world != world || ticks < 0L || ticks >= DURATION_TICKS
                || nanos < 0L || nanos >= DURATION_NANOS) {
            reset();
            return false;
        }
        return true;
    }

    public void reset() {
        world = null;
    }
}
