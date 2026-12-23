package com.aeroportal.client;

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
import net.minecraft.world.level.block.entity.BlockEntity;
import org.joml.Vector3d;

/** Renderer-only replicas. Never add these to the level, ticker list or Flywheel instance storage. */
public final class PlotMachines {
    private static boolean rendering;
    private final Map<BlockPos, PlotDrive.Sample> samples = new HashMap<>();
    private final Map<BlockPos, Long> lastUpdate = new HashMap<>();
    private final Map<BlockPos, BlockEntity> replicas = new HashMap<>();

    public static boolean renderingMirror() { return rendering; }

    boolean isEmpty() { return samples.isEmpty(); }
    void release() { replicas.clear(); lastUpdate.clear(); }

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
        // A held item uses an entity layer that unbinds the lightmap when flushed.
        // Submit all rotating block layers first, while the destination lightmap is active.
        try (var scratch = new ByteBufferBuilder(RenderType.SMALL_BUFFER_SIZE)) {
            var items = MultiBufferSource.immediate(scratch);
            MultiBufferSource output = layer -> RenderType.chunkBufferLayers().contains(layer)
                    ? buffers.getBuffer(remote ? RemoteRenderTypes.forLayer(layer) : layer)
                    : items.getBuffer(layer);
            drawReplicas(blocks, pose, standard, clipped, eye, partial, output);
            buffers.endBatch();
            items.endBatch();
        }
    }

    private void drawReplicas(RemoteBlockView blocks, Motion pose, Frustum standard, Frustum clipped,
                              Vector3d eye, float partial, MultiBufferSource output) {
        var mc = Minecraft.getInstance();
        var stack = new PoseStack();
        for (var entry : samples.entrySet()) {
            var pos = entry.getKey();
            var sample = entry.getValue();
            var state = blocks.getBlockState(pos);
            if (Block.getId(state) != sample.state() || !(state.getBlock() instanceof EntityBlock factory)) continue;
            var box = PlotRenderer.bounds(pose, SectionPos.of(pos)).inflate(sample.arm() == null ? 1 : 4);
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
                renderer.render(replica, alpha, stack, output, LightTexture.pack(0, 15), OverlayTexture.NO_OVERLAY);
            } finally {
                rendering = false;
                stack.popPose();
            }
        }
    }
}
