package com.aeroportal.compat.iris.mixin;

import com.aeroportal.compat.iris.IrisPortal;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import org.joml.Vector2i;
import org.joml.Vector3d;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

@Pseudo
@Mixin(targets = "net.irisshaders.iris.uniforms.CommonUniforms", remap = false)
abstract class CommonUniformsMixin {
    @ModifyReturnValue(method = "getRainStrength", at = @At("RETURN"))
    private static float aeroportal$rain(float value) {
        var state = IrisPortal.remote();
        return state == null ? value : state.rainLevel();
    }

    @ModifyReturnValue(method = "getEyeBrightness", at = @At("RETURN"))
    private static Vector2i aeroportal$brightness(Vector2i value) { return IrisPortal.brightness(value); }

    @ModifyReturnValue(method = "getSkyColor", at = @At("RETURN"))
    private static Vector3d aeroportal$sky(Vector3d value) { return IrisPortal.sky(value); }
}
