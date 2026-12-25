package com.aeroportal.compat.iris.mixin;

import com.aeroportal.compat.iris.IrisPipelines;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Shader properties can define smooth() independently of Iris's built-in uniforms. */
@Pseudo
@Mixin(targets = "net.irisshaders.iris.parsing.SmoothFloat", remap = false)
abstract class ExpressionHistoryMixin {
    @Shadow private boolean hasInitialValue;

    @Inject(method = "updateAndGet", at = @At("HEAD"))
    private void aeroportal$resetSmoothing(CallbackInfoReturnable<Float> ci) {
        if (IrisPipelines.resetHistory()) hasInitialValue = false;
    }
}
