package com.aeroportal.compat.iris.mixin;

import com.aeroportal.compat.iris.PortalClip;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "net.irisshaders.iris.pipeline.programs.SodiumShader", remap = false)
abstract class ChunkClipMixin {
    @Inject(method = "setupState", at = @At("RETURN"))
    private void aeroportal$updateClip(CallbackInfo ci) { PortalClip.apply(); }
}
