package com.aeroportal.client;

import com.aeroportal.compat.SablePlots;
import com.aeroportal.compat.iris.IrisPortal;
import com.aeroportal.net.PlotPayload;
import com.aeroportal.net.PlotPayload.Motion;
import com.aeroportal.portal.Pose;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import dev.ryanhcode.sable.companion.SableCompanion;
import java.util.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import org.joml.Matrix4f;
import org.joml.Quaterniond;
import org.joml.Quaternionf;
import org.joml.Vector3d;

/** Client thread only. Never install remote plot chunks in ClientLevel or Sable's plot grid. */
public final class PlotRenderer {
    private record Key(ResourceLocation dimension, UUID id) {}
    private static final Map<Key, Plot> REMOTE = new HashMap<>();
    private static int budget;
    private PlotRenderer() {}

    private static final class Plot extends RemoteBlockView {
        final Map<SectionPos, int[]> sections = new HashMap<>();
        final Map<SectionPos, RemoteChunkMesh> meshes = new HashMap<>();
        final PlotMachines machines = new PlotMachines();
        Motion previous, next;
        Plot() { super(Map.of(), -2048, 2048); }

        @Override public BlockState getBlockState(BlockPos p) {
            int[] states = sections.get(SectionPos.of(p));
            if (states == null) return Blocks.AIR.defaultBlockState();
            return Block.stateById(states[((p.getY() & 15) << 8) | ((p.getZ() & 15) << 4) | (p.getX() & 15)]);
        }

        /** 仅供静态网格烘焙使用的只读视图：跳过已由 BER 副本绘制的 shaft/cogwheel 样本格，本体 getBlockState 不变。 */
        private static final class BakeView extends RemoteBlockView {
            private final Plot plot;
            private final it.unimi.dsi.fastutil.longs.LongOpenHashSet suppressed;

            BakeView(Plot plot) {
                super(Map.of(), -2048, 2048);
                this.plot = plot;
                this.suppressed = plot.machines.bakeSuppressedPositions(plot);
            }

            @Override public BlockState getBlockState(BlockPos p) {
                if (suppressed.contains(p.asLong())) return Blocks.AIR.defaultBlockState();
                return plot.getBlockState(p);
            }
        }

        void invalidateSection(SectionPos pos) {
            var old = meshes.remove(pos);
            if (old != null) old.release();
        }

        void replace(SectionPos pos, int[] states) {
            if (Arrays.equals(sections.get(pos), states)) return;
            if (states.length == 0) sections.remove(pos);
            else sections.put(pos, states);
            // Face visibility and ambient occlusion can depend on diagonally adjacent sections.
            for (int x = -1; x <= 1; x++) for (int y = -1; y <= 1; y++) for (int z = -1; z <= 1; z++) {
                var old = meshes.remove(SectionPos.of(pos.x()+x, pos.y()+y, pos.z()+z));
                if (old != null) old.release();
            }
        }

        void release() {
            meshes.values().forEach(RemoteChunkMesh::release);
            meshes.clear();
            machines.release();
        }
    }

    public static void drive(com.aeroportal.net.PlotDrive packet) {
        var plot = REMOTE.get(new Key(packet.dimension(), packet.ship()));
        if (plot != null) {
            BlockPos pos = packet.pos();
            boolean had = plot.machines.isBakeSuppressed(plot, pos);
            plot.machines.update(pos, packet.sample());
            boolean now = plot.machines.isBakeSuppressed(plot, pos);
            if (had != now) plot.invalidateSection(SectionPos.of(pos));
        }
    }

    public static void accept(PlotPayload packet) {
        var key = new Key(packet.dimension(), packet.id());
        switch (packet.update()) {
            case PlotPayload.Remove ignored -> {
                var plot = REMOTE.remove(key);
                if (plot != null) plot.release();
            }
            case Motion m -> {
                var plot = REMOTE.computeIfAbsent(key, k -> new Plot());
                plot.previous = plot.next;
                plot.next = m;
            }
            case PlotPayload.Section s -> {
                var plot = REMOTE.get(key);
                if (plot != null) plot.replace(s.pos(), s.states());
            }
        }
    }

    // --- 持久 ByteBufferBuilder 分槽小池：正常 endBatch 已通过 VertexBuffer.upload 关闭 Result 并复位偏移 ---
    private static final ByteBufferBuilder[] BACKING_POOL = new ByteBufferBuilder[8];
    private static final boolean[] BACKING_IN_USE = new boolean[BACKING_POOL.length];
    private static final Set<ByteBufferBuilder> BACKING_OVERFLOW =
            Collections.newSetFromMap(new IdentityHashMap<>());

    static ByteBufferBuilder acquireBacking() {
        for (int i = 0; i < BACKING_POOL.length; i++) {
            if (BACKING_IN_USE[i]) continue;
            ByteBufferBuilder b = BACKING_POOL[i];
            if (b == null) {
                b = new ByteBufferBuilder(RenderType.SMALL_BUFFER_SIZE);
                BACKING_POOL[i] = b;
            }
            BACKING_IN_USE[i] = true;
            return b;
        }
        ByteBufferBuilder extra = new ByteBufferBuilder(RenderType.SMALL_BUFFER_SIZE);
        BACKING_OVERFLOW.add(extra);
        return extra;
    }

    static void releaseBacking(ByteBufferBuilder b) {
        releaseBacking(b, true);
    }

    /**
     * 归还 ByteBufferBuilder。clean=false（try 块异常退出或 endBatch 未完成）时绝不回池：
     * ByteBufferBuilder.clear()/discard() 仅在 resultCount>0 时重排游标，若异常发生在 reserve 推进 writeOffset
     * 但 build() 生成 Result 之前（resultCount==0），clear() 完全不复位 writeOffset，脏字节会拼进下次 Result 开头。
     * 因此脏实例一律 close()（幂等）并置空池槽，下次借用新建干净实例。
     */
    static void releaseBacking(ByteBufferBuilder b, boolean clean) {
        if (b == null) return;
        if (BACKING_OVERFLOW.remove(b)) {
            b.close();
            return;
        }
        for (int i = 0; i < BACKING_POOL.length; i++) {
            if (BACKING_POOL[i] != b) continue;
            BACKING_IN_USE[i] = false;
            if (!clean) {
                BACKING_POOL[i] = null;
                try { b.close(); } catch (RuntimeException ignored) { }
                return;
            }
            try {
                b.clear();
            } catch (RuntimeException e) {
                // 内部路径若已 close（pointer==0）会使 clear 抛 checkOpen：丢弃该槽下次重建，并兜底 close 防泄漏。
                BACKING_POOL[i] = null;
                try { b.close(); } catch (RuntimeException ignored) { }
            }
            return;
        }
        b.close();
    }

    private static void closeBackingPool() {
        // 只关闭当前空闲槽：借出中的槽若强行 close，pointer=0 后 reserve() 会返回接近 NULL 的原生地址，
        // 后续 BufferBuilder memPut 会触发不可 catch 的 JVM 段错误。借出实例由各自 finally releaseBacking 清理。
        // BACKING_OVERFLOW 中装的全是正在借出、尚未归还的临时实例，同样不在这里强关。
        for (int i = 0; i < BACKING_POOL.length; i++) {
            if (BACKING_IN_USE[i] || BACKING_POOL[i] == null) continue;
            BACKING_POOL[i].close();
            BACKING_POOL[i] = null;
        }
    }

    static void beginFrame() { budget = 8; }
    static void reload() {
        REMOTE.values().forEach(Plot::release);
        closeBackingPool();
    }
    static void clear() {
        reload();
        REMOTE.clear();
    }

    // Never interpolate the affine translation of a rotated 20-million-block plot.
    static Motion interpolate(Motion a, Motion b, float alpha) {
        if (a == null || b.tick() != a.tick() + 1) return b;
        return new Motion(b.tick(), new Vector3d(a.position()).lerp(b.position(), alpha),
                new Quaterniond(a.rotation()).slerp(b.rotation(), alpha).normalize(),
                new Vector3d(a.pivot()).lerp(b.pivot(), alpha));
    }

    static Pose pose(UUID id) {
        for (var entry : REMOTE.entrySet()) {
            if (!entry.getKey().id.equals(id)) continue;
            var plot = entry.getValue();
            var m = interpolate(plot.previous, plot.next,
                    Minecraft.getInstance().getTimer().getGameTimeDeltaPartialTick(false));
            return Pose.fromRotatedAbout(m.position(), m.rotation(), m.pivot());
        }
        return null;
    }

    static AABB bounds(Motion pose, SectionPos section) {
        var center = new Vector3d(section.minBlockX()+8, section.minBlockY()+8, section.minBlockZ()+8);
        pose.rotation().transform(center.sub(pose.pivot())).add(pose.position());
        var r = new org.joml.Matrix3d().rotation(pose.rotation());
        double x = 8 * (Math.abs(r.m00)+Math.abs(r.m10)+Math.abs(r.m20));
        double y = 8 * (Math.abs(r.m01)+Math.abs(r.m11)+Math.abs(r.m21));
        double z = 8 * (Math.abs(r.m02)+Math.abs(r.m12)+Math.abs(r.m22));
        return new AABB(center.x-x, center.y-y, center.z-z, center.x+x, center.y+y, center.z+z);
    }

    static void draw(Minecraft mc, ResourceKey<Level> dimension, RemoteDimensionState state,
                     Vector3d eye, Matrix4f view, Matrix4f projection, Frustum standard,
                     float partialTick, boolean nativePass) {
        if (REMOTE.isEmpty()) return;
        boolean translucent = IrisPortal.inView() && IrisPortal.translucent();
        Frustum clipped = new Frustum(view, projection);
        clipped.prepare(eye.x, eye.y, eye.z);
        for (var entry : REMOTE.entrySet()) {
            if (!entry.getKey().dimension.equals(dimension.location())) continue;
            Plot plot = entry.getValue();
            if (plot.sections.isEmpty()) continue;
            if (nativePass && SablePlots.available()) {
                // Only the current ClientLevel can have a native render pass. Plot coordinates
                // can be identical across dimensions and can be reused after disassembly.
                var local = SableCompanion.INSTANCE.getContainingClient(plot.sections.keySet().iterator().next());
                if (local != null && local.getUniqueId().equals(entry.getKey().id)) continue;
            }
            Motion pose = interpolate(plot.previous, plot.next, partialTick);
            var draws = new ArrayList<RemoteGpuMesh.Draw>();
            for (var pos : plot.sections.keySet()) {
                var box = bounds(pose, pos);
                if (!standard.isVisible(box) || !clipped.isVisible(box)) continue;
                var mesh = plot.meshes.get(pos);
                if (mesh == null) {
                    if (budget <= 0) continue;
                    budget--;
                    mesh = RemoteChunkMesh.bakeLocal(pos.x(), pos.z(), new Plot.BakeView(plot), pos.minBlockY(), pos.minBlockY()+16,
                            mc.getBlockRenderer(), pos.minBlockX(), pos.minBlockY(), pos.minBlockZ());
                    plot.meshes.put(pos, mesh);
                }
                if (!mesh.isEmpty()) draws.add(new RemoteGpuMesh.Draw(mesh, translucent ? null : mesh.uploaded(), pos.x(), pos.z()));
            }
            if (draws.isEmpty() && plot.machines.isEmpty()) continue;
            Vector3d localEye = new Quaterniond(pose.rotation()).conjugate()
                    .transform(new Vector3d(eye).sub(pose.position())).add(pose.pivot());
            Matrix4f localView = new Matrix4f(view).rotate(new Quaternionf(pose.rotation()));
            drawLayers(draws, localEye, localView, projection, state, mc, plot, pose, standard, clipped, partialTick);
        }
    }

    private static void drawLayers(List<RemoteGpuMesh.Draw> draws, Vector3d eye, Matrix4f view,
                                   Matrix4f projection, RemoteDimensionState state, Minecraft mc,
                                   Plot plot, Motion pose, Frustum standard, Frustum clipped, float partialTick) {
        var stack = RenderSystem.getModelViewStack();
        stack.pushMatrix();
        stack.set(view);
        RenderSystem.applyModelViewMatrix();
        ByteBufferBuilder backing = acquireBacking();
        try (var light = state == null ? null : RemoteDimensionLightmap.activate(state, mc.options.gamma().get().floatValue())) {
            boolean backingClean = false;
            try {
                var buffers = MultiBufferSource.immediate(backing);
                RemoteGpuMesh.draw(draws, state != null, null, eye, view, projection);
                RemoteChunkMesh.drawRemaining(draws, state == null ? buffers :
                        layer -> buffers.getBuffer(RemoteRenderTypes.forLayer(layer)), null, eye.x, eye.y, eye.z, buffers);
                buffers.endBatch();
                if (!IrisPortal.inView() || !IrisPortal.translucent()) {
                    plot.machines.draw(plot, pose, standard, clipped, eye, partialTick, buffers, state != null);
                }
                backingClean = true;
            } finally {
                releaseBacking(backing, backingClean);
            }
        } finally {
            stack.popMatrix();
            RenderSystem.applyModelViewMatrix();
        }
    }
}
