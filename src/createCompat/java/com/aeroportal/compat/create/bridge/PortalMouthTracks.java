package com.aeroportal.compat.create.bridge;

import com.simibubi.create.content.trains.graph.TrackNodeLocation;
import com.simibubi.create.content.trains.graph.TrackNodeLocation.DiscoveredLocation;
import com.simibubi.create.content.trains.track.TrackBlock;
import com.simibubi.create.content.trains.track.TrackBlockEntity;
import com.simibubi.create.content.trains.track.TrackShape;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

/** An ordinary rail left inside a virtual portal may stay placed, but cannot join its bound mouth. */
public final class PortalMouthTracks {
    private PortalMouthTracks() {
    }

    public static boolean isIsolatedInterior(BlockGetter world, BlockPos pos, BlockState state) {
        return state.getBlock() instanceof TrackBlock && blockedFaces(world, pos, state, null).size() == 2;
    }

    public static List<DiscoveredLocation> blockedFaces(BlockGetter world, BlockPos pos, BlockState state,
                                                         @Nullable TrackNodeLocation connectedTo) {
        TrackShape shape = state.getOptionalValue(TrackBlock.SHAPE).orElse(null);
        if (!(world instanceof ServerLevel current) || (shape != TrackShape.XO && shape != TrackShape.ZO)) {
            return List.of();
        }
        ServerLevel level = connectedTo == null || current.dimension().equals(connectedTo.dimension)
                ? current : current.getServer().getLevel(connectedTo.dimension);
        if (level == null) {
            return List.of();
        }

        Direction along = shape == TrackShape.XO ? Direction.EAST : Direction.SOUTH;
        List<DiscoveredLocation> blocked = new ArrayList<>(2);
        for (Direction towardRail : List.of(along, along.getOpposite())) {
            BlockPos rail = pos.relative(towardRail);
            if (isBoundMouth(level, rail, towardRail.getOpposite())) {
                blocked.add(face(level, pos, state, towardRail));
            }
        }
        return blocked;
    }

    private static boolean isBoundMouth(ServerLevel level, BlockPos pos, Direction towardPortal) {
        if (!CreateRailPortals.INSTANCE.isKnownMouth(level, pos, towardPortal) || !level.hasChunkAt(pos)
                || level.getBlockState(pos).getOptionalValue(TrackBlock.SHAPE).orElse(null)
                        != TrackShape.asPortal(towardPortal)) {
            return false;
        }
        CreateRailPortals.Attempt attempt = CreateRailPortals.connecting();
        return (attempt != null && attempt.includes(level, pos))
                || level.getBlockEntity(pos) instanceof TrackBlockEntity track && track.boundLocation != null
                    && CreateRailPortals.isManaged(track);
    }

    private static DiscoveredLocation face(ServerLevel level, BlockPos pos, BlockState state, Direction facing) {
        TrackBlock block = (TrackBlock) state.getBlock();
        Vec3 center = Vec3.atBottomCenterOf(pos).add(0, block.getElevationAtCenter(level, pos, state), 0);
        return new DiscoveredLocation(level, center.add(Vec3.atLowerCornerOf(facing.getNormal()).scale(0.5)));
    }
}
