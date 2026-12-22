package com.aeroportal.compat.create.bridge.mixin;

import com.aeroportal.compat.create.bridge.LiftDrive;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.vertex.PoseStack;
import com.simibubi.create.content.contraptions.ControlledContraptionEntity;
import com.simibubi.create.content.contraptions.behaviour.MovementContext;
import com.simibubi.create.content.contraptions.render.ContraptionMatrices;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

@Pseudo
@Mixin(targets = "com.simibubi.create.content.contraptions.actors.contraptionControls.ContraptionControlsRenderer", remap = false)
abstract class LiftControlsRendererMixin {
    // Native elevators translate only. After a turn the screen, button and digits
    // need the same model rotation as the blocks and the interaction ray.
    @WrapOperation(method = "renderInContraption", at = @At(value = "INVOKE",
            target = "Lcom/simibubi/create/content/contraptions/render/ContraptionMatrices;getViewProjection()Lcom/mojang/blaze3d/vertex/PoseStack;"))
    private static PoseStack aeroportal$panel(ContraptionMatrices matrices, Operation<PoseStack> original,
                                               @Local(argsOnly = true) MovementContext context) {
        if (context.contraption.entity instanceof ControlledContraptionEntity car
                && car.getAngle(1) != 0 && LiftDrive.active(car)) return matrices.getModelViewProjection();
        return original.call(matrices);
    }
}
