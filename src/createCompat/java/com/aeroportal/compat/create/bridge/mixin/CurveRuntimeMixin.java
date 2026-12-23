package com.aeroportal.compat.create.bridge.mixin;

import com.aeroportal.compat.create.bridge.CurveHandle;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "com.simibubi.create.content.trains.track.BezierConnection$Runtime", remap = false)
abstract class CurveRuntimeMixin {
    @Shadow private double handleLength;

    @WrapOperation(method = "<init>", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/phys/Vec3;normalize()Lnet/minecraft/world/phys/Vec3;"))
    private Vec3 aeroportal$keepOffset(Vec3 axis, Operation<Vec3> original) {
        return axis instanceof CurveHandle ? axis : original.call(axis);
    }

    @Inject(method = "determineHandles", at = @At("HEAD"), cancellable = true)
    private void aeroportal$exact(Vec3 p, Vec3 q, Vec3 start, Vec3 end, CallbackInfo ci) {
        if (start instanceof CurveHandle && end instanceof CurveHandle) {
            handleLength = 1;
            ci.cancel();
        }
    }
}
