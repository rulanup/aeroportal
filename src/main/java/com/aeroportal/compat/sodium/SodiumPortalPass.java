package com.aeroportal.compat.sodium;

import com.aeroportal.client.PortalRenderHook;
import com.aeroportal.compat.iris.IrisPortal;
import com.aeroportal.compat.sodium.mixin.ModernListAccess;
import com.aeroportal.compat.sodium.mixin.SectionManagerAccess;
import com.aeroportal.compat.sodium.mixin.SortedListsAccess;
import com.aeroportal.compat.sodium.mixin.WorldRendererAccess;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.lang.reflect.Field;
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
    private static final int WORKSPACE_SLOTS = 8;
    private static final Workspace[] WORKSPACES = new Workspace[WORKSPACE_SLOTS];
    private static long passCounter;
    private static Object lastOwner;
    private static boolean clearPoolsWhenSafe;

    static {
        for (int i = 0; i < WORKSPACE_SLOTS; i++) WORKSPACES[i] = new Workspace();
    }

    private static SodiumPortalPass current;
    private static MultiDrawBatch scratch;

    private static final class PoolList {
        final ChunkRenderList list;
        long lastUsedPass;

        PoolList(ChunkRenderList list) { this.list = list; }
    }

    /** Render-thread workspace reused across sequential passes of the same recursion depth.
     * Camera pools and shadow pools are strictly separate so the same region never gets reset by its sibling pass. */
    private static final class Workspace {
        boolean leased;
        final ObjectArrayList<RenderSection> candidates = new ObjectArrayList<>();

        final ObjectArrayList<ChunkRenderList> cameraOrdered = new ObjectArrayList<>();
        SortedRenderLists cameraSorted;
        final IdentityHashMap<RenderRegion, PoolList> cameraPool = new IdentityHashMap<>(256);
        final IdentityHashMap<RenderRegion, PoolList> cameraActive = new IdentityHashMap<>(256);

        final ObjectArrayList<ChunkRenderList> shadowOrdered = new ObjectArrayList<>();
        SortedRenderLists shadowSorted;
        final IdentityHashMap<RenderRegion, PoolList> shadowPool = new IdentityHashMap<>(256);
        final IdentityHashMap<RenderRegion, PoolList> shadowActive = new IdentityHashMap<>(256);

        void resetPerPassContainers() {
            candidates.clear();
            cameraOrdered.clear();
            cameraActive.clear();
            shadowOrdered.clear();
            shadowActive.clear();
        }

        void clearPersistentPools() {
            resetPerPassContainers();
            cameraPool.clear();
            shadowPool.clear();
        }
    }

    private final SodiumPortalPass parent;
    private final Frustum frustum;
    private final Vec3 eye;
    private final SectionManagerAccess manager;
    private final SortedRenderLists previous;
    private final Workspace ws;
    private final boolean pooledWorkspace;
    private boolean shadowInstalled;
    private SortedRenderLists previousShadow;
    private Frustum shadowFrustum;
    private boolean closed;
    private boolean missing;

    private SodiumPortalPass(RenderSectionManager owner, Frustum frustum, Vec3 eye) {
        this.parent = current;
        this.frustum = frustum;
        this.eye = eye;
        this.manager = (SectionManagerAccess) owner;
        this.previous = owner.getRenderLists();
        if (lastOwner != owner) {
            // New ClientLevel / RenderSectionManager: drop all cached regions from previous worlds immediately.
            clearAllWorkspacePools();
            lastOwner = owner;
        }
        if (clearPoolsWhenSafe && current == null) {
            clearAllWorkspacePools();
            clearPoolsWhenSafe = false;
        }
        passCounter++;
        if ((passCounter & 63L) == 0L) pruneStaleRegions(passCounter);

        int depth = PortalRenderHook.currentRenderDepth();
        Workspace selected = null;
        boolean fromPool = false;
        int slot = depth >= 1 && depth <= WORKSPACE_SLOTS ? depth - 1 : -1;
        if (slot >= 0 && !WORKSPACES[slot].leased) {
            selected = WORKSPACES[slot];
            fromPool = true;
        } else {
            // Fallback for unusual same-depth nesting: use an unleased pool workspace or a temporary non-pooled one.
            for (Workspace candidate : WORKSPACES) {
                if (!candidate.leased) { selected = candidate; fromPool = true; break; }
            }
            if (selected == null) selected = new Workspace();
        }
        this.ws = selected;
        this.pooledWorkspace = fromPool;
        ws.leased = true;

        try {
            ws.resetPerPassContainers();
            // ONE O(S) scan of sectionByPosition produces compact built candidates + job hints + missing flag.
            collectCandidatesOnce();
            buildLists(frustum, ws.cameraPool, ws.cameraActive, ws.cameraOrdered, SodiumCompat.modern());
            if (ws.cameraSorted == null) ws.cameraSorted = SortedListsAccess.aeroportal$create(ws.cameraOrdered);
            manager.aeroportal$lists(ws.cameraSorted);
            try {
                // Both audited versions only mark animated atlas sprites used by the installed lists.
                // A sprite visible exclusively through a door would otherwise stay inactive.
                owner.tickVisibleRenders();
            } catch (RuntimeException | Error failure) {
                manager.aeroportal$lists(previous);
                throw failure;
            }
        } catch (RuntimeException | Error failure) {
            // Never leave the borrowed workspace marked leased on constructor failure.
            ws.resetPerPassContainers();
            if (fromPool) ws.leased = false;
            throw failure;
        }
        current = this;
    }

    private void collectCandidatesOnce() {
        var sections = manager.aeroportal$sections();
        int visibleForProbe = 0;
        for (RenderSection section : sections.values()) {
            if (section.isDisposed()) continue;
            boolean built = section.isBuilt();
            int flags = section.getFlags();
            if (built && flags != 0) {
                ws.candidates.add(section);
                if (frustum.isVisible(boundsOf(section))) {
                    visibleForProbe++;
                    if (PortalSectionJobs.pending(section)) ((PortalSectionJobs) manager).aeroportal$request(section);
                }
                continue;
            }
            // Unbuilt or empty-flag sections: preserve original pending/job/missing semantics.
            boolean dirty = PortalSectionJobs.pending(section);
            if (!dirty && built && flags == 0) continue;
            if (!frustum.isVisible(boundsOf(section))) continue;
            if (dirty) ((PortalSectionJobs) manager).aeroportal$request(section);
            if (!built) {
                missing = true;
                continue;
            }
            // built && flags == 0 && dirty: contributes zero geometry/sprites/entities, keep probe count only.
            visibleForProbe++;
        }

        // Sort compact candidates once by distance to this pass's eye; camera and shadow lists are subsequences
        // of this same sorted sequence -> exact relative order of sorting each subset separately.
        final double ex = eye.x, ey = eye.y, ez = eye.z;
        ws.candidates.sort((a, b) -> Double.compare(distanceSquared(a, ex, ey, ez), distanceSquared(b, ex, ey, ez)));

        if (parent == null) {
            PortalRenderHook.probeViewAreaSections = sections.size();
            PortalRenderHook.probeCollectedSections = PortalRenderHook.probeSectionsInFrustum = visibleForProbe;
            PortalRenderHook.probeVisibleAtDraw = PortalRenderHook.probeDrawableSections = visibleForProbe;
        }
    }

    private void buildLists(Frustum bounds, IdentityHashMap<RenderRegion, PoolList> pool,
                            IdentityHashMap<RenderRegion, PoolList> active,
                            ObjectArrayList<ChunkRenderList> ordered, boolean modern) {
        active.clear();
        ordered.clear();
        for (int i = 0; i < ws.candidates.size(); i++) {
            RenderSection section = ws.candidates.get(i);
            if (!bounds.isVisible(boundsOf(section))) continue;
            RenderRegion region = section.getRegion();
            PoolList entry = active.get(region);
            if (entry == null) {
                PoolList pooled = pool.get(region);
                if (pooled == null) {
                    pooled = new PoolList(new ChunkRenderList(region));
                    pool.put(region, pooled);
                }
                ChunkRenderList list = pooled.list;
                if (modern) ((ModernListAccess) (Object) list).aeroportal$reset(0, true);
                else list.reset(0);
                pooled.lastUsedPass = passCounter;
                active.put(region, pooled);
                ordered.add(list);
                entry = pooled;
            }
            ChunkRenderList list = entry.list;
            if (modern) ((ModernListAccess) (Object) list).aeroportal$add(section.getSectionIndex(), section.getFlags());
            else list.add(section);
        }
    }

    private static AABB boundsOf(RenderSection section) {
        int x = section.getChunkX() << 4;
        int y = section.getChunkY() << 4;
        int z = section.getChunkZ() << 4;
        return new AABB(x, y, z, x + 16, y + 16, z + 16);
    }

    private static double distanceSquared(RenderSection s, double ex, double ey, double ez) {
        double dx = (s.getChunkX() << 4) + 8 - ex;
        double dy = (s.getChunkY() << 4) + 8 - ey;
        double dz = (s.getChunkZ() << 4) + 8 - ez;
        return dx * dx + dy * dy + dz * dz;
    }

    // Iris redirects RenderSectionManager.renderLayer to its own list during shadow rendering.
    // Resolve the injected field only in a supported Iris pass, after mixin transformation.
    private static final class ShadowLists {
        static final Field FIELD = resolve();

        static SortedRenderLists get(Object target) {
            try { return (SortedRenderLists) FIELD.get(target); }
            catch (IllegalAccessException e) { throw new IllegalStateException("Cannot read Iris shadow render lists field", e); }
        }

        static void set(Object target, SortedRenderLists value) {
            try { FIELD.set(target, value); }
            catch (IllegalAccessException e) { throw new IllegalStateException("Cannot write Iris shadow render lists field", e); }
        }

        private static Field resolve() {
            try {
                for (Field field : RenderSectionManager.class.getDeclaredFields()) {
                    if (field.getType() == SortedRenderLists.class && field.getName().contains("shadowRenderLists")) {
                        field.setAccessible(true);
                        return field;
                    }
                }
            } catch (RuntimeException e) {
                throw new IllegalStateException("Cannot bind Iris shadow render lists field", e);
            }
            throw new IllegalStateException("Missing Iris shadow render lists on Sodium section manager");
        }
    }

    /** Called after Iris prepares the light frustum. Casters outside the camera can still cast into it. */
    public static void prepareShadow(Frustum frustum) {
        var pass = current;
        if (pass == null || frustum == null || !SodiumCompat.modern() || !IrisPortal.inView()
                || IrisPortal.remote() != null || !IrisPortal.shadow()) return;
        // Reuses the single already-collected, already-sorted candidate array: zero second sectionByPosition scan.
        pass.buildLists(frustum, pass.ws.shadowPool, pass.ws.shadowActive, pass.ws.shadowOrdered, true);
        if (pass.ws.shadowSorted == null) {
            pass.ws.shadowSorted = SortedListsAccess.aeroportal$create(pass.ws.shadowOrdered);
        }
        if (!pass.shadowInstalled) {
            pass.previousShadow = ShadowLists.get(pass.manager);
            pass.shadowInstalled = true;
        }
        ShadowLists.set(pass.manager, pass.ws.shadowSorted);
        pass.shadowFrustum = frustum;
    }

    static SodiumView open(Frustum frustum, Vec3 eye) {
        var renderer = (WorldRendererAccess) (Object) SodiumWorldRenderer.instance();
        return new SodiumPortalPass(renderer.aeroportal$manager(), frustum, eye);
    }

    public static SodiumPortalPass current() {
        return current;
    }

    public boolean uses(RenderRegion region) {
        return ws.cameraActive.containsKey(region) || ws.shadowActive.containsKey(region);
    }

    public boolean visible(AABB bounds) {
        return (shadowFrustum != null && IrisPortal.shadow() ? shadowFrustum : frustum).isVisible(bounds);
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
        if (current == null) clearAllWorkspacePools();
        else clearPoolsWhenSafe = true;
        lastOwner = null;
    }

    private static void clearAllWorkspacePools() {
        for (Workspace workspace : WORKSPACES) workspace.clearPersistentPools();
    }

    private static void pruneStaleRegions(long nowPass) {
        long threshold = nowPass - 128L;
        for (Workspace workspace : WORKSPACES) {
            workspace.cameraPool.entrySet().removeIf(e -> e.getValue().lastUsedPass < threshold);
            workspace.shadowPool.entrySet().removeIf(e -> e.getValue().lastUsedPass < threshold);
        }
    }

    @Override
    public void close() {
        if (closed) return;
        if (current != this) throw new IllegalStateException("Sodium portal passes closed out of order");
        try {
            try {
                if (shadowInstalled) ShadowLists.set(manager, previousShadow);
            } finally {
                manager.aeroportal$lists(previous);
            }
        } finally {
            closed = true;
            current = parent;
            shadowInstalled = false;
            shadowFrustum = null;
            previousShadow = null;
            ws.cameraActive.clear();
            ws.shadowActive.clear();
            if (pooledWorkspace) ws.leased = false;
        }
    }
}
