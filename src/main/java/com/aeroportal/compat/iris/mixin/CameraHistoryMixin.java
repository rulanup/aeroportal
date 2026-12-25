package com.aeroportal.compat.iris.mixin;

import com.aeroportal.compat.iris.IrisPipelines;
import org.joml.Vector3d;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "net.irisshaders.iris.uniforms.CameraUniforms$CameraPositionTracker", remap = false)
abstract class CameraHistoryMixin {
    @Shadow private Vector3d currentCameraPosition;
    @Shadow private Vector3d previousCameraPosition;
    @Shadow private Vector3d currentCameraPositionUnshifted;
    @Shadow private Vector3d previousCameraPositionUnshifted;

    @Inject(method = "update", at = @At("RETURN"))
    private void aeroportal$resetPortalVelocity(CallbackInfo ci) {
        if (!IrisPipelines.resetHistory()) return;
        previousCameraPosition = new Vector3d(currentCameraPosition);
        previousCameraPositionUnshifted = new Vector3d(currentCameraPositionUnshifted);
    }
}
