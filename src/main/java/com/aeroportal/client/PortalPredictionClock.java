package com.aeroportal.client;

import com.aeroportal.teleport.PortalPoseHistory;

/** The most recent time sync belongs to its ClientLevel. No connections or worlds are retained. */
public interface PortalPredictionClock {
    double aeroportal$clockLead(double visualTick);

    /**
     * After the client stalls, vanilla may advance several simulation ticks immediately after
     * processing a server time sync. Bound the local estimate by elapsed time since receipt.
     * Apply the same offset to both ends of a static sweep. Never advance a delayed sample.
     */
    static double lead(double visualTick, long serverTick, long elapsedNanos, long nanosPerTick) {
        if (serverTick == Long.MIN_VALUE || elapsedNanos < 0 || nanosPerTick <= 0
                || !Double.isFinite(visualTick) || visualTick - serverTick > PortalPoseHistory.MAX_AGE_TICKS) return 0;
        double elapsedTicks = (double) elapsedNanos / nanosPerTick;
        if (elapsedTicks >= PortalPoseHistory.MAX_AGE_TICKS) return 0;
        return Math.max(0, visualTick - (serverTick + elapsedTicks));
    }
}
