package com.aeroportal.compat.create.bridge.mixin;

import com.aeroportal.compat.create.bridge.LiftFloors;
import com.simibubi.create.content.contraptions.elevator.ElevatorColumn;
import java.util.List;
import net.createmod.catnip.data.Couple;
import net.createmod.catnip.data.IntAttached;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets = "com.simibubi.create.content.contraptions.elevator.ElevatorColumn", remap = false)
abstract class ElevatorColumnPortalMixin {
    @Inject(method = "compileNamesList", at = @At("HEAD"), cancellable = true)
    private void aeroportal$floors(CallbackInfoReturnable<List<IntAttached<Couple<String>>>> cir) {
        var floors = LiftFloors.floors((ElevatorColumn) (Object) this);
        if (floors != null) cir.setReturnValue(floors);
    }
}
