package com.aeroportal.compat.create.bridge.mixin;

import com.aeroportal.compat.create.bridge.LiftHost;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.simibubi.create.content.contraptions.pulley.PulleyBlockEntity;
import com.simibubi.create.content.kinetics.base.KineticBlockEntity;
import dev.engine_room.flywheel.api.visualization.VisualizationContext;
import dev.engine_room.flywheel.lib.instance.TransformedInstance;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "com.simibubi.create.content.contraptions.pulley.AbstractPulleyVisual", remap = false)
abstract class LiftRopeVisualMixin {
    @Unique private PulleyBlockEntity aeroportal$pulley;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void aeroportal$remember(VisualizationContext ctx, KineticBlockEntity be, float pt, CallbackInfo ci) {
        if (be instanceof PulleyBlockEntity pulley) aeroportal$pulley = pulley;
    }

    @WrapOperation(method = "animate", at = @At(value = "INVOKE",
            target = "Ldev/engine_room/flywheel/lib/instance/TransformedInstance;translate(FFF)Ldev/engine_room/flywheel/lib/instance/TransformedInstance;"))
    private TransformedInstance aeroportal$segment(TransformedInstance part, float x, float y, float z,
                                                  Operation<TransformedInstance> original) {
        if (aeroportal$pulley != null) {
            var path = LiftHost.of(aeroportal$pulley).path();
            if (path != null && path.remote(-y - 1)) {
                var delta = path.segment(-y).top().subtract(path.motor());
                return original.call(part, x + delta.getX(), y + delta.getY(), z + delta.getZ());
            }
        }
        return original.call(part, x, y, z);
    }
}
