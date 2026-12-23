package com.aeroportal.compat.create.bridge.mixin;

import com.aeroportal.compat.create.bridge.CreateRailPortals;
import com.aeroportal.compat.create.bridge.CurvePortals;
import com.aeroportal.compat.create.bridge.PortalMouthTracks;
import com.aeroportal.registry.ModBlocks;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.simibubi.create.api.contraption.train.PortalTrackProvider;
import com.simibubi.create.content.trains.graph.TrackNodeLocation;
import com.simibubi.create.content.trains.graph.TrackNodeLocation.DiscoveredLocation;
import com.simibubi.create.content.trains.track.TrackBlock;
import com.simibubi.create.content.trains.track.TrackBlockEntity;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import net.createmod.catnip.math.BlockFace;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import net.minecraft.util.RandomSource;

@Pseudo
@Mixin(targets = "com.simibubi.create.content.trains.track.TrackBlock")
abstract class TrackBlockPortalMixin {
    // A curve can be placed before the door and still be waiting for a ticking chunk
    // when the link index scans Create's graph. Observe the completed native graph too.
    @Inject(method = "tick", at = @At("RETURN"), remap = false)
    private void aeroportal$afterTrackPropagation(BlockState state, ServerLevel level, BlockPos pos,
                                                 RandomSource random, CallbackInfo ci) {
        if (state.getValue(TrackBlock.HAS_BE) && level.getBlockEntity(pos) instanceof TrackBlockEntity track
                && !track.getConnections().isEmpty()) {
            CurvePortals.INSTANCE.observe(track);
        }
    }

    @WrapMethod(method = "getConnected", remap = false)
    private Collection<DiscoveredLocation> aeroportal$isolateInteriorRail(BlockGetter level, BlockPos pos,
            BlockState state, boolean linear, TrackNodeLocation connectedTo,
            Operation<Collection<DiscoveredLocation>> original) {
        List<DiscoveredLocation> blocked = PortalMouthTracks.blockedFaces(level, pos, state, connectedTo);
        if (connectedTo != null && blocked.contains(connectedTo)) {
            return List.of();
        }
        Collection<DiscoveredLocation> discovered = original.call(level, pos, state, linear, connectedTo);
        if (!linear && level instanceof ServerLevel server) {
            CurvePortals.INSTANCE.filter(server, pos, connectedTo, discovered);
        }
        // ITrackBlock only forces a graph node for different dimensions. Preserve both
        // pivots even when two collinear approaches would otherwise be merged.
        if (level instanceof ServerLevel server && state.getValue(TrackBlock.HAS_BE)
                && server.getBlockEntity(pos) instanceof TrackBlockEntity track
                && CreateRailPortals.isManaged(track) && track.boundLocation != null
                && server.dimension().equals(track.boundLocation.getFirst())) {
            for (DiscoveredLocation end : discovered) {
                if (connectedTo == null || CreateRailPortals.INSTANCE.linksPivots(connectedTo, end)) {
                    end.forceNode();
                }
            }
        }
        if (blocked.isEmpty()) {
            return discovered;
        }
        List<DiscoveredLocation> reachable = new ArrayList<>(discovered);
        reachable.removeAll(blocked);
        return reachable;
    }

    @WrapMethod(method = "connectToPortal", remap = false)
    private void aeroportal$connectVirtualMouth(ServerLevel level, BlockPos pos, BlockState state,
                                               Operation<Void> original) {
        CreateRailPortals.INSTANCE.connect(level, pos, state, () -> original.call(level, pos, state));
    }

    // The real block in an AeroPortal aperture is usually air. Only the scoped, validated native
    // connection treats that space as a provider mouth.
    @WrapOperation(method = "connectToPortal", remap = false, at = @At(value = "INVOKE",
            target = "Lcom/simibubi/create/api/contraption/train/PortalTrackProvider;isSupportedPortal(Lnet/minecraft/world/level/block/state/BlockState;)Z"))
    private boolean aeroportal$recognizeVirtualMouth(BlockState neighbor, Operation<Boolean> original,
                                                      @Local(argsOnly = true) ServerLevel level,
                                                      @Local(argsOnly = true) BlockPos pos,
                                                      @Local Direction direction) {
        CreateRailPortals.Attempt attempt = CreateRailPortals.connecting();
        if (attempt != null && attempt.source() == level && attempt.entry().rail().pos().equals(pos)
                && attempt.entry().towardPortal() == direction) {
            return true;
        }
        return !CreateRailPortals.isProviderBlock(neighbor) && original.call(neighbor);
    }

    @WrapOperation(method = "connectToPortal", remap = false, at = @At(value = "INVOKE",
            target = "Lcom/simibubi/create/api/contraption/train/PortalTrackProvider;getOtherSide(Lnet/minecraft/server/level/ServerLevel;Lnet/createmod/catnip/math/BlockFace;)Lcom/simibubi/create/api/contraption/train/PortalTrackProvider$Exit;"))
    private PortalTrackProvider.Exit aeroportal$findExit(ServerLevel level, BlockFace source,
                                                        Operation<PortalTrackProvider.Exit> original) {
        PortalTrackProvider provider = PortalTrackProvider.REGISTRY.get(ModBlocks.PORTAL_FRAME.get());
        PortalTrackProvider.Exit exit = provider == null ? null : provider.findExit(level, source);
        return exit != null ? exit : original.call(level, source);
    }

    @WrapOperation(method = "connectToPortal", remap = false, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/block/state/BlockState;canBeReplaced()Z"))
    private boolean aeroportal$allowExistingExitTrack(BlockState state, Operation<Boolean> original,
                                                       @Local PortalTrackProvider.Exit exit) {
        CreateRailPortals.Attempt attempt = CreateRailPortals.connecting();
        return (attempt != null && exit == attempt.exit() && state == attempt.beforeExit()) || original.call(state);
    }

    @WrapOperation(method = "connectToPortal", remap = false, at = @At(value = "INVOKE", ordinal = 1,
            target = "Lnet/minecraft/server/level/ServerLevel;setBlock(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;I)Z"))
    private boolean aeroportal$keepExistingTrackMaterial(ServerLevel level, BlockPos pos, BlockState portalState,
                                                           int flags, Operation<Boolean> original) {
        CreateRailPortals.Attempt attempt = CreateRailPortals.connecting();
        if (attempt != null && level == attempt.exit().level() && pos.equals(attempt.exit().face().getPos())
                && !attempt.beforeExit().isAir()) {
            portalState = attempt.beforeExit()
                    .setValue(TrackBlock.SHAPE, portalState.getValue(TrackBlock.SHAPE))
                    .setValue(TrackBlock.HAS_BE, true);
        }
        return original.call(level, pos, portalState, flags);
    }

    @WrapOperation(method = "updateShape", at = @At(value = "INVOKE", remap = false,
            target = "Lcom/simibubi/create/api/contraption/train/PortalTrackProvider;isSupportedPortal(Lnet/minecraft/world/level/block/state/BlockState;)Z"))
    private boolean aeroportal$keepBoundVirtualTrack(BlockState neighbor, Operation<Boolean> original,
                                                      @Local(argsOnly = true) LevelAccessor level,
                                                      @Local(argsOnly = true, ordinal = 0) BlockPos pos) {
        CreateRailPortals.Attempt attempt = CreateRailPortals.connecting();
        if (attempt != null && attempt.includes(level, pos)) {
            return true;
        }
        if (level.getBlockEntity(pos) instanceof TrackBlockEntity track && CreateRailPortals.isManaged(track)) {
            return true;
        }
        return !CreateRailPortals.isProviderBlock(neighbor) && original.call(neighbor);
    }
}
