package com.aeroportal.compat.create.bridge.mixin;

import com.aeroportal.compat.create.bridge.LiftFloors;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.simibubi.create.content.contraptions.elevator.ElevatorColumn;
import com.simibubi.create.content.contraptions.elevator.ElevatorContraption;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelAccessor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "com.simibubi.create.content.contraptions.elevator.ElevatorContraption", remap = false)
abstract class ElevatorCabPortalMixin {
    @WrapOperation(method = {"tickStorage", "getCurrentTargetY"}, at = @At(value = "INVOKE",
            target = "Lcom/simibubi/create/content/contraptions/elevator/ElevatorColumn;get(Lnet/minecraft/world/level/LevelAccessor;Lcom/simibubi/create/content/contraptions/elevator/ElevatorColumn$ColumnCoords;)Lcom/simibubi/create/content/contraptions/elevator/ElevatorColumn;"))
    private ElevatorColumn aeroportal$controller(LevelAccessor world, ElevatorColumn.ColumnCoords coords,
                                                  Operation<ElevatorColumn> original) {
        var column = world instanceof net.minecraft.server.level.ServerLevel
                ? LiftFloors.controller((ElevatorContraption) (Object) this) : null;
        return column == null ? original.call(world, coords) : column;
    }

    @Inject(method = "broadcastFloorData", at = @At("HEAD"), cancellable = true)
    private void aeroportal$indicators(Level world, BlockPos contact, CallbackInfo ci) {
        if (!world.isClientSide() && LiftFloors.broadcast((ElevatorContraption) (Object) this, world, contact)) {
            ci.cancel();
        }
    }
}
