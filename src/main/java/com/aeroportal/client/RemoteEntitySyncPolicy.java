package com.aeroportal.client;

/** Pure client-side clock and interpolation policy for remote entity snapshots. */
public final class RemoteEntitySyncPolicy {
    private RemoteEntitySyncPolicy() {
    }

    /** A paused single-player client must not age snapshots while its integrated server is frozen. */
    public static long advanceTick(long currentTick, boolean paused) {
        return paused ? currentTick : currentTick + 1L;
    }

    public static boolean isStale(long lastUpdateTick, long nowTick, int timeoutTicks) {
        return nowTick - lastUpdateTick > (long) timeoutTicks;
    }

    /** Elapsed client ticks between snapshots, clamped to the protocol's two-tick update cadence. */
    public static int interpolationSteps(long nowTick, long previousSnapshotTick) {
        long elapsed = nowTick - previousSnapshotTick;
        if (elapsed <= 1L) {
            return 1;
        }
        return 2;
    }

    /** Move one evenly-sized step toward a target, taking the shortest route for angles. */
    public static float advanceAngle(float current, float target, int remainingSteps) {
        if (remainingSteps <= 1) {
            return current + wrapDegrees(target - current);
        }
        return current + wrapDegrees(target - current) / remainingSteps;
    }

    /** Pitch is bounded, not circular: advance it linearly rather than wrapping at 360 degrees. */
    public static float advanceLinearAngle(float current, float target, int remainingSteps) {
        if (remainingSteps <= 1) {
            return target;
        }
        return current + (target - current) / remainingSteps;
    }

    public static double advanceValue(double current, double target, int remainingSteps) {
        if (remainingSteps <= 1) {
            return target;
        }
        return current + (target - current) / remainingSteps;
    }

    /** Interpolate angular values along the shortest arc; endpoints may be unwrapped for smooth rendering. */
    public static float lerpAngle(float from, float to, float partialTick) {
        return from + wrapDegrees(to - from) * partialTick;
    }

    private static float wrapDegrees(float degrees) {
        float wrapped = degrees % 360.0F;
        if (wrapped >= 180.0F) {
            wrapped -= 360.0F;
        }
        if (wrapped < -180.0F) {
            wrapped += 360.0F;
        }
        return wrapped;
    }
}
