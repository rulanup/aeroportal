package com.aeroportal.client;

import com.aeroportal.portal.FrameSpace;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalGeometry;
import java.util.UUID;
import org.joml.Vector3d;
import org.joml.Vector3fc;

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
    private MovingExit movingExit;

    /**
     * The confirmed side comes from the physical sweep. Sable's interpolated deck may still
     * place the exit in front of the eye. In that narrow interval the bidirectional aperture
     * would composite the source over the entire destination, even though the terrain is ready.
     */
    record MovingExit(UUID pair, PortalEndpoint endpoint, double sign) {
        boolean occludes(UUID candidatePair, PortalEndpoint candidate, PortalGeometry rendered,
                         Vector3d eye, Vector3fc look) {
            if (!pair.equals(candidatePair) || !endpoint.equals(candidate)) return false;
            var local = rendered.toLocal(eye);
            if (sign * local.z >= 0 || !rendered.containsLocal(local.x, local.y)) return false;
            return sign * rendered.normal().dot(look.x(), look.y(), look.z()) > 0;
        }
    }

    public void begin(Object world, long gameTime, long nanoTime) {
        this.world = world;
        this.startedTick = gameTime;
        this.startedNanos = nanoTime;
        clearExit();
    }

    void recordExit(UUID pair, PortalEndpoint endpoint, double sign) {
        movingExit = endpoint.space() instanceof FrameSpace.SubLevel ? new MovingExit(pair, endpoint, sign) : null;
    }

    MovingExit movingExit(Object level, long gameTime, long nanoTime) {
        return movingExit != null && isActive(level, gameTime, nanoTime) ? movingExit : null;
    }

    void clearExit() {
        movingExit = null;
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
        clearExit();
    }
}
