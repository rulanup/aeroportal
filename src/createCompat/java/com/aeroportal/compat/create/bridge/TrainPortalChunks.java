package com.aeroportal.compat.create.bridge;

import com.aeroportal.compat.create.PortalRailLayout.Mouth;
import com.simibubi.create.content.trains.entity.CarriageEntityHandler;
import com.simibubi.create.content.trains.entity.Train;
import com.simibubi.create.content.trains.entity.TravellingPoint;
import java.util.Comparator;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;

/** A region ticket loads asynchronously. A FULL chunk alone cannot host a Create carriage. */
final class TrainPortalChunks {
    private static final TicketType<ChunkPos> EXIT = TicketType.create("aeroportal_train_exit",
            Comparator.comparingLong(ChunkPos::toLong), 60);

    private TrainPortalChunks() {
    }

    static boolean waitForExit(MinecraftServer server, Train train) {
        if (train.speed == 0 || train.graph == null || train.derailed) {
            return false;
        }
        boolean reverse = train.speed < 0;
        double speed = Math.abs(train.speed);
        for (var carriage : train.carriages) {
            TravellingPoint wheel = reverse ? carriage.getTrailingPoint() : carriage.getLeadingPoint();
            if (wheel.edge == null || wheel.edge.isInterDimensional()) {
                continue;
            }
            double remaining = reverse ? wheel.position : wheel.edge.getLength() - wheel.position;
            if (remaining > Math.max(16, 20 * speed)) {
                continue;
            }
            var node = (reverse ? wheel.node1 : wheel.node2).getLocation();
            ServerLevel source = server.getLevel(node.dimension);
            var portals = CreateRailPortals.INSTANCE;
            Mouth entry = source == null ? null : portals.boundMouth(source, node.getLocation());
            if (entry == null) {
                continue;
            }
            Mouth exit = portals.crossingAt(entry.rail()).other(entry.rail());
            ServerLevel target = server.getLevel(exit.rail().dimension());
            if (target == null) {
                continue;
            }
            warm(target, exit.rail().pos());
            // The carriage anchor may lie on either side of a chunk boundary. Create also
            // probes sixteen blocks ahead of a ridden carriage in alignEntity().
            BlockPos pos = exit.rail().pos();
            if (remaining <= speed + 1 && (!CarriageEntityHandler.isActiveChunk(target, pos)
                    || !CarriageEntityHandler.isActiveChunk(target, pos.relative(exit.towardPortal(), 16))
                    || !CarriageEntityHandler.isActiveChunk(target, pos.relative(exit.towardPortal().getOpposite(), 16)))) {
                return true;
            }
        }
        return false;
    }

    static void warm(ServerLevel level, BlockPos pos) {
        ChunkPos chunk = new ChunkPos(pos);
        // Radius 4 yields entity-ticking chunks up to two chunks from the anchor. Re-adding the
        // same key refreshes the timeout. No forced-chunk record is written to the world.
        level.getChunkSource().addRegionTicket(EXIT, chunk, 4, chunk);
        level.resetEmptyTime();
    }
}
