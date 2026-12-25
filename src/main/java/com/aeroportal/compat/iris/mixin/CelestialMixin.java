package com.aeroportal.compat.iris.mixin;

import com.aeroportal.compat.iris.IrisPortal;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

@Pseudo
@Mixin(targets = {"net.irisshaders.iris.uniforms.CelestialUniforms", "net.irisshaders.iris.shadows.ShadowRenderer"}, remap = false)
abstract class CelestialMixin {
    @ModifyReturnValue(method = "getSkyAngle", at = @At("RETURN"))
    private static float aeroportal$skyAngle(float value) {
        return IrisPortal.celestialSkyAngle(value);
    }
}
