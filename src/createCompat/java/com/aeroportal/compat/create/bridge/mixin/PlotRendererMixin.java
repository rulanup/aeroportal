package com.aeroportal.compat.create.bridge.mixin;

import com.aeroportal.client.PlotMachines;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Flywheel does not own the detached block entities in the portal snapshot. */
@Mixin(targets = {
        "com.simibubi.create.content.kinetics.base.KineticBlockEntityRenderer",
        "com.simibubi.create.content.kinetics.simpleRelays.BracketedKineticBlockEntityRenderer",
        "com.simibubi.create.content.kinetics.mechanicalArm.ArmRenderer"
}, remap = false)
abstract class PlotRendererMixin {
    @ModifyExpressionValue(method = "renderSafe", at = @At(value = "INVOKE",
            target = "Ldev/engine_room/flywheel/api/visualization/VisualizationManager;supportsVisualization(Lnet/minecraft/world/level/LevelAccessor;)Z"))
    private boolean aeroportal$useNativeRenderer(boolean supported) {
        return supported && !PlotMachines.renderingMirror();
    }
}
