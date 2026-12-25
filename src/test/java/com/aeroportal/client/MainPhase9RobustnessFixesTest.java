package com.aeroportal.client;

import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.VertexConsumer;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pure headless regression tests for Phase 9 robustness fixes (P1-1 staging isolation, P1-2 clean pool release,
 * P1-3 local chunk identity + revision + age freshness, P2-5 never closing borrowed native buffers).
 */
class MainPhase9RobustnessFixesTest {

    @AfterEach
    void cleanup() {
        PlotRenderer.reload();
        RemoteGpuMesh.releaseScratchPool();
        RemoteMeshCache.clear();
    }

    @Test
    void p1_1_replicaStagingDropsPartialFailedReplicaAndReplaysCompleteReplica() {
        PlotMachines.ReplicaStaging staging = new PlotMachines.ReplicaStaging();
        RenderType layer = RenderType.solid();

        // Simulate replica A writing 2 incomplete vertices then throwing: discard staging -> replay must emit nothing.
        VertexConsumer c = staging.getBuffer(layer);
        c.addVertex(0, 0, 0).setColor(1, 2, 3, 4);
        c.addVertex(1, 0, 0); // partial vertex missing color/uv/normal
        staging.reset();      // what catch block does on RuntimeException

        RecordingConsumer realSink = new RecordingConsumer();
        MultiBufferSource realOut = ignored -> realSink;
        staging.replayTo(realOut);
        assertEquals(0, realSink.positions.size(), "failed replica must not emit any vertex to shared output");

        // Simulate replica B writing a complete 4-vertex quad with all attributes, then succeeding.
        float[][] quad = {{0, 0, 0}, {1, 0, 0}, {1, 1, 0}, {0, 1, 0}};
        for (int i = 0; i < 4; i++) {
            staging.getBuffer(layer).addVertex(quad[i][0], quad[i][1], quad[i][2])
                    .setColor(10 + i, 20, 30, 255)
                    .setUv(i, 0.5f)
                    .setUv1(1, 2)
                    .setUv2(100, 200)
                    .setNormal(0, 0, 1);
        }
        staging.replayTo(realOut);
        assertEquals(4, realSink.positions.size(), "complete replica quad replays all 4 vertices");
        for (int i = 0; i < 4; i++) {
            assertArrayEquals(quad[i], realSink.positions.get(i));
            assertEquals(10 + i, realSink.colors.get(i)[0]);
            assertEquals(100, realSink.uv2.get(i)[0]);
        }

        // After clean replay, internal buffers must be empty so a subsequent reset/replay emits nothing extra.
        staging.reset();
        staging.replayTo(realOut);
        assertEquals(4, realSink.positions.size(), "no duplicate or leftover vertices after replay");
    }

    @Test
    void p1_2_dirtyBackingReleasedWithCleanFalseIsClosedAndNeverReused() {
        PlotRenderer.reload();
        ByteBufferBuilder dirty = PlotRenderer.acquireBacking();
        // Reproduce exact failure window: writeOffset advanced by reserve() without build() producing a Result.
        dirty.reserve(128);
        PlotRenderer.releaseBacking(dirty, false);

        ByteBufferBuilder fresh = PlotRenderer.acquireBacking();
        assertNotSame(dirty, fresh, "dirty backing must not be returned to pool for reuse");

        // Build a Result containing only newly reserved 64 bytes; if old bytes remained, remaining() would be 192.
        fresh.reserve(64);
        ByteBufferBuilder.Result r = fresh.build();
        try {
            assertEquals(64, r.byteBuffer().remaining(), "borrowed builder must not prepend stale dirty bytes");
        } finally {
            r.close();
        }
        PlotRenderer.releaseBacking(fresh, true);
    }

    @Test
    void p1_2_cleanBackingIsReusedAndStaysValid() {
        PlotRenderer.reload();
        ByteBufferBuilder b1 = PlotRenderer.acquireBacking();
        b1.reserve(32);
        ByteBufferBuilder.Result r = b1.build();
        r.close();
        PlotRenderer.releaseBacking(b1, true);

        ByteBufferBuilder b2 = PlotRenderer.acquireBacking();
        assertSame(b1, b2, "clean pooled backing should be reused to avoid native churn");
        ByteBufferBuilder.Result r2 = b2.build();
        // ByteBufferBuilder.build() returns null when writeOffset == nextResultOffset (0 pending bytes).
        assertNull(r2, "clean borrow has zero pending writeOffset (build() returns null for 0 bytes)");
        PlotRenderer.releaseBacking(b2, true);
    }

    @Test
    void p2_5_plotPoolReleaseDoesNotCloseCurrentlyBorrowedBacking() {
        PlotRenderer.reload();
        ByteBufferBuilder borrowed = PlotRenderer.acquireBacking();
        // Reload while borrowed (e.g. pack reload reentrancy) must NOT close this active builder.
        PlotRenderer.reload();
        assertDoesNotThrow(() -> borrowed.reserve(48), "borrowed native buffer must remain open and writable");
        PlotRenderer.releaseBacking(borrowed, true);
        PlotRenderer.reload();
    }

    @Test
    void p2_5_remoteGpuScratchReleaseDoesNotCloseBorrowedInstance() {
        RemoteGpuMesh.releaseScratchPool();
        ByteBufferBuilder borrowed = RemoteGpuMesh.borrowScratch();
        RemoteGpuMesh.releaseScratchPool();
        assertDoesNotThrow(() -> borrowed.reserve(48), "borrowed scratch must stay open after pool release");
        // Returned after pool release: cleanly recycled, then closed on next pool release without double-free.
        RemoteGpuMesh.recycleScratch(borrowed, true);
        RemoteGpuMesh.releaseScratchPool();
    }

    @Test
    void p2_5_recycleScratchDirtyClosesAndNeverReturnsToIdle() {
        RemoteGpuMesh.releaseScratchPool();
        ByteBufferBuilder dirty = RemoteGpuMesh.borrowScratch();
        dirty.reserve(96);
        RemoteGpuMesh.recycleScratch(dirty, false);
        ByteBufferBuilder next = RemoteGpuMesh.borrowScratch();
        assertNotSame(dirty, next);
        ByteBufferBuilder.Result r = next.build();
        assertNull(r, "next borrowed scratch has 0 pending bytes (if dirty 96B remained build() would return non-null Result)");
        RemoteGpuMesh.recycleScratch(next, true);
        RemoteGpuMesh.releaseScratchPool();
    }

    @Test
    void p1_3_localFreshnessRequiresChunkIdentityRevisionAndMaxAge() {
        Object idA = new Object(), idB = new Object();
        assertTrue(RemoteMeshCache.isLocalEntryFresh(true, idA, 0L, idA, 0L, 100L, 110L));
        // Chunk unload/reload: new LevelChunk instance with revision restarted at 0 -> must NOT reuse old mesh.
        assertFalse(RemoteMeshCache.isLocalEntryFresh(true, idA, 0L, idB, 0L, 100L, 110L));
        // Block change bumped revision on same chunk instance -> immediate invalidation.
        assertFalse(RemoteMeshCache.isLocalEntryFresh(true, idA, 0L, idA, 1L, 100L, 110L));
        // Unchanged revision & identity still refreshes after max age for async light convergence.
        assertFalse(RemoteMeshCache.isLocalEntryFresh(true, idA, 0L, idA, 0L, 100L,
                100L + RemoteMeshCache.LOCAL_REFRESH_TICKS));
        // Null identity on hasRevision branch is never trusted.
        assertFalse(RemoteMeshCache.isLocalEntryFresh(true, null, 0L, null, 0L, 100L, 110L));
        // Clock rollback is stale.
        assertFalse(RemoteMeshCache.isLocalEntryFresh(true, idA, 0L, idA, 0L, 110L, 100L));
    }

    @Test
    void p1_3_nonRevisionFallbackBranchPreserved() {
        assertTrue(RemoteMeshCache.isLocalEntryFresh(false, null, 0L, null, 0L, 10L, 49L));
        assertFalse(RemoteMeshCache.isLocalEntryFresh(false, null, 0L, null, 0L, 10L,
                10L + RemoteMeshCache.LOCAL_REFRESH_TICKS));
    }

    private static final class RecordingConsumer implements VertexConsumer {
        final List<float[]> positions = new ArrayList<>();
        final List<int[]> colors = new ArrayList<>();
        final List<int[]> uv2 = new ArrayList<>();
        int currentIndex = -1;

        @Override public VertexConsumer addVertex(float x, float y, float z) {
            positions.add(new float[]{x, y, z});
            colors.add(new int[]{-1, 0, 0, 0});
            uv2.add(new int[]{-1, -1});
            currentIndex = positions.size() - 1;
            return this;
        }
        @Override public VertexConsumer setColor(int r, int g, int b, int a) {
            assertTrue(currentIndex >= 0, "color after addVertex");
            colors.set(currentIndex, new int[]{r, g, b, a}); return this;
        }
        @Override public VertexConsumer setUv(float u, float v) { return this; }
        @Override public VertexConsumer setUv1(int u, int v) { return this; }
        @Override public VertexConsumer setUv2(int u, int v) {
            uv2.set(currentIndex, new int[]{u, v}); return this;
        }
        @Override public VertexConsumer setNormal(float x, float y, float z) { return this; }
    }
}
