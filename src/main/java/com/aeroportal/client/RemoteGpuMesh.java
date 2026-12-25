package com.aeroportal.client;

import com.aeroportal.compat.iris.IrisPortal;
import com.aeroportal.compat.sodium.SodiumView;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexBuffer;
import com.mojang.blaze3d.vertex.VertexFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.RenderType;
import org.joml.Matrix4f;
import org.joml.Vector3d;

/**
 * Immutable destination geometry only. Never pass vanilla vertices to Sodium's compact encoder.
 * Static opaque/clip layers are uploaded as vanilla BLOCK-format VertexBuffers and can be drawn
 * by both vanilla (non-Sodium) and Sodium supplemental paths. Translucent geometry stays on the
 * camera-sorted CPU path. The byte ceiling is shared by all worlds, exits and recursion depths.
 */
final class RemoteGpuMesh implements AutoCloseable {
    static final long MAX_BYTES = 96L * 1024 * 1024;
    private static long bytes;
    private static int buffers;
    private record Part(RenderType layer, int sectionY, VertexBuffer buffer, int quads, int vertexBytes) {}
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
        // BufferBuilder 固定按原版 BLOCK 格式写入，预检 stride 也用 BLOCK 大小（32B），
        // 使预检估计字节严格 >= 实际上传 opaque 字节，绝不会循环中途超预算造成部分层缺失。
        int stride = DefaultVertexFormat.BLOCK.getVertexSize();
        if (bytes + (long) source.quads() * 4 * stride > MAX_BYTES) return null;
        var uploaded = new RemoteGpuMesh(x, y, z);
        // 借用/归还池：借出的实例同时不会借给其它活跃调用（render backing 与 upload scratch 重叠安全）。
        // 正常完成后 clean=true 归还复用（不 close 底层 ByteBufferBuilder）；异常时 evict 关闭并释放原生内存。
        ByteBufferBuilder scratch = borrowScratch();
        boolean clean = false;
        try {
            for (var batch : groups.keySet()) {
                if (!opaque(batch.layer())) continue;
                var builder = new BufferBuilder(scratch, VertexFormat.Mode.QUADS, DefaultVertexFormat.BLOCK);
                int count = source.drawLayer(batch.layer(), sy -> sy == batch.sectionY(), builder, x, y, z);
                if (count == 0) {
                    // 0 quad：正常收尾空 builder，不留下未关闭内部游标
                    MeshData empty = builder.build();
                    if (empty != null) empty.close();
                    continue;
                }
                VertexBuffer created = null;
                boolean registered = false;
                MeshData mesh = null;
                try {
                    mesh = builder.buildOrThrow();
                    created = new VertexBuffer(VertexBuffer.Usage.STATIC);
                    int vertexBytes = mesh.vertexBuffer().remaining();
                    created.bind();
                    created.upload(mesh); // VertexBuffer.upload 内部 finally 会关闭 mesh
                    mesh = null;
                    uploaded.parts.add(new Part(batch.layer(), batch.sectionY(), created, count, vertexBytes));
                    registered = true;
                    buffers++;
                    bytes += vertexBytes;
                } finally {
                    try {
                        if (mesh != null) mesh.close(); // MeshData/Result.close 幂等（javap 核 closed 标志）
                    } finally {
                        if (created != null && !registered) {
                            // 关键防泄漏：buildOrThrow/upload 失败时尚未加入 parts 的 VBO/VAO 也必须关闭
                            created.close();
                        }
                    }
                }
            }
            clean = true;
            return uploaded;
        } catch (RuntimeException | Error failure) {
            uploaded.close();
            throw failure;
        } finally {
            recycleScratch(scratch, clean);
            VertexBuffer.unbind();
        }
    }

    /** Set samplers once per layer, just as the vanilla chunk draw path does. */
    static int draw(List<Draw> draws, boolean remoteOnly, SodiumView nativeView, Vector3d eye,
                     Matrix4f view, Matrix4f projection) {
        int quads = 0;
        boolean iris = IrisPortal.inView();
        if (iris && IrisPortal.translucent()) return 0;
        String previous = iris ? IrisPortal.phase() : null;
        String appliedPhase = previous;
        try {
            for (RenderType layer : RenderType.chunkBufferLayers()) {
                if (!opaque(layer)) continue;
                RenderType target = remoteOnly ? RemoteRenderTypes.forLayer(layer) : layer;
                try {
                    if (iris) {
                        String nextPhase = IrisMaterials.phase(layer);
                        if (nextPhase != null && !nextPhase.equals(appliedPhase)) {
                            IrisPortal.phase(nextPhase);
                            appliedPhase = nextPhase;
                        }
                    }
                    target.setupRenderState();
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
        } finally {
            // 整个循环只在外层恢复一次原 phase，避免每层 set 后再 restore 立刻被下一层覆盖的多余往返
            if (iris && appliedPhase != null && !appliedPhase.equals(previous) && previous != null) {
                IrisPortal.phase(previous);
            }
        }
        return quads;
    }

    @Override
    public void close() {
        if (parts.isEmpty()) {
            return;
        }
        // 先摘空 parts 保证幂等（即使个别 VertexBuffer.close 抛异常，二次调用也不会重复扣计数）
        List<Part> toRelease = new ArrayList<>(parts);
        parts.clear();
        Throwable firstFailure = null;
        for (Part part : toRelease) {
            try {
                part.buffer.close();
            } catch (RuntimeException | Error closeError) {
                if (firstFailure == null) {
                    firstFailure = closeError;
                } else {
                    firstFailure.addSuppressed(closeError);
                }
            } finally {
                bytes -= part.vertexBytes;
                buffers--;
            }
        }
        if (bytes < 0) bytes = 0;
        if (buffers < 0) buffers = 0;
        if (firstFailure instanceof RuntimeException runtimeFailure) {
            throw runtimeFailure;
        }
        if (firstFailure instanceof Error errorFailure) {
            throw errorFailure;
        }
    }

    // ------------------------------------------------------------------
    // 渲染线程 ByteBufferBuilder 借用/归还池（池上限 8，借用期间不共享实例）
    // ------------------------------------------------------------------

    private static final int MAX_POOLED_SCRATCH = 8;
    private static final ArrayDeque<ByteBufferBuilder> IDLE_SCRATCH = new ArrayDeque<>();
    private static final Set<ByteBufferBuilder> POOLED_LIVE =
            Collections.newSetFromMap(new IdentityHashMap<>());

    /** 借出一个干净可写的 ByteBufferBuilder；池满时新建临时实例（归还时直接 close 不入池）。 */
    static ByteBufferBuilder borrowScratch() {
        ByteBufferBuilder idle = IDLE_SCRATCH.pollFirst();
        if (idle != null) {
            return idle;
        }
        ByteBufferBuilder created = new ByteBufferBuilder(RenderType.SMALL_BUFFER_SIZE);
        if (POOLED_LIVE.size() < MAX_POOLED_SCRATCH) {
            POOLED_LIVE.add(created);
        }
        return created;
    }

    /**
     * 归还借出的 builder。clean=true 仅在所有批次已 endBatch / 所有 MeshData 已关闭时调用；
     * clean=false 直接释放原生内存（下次重新分配干净实例），绝不带脏游标回池。
     */
    static void recycleScratch(ByteBufferBuilder builder, boolean clean) {
        if (builder == null) {
            return;
        }
        if (!POOLED_LIVE.contains(builder)) {
            // 超池上限的临时实例：用完即释放，绝不漏 native 内存
            builder.close();
            return;
        }
        if (!clean) {
            POOLED_LIVE.remove(builder);
            builder.close();
            return;
        }
        // 无未结 Result 时 discard() 为无操作且不打 warn；随后归还空闲队列
        builder.discard();
        IDLE_SCRATCH.offerFirst(builder);
    }

    /** 在 RemoteTerrainRenderer.reset()（世界卸载/资源重载/光影切换）时释放池内空闲原生缓冲（借出中的留给其 finally 归还）。 */
    static void releaseScratchPool() {
        // 借出中的实例绝不强关：close() 置 pointer=0 后若活跃 builder 继续 reserve()，会拿到接近 NULL 的原生地址导致段错误。
        // 借出实例仍在 POOLED_LIVE 中，其所有者 finally recycleScratch 后正常归还 IDLE_SCRATCH 供下次复用或下次 reset 关闭。
        while (!IDLE_SCRATCH.isEmpty()) {
            ByteBufferBuilder builder = IDLE_SCRATCH.pollFirst();
            POOLED_LIVE.remove(builder);
            builder.close();
        }
    }
}
