package com.aeroportal.compat.create.bridge;

import net.minecraft.world.phys.Vec3;

/** Exact control-point offset, not a unit tangent. Native curves use two equal-length handles. */
public final class CurveHandle extends Vec3 {
    public CurveHandle(Vec3 delta) {
        super(delta.x, delta.y, delta.z);
    }
}
