package com.aeroportal.compat.sodium;

/** Lightweight flag shared with the client. Resolving this class must never load Sodium. */
public final class SodiumCompat {
    private static SodiumVersion selected = SodiumVersion.ABSENT;

    private SodiumCompat() {}

    static void select(SodiumVersion version) {
        selected = version;
    }

    public static boolean installed() {
        return selected != SodiumVersion.ABSENT;
    }

    public static boolean supported() {
        return selected.supported();
    }

    static boolean modern() {
        return selected == SodiumVersion.MODERN;
    }
}
