package com.aeroportal.compat.create.bridge.mixin;

import com.aeroportal.compat.create.bridge.CreateRailPortals;
import com.aeroportal.compat.create.bridge.PortalMouthTracks;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.simibubi.create.content.trains.graph.TrackGraph;
import com.simibubi.create.content.trains.graph.TrackNodeLocation;
import com.simibubi.create.content.trains.graph.TrackNodeLocation.DiscoveredLocation;
import com.simibubi.create.content.trains.track.ITrackBlock;
import java.util.Collection;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets = "com.simibubi.create.content.trains.track.TrackPropagator")
abstract class TrackPropagatorPortalMixin {
    // During the second portal binding, onRailRemoved immediately re-propagates adjacent
    // rails. Both faces of the aperture block now belong to separate portal edges. Create
    // requires at least one linear seed, so skip this block before it touches either graph.
    @Inject(method = "onRailAdded", at = @At("HEAD"), cancellable = true, remap = false)
    private static void aeroportal$skipIsolatedInterior(LevelAccessor level, BlockPos pos, BlockState state,
                                                         CallbackInfoReturnable<TrackGraph> cir) {
        if (PortalMouthTracks.isIsolatedInterior(level, pos, state)) {
            cir.setReturnValue(null);
        }
    }

    @WrapOperation(method = "onRailRemoved", remap = false, at = @At(value = "INVOKE",
            target = "Lcom/simibubi/create/content/trains/track/ITrackBlock;getConnected(Lnet/minecraft/world/level/BlockGetter;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;ZLcom/simibubi/create/content/trains/graph/TrackNodeLocation;)Ljava/util/Collection;"))
    private static Collection<DiscoveredLocation> aeroportal$oldCrossDimensionalConnections(
            ITrackBlock track, BlockGetter level, BlockPos pos, BlockState state, boolean linear,
            TrackNodeLocation from, Operation<Collection<DiscoveredLocation>> original) {
        Collection<DiscoveredLocation> oldConnections = level instanceof LevelAccessor accessor
                ? CreateRailPortals.oldConnections(accessor, pos) : null;
        return oldConnections != null ? oldConnections : original.call(track, level, pos, state, linear, from);
    }
}
