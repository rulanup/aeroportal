package com.aeroportal.compat.iris.mixin;

import com.aeroportal.compat.iris.IrisPipelines;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** A cleared color history must also start eye brightness and wetness at this eye. */
@Pseudo
@Mixin(targets = "net.irisshaders.iris.uniforms.transforms.SmoothedFloat", remap = false)
abstract class BrightnessHistoryMixin {
    @Shadow private boolean hasInitialValue;

    @Inject(method = "update", at = @At("HEAD"))
    private void aeroportal$resetSmoothing(CallbackInfo ci) {
        if (IrisPipelines.resetHistory()) hasInitialValue = false;
    }
}
