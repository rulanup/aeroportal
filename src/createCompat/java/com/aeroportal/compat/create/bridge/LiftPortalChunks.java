package com.aeroportal.compat.create.bridge;

import java.util.Comparator;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;

final class LiftPortalChunks {
    private static final TicketType<ChunkPos> EXIT = TicketType.create("aeroportal_lift_exit",
            Comparator.comparingLong(ChunkPos::toLong), 60);

    private LiftPortalChunks() {}

    static void warm(ServerLevel level, BlockPos pos) {
        ChunkPos chunk = new ChunkPos(pos);
        // Radius 4 yields entity-ticking chunks up to two chunks from the anchor. Re-adding the
        // same key refreshes the timeout. No forced-chunk record is written to the world.
        level.getChunkSource().addRegionTicket(EXIT, chunk, 4, chunk);
        level.resetEmptyTime();
    }
}
