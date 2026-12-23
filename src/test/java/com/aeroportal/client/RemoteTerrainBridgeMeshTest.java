package com.aeroportal.client;

import com.mojang.blaze3d.vertex.VertexConsumer;
import java.lang.reflect.Constructor;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.minecraft.client.renderer.RenderType;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class RemoteTerrainBridgeMeshTest {
    // Catch replay of an already uploaded neighbouring section/layer, and lost anchor rebasing.
    @Test
    void replayOnlyMissingSectionsOfTheCurrentLayerInMainCameraSpace() throws Exception {
        RenderType solid = RenderType.solid();
        Constructor<RemoteChunkMesh> constructor = RemoteChunkMesh.class.getDeclaredConstructor(
                Map.class, int.class, double.class, double.class, double.class);
        constructor.setAccessible(true);
        RemoteChunkMesh mesh = constructor.newInstance(Map.of(
                new RemoteChunkMesh.Batch(solid, -4), quad(1, 2, 3),
                new RemoteChunkMesh.Batch(solid, -3), quad(4, 5, 6),
                new RemoteChunkMesh.Batch(RenderType.cutout(), -4), quad(7, 8, 9)),
                3, 10011.0, -59.0, 100005.5);
        RecordingVertices vertices = new RecordingVertices();
        assertEquals(1, mesh.drawLayer(solid, sectionY -> sectionY == -4, vertices,
                10011.625, -57.380, 100004.757));
        assertEquals(4, vertices.count);
        assertEquals(.375f, vertices.x, 1e-5);
        assertEquals(.380f, vertices.y, 1e-5);
        assertEquals(3.743f, vertices.z, 1e-5);
        assertEquals(0, mesh.drawLayer(solid, sectionY -> false, vertices, 0, 0, 0));
        assertEquals(4, vertices.count, "uploaded sections must emit no duplicate vertices");
    }

    @Test
    void glassInANearChunkIsSubmittedAfterOpaqueGeometryInTheNextChunk() throws Exception {
        var constructor = RemoteChunkMesh.class.getDeclaredConstructor(
                Map.class, int.class, double.class, double.class, double.class);
        constructor.setAccessible(true);
        var solid = RenderType.solid();
        var glass = RenderType.translucent();
        var near = constructor.newInstance(Map.of(
                new RemoteChunkMesh.Batch(glass, -3), quad(1, 2, 3),
                new RemoteChunkMesh.Batch(solid, -4), quad(4, 5, 6)), 2, 0.0, 0.0, 0.0);
        var far = constructor.newInstance(Map.of(
                new RemoteChunkMesh.Batch(solid, -3), quad(7, 8, 9)), 1, 0.0, 0.0, 0.0);
        var layers = new ArrayList<RenderType>();
        var vertices = new RecordingVertices();
        assertEquals(3, RemoteChunkMesh.drawRemaining(List.of(
                new RemoteGpuMesh.Draw(near, null, 0, 0),
                new RemoteGpuMesh.Draw(far, null, 0, 1)), layer -> {
                    layers.add(layer);
                    return vertices;
                }, null, 0, 0, 0));
        assertEquals(List.of(solid, glass), layers);
        assertEquals(12, vertices.count);
    }

    private static float[] quad(float x, float y, float z) {
        float[] data = new float[RemoteChunkMesh.FLOATS_PER_VERTEX * 4];
        for (int i = 0; i < data.length; i += RemoteChunkMesh.FLOATS_PER_VERTEX) {
            data[i] = x; data[i + 1] = y; data[i + 2] = z;
        }
        return data;
    }

    private static final class RecordingVertices implements VertexConsumer {
        int count;
        float x, y, z;
        public VertexConsumer addVertex(float x, float y, float z) {
            count++; this.x = x; this.y = y; this.z = z; return this;
        }
        public VertexConsumer setColor(int r, int g, int b, int a) { return this; }
        public VertexConsumer setUv(float u, float v) { return this; }
        public VertexConsumer setUv1(int u, int v) { return this; }
        public VertexConsumer setUv2(int u, int v) { return this; }
        public VertexConsumer setNormal(float x, float y, float z) { return this; }
    }
}
