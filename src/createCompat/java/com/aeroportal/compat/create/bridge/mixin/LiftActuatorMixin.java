package com.aeroportal.compat.create.bridge.mixin;

import com.aeroportal.compat.create.bridge.LiftHost;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.simibubi.create.content.contraptions.piston.LinearActuatorBlockEntity;
import com.simibubi.create.content.contraptions.pulley.PulleyBlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "com.simibubi.create.content.contraptions.piston.LinearActuatorBlockEntity", remap = false)
abstract class LiftActuatorMixin {
    @Shadow protected boolean waitingForSpeedChange;

    @WrapOperation(method = "tick", at = @At(value = "INVOKE",
            target = "Lcom/simibubi/create/content/contraptions/piston/LinearActuatorBlockEntity;getMovementSpeed()F"))
    private float aeroportal$step(LinearActuatorBlockEntity actuator, Operation<Float> original) {
        float speed = original.call(actuator);
        return actuator instanceof PulleyBlockEntity pulley ? LiftHost.of(pulley).plan(pulley, speed) : speed;
    }

    @WrapOperation(method = "tick", at = @At(value = "INVOKE",
            target = "Lcom/simibubi/create/content/contraptions/piston/LinearActuatorBlockEntity;moveAndCollideContraption()Z"))
    private boolean aeroportal$move(LinearActuatorBlockEntity actuator, Operation<Boolean> original) {
        if (actuator instanceof PulleyBlockEntity pulley && LiftHost.of(pulley).handlesMovement()) return false;
        return original.call(actuator);
    }

    @Inject(method = "tryDisassemble", at = @At("HEAD"), cancellable = true)
    private void aeroportal$holdAcrossDoor(CallbackInfo ci) {
        if ((Object) this instanceof PulleyBlockEntity pulley && LiftHost.of(pulley).remote()
                && !pulley.isRemoved()) {
            // A normal placement here would write the rope through the original shaft.
            waitingForSpeedChange = true;
            if (pulley.movedContraption != null) {
                pulley.movedContraption.setContraptionMotion(net.minecraft.world.phys.Vec3.ZERO);
            }
            ci.cancel();
        }
    }
}
