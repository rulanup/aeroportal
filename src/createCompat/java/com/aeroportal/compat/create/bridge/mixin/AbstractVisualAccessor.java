package com.aeroportal.compat.create.bridge.mixin;

import dev.engine_room.flywheel.api.instance.InstancerProvider;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.gen.Invoker;

/** Optional access to the visual's backend-aware model instancer provider. */
@Pseudo
@Mixin(targets = "dev.engine_room.flywheel.lib.visual.AbstractVisual", remap = false)
public interface AbstractVisualAccessor {

    @Invoker(value = "instancerProvider", remap = false)
    InstancerProvider aeroportal$getInstancerProvider();
}
