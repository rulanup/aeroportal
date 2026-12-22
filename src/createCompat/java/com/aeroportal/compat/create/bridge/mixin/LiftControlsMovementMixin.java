package com.aeroportal.compat.create.bridge.mixin;

import com.aeroportal.compat.create.bridge.LiftDrive;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.simibubi.create.content.contraptions.AbstractContraptionEntity;
import com.simibubi.create.content.contraptions.ControlledContraptionEntity;
import com.simibubi.create.content.contraptions.actors.contraptionControls.ContraptionControlsMovement.ElevatorFloorSelection;
import com.simibubi.create.content.contraptions.elevator.ElevatorContraption;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

@Pseudo
@Mixin(targets = "com.simibubi.create.content.contraptions.actors.contraptionControls.ContraptionControlsMovement", remap = false)
abstract class LiftControlsMovementMixin {
    // Both floor packets can arrive before Create allocates the display on a fresh
    // client entity. Seed the new display once; never undo subsequent scroll input.
    @WrapOperation(method = "tick", at = @At(value = "INVOKE",
            target = "Lcom/simibubi/create/content/contraptions/actors/contraptionControls/ContraptionControlsMovement;tickFloorSelection(Lcom/simibubi/create/content/contraptions/actors/contraptionControls/ContraptionControlsMovement$ElevatorFloorSelection;Lcom/simibubi/create/content/contraptions/elevator/ElevatorContraption;)V"))
    private void aeroportal$initialFloor(ElevatorFloorSelection selection, ElevatorContraption cab,
                                         Operation<Void> original) {
        if (selection.currentShortName.isEmpty() && cab.entity instanceof ControlledContraptionEntity car
                && LiftDrive.active(car)) {
            for (int i = 0; i < cab.namesList.size(); i++) {
                if (cab.namesList.get(i).getFirst() == cab.clientYTarget) {
                    selection.currentIndex = i;
                    break;
                }
            }
        }
        original.call(selection, cab);
    }

    @WrapOperation(method = "tick", at = @At(value = "INVOKE",
            target = "Lcom/simibubi/create/content/contraptions/AbstractContraptionEntity;getY()D"))
    private double aeroportal$indicator(AbstractContraptionEntity entity, Operation<Double> original) {
        return original.call(entity) - (entity instanceof ControlledContraptionEntity car ? LiftDrive.rise(car) : 0);
    }
}
