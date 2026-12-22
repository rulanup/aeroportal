package com.aeroportal.compat.create.bridge.mixin;

import com.aeroportal.compat.create.bridge.LiftFloors;
import com.simibubi.create.content.contraptions.elevator.ElevatorColumn;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "com.simibubi.create.content.contraptions.elevator.ElevatorContactBlock", remap = false)
abstract class ElevatorContactPortalMixin {
    @Inject(method = "callToContactAndUpdate", at = @At("HEAD"), cancellable = true)
    private void aeroportal$checkShaft(ElevatorColumn column, BlockState state, Level level, BlockPos pos,
                                        boolean powered, CallbackInfo ci) {
        if (!level.isClientSide() && !LiftFloors.accepts(column, pos)) ci.cancel();
    }

    @Inject(method = "callToContactAndUpdate", at = @At("RETURN"))
    private void aeroportal$call(ElevatorColumn column, BlockState state, Level level, BlockPos pos,
                                  boolean powered, CallbackInfo ci) {
        if (level instanceof ServerLevel server) LiftFloors.called(server, column, pos);
    }
}
