package com.aeroportal.compat.create.bridge.mixin;

import com.aeroportal.compat.create.bridge.LiftFloors;
import com.aeroportal.compat.create.bridge.LiftHost;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.simibubi.create.content.contraptions.AbstractContraptionEntity;
import com.simibubi.create.content.contraptions.elevator.ElevatorContraption;
import com.simibubi.create.content.contraptions.pulley.PulleyBlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets = "com.simibubi.create.content.contraptions.elevator.ElevatorPulleyBlockEntity", remap = false)
abstract class ElevatorPulleyPortalMixin {
    @Shadow private boolean arrived;
    @Shadow private int getTargetOffset() { throw new AssertionError(); }

    @Inject(method = "getMovementSpeed", at = @At("RETURN"))
    private void aeroportal$exactArrival(CallbackInfoReturnable<Float> cir) {
        var pulley = (PulleyBlockEntity) (Object) this;
        // Native Create starts easing the car independently within half a block.
        // A portal ride already places the deck and its riders from the same offset.
        if (LiftHost.of(pulley).controlsElevator()) arrived = Math.abs(getTargetOffset() - pulley.offset) < 1e-5;
    }

    @WrapOperation(method = {"tick", "lazyTick"}, at = @At(value = "INVOKE",
            target = "Lcom/simibubi/create/content/contraptions/AbstractContraptionEntity;getY()D"))
    private double aeroportal$logicalHeight(AbstractContraptionEntity entity, Operation<Double> original) {
        var drive = LiftHost.of((PulleyBlockEntity) (Object) this);
        return original.call(entity) - (drive.remote() ? drive.shaft().rise() : 0);
    }

    @Inject(method = "triggerContact", at = @At("HEAD"), cancellable = true)
    private void aeroportal$signal(ElevatorContraption cab, int target, CallbackInfo ci) {
        if (LiftFloors.signal(cab, target + cab.getContactYOffset())) ci.cancel();
    }
}
