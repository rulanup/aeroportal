package com.aeroportal.compat.create.bridge.mixin;

import com.aeroportal.compat.create.bridge.LiftFloors;
import com.simibubi.create.content.contraptions.ControlledContraptionEntity;
import com.simibubi.create.content.contraptions.elevator.ElevatorContraption;
import com.simibubi.create.content.contraptions.elevator.ElevatorTargetFloorPacket;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "com.simibubi.create.content.contraptions.elevator.ElevatorTargetFloorPacket", remap = false)
abstract class ElevatorSelectionPortalMixin {
    @Inject(method = "handle", at = @At("HEAD"), cancellable = true)
    private void aeroportal$select(ServerPlayer player, CallbackInfo ci) {
        var packet = (ElevatorTargetFloorPacket) (Object) this;
        var level = player.serverLevel();
        if (level.getEntity(packet.entityId()) instanceof ControlledContraptionEntity car
                && car.distanceToSqr(player) <= 2500 && car.getContraption() instanceof ElevatorContraption cab
                && LiftFloors.select(cab, packet.targetY())) ci.cancel();
    }
}
