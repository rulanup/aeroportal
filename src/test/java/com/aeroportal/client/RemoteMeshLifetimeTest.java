package com.aeroportal.client;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Set;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class RemoteMeshLifetimeTest {
    @AfterEach
    void clear() {
        RemoteMeshCache.clear();
    }

    // Empty vertical windows exercise cache identity and budgeting without a game or GL context.
    private static RemoteChunkMesh mesh(int x, int y) {
        return RemoteMeshCache.localMeshFor(Level.OVERWORLD, x, -1, null,
                y, y, null, 0, 0, 0, 10);
    }

    @Test
    void disjointPortalsShareTheFrameBudgetWithoutEvictingEachOther() {
        RemoteMeshCache.beginFrame();
        var left = mesh(-100, -64);
        var right = mesh(100, 64);
        assertNotNull(left);
        assertNotNull(right);
        assertNotSame(left, mesh(-100, 32));
        assertSame(left, mesh(-100, -64));
        assertSame(right, mesh(100, 64));
        assertEquals(3, RemoteMeshCache.bakedThisFrame());
        for (int i = 3; i < RemoteMeshCache.MAX_BAKES_PER_FRAME; i++) assertNotNull(mesh(i, 0));
        assertNull(mesh(40, 0));
        RemoteMeshCache.beginFrame();
        assertNotNull(mesh(40, 0));
        assertSame(left, mesh(-100, -64));
    }

    @Test
    void localOnlyCacheReleasesUnloadedAndUnusedColumns() {
        RemoteMeshCache.beginFrame();
        var stale = mesh(-20, -64);
        var retained = mesh(-21, -64);
        RemoteMeshCache.prune(Level.OVERWORLD, Set.of(RemoteChunkStorage.chunkKey(-21, -1)));
        assertNotSame(stale, mesh(-20, -64));
        assertSame(retained, mesh(-21, -64));
        for (int i = 0; i < 35; i++) RemoteMeshCache.beginFrame();
        assertNotSame(retained, mesh(-21, -64));
        var previous = mesh(-22, 5);
        RemoteMeshCache.clear();
        assertNotSame(previous, mesh(-22, 5));
    }
}
