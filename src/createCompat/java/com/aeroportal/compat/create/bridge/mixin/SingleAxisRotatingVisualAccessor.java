package com.aeroportal.compat.create.bridge.mixin;

import com.simibubi.create.content.kinetics.base.RotatingInstance;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Optional access to the one rotating Flywheel instance owned by Create's shaft visual. */
@Pseudo
@Mixin(targets = "com.simibubi.create.content.kinetics.base.SingleAxisRotatingVisual", remap = false)
public interface SingleAxisRotatingVisualAccessor {

    @Accessor(value = "rotatingModel", remap = false)
    RotatingInstance aeroportal$getRotatingModel();

}
