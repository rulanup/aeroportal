package com.aeroportal.client;

import com.aeroportal.compat.iris.IrisPortal;
import com.aeroportal.net.PlotDrive;
import com.aeroportal.net.PlotPayload.Motion;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.PoseStack;
import java.util.HashMap;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.joml.Vector3d;

/** Renderer-only replicas. Never add these to the level, ticker list or Flywheel instance storage. */
public final class PlotMachines {
    private static boolean rendering;
    private final Map<BlockPos, PlotDrive.Sample> samples = new HashMap<>();
    private final Map<BlockPos, Long> lastUpdate = new HashMap<>();
    private final Map<BlockPos, BlockEntity> replicas = new HashMap<>();

    public static boolean renderingMirror() { return rendering; }

    private int errorLogCooldownFrames;

    boolean isEmpty() { return samples.isEmpty(); }
    void release() { replicas.clear(); lastUpdate.clear(); }

    /**
     * 该位置是否会作为静态 shaft/cogwheel BER 副本被绘制（机械臂 Base 在实机截图确认前不剔除）。
     * 若返回 true，静态网格烘焙应跳过该格以避免静态烘焙与 BER 双画同一几何。
     */
    boolean isBakeSuppressed(RemoteBlockView blocks, BlockPos pos) {
        PlotDrive.Sample sample = samples.get(pos);
        if (sample == null) return false;
        BlockState state = blocks.getBlockState(pos);
        if (Block.getId(state) != sample.state() || !(state.getBlock() instanceof EntityBlock)) return false;
        var id = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(state.getBlock());
        if (!id.getNamespace().equals("create")) return false;
        String path = id.getPath();
        return path.equals("shaft") || path.equals("cogwheel") || path.equals("large_cogwheel");
    }

    /** 预烘焙一次本次烘焙需要跳过的方块格 packed pos 集合，供 BakeView O(1) 无装箱查询。 */
    it.unimi.dsi.fastutil.longs.LongOpenHashSet bakeSuppressedPositions(RemoteBlockView blocks) {
        var out = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
        if (samples.isEmpty()) return out;
        for (BlockPos pos : samples.keySet()) {
            if (isBakeSuppressed(blocks, pos)) out.add(pos.asLong());
        }
        return out;
    }

    void update(BlockPos pos, PlotDrive.Sample sample) {
        if (sample == null) {
            samples.remove(pos);
            lastUpdate.remove(pos);
            replicas.remove(pos);
            return;
        }
        samples.put(pos, sample);
        var replica = replicas.get(pos);
        if (replica == null) return;
        if (Block.getId(replica.getBlockState()) != sample.state()) replicas.remove(pos);
        else {
            ((PlotDrive.Source) replica).aeroportal$apply(sample);
            lastUpdate.put(pos, replica.getLevel().getGameTime());
        }
    }

    void draw(RemoteBlockView blocks, Motion pose, Frustum standard, Frustum clipped, Vector3d eye,
              float partial, MultiBufferSource.BufferSource buffers, boolean remote) {
        if (samples.isEmpty()) return;
        boolean iris = IrisPortal.inView();
        String previous = iris ? IrisPortal.phase() : null;
        int previousId = iris ? IrisMaterials.blockEntity() : 0;
        // A held item uses an entity layer that unbinds the lightmap when flushed.
        // Submit all rotating block layers first, while the destination lightmap is active.
        ByteBufferBuilder scratch = PlotRenderer.acquireBacking();
        boolean clean = false;
        try {
            try {
                // The detached replicas bypass BlockEntityRenderDispatcher.render, so its usual Iris
                // wrapper is absent. Keep the phase until both the moving blocks and held items flush.
                if (iris) IrisPortal.phase("BLOCK_ENTITIES");
                var items = MultiBufferSource.immediate(scratch);
                MultiBufferSource output = layer -> RenderType.chunkBufferLayers().contains(layer)
                        ? buffers.getBuffer(remote ? RemoteRenderTypes.forLayer(layer) : layer)
                        : items.getBuffer(layer);
                drawReplicas(blocks, pose, standard, clipped, eye, partial, output);
                buffers.endBatch();
                items.endBatch();
                clean = true;
            } finally {
                PlotRenderer.releaseBacking(scratch, clean);
            }
        } finally {
            if (iris) {
                IrisMaterials.blockEntity(previousId);
                IrisPortal.phase(previous);
            }
        }
    }

    private void drawReplicas(RemoteBlockView blocks, Motion pose, Frustum standard, Frustum clipped,
                              Vector3d eye, float partial, MultiBufferSource output) {
        var mc = Minecraft.getInstance();
        var stack = new PoseStack();
        var ids = IrisPortal.inView() ? IrisMaterials.ids() : null;
        if (errorLogCooldownFrames > 0) errorLogCooldownFrames--;
        var rot = new org.joml.Matrix3d().rotation(pose.rotation());
        var pivot = pose.pivot();
        var posOrigin = pose.position();
        double radius = 1.5;
        double armRadius = 4.5;
        double ex = radius * (Math.abs(rot.m00) + Math.abs(rot.m10) + Math.abs(rot.m20));
        double ey = radius * (Math.abs(rot.m01) + Math.abs(rot.m11) + Math.abs(rot.m21));
        double ez = radius * (Math.abs(rot.m02) + Math.abs(rot.m12) + Math.abs(rot.m22));
        double aex = armRadius * (Math.abs(rot.m00) + Math.abs(rot.m10) + Math.abs(rot.m20));
        double aey = armRadius * (Math.abs(rot.m01) + Math.abs(rot.m11) + Math.abs(rot.m21));
        double aez = armRadius * (Math.abs(rot.m02) + Math.abs(rot.m12) + Math.abs(rot.m22));
        var localCenter = new Vector3d();
        ReplicaStaging staging = new ReplicaStaging();
        for (var entry : samples.entrySet()) {
            var pos = entry.getKey();
            var sample = entry.getValue();
            var state = blocks.getBlockState(pos);
            if (Block.getId(state) != sample.state() || !(state.getBlock() instanceof EntityBlock factory)) continue;
            // 用方块自身小盒经门姿态旋转后的世界 AABB 替代整 16³ section 盒，减少远离视锥方块的误画。
            localCenter.set(pos.getX() + 0.5 - pivot.x, pos.getY() + 0.5 - pivot.y, pos.getZ() + 0.5 - pivot.z);
            pose.rotation().transform(localCenter).add(posOrigin);
            boolean arm = sample.arm() != null;
            double hx = arm ? aex : ex, hy = arm ? aey : ey, hz = arm ? aez : ez;
            var box = new net.minecraft.world.phys.AABB(localCenter.x - hx, localCenter.y - hy, localCenter.z - hz,
                    localCenter.x + hx, localCenter.y + hy, localCenter.z + hz);
            if (!standard.isVisible(box) || !clipped.isVisible(box)) continue;
            var replica = replicas.get(pos);
            if (replica == null) {
                var id = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(state.getBlock());
                if (!id.getNamespace().equals("create")) continue;
                switch (id.getPath()) {
                    case "mechanical_arm", "shaft", "cogwheel", "large_cogwheel" -> { }
                    default -> { continue; }
                }
                replica = factory.newBlockEntity(pos, state);
                if (!(replica instanceof PlotDrive.Source drive)) continue;
                replica.setLevel(mc.level);
                drive.aeroportal$apply(sample);
                replicas.put(pos, replica);
            }
            var renderer = mc.getBlockEntityRenderDispatcher().getRenderer(replica);
            if (renderer == null) continue;
            stack.pushPose();
            try {
                stack.translate(pos.getX() - eye.x, pos.getY() - eye.y, pos.getZ() - eye.z);
                rendering = true;
                // Once updates stop, do not replay the final interpolation on every client tick.
                float alpha = lastUpdate.getOrDefault(pos, Long.MIN_VALUE) == mc.level.getGameTime() ? partial : 1f;
                MultiBufferSource realDestination = output;
                final int material = ids != null ? ids.getOrDefault(state, -1) : -1;
                if (ids != null) {
                    IrisMaterials.blockEntity(material);
                    realDestination = layer -> {
                        var consumer = output.getBuffer(layer);
                        if (RenderType.chunkBufferLayers().contains(layer)) {
                            IrisMaterials.begin(consumer, IrisMaterials.pack(material, false, 0, 0, 0),
                                    (int) Math.round(pos.getX() - eye.x), (int) Math.round(pos.getY() - eye.y),
                                    (int) Math.round(pos.getZ() - eye.z));
                        }
                        return consumer;
                    };
                }
                // Stage into pure memory first: shared BufferBuilders only ever receive complete replicas.
                staging.reset();
                try {
                    renderer.render(replica, alpha, stack, staging, LightTexture.pack(0, 15), OverlayTexture.NO_OVERLAY);
                } catch (RuntimeException e) {
                    staging.reset();
                    // 单个副本渲染异常只丢弃该副本 staging（真实 BufferBuilder 零污染），不冒泡触发外层全局熔断；
                    // PoseStack 与 rendering 标志仍由外层 finally 严格恢复；完整堆栈按帧限频输出。
                    if (errorLogCooldownFrames <= 0) {
                        errorLogCooldownFrames = 60;
                        com.aeroportal.AeroPortals.LOGGER.warn(
                                "[plot] replica BER render failed at {} (skipped this replica)", pos, e);
                    }
                    continue;
                }
                if (ids != null) IrisMaterials.blockEntity(material);
                staging.replayTo(realDestination);
            } finally {
                rendering = false;
                stack.popPose();
            }
        }
    }

    /**
     * Per-replica pure in-memory staging collector: records vertices per RenderType and only replays them into
     * the real output when renderer.render returned normally. If a replica throws mid-vertex, staging.reset()
     * discards its partial vertices/elements so shared BufferBuilders never see half-filled quads or missing elements.
     */
    static final class ReplicaStaging implements MultiBufferSource {
        private static final class V {
            float x, y, z;
            boolean hasColor; int r, g, b, a;
            boolean hasUv; float u, v;
            boolean hasUv1; int u1, v1;
            boolean hasUv2; int u2, v2;
            boolean hasNormal; float nx, ny, nz;
            Map<com.mojang.blaze3d.vertex.VertexFormatElement, int[]> misc;
        }

        private static final class LayerData {
            final java.util.List<V> vertices = new java.util.ArrayList<>();
            V current;
            void reset() { vertices.clear(); current = null; }
            void finishCurrent() { if (current != null) { vertices.add(current); current = null; } }
            void emitTo(com.mojang.blaze3d.vertex.VertexConsumer out) {
                for (int i = 0; i < vertices.size(); i++) {
                    V v = vertices.get(i);
                    out.addVertex(v.x, v.y, v.z);
                    if (v.hasColor) out.setColor(v.r, v.g, v.b, v.a);
                    if (v.hasUv) out.setUv(v.u, v.v);
                    if (v.hasUv1) out.setUv1(v.u1, v.v1);
                    if (v.hasUv2) out.setUv2(v.u2, v.v2);
                    if (v.hasNormal) out.setNormal(v.nx, v.ny, v.nz);
                    if (v.misc != null) {
                        for (var e : v.misc.entrySet()) out.misc(e.getKey(), e.getValue().clone());
                    }
                }
            }
        }

        private static final class LayerConsumer implements com.mojang.blaze3d.vertex.VertexConsumer {
            private final LayerData data;
            LayerConsumer(LayerData d) { this.data = d; }
            private V require() {
                if (data.current == null) throw new IllegalStateException("vertex attribute before addVertex");
                return data.current;
            }
            @Override public com.mojang.blaze3d.vertex.VertexConsumer addVertex(float x, float y, float z) {
                data.finishCurrent();
                V v = new V(); v.x = x; v.y = y; v.z = z;
                data.current = v;
                return this;
            }
            @Override public com.mojang.blaze3d.vertex.VertexConsumer setColor(int r, int g, int b, int a) {
                V v = require(); v.hasColor = true; v.r = r; v.g = g; v.b = b; v.a = a; return this;
            }
            @Override public com.mojang.blaze3d.vertex.VertexConsumer setUv(float u, float v0) {
                V v = require(); v.hasUv = true; v.u = u; v.v = v0; return this;
            }
            @Override public com.mojang.blaze3d.vertex.VertexConsumer setUv1(int u, int v0) {
                V v = require(); v.hasUv1 = true; v.u1 = u; v.v1 = v0; return this;
            }
            @Override public com.mojang.blaze3d.vertex.VertexConsumer setUv2(int u, int v0) {
                V v = require(); v.hasUv2 = true; v.u2 = u; v.v2 = v0; return this;
            }
            @Override public com.mojang.blaze3d.vertex.VertexConsumer setNormal(float x, float y, float z) {
                V v = require(); v.hasNormal = true; v.nx = x; v.ny = y; v.nz = z; return this;
            }
            @Override public com.mojang.blaze3d.vertex.VertexConsumer misc(
                    com.mojang.blaze3d.vertex.VertexFormatElement element, int... values) {
                V v = require();
                if (v.misc == null) v.misc = new java.util.LinkedHashMap<>();
                v.misc.put(element, values.clone());
                return this;
            }
        }

        private final Map<RenderType, LayerData> layers = new HashMap<>();
        private final Map<RenderType, LayerConsumer> consumers = new HashMap<>();

        @Override public com.mojang.blaze3d.vertex.VertexConsumer getBuffer(RenderType layer) {
            LayerData ld = layers.get(layer);
            if (ld == null) { ld = new LayerData(); layers.put(layer, ld); }
            LayerConsumer lc = consumers.get(layer);
            if (lc == null) { lc = new LayerConsumer(ld); consumers.put(layer, lc); }
            return lc;
        }

        void reset() {
            for (LayerData ld : layers.values()) ld.reset();
        }

        void replayTo(MultiBufferSource output) {
            for (var entry : layers.entrySet()) {
                LayerData ld = entry.getValue();
                ld.finishCurrent();
                if (!ld.vertices.isEmpty()) {
                    var target = output.getBuffer(entry.getKey());
                    ld.emitTo(target);
                    ld.vertices.clear();
                }
            }
        }
    }
}
