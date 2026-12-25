package com.aeroportal.compat.iris.mixin;

import com.aeroportal.compat.iris.PortalClip;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.llamalad7.mixinextras.sugar.Local;
import java.util.Map;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

@Pseudo
@Mixin(targets = "net.irisshaders.iris.pipeline.transform.TransformPatcher", remap = false)
abstract class ClipShaderMixin {
    @ModifyReturnValue(method = {"patchVanilla", "patchSodium"}, at = @At("RETURN"))
    private static Map<?, String> aeroportal$exitPlane(Map<?, String> stages,
            @Local(argsOnly = true, ordinal = 0) String name) {
        return PortalClip.patchCopy(stages, name);
    }
}
