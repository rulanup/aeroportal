package com.aeroportal.compat.create.bridge.mixin;

import com.simibubi.create.content.kinetics.mechanicalArm.ArmAngleTarget;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value = ArmAngleTarget.class, remap = false)
public interface PlotAnglesAccessor {
    @Accessor("baseAngle") float aeroportal$base();
    @Accessor("lowerArmAngle") float aeroportal$lower();
    @Accessor("upperArmAngle") float aeroportal$upper();
    @Accessor("headAngle") float aeroportal$head();
}
