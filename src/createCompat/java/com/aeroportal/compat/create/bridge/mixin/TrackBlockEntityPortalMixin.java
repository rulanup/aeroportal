package com.aeroportal.compat.create.bridge.mixin;

import com.aeroportal.compat.create.bridge.CreateRailPortals;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.simibubi.create.content.trains.track.TrackBlockEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

@Pseudo
@Mixin(targets = "com.simibubi.create.content.trains.track.TrackBlockEntity")
abstract class TrackBlockEntityPortalMixin {
    @WrapOperation(method = "remove", remap = false, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerLevel;destroyBlock(Lnet/minecraft/core/BlockPos;Z)Z"))
    private boolean aeroportal$preserveOwnedPeer(ServerLevel level, BlockPos pos, boolean drop,
                                                 Operation<Boolean> original) {
        TrackBlockEntity track = (TrackBlockEntity) (Object) this;
        if (!CreateRailPortals.isManaged(track)) {
            return original.call(level, pos, drop);
        }
        CreateRailPortals.INSTANCE.onRailRemoved(track);
        return false;
    }
}
