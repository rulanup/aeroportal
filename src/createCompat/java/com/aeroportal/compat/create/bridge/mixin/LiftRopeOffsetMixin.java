package com.aeroportal.compat.create.bridge.mixin;

import com.aeroportal.compat.create.bridge.LiftHost;
import com.simibubi.create.content.contraptions.pulley.PulleyBlockEntity;
import net.minecraft.util.Mth;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets = "com.simibubi.create.content.contraptions.pulley.PulleyRenderer", remap = false)
abstract class LiftRopeOffsetMixin {
    @Inject(method = "getBlockEntityOffset", at = @At("HEAD"), cancellable = true)
    private static void aeroportal$logicalLength(float partial, PulleyBlockEntity pulley,
                                                  CallbackInfoReturnable<Float> cir) {
        var lift = LiftHost.of(pulley);
        var car = pulley.getAttachedContraption();
        if (lift.path() != null && lift.path().crossDimension()
                && (car == null || !lift.shaft().dimension().equals(lift.path().sourceDimension()))) {
            // The other shaft does not occupy the projected coordinates in this level.
            cir.setReturnValue((float) lift.path().firstDimensionCut());
        } else if (lift.remote() && car != null) {
            double y = Mth.lerp(partial, car.yOld, car.getY());
            cir.setReturnValue((float) (lift.shaft().top().getY() - 1 - y));
        }
    }
}
