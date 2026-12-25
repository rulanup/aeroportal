package com.aeroportal.compat.iris.mixin;

import com.aeroportal.compat.iris.IrisPortal;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "net.irisshaders.iris.pipeline.PipelineManager", remap = false)
abstract class PipelineLifecycleMixin {
    @Inject(method = "destroyPipeline", at = @At("HEAD"))
    private void aeroportal$beforeDestroy(CallbackInfo ci) { IrisPortal.release(); }
}
