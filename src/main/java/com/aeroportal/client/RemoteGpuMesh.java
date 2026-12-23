package com.aeroportal.client;

import com.aeroportal.compat.sodium.SodiumView;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexBuffer;
import com.mojang.blaze3d.vertex.VertexFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.RenderType;
import org.joml.Matrix4f;
import org.joml.Vector3d;

/**
 * Immutable destination geometry only. Never pass vanilla vertices to Sodium's compact encoder.
 * Dynamic translucent geometry stays on the camera-sorted path. An evicted CPU mesh owns and
 * releases its buffers. The byte ceiling is shared by all worlds, exits and recursion depths.
 */
final class RemoteGpuMesh implements AutoCloseable {
    static final long MAX_BYTES = 96L * 1024 * 1024;
    private static long bytes;
    private static int buffers;
    private static final int STRIDE = DefaultVertexFormat.BLOCK.getVertexSize();
    private record Part(RenderType layer, int sectionY, VertexBuffer buffer, int quads) {}
    record Draw(RemoteChunkMesh source, RemoteGpuMesh mesh, int cx, int cz) {}

    private final List<Part> parts = new ArrayList<>();
    private final double x, y, z;

    private RemoteGpuMesh(double x, double y, double z) {
        this.x = x;
        this.y = y;
        this.z = z;
    }

    static boolean opaque(RenderType layer) {
        return layer == RenderType.solid() || layer == RenderType.cutoutMipped() || layer == RenderType.cutout();
    }

    static RemoteGpuMesh upload(RemoteChunkMesh source, Map<RemoteChunkMesh.Batch, float[]> groups,
                                double x, double y, double z) {
        if (bytes + (long) source.quads() * 4 * STRIDE > MAX_BYTES) return null;
        var uploaded = new RemoteGpuMesh(x, y, z);
        try (var scratch = new ByteBufferBuilder(RenderType.SMALL_BUFFER_SIZE)) {
            for (var batch : groups.keySet()) {
                if (!opaque(batch.layer())) continue;
                var builder = new BufferBuilder(scratch, VertexFormat.Mode.QUADS, DefaultVertexFormat.BLOCK);
                int count = source.drawLayer(batch.layer(), sy -> sy == batch.sectionY(), builder, x, y, z);
                if (count == 0) continue;
                var buffer = new VertexBuffer(VertexBuffer.Usage.STATIC);
                uploaded.parts.add(new Part(batch.layer(), batch.sectionY(), buffer, count));
                buffers++;
                bytes += (long) count * 4 * STRIDE;
                buffer.bind();
                buffer.upload(builder.buildOrThrow());
            }
            return uploaded;
        } catch (RuntimeException | Error failure) {
            uploaded.close();
            throw failure;
        } finally {
            VertexBuffer.unbind();
        }
    }

    /** Set samplers once per layer, just as the vanilla chunk draw path does. */
    static int draw(List<Draw> draws, boolean remoteOnly, SodiumView nativeView, Vector3d eye,
                    Matrix4f view, Matrix4f projection) {
        int quads = 0;
        for (RenderType layer : RenderType.chunkBufferLayers()) {
            if (!opaque(layer)) continue;
            RenderType target = remoteOnly ? RemoteRenderTypes.forLayer(layer) : layer;
            target.setupRenderState();
            try {
                var shader = RenderSystem.getShader();
                if (shader == null) throw new IllegalStateException("Missing shader for " + layer);
                shader.setDefaultUniforms(VertexFormat.Mode.QUADS, view, projection, Minecraft.getInstance().getWindow());
                var offset = shader.CHUNK_OFFSET;
                try {
                    shader.apply();
                    for (Draw draw : draws) {
                        var mesh = draw.mesh;
                        if (mesh == null) continue;
                        for (Part part : mesh.parts) {
                            if (part.layer != layer || nativeView != null
                                    && nativeView.built(draw.cx, part.sectionY, draw.cz)) continue;
                            float dx = (float) (mesh.x - eye.x);
                            float dy = (float) (mesh.y - eye.y);
                            float dz = (float) (mesh.z - eye.z);
                            part.buffer.bind();
                            if (offset != null) {
                                offset.set(dx, dy, dz);
                                offset.upload();
                                part.buffer.draw();
                            } else {
                                part.buffer.drawWithShader(new Matrix4f(view).translate(dx, dy, dz), projection, shader);
                            }
                            quads += part.quads;
                        }
                    }
                } finally {
                    if (offset != null) offset.set(0f, 0f, 0f);
                    shader.clear();
                    VertexBuffer.unbind();
                }
            } finally {
                target.clearRenderState();
            }
        }
        return quads;
    }

    @Override
    public void close() {
        for (Part part : parts) {
            part.buffer.close();
            bytes -= (long) part.quads * 4 * STRIDE;
            buffers--;
        }
        parts.clear();
    }
}
