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
    private static final ThreadLocal<Long> AEROPORTAL_STARTED = ThreadLocal.withInitial(() -> 0L);

    @Inject(method = "getChunk", at = @At("HEAD"))
    private void aeroportal$beginGetChunk(int chunkX, int chunkZ, ChunkStatus status, boolean load,
                                           CallbackInfoReturnable<ChunkAccess> cir) {
        AEROPORTAL_STARTED.set(PortalPerformanceDiagnostics.begin());
    }

    @Inject(method = "getChunk", at = @At("RETURN"))
    private void aeroportal$endGetChunk(int chunkX, int chunkZ, ChunkStatus status, boolean load,
                                         CallbackInfoReturnable<ChunkAccess> cir) {
        long started = AEROPORTAL_STARTED.get();
        AEROPORTAL_STARTED.remove();
        PortalPerformanceDiagnostics.end(PortalPerformanceDiagnostics.TARGET_GET_CHUNK, started);
    }
}
