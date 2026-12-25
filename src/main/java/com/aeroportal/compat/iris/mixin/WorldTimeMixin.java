package com.aeroportal.compat.iris.mixin;

import com.aeroportal.compat.iris.IrisPortal;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

@Pseudo
@Mixin(targets = "net.irisshaders.iris.uniforms.WorldTimeUniforms", remap = false)
abstract class WorldTimeMixin {
    @ModifyReturnValue(method = "getWorldDayTime", at = @At("RETURN"))
    private static int aeroportal$time(int value) {
        var state = IrisPortal.remote();
        return state == null ? value : Math.floorMod(state.dayTime(), 24000);
    }

    @ModifyReturnValue(method = "getWorldDay", at = @At("RETURN"))
    private static int aeroportal$day(int value) {
        var state = IrisPortal.remote();
        return state == null ? value : (int) Math.floorDiv(state.dayTime(), 24000);
    }
}
