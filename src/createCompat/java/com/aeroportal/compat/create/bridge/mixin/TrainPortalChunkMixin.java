package com.aeroportal.compat.create.bridge.mixin;

import com.aeroportal.compat.create.bridge.CreateRailPortals;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.simibubi.create.content.trains.entity.Train;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

@Pseudo
@Mixin(targets = "com.simibubi.create.content.trains.entity.Train")
abstract class TrainPortalChunkMixin {
    // Use Create's existing zero-travel branch. Keep running its entity management and sync.
    @WrapOperation(method = "tick", remap = false, at = @At(value = "FIELD",
            target = "Lcom/simibubi/create/content/trains/entity/Train;carriageWaitingForChunks:I"))
    private int aeroportal$waitForExit(Train train, Operation<Integer> original,
                                       @Local(argsOnly = true) Level level) {
        int waiting = original.call(train);
        boolean portalWait = CreateRailPortals.INSTANCE.waitForPortal(train, level);
        return waiting == -1 && portalWait ? 0 : waiting;
    }
}
