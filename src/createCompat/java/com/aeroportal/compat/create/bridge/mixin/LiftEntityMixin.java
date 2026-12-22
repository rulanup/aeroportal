package com.aeroportal.compat.create.bridge.mixin;

import com.aeroportal.compat.create.bridge.LiftAngles;
import com.aeroportal.compat.create.bridge.LiftDrive;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.simibubi.create.content.contraptions.ControlledContraptionEntity;
import com.simibubi.create.content.contraptions.IControlContraption;
import com.simibubi.create.content.contraptions.elevator.ElevatorContraption;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets = "com.simibubi.create.content.contraptions.ControlledContraptionEntity", remap = false)
abstract class LiftEntityMixin implements LiftAngles {
    @Shadow protected BlockPos controllerPos;
    @Shadow protected float prevAngle;
    @Shadow protected float angleDelta;

    @Override
    public BlockPos aeroportal$controller() {
        return controllerPos;
    }

    @Override
    public void aeroportal$snapAngle(float angle) {
        prevAngle = angle;
        angleDelta = 0;
    }

    @WrapOperation(method = "tickContraption", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;isLoaded(Lnet/minecraft/core/BlockPos;)Z"))
    private boolean aeroportal$motorLoaded(Level level, BlockPos pos, Operation<Boolean> original) {
        var car = (ControlledContraptionEntity) (Object) this;
        if (car.getContraption() instanceof ElevatorContraption && LiftDrive.foreign(car)) {
            // The source pulley owns reattachment. Never attach to a lookalike at
            // the same coordinates in the destination or discard a remote car.
            if (!level.isClientSide()) LiftDrive.waitForMotor(car, pos);
            return false;
        }
        return original.call(level, pos);
    }

    @Inject(method = "getController", at = @At("HEAD"), cancellable = true)
    private void aeroportal$motor(CallbackInfoReturnable<IControlContraption> cir) {
        var car = (ControlledContraptionEntity) (Object) this;
        if (car.getContraption() instanceof ElevatorContraption && LiftDrive.foreign(car)) {
            cir.setReturnValue(LiftDrive.controller(car, controllerPos));
        }
    }

    @Inject(method = "writeAdditional", at = @At("RETURN"))
    private void aeroportal$write(CompoundTag tag, HolderLookup.Provider registries, boolean spawn, CallbackInfo ci) {
        var car = (ControlledContraptionEntity) (Object) this;
        if (spawn && car.getContraption() instanceof ElevatorContraption) LiftDrive.writeSpawn(car, tag);
    }

    @Inject(method = "readAdditional", at = @At("RETURN"))
    private void aeroportal$read(CompoundTag tag, boolean spawn, CallbackInfo ci) {
        var car = (ControlledContraptionEntity) (Object) this;
        if (spawn && car.getContraption() instanceof ElevatorContraption) LiftDrive.readSpawn(car, tag);
    }
}
