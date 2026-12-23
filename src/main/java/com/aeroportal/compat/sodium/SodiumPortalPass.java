package com.aeroportal.compat.sodium;

import com.aeroportal.client.PortalRenderHook;
import com.aeroportal.compat.sodium.mixin.ModernListAccess;
import com.aeroportal.compat.sodium.mixin.SectionManagerAccess;
import com.aeroportal.compat.sodium.mixin.SortedListsAccess;
import com.aeroportal.compat.sodium.mixin.WorldRendererAccess;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.util.Comparator;
import java.util.IdentityHashMap;
import net.caffeinemc.mods.sodium.client.gl.device.MultiDrawBatch;
import net.caffeinemc.mods.sodium.client.model.quad.properties.ModelQuadFacing;
import net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSection;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionManager;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.ChunkRenderList;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.SortedRenderLists;
import net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegion;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.core.SectionPos;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * Render-thread only. Share uploaded meshes, but never the main eye's graph, region lists or batches.
 * The owner still performs exactly one setup/upload per normal frame. Do not set lastVisibleFrame,
 * submit jobs or advance Sodium's frame counter from a secondary camera.
 */
public final class SodiumPortalPass implements SodiumView {
    private static SodiumPortalPass current;
    private static MultiDrawBatch scratch;

    private final SodiumPortalPass parent;
    private final Frustum frustum;
    private final SectionManagerAccess manager;
    private final SortedRenderLists previous;
    private final IdentityHashMap<RenderRegion, ChunkRenderList> regions = new IdentityHashMap<>();
    private boolean closed;
    private boolean missing;

    private SodiumPortalPass(RenderSectionManager owner, Frustum frustum, Vec3 eye) {
        this.parent = current;
        this.frustum = frustum;
        this.manager = (SectionManagerAccess) owner;
        this.previous = owner.getRenderLists();
        // Build completely before publishing. A collection failure cannot replace the parent lists.
        var visible = new ObjectArrayList<RenderSection>();
        for (var section : manager.aeroportal$sections().values()) {
            if (section.isDisposed()) continue;
            boolean dirty = PortalSectionJobs.pending(section);
            if (!dirty && section.isBuilt() && section.getFlags() == 0) continue;
            int x = section.getChunkX() << 4;
            int y = section.getChunkY() << 4;
            int z = section.getChunkZ() << 4;
            if (!frustum.isVisible(new AABB(x, y, z, x + 16, y + 16, z + 16))) continue;
            if (dirty) ((PortalSectionJobs) owner).aeroportal$request(section);
            if (!section.isBuilt()) {
                missing = true;
                continue;
            }
            visible.add(section);
        }

        // Insertion order determines both region and section traversal. Sodium reverses it for glass.
        visible.sort(Comparator.comparingDouble(s -> eye.distanceToSqr(
                (s.getChunkX() << 4) + 8, (s.getChunkY() << 4) + 8, (s.getChunkZ() << 4) + 8)));
        var ordered = new ObjectArrayList<ChunkRenderList>();
        for (RenderSection section : visible) {
            RenderRegion region = section.getRegion();
            ChunkRenderList list = regions.get(region);
            if (list == null) {
                list = new ChunkRenderList(region);
                if (SodiumCompat.modern()) ((ModernListAccess) (Object) list).aeroportal$reset(0, true);
                else list.reset(0);
                regions.put(region, list);
                ordered.add(list);
            }
            if (SodiumCompat.modern()) {
                ((ModernListAccess) (Object) list).aeroportal$add(section.getSectionIndex(), section.getFlags());
            } else {
                list.add(section);
            }
        }
        if (parent == null) {
            PortalRenderHook.probeViewAreaSections = manager.aeroportal$sections().size();
            PortalRenderHook.probeCollectedSections = PortalRenderHook.probeSectionsInFrustum = visible.size();
            PortalRenderHook.probeVisibleAtDraw = PortalRenderHook.probeDrawableSections = visible.size();
        }
        manager.aeroportal$lists(SortedListsAccess.aeroportal$create(ordered));
        try {
            // Both audited versions only mark animated atlas sprites used by the installed lists.
            // A sprite visible exclusively through a door would otherwise stay inactive.
            owner.tickVisibleRenders();
        } catch (RuntimeException | Error failure) {
            manager.aeroportal$lists(previous);
            throw failure;
        }
        current = this;
    }

    static SodiumView open(Frustum frustum, Vec3 eye) {
        var renderer = (WorldRendererAccess) (Object) SodiumWorldRenderer.instance();
        return new SodiumPortalPass(renderer.aeroportal$manager(), frustum, eye);
    }

    public static SodiumPortalPass current() {
        return current;
    }

    public boolean uses(RenderRegion region) {
        return regions.containsKey(region);
    }

    public boolean visible(AABB bounds) {
        return frustum.isVisible(bounds);
    }

    public boolean missingSections() {
        return missing;
    }

    public boolean built(int cx, int sy, int cz) {
        RenderSection section = manager.aeroportal$sections().get(SectionPos.asLong(cx, sy, cz));
        return section != null && !section.isDisposed() && section.isBuilt();
    }

    /** 0.8.12 executes each multi-draw before requesting the next batch. Never invalidate the main cache. */
    public MultiDrawBatch scratchBatch() {
        if (scratch == null) scratch = new MultiDrawBatch(ModelQuadFacing.COUNT * RenderRegion.REGION_SIZE + 1);
        scratch.clear();
        return scratch;
    }

    public static void release() {
        if (scratch != null) {
            scratch.delete();
            scratch = null;
        }
    }

    @Override
    public void close() {
        if (closed) return;
        if (current != this) throw new IllegalStateException("Sodium portal passes closed out of order");
        current = parent;
        manager.aeroportal$lists(previous);
        closed = true;
    }
}
