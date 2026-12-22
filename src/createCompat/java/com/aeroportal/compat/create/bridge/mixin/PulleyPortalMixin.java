package com.aeroportal.compat.create.bridge.mixin;

import com.aeroportal.compat.create.bridge.LiftDrive;
import com.aeroportal.compat.create.bridge.LiftHost;
import com.simibubi.create.content.contraptions.pulley.PulleyBlockEntity;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets = "com.simibubi.create.content.contraptions.pulley.PulleyBlockEntity", remap = false)
abstract class PulleyPortalMixin implements LiftHost {
    @Unique private final LiftDrive aeroportal$lift = new LiftDrive();

    @Override
    public LiftDrive aeroportal$drive() {
        return aeroportal$lift;
    }

    @Inject(method = "tick", at = @At("HEAD"))
    private void aeroportal$bind(CallbackInfo ci) {
        aeroportal$lift.begin((PulleyBlockEntity) (Object) this);
    }

    @Inject(method = "tick", at = @At("RETURN"))
    private void aeroportal$send(CallbackInfo ci) {
        aeroportal$lift.finish((PulleyBlockEntity) (Object) this);
    }

    // ElevatorPulleyBlockEntity.getMovementSpeed advances its acceleration on every
    // call. Flywheel may sample this getter several times per frame. Only the tick
    // may integrate speed, or the client will run ahead of the server and drop riders.
    @Inject(method = "getInterpolatedOffset", at = @At("HEAD"), cancellable = true)
    private void aeroportal$sampleOffset(float partial, CallbackInfoReturnable<Float> cir) {
        var pulley = (PulleyBlockEntity) (Object) this;
        if (aeroportal$lift.controlsElevator() && pulley.movedContraption != null) {
            float dy = (float) pulley.movedContraption.getDeltaMovement().y;
            cir.setReturnValue(pulley.offset - (partial - .5f) * dy);
        }
    }

    @Inject(method = "toPosition", at = @At("RETURN"), cancellable = true)
    private void aeroportal$position(float offset, CallbackInfoReturnable<Vec3> cir) {
        if (aeroportal$lift.path() != null && aeroportal$lift.path().remote(offset)) {
            cir.setReturnValue(aeroportal$lift.path().anchor(offset));
        }
    }

    @Inject(method = "getExtensionRange", at = @At("RETURN"), cancellable = true)
    private void aeroportal$range(CallbackInfoReturnable<Integer> cir) {
        var pulley = (PulleyBlockEntity) (Object) this;
        if (aeroportal$lift.path() != null && pulley.getLevel() != null) {
            cir.setReturnValue(aeroportal$lift.range(pulley, cir.getReturnValue()));
        }
    }

    @Inject(method = "shouldCreateRopes", at = @At("HEAD"), cancellable = true)
    private void aeroportal$neverFillSourceShaft(CallbackInfoReturnable<Boolean> cir) {
        if (aeroportal$lift.remote()) cir.setReturnValue(false);
    }

    @Inject(method = "write", at = @At("RETURN"))
    private void aeroportal$save(net.minecraft.nbt.CompoundTag tag, net.minecraft.core.HolderLookup.Provider registries,
                                 boolean client, CallbackInfo ci) {
        aeroportal$lift.write(tag);
    }

    @Inject(method = "read", at = @At("RETURN"))
    private void aeroportal$read(net.minecraft.nbt.CompoundTag tag, net.minecraft.core.HolderLookup.Provider registries,
                                 boolean client, CallbackInfo ci) {
        aeroportal$lift.read(tag);
    }

    @Inject(method = "disassemble", at = @At("RETURN"))
    private void aeroportal$release(CallbackInfo ci) {
        aeroportal$lift.release();
    }
}
