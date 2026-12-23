package com.aeroportal.compat.sodium;

import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.world.phys.Vec3;

/** Client boundary with no Sodium types in signatures. Null selects the original vanilla path. */
public interface SodiumView extends AutoCloseable {
    static SodiumView open(Frustum frustum, Vec3 eye) {
        return SodiumCompat.supported() ? SodiumPortalPass.open(frustum, eye) : null;
    }

    static void release() {
        if (SodiumCompat.supported()) SodiumPortalPass.release();
    }

    boolean missingSections();
    boolean built(int cx, int sy, int cz);

    default boolean covers(int cx, int cz, int minY, int maxY) {
        for (int sy = minY >> 4; sy <= (maxY - 1) >> 4; sy++) {
            if (!built(cx, sy, cz)) return false;
        }
        return true;
    }

    @Override void close();
}
