package com.aeroportal.client;

import com.aeroportal.compat.sodium.SodiumCompat;
import com.aeroportal.compat.iris.IrisPortal;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalLink;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.VertexSorting;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.AABB;
import org.joml.Matrix4f;
import org.joml.Vector3d;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** A bounded handoff from an already rendered far exit to the main ViewArea's uploaded sections. */
@net.neoforged.fml.common.EventBusSubscriber(modid = com.aeroportal.AeroPortals.MODID,
        value = net.neoforged.api.distmarker.Dist.CLIENT)
public final class PortalTerrainBridge {
    private static final Logger LOGGER = LoggerFactory.getLogger("aeroportal-terrain-bridge");
    private static final PortalTerrainBridgeState STATE = new PortalTerrainBridgeState();
    private record Replay(int chunkX, int chunkZ, RemoteChunkMesh mesh, Set<Integer> sections) { }
    private static Map<Long, RemoteChunkMesh> meshes = Map.of();
    private static final Map<Long, SectionRenderDispatcher.RenderSection> mainSections = new HashMap<>();
    private static List<Replay> pending = List.of();
    private static Object world;
    private static Vector3d exit;
    private static boolean frameActive, shaderHandoff;
    private static ByteBufferBuilder scratch;
    private static MultiBufferSource.BufferSource buffers;
    private static int frames, quads, missingSections;
    private static String outcome = "idle";

    private PortalTerrainBridge() { }

    /** Called exactly once when prediction moves the player, before any render-stage reentry or unload. */
    static void begin(Minecraft mc, PortalGeometry source, PortalGeometry destination, Vector3d feet,
                      PortalLink link, PortalEndpoint exitEndpoint, double exitSign) {
        reset();
        if (mc.level == null) return;
        long tick = mc.level.getGameTime(), nanos = System.nanoTime();
        PortalVisibilityGrace.GLOBAL.begin(mc.level, tick, nanos);
        if (SodiumCompat.supported()) {
            PortalVisibilityGrace.GLOBAL.recordExit(link.pairId(), exitEndpoint, exitSign);
        }
        meshes = RemoteMeshCache.snapshotNear(mc.level.dimension(),
                Mth.floor(feet.x) >> 4, Mth.floor(feet.z) >> 4, Mth.floor(feet.y), RemoteTerrainRenderer.RADIUS_CHUNKS, tick);
        boolean insideGrid = SodiumCompat.installed()
                ? mc.levelRenderer.isSectionCompiled(BlockPos.containing(feet.x, feet.y, feet.z))
                : mc.levelRenderer instanceof PortalLevelRendererState renderer
                    && renderer.aeroportal$isInsideViewArea(feet.x, feet.z);
        if (!PortalTerrainBridgeState.canStart(!meshes.isEmpty(),
                RemoteBlockView.loaded(mc.level, Mth.floor(feet.x) >> 4, Mth.floor(feet.z) >> 4),
                insideGrid, source.origin().distance(destination.origin()), mc.options.renderDistance().get())) {
            outcome = meshes.isEmpty() ? "no-cached-exit" : "main-grid-eligible";
            meshes = Map.of();
            return;
        }
        world = mc.level;
        exit = new Vector3d(feet);
        shaderHandoff = IrisPortal.active();
        STATE.begin(world, tick, nanos);
        outcome = "armed";
    }

    /** Snapshot each layer's actual draw eligibility before vanilla submits it. No compiling or baking here. */
    public static void beforeLayer(PortalLevelRendererState renderer, RenderType layer,
                                   double x, double y, double z, Matrix4f view, Matrix4f projection) {
        if (PortalRenderHook.isRenderingPortalView()) return;
        pending = List.of();
        Minecraft mc = Minecraft.getInstance();
        if (meshes.isEmpty()) return;
        if (mc.level != world || exit == null || exit.distanceSquared(x, y, z) > 64.0 * 64.0) {
            stop("world-or-position-changed");
            return;
        }
        // Shader construction can stall across several simulation ticks before the first
        // destination frame. Start the short replay window at its first color pass without
        // extending the main occlusion graph grace or counting shadow layers as frames.
        if (IrisPortal.shadow()) return;
        if (layer == RenderType.solid()) {
            if (shaderHandoff && frames == 0) {
                STATE.begin(world, mc.level.getGameTime(), System.nanoTime());
            }
            mainSections.clear();
            if (!SodiumCompat.installed()) {
                for (var section : renderer.aeroportal$terrainSections()) {
                    if (section != null) mainSections.put(SectionPos.asLong(section.getOrigin()), section);
                }
            }
            int cx = Mth.floor(x) >> 4, cz = Mth.floor(z) >> 4;
            int groundY = Mth.clamp(Mth.floor(y - 2.0) >> 4, mc.level.getMinSection(), mc.level.getMaxSection() - 1);
            boolean ready = true;
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    for (int sy = Math.max(mc.level.getMinSection(), groundY - 1);
                         sy <= Math.min(mc.level.getMaxSection() - 1, groundY + 1); sy++) {
                        if (SodiumCompat.installed()) {
                            ready &= mc.levelRenderer.isSectionCompiled(new BlockPos((cx + dx) << 4, sy << 4, (cz + dz) << 4));
                            continue;
                        }
                        var section = mainSections.get(SectionPos.asLong(cx + dx, sy, cz + dz));
                        ready &= PortalTerrainBridgeState.isReady(section != null,
                                section != null && section.isDirty(), section == null || section.getCompiled()
                                        == SectionRenderDispatcher.CompiledSection.UNCOMPILED);
                    }
                }
            }
            frameActive = STATE.nextFrame(world, mc.level.getGameTime(), System.nanoTime(), false, ready);
            if (!frameActive) {
                stop(ready ? "main-ready" : "expired");
                return;
            }
            frames++;
            quads = 0;
            missingSections = 0;
            outcome = "drawing";
        }
        if (!frameActive) return;
        if (!shaderHandoff && !PortalVisibilityGrace.GLOBAL.isActive(world, mc.level.getGameTime(), System.nanoTime())) {
            stop("grace-expired");
            return;
        }
        Frustum frustum = new Frustum(view, projection);
        frustum.prepare(x, y, z);
        List<Replay> selected = new ArrayList<>();
        for (var entry : meshes.entrySet()) {
            int cx = (int) (entry.getKey() >> 32), cz = (int) (long) entry.getKey();
            Set<Integer> missing = new HashSet<>();
            for (var batch : entry.getValue().batches()) {
                if (batch.layer() != layer) continue;
                int sy = batch.sectionY();
                var section = mainSections.get(SectionPos.asLong(cx, sy, cz));
                // Origin equality also guards against a ring slot relocated by a nested renderer.
                boolean present = section != null && section.getOrigin().equals(new BlockPos(cx << 4, sy << 4, cz << 4));
                var compiled = present ? section.getCompiled() : SectionRenderDispatcher.CompiledSection.UNCOMPILED;
                boolean needsFallback = SodiumCompat.installed()
                        ? !mc.levelRenderer.isSectionCompiled(new BlockPos(cx << 4, sy << 4, cz << 4))
                        : PortalTerrainBridgeState.needsFallback(present, present && section.isDirty(),
                                compiled == SectionRenderDispatcher.CompiledSection.UNCOMPILED, !compiled.isEmpty(layer));
                if (needsFallback && frustum.isVisible(new AABB(cx << 4, sy << 4, cz << 4,
                                (cx << 4) + 16, (sy << 4) + 16, (cz << 4) + 16))) missing.add(sy);
            }
            if (!missing.isEmpty()) selected.add(new Replay(cx, cz, entry.getValue(), missing));
            missingSections += missing.size();
        }
        Comparator<Replay> byDistance = Comparator.comparingDouble(replay ->
                Math.pow((replay.chunkX() << 4) + 8.0 - x, 2) + Math.pow((replay.chunkZ() << 4) + 8.0 - z, 2));
        selected.sort(layer == RenderType.translucent() ? byDistance.reversed() : byDistance);
        pending = selected;
    }

    /** Both vanilla and Sodium dispatch these events. Translucent composition runs at NORMAL. */
    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void onLayer(RenderLevelStageEvent event) {
        if (meshes.isEmpty() || PortalRenderHook.isRenderingPortalView()) return;
        for (var layer : RenderType.chunkBufferLayers()) {
            if (event.getStage() != RenderLevelStageEvent.Stage.fromRenderType(layer)) continue;
            var eye = event.getCamera().getPosition();
            var view = event.getModelViewMatrix();
            var projection = event.getProjectionMatrix();
            if (SodiumCompat.installed()) {
                beforeLayer((PortalLevelRendererState) event.getLevelRenderer(), layer, eye.x, eye.y, eye.z, view, projection);
            }
            afterLayer(layer, eye.x, eye.y, eye.z, view, projection);
            return;
        }
    }

    private static void afterLayer(RenderType layer, double x, double y, double z, Matrix4f view, Matrix4f projection) {
        if (PortalRenderHook.isRenderingPortalView() || pending.isEmpty()) return;
        var replay = pending;
        pending = List.of();
        var modelView = RenderSystem.getModelViewStack();
        modelView.pushMatrix();
        try {
            modelView.identity().mul(view);
            RenderSystem.applyModelViewMatrix();
            var state = PortalRenderHook.ProjectionState.capture(projection, VertexSorting.DISTANCE_TO_ORIGIN);
            try (var ignored = PortalRenderHook.ProjectionScope.renderSystem(state)) {
                if (scratch == null) {
                    scratch = new ByteBufferBuilder(262144);
                    buffers = MultiBufferSource.immediate(scratch);
                }
                var consumer = buffers.getBuffer(layer);
                for (Replay chunk : replay) {
                    quads += chunk.mesh().drawLayer(layer, chunk.sections()::contains, consumer, x, y, z);
                }
                buffers.endBatch(layer);
            }
        } catch (RuntimeException failure) {
            stop("render-failed");
            LOGGER.error("post-crossing terrain bridge stopped", failure);
        } finally {
            modelView.popMatrix();
            RenderSystem.applyModelViewMatrix();
            if (!SodiumCompat.installed()) layer.setupRenderState();
        }
    }

    private static void stop(String reason) {
        meshes = Map.of();
        mainSections.clear();
        pending = List.of();
        world = null;
        exit = null;
        shaderHandoff = false;
        frameActive = false;
        STATE.reset();
        if (scratch != null) scratch.close();
        scratch = null;
        buffers = null;
        outcome = reason;
    }

    static void reset() {
        stop("idle");
        frames = 0;
        quads = 0;
        missingSections = 0;
    }

    static String probe() {
        return "terrainBridge=" + outcome + " frames=" + frames + " cachedChunks=" + meshes.size()
                + " missingSectionLayers=" + missingSections + " quads=" + quads;
    }
}
