package com.aeroportal.compat.create.bridge;

import com.aeroportal.compat.create.PortalRailLayout.Mouth;
import com.simibubi.create.Create;
import com.simibubi.create.content.trains.graph.TrackEdge;
import com.simibubi.create.content.trains.graph.TrackGraph;
import com.simibubi.create.content.trains.graph.TrackNode;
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
        if (!(world instanceof ServerLevel current) || (shape != TrackShape.XO && shape != TrackShape.ZO)
                || !CreateRailPortals.INSTANCE.hasStraightCrossings()) {
            return List.of();
        }
        ServerLevel level = connectedTo == null || current.dimension().equals(connectedTo.dimension)
                ? current : current.getServer().getLevel(connectedTo.dimension);
        if (level == null) {
            return List.of();
        }

        Direction along = shape == TrackShape.XO ? Direction.EAST : Direction.SOUTH;
        List<DiscoveredLocation> blocked = new ArrayList<>(2);
        for (int i = 0; i < 2; i++) {
            Direction towardRail = i == 0 ? along : along.getOpposite();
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

    /** Repairs a saved one-block dead end without rebuilding the shared portal node. */
    static boolean repairInteriorBranch(ServerLevel level, Mouth mouth) {
        Direction inward = mouth.towardPortal();
        BlockPos inside = mouth.rail().pos().relative(inward);
        if (!level.hasChunkAt(inside)) {
            return true;
        }
        BlockState state = level.getBlockState(inside);
        TrackShape straight = inward.getAxis() == Direction.Axis.X ? TrackShape.XO : TrackShape.ZO;
        if (!(state.getBlock() instanceof TrackBlock)
                || state.getOptionalValue(TrackBlock.SHAPE).orElse(null) != straight) {
            return true;
        }

        DiscoveredLocation sharedFace = face(level, inside, state, inward.getOpposite());
        DiscoveredLocation farFace = face(level, inside, state, inward);
        for (TrackGraph graph : Create.RAILWAYS.getGraphs(level, sharedFace)) {
            TrackNode mouthNode = graph.locateNode(sharedFace);
            TrackNode deadEnd = graph.locateNode(farFace);
            if (mouthNode == null || deadEnd == null) {
                continue;
            }
            var connections = graph.getConnectionsFrom(deadEnd);
            TrackEdge spur = connections.get(mouthNode);
            if (spur == null || spur.isTurn() || connections.size() != 1) {
                continue;
            }
            if (Create.RAILWAYS.trains.values().stream()
                    .anyMatch(train -> train.graph == graph && train.isTravellingOn(deadEnd))) {
                return false;
            }

            // Removing the far node deletes the spur in both directions while preserving the
            // approach and cross-dimensional edges that trains can still be travelling on.
            graph.removeNode(level, farFace);
            Create.RAILWAYS.sync.nodeRemoved(graph, deadEnd);
            Create.RAILWAYS.markTracksDirty();
        }
        return true;
    }
}
