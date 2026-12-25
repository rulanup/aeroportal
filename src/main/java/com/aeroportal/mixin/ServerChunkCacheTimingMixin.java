package com.aeroportal.mixin;

import com.aeroportal.teleport.PortalPerformanceDiagnostics;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Opt-in timing around the real ServerChunkCache#getChunk call. */
@Mixin(ServerChunkCache.class)
public abstract class ServerChunkCacheTimingMixin {
    /** Reused per-thread slot: avoids ThreadLocalMap set/remove Entry churn on every getChunk when diagnostics are off. */
    private static final ThreadLocal<long[]> AEROPORTAL_STARTED = ThreadLocal.withInitial(() -> new long[1]);

    @Inject(method = "getChunk", at = @At("HEAD"))
    private void aeroportal$beginGetChunk(int chunkX, int chunkZ, ChunkStatus status, boolean load,
                                           CallbackInfoReturnable<ChunkAccess> cir) {
        AEROPORTAL_STARTED.get()[0] = PortalPerformanceDiagnostics.begin();
    }

    @Inject(method = "getChunk", at = @At("RETURN"))
    private void aeroportal$endGetChunk(int chunkX, int chunkZ, ChunkStatus status, boolean load,
                                         CallbackInfoReturnable<ChunkAccess> cir) {
        long[] slot = AEROPORTAL_STARTED.get();
        long started = slot[0];
        slot[0] = 0L;
        PortalPerformanceDiagnostics.end(PortalPerformanceDiagnostics.TARGET_GET_CHUNK, started);
    }
}
