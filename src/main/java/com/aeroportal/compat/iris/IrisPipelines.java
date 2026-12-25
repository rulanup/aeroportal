package com.aeroportal.compat.iris;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Vector3d;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Render-thread scope. The caller switches the camera and main target before opening this scope.
 * Physical pipeline slots are a fixed pool bounded by MAX_PIPELINES (VRAM ceiling depends on slot count,
 * never on idle timeout). Slot identity/lease and TAA reset decisions live in pure JDK SlotLeasePolicy. */
public final class IrisPipelines implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger("aeroportal/iris");
    private static final int MAX_PIPELINES = 4;
    // 2400 frames (~40s at 60fps): VRAM bound is MAX_PIPELINES, so longer idle retention costs no extra worst-case slots
    // and avoids disposing/recompiling a whole shader pipeline when the player turns away for 2 seconds.
    private static final long IDLE_FRAMES = 2400L;
    private static final int MAX_CREATES_PER_FRAME = maxCreatesPerFrame();
    private static final Slot[] PHYSICAL = new Slot[MAX_PIPELINES];
    private static final SlotLeasePolicy POLICY = new SlotLeasePolicy(MAX_PIPELINES);
    private static final FailureBackoff BACKOFF = new FailureBackoff();
    private static IrisPipelineAccess api;
    private static long apiInitRetryAtNanos;
    private static long lastApiInitLogNanos;
    private static int apiInitFailures;
    private static IrisPipelines current;
    private static List<UUID> currentPath = List.of();
    private static Object mainPipeline;
    private static long frame;
    private static long budgetFrame = Long.MIN_VALUE;
    private static int createsThisFrame;
    private static boolean pendingRelease;
    private static String lastOpenStatus = "ok";

    static {
        for (int i = 0; i < MAX_PIPELINES; i++) PHYSICAL[i] = new Slot(i);
    }

    private static int maxCreatesPerFrame() {
        Integer configured = Integer.getInteger("aeroportal.irisPipelineCreatesPerFrame", 1);
        return Math.max(1, Math.min(MAX_PIPELINES, configured));
    }

    // ------------------------------------------------------------------
    // Pure policy types (JDK only — directly unit-testable without GL/Iris/MC).
    // ------------------------------------------------------------------

    /** Pure lease-to-slot assignment policy. A physical slot belongs to at most one open scope at a time. */
    static final class SlotLeasePolicy {
        static final class Lease {
            final int depth;
            final Object programKey;
            final Object pathToken;

            Lease(int depth, Object programKey, Object pathToken) {
                this.depth = depth;
                this.programKey = programKey;
                this.pathToken = pathToken;
            }

            @Override public boolean equals(Object o) {
                if (this == o) return true;
                if (!(o instanceof Lease other)) return false;
                return depth == other.depth && Objects.equals(programKey, other.programKey)
                        && Objects.equals(pathToken, other.pathToken);
            }

            @Override public int hashCode() {
                return Objects.hash(depth, programKey, pathToken);
            }
        }

        static final class Plan {
            final int slotIndex;
            final Lease lease;
            final Object programKey;
            final boolean createPipeline;
            final boolean reassignLease;
            final boolean resetHistory;
            final String unavailableReason;

            Plan(int slotIndex, Lease lease, Object programKey, boolean createPipeline,
                 boolean reassignLease, boolean resetHistory, String unavailableReason) {
                this.slotIndex = slotIndex;
                this.lease = lease;
                this.programKey = programKey;
                this.createPipeline = createPipeline;
                this.reassignLease = reassignLease;
                this.resetHistory = resetHistory;
                this.unavailableReason = unavailableReason;
            }

            static Plan unavailable(String reason) {
                return new Plan(-1, null, null, false, false, false, reason);
            }

            int slotIndex() { return slotIndex; }
            boolean createPipeline() { return createPipeline; }
            boolean reassignLease() { return reassignLease; }
            boolean resetHistory() { return resetHistory; }
            String unavailableReason() { return unavailableReason; }
        }

        private static final class Entry {
            final int slotIndex;
            Lease lease;
            Object programKey;
            Object lastPath;
            double lastX, lastY, lastZ;
            boolean hasEye;
            long lastFrame;
            long lastOrder;
            boolean active;

            Entry(int slotIndex, Lease lease) {
                this.slotIndex = slotIndex;
                this.lease = lease;
            }
        }

        private final int capacity;
        private final List<Entry> entries = new ArrayList<>();
        private long sequence;

        SlotLeasePolicy(int capacity) {
            this.capacity = Math.max(1, capacity);
        }

        /** Pure decision: does NOT mutate entries. Caller performs physical work then calls commit, or skips on failure. */
        Plan plan(Object programKey, int depth, Object pathToken,
                  double ex, double ey, double ez, long frame, boolean allowCreate) {
            Lease want = new Lease(depth, programKey, pathToken);

            // A. Exact stable lease match on an idle slot -> preserves TAA history when continuously rendered.
            for (Entry e : entries) {
                if (!e.active && e.lease != null && e.lease.equals(want)) {
                    boolean create = e.programKey == null;
                    if (create && !allowCreate) return Plan.unavailable("throttled");
                    boolean reset = create || needsReset(e, pathToken, ex, ey, ez, frame);
                    return new Plan(e.slotIndex, want, programKey, create, false, reset, null);
                }
            }

            // B. Free capacity and creation budget available -> allocate a fresh stable lease slot.
            if (entries.size() < capacity && allowCreate) {
                int index = firstFreeIndex();
                return new Plan(index, want, programKey, true, true, true, null);
            }

            // C. Pool full: permanent LRU lease handover only to slots not already used this frame (hysteresis).
            if (allowCreate && entries.size() >= capacity) {
                Entry victim = pickLruOldFrame(frame);
                if (victim != null) {
                    boolean create = victim.programKey == null || !Objects.equals(victim.programKey, programKey);
                    return new Plan(victim.slotIndex, want, programKey, create, true, true, null);
                }
            }

            // D. Borrow an already-built compatible physical pipeline without stealing its lease (no recompile).
            Entry borrow = pickCompatibleBorrow(programKey, frame);
            if (borrow != null) {
                // Borrowing a slot owned by another lease must isolate TAA history for this pass once.
                return new Plan(borrow.slotIndex, want, programKey, false, false, true, null);
            }
            return Plan.unavailable(allowCreate ? "no-slot" : "throttled");
        }

        void commit(Plan plan, Object pathToken, double ex, double ey, double ez, long frame) {
            if (plan.slotIndex < 0) throw new IllegalArgumentException("Cannot commit unavailable plan");
            Entry e = findBySlot(plan.slotIndex);
            if (e == null) {
                e = new Entry(plan.slotIndex, plan.lease);
                entries.add(e);
            } else if (plan.reassignLease) {
                e.lease = plan.lease;
            }
            e.programKey = plan.programKey;
            e.lastPath = pathToken;
            e.lastX = ex;
            e.lastY = ey;
            e.lastZ = ez;
            e.hasEye = true;
            e.lastFrame = frame;
            e.lastOrder = ++sequence;
            e.active = true;
        }

        /** Pure convenience for unit tests (simulates a successful physical pipeline creation). */
        Plan acquire(Object programKey, int depth, Object pathToken,
                     double ex, double ey, double ez, long frame, boolean allowCreate) {
            Plan plan = plan(programKey, depth, pathToken, ex, ey, ez, frame, allowCreate);
            if (plan.slotIndex >= 0) commit(plan, pathToken, ex, ey, ez, frame);
            return plan;
        }

        void release(int slotIndex) {
            Entry e = findBySlot(slotIndex);
            if (e != null) e.active = false;
        }

        /** Mirrors physical Slot.pipeline becoming null after an abnormal-exit dispose. */
        void notePipelineGone(int slotIndex) {
            Entry e = findBySlot(slotIndex);
            if (e != null) e.programKey = null;
        }

        /** Marks a slot's continuity bookkeeping dirty without forcing pipeline recreation. */
        void invalidateContinuity(int slotIndex) {
            Entry e = findBySlot(slotIndex);
            if (e != null) e.hasEye = false;
        }

        /** Returns slot indices whose leases are idle beyond idleFrames and removes them from policy. */
        List<Integer> retireIdle(long frame, long idleFrames) {
            List<Integer> retired = new ArrayList<>();
            var it = entries.iterator();
            while (it.hasNext()) {
                Entry e = it.next();
                if (!e.active && frame - e.lastFrame >= idleFrames) {
                    retired.add(e.slotIndex);
                    it.remove();
                }
            }
            return retired;
        }

        void clear() {
            entries.clear();
            sequence = 0;
        }

        int size() { return entries.size(); }

        int activeCount() {
            int n = 0;
            for (Entry e : entries) if (e.active) n++;
            return n;
        }

        boolean isActive(int slotIndex) {
            Entry e = findBySlot(slotIndex);
            return e != null && e.active;
        }

        int findLeaseIndex(int depth, Object programKey, Object pathToken) {
            Lease want = new Lease(depth, programKey, pathToken);
            for (Entry e : entries) if (want.equals(e.lease)) return e.slotIndex;
            return -1;
        }

        Object leaseOf(int slotIndex) {
            Entry e = findBySlot(slotIndex);
            return e == null ? null : e.lease;
        }

        private Entry findBySlot(int slotIndex) {
            for (Entry e : entries) if (e.slotIndex == slotIndex) return e;
            return null;
        }

        private boolean needsReset(Entry e, Object pathToken, double ex, double ey, double ez, long frame) {
            if (!e.hasEye) return true;
            long gap = frame - e.lastFrame;
            if (gap < 0 || gap > 1) return true; // consecutive frame or same-frame repeat is continuous
            if (!Objects.equals(e.lastPath, pathToken)) return true;
            double dx = ex - e.lastX, dy = ey - e.lastY, dz = ez - e.lastZ;
            return dx * dx + dy * dy + dz * dz > 16.0 * 16.0;
        }

        private int firstFreeIndex() {
            for (int i = 0; i < capacity; i++) {
                if (findBySlot(i) == null) return i;
            }
            return -1;
        }

        private Entry pickLruOldFrame(long frame) {
            Entry bestEmpty = null, bestPipeline = null;
            for (Entry e : entries) {
                if (e.active || e.lastFrame >= frame) continue;
                if (e.programKey == null) {
                    if (bestEmpty == null || e.lastOrder < bestEmpty.lastOrder) bestEmpty = e;
                } else {
                    if (bestPipeline == null || e.lastOrder < bestPipeline.lastOrder) bestPipeline = e;
                }
            }
            return bestEmpty != null ? bestEmpty : bestPipeline;
        }

        private Entry pickCompatibleBorrow(Object programKey, long frame) {
            Entry bestOldFrame = null, bestAny = null;
            for (Entry e : entries) {
                if (e.active || e.programKey == null || !e.programKey.equals(programKey)) continue;
                if (bestAny == null || e.lastOrder < bestAny.lastOrder) bestAny = e;
                if (e.lastFrame < frame && (bestOldFrame == null || e.lastOrder < bestOldFrame.lastOrder)) bestOldFrame = e;
            }
            return bestOldFrame != null ? bestOldFrame : bestAny;
        }
    }

    /** Pure per-key failure backoff: 5s -> 30s -> 120s delays across 3 retries, then pause until cleared. */
    static final class FailureBackoff {
        private static final long[] DELAYS_NANOS = {5_000_000_000L, 30_000_000_000L, 120_000_000_000L};
        private static final int MAX_RETRIES = 3;
        private static final int MAX_KEYS = 64;

        private static final class Entry {
            int failures;
            long nextAllowedNanos;
            boolean paused;
        }

        private final Map<Object, Entry> entries = new LinkedHashMap<>(16, 0.75f, true) {
            @Override protected boolean removeEldestEntry(Map.Entry<Object, Entry> eldest) {
                return size() > MAX_KEYS;
            }
        };

        boolean isEmpty() { return entries.isEmpty(); }

        boolean canAttempt(Object key, long nowNanos) {
            Entry e = entries.get(key);
            return e == null || (!e.paused && nowNanos >= e.nextAllowedNanos);
        }

        void onFailure(Object key, long nowNanos) {
            Entry e = entries.computeIfAbsent(key, k -> new Entry());
            if (e.paused) return;
            e.failures++;
            if (e.failures > MAX_RETRIES) {
                e.paused = true;
            } else {
                e.nextAllowedNanos = nowNanos + DELAYS_NANOS[e.failures - 1];
            }
        }

        void onSuccess(Object key) { entries.remove(key); }

        void clear() { entries.clear(); }

        int failureCount(Object key) {
            Entry e = entries.get(key);
            return e == null ? 0 : e.failures;
        }

        boolean isPaused(Object key) {
            Entry e = entries.get(key);
            return e != null && e.paused;
        }
    }

    // ------------------------------------------------------------------
    // Physical render-thread slots (never touched by SlotLeasePolicy unit tests).
    // ------------------------------------------------------------------

    private static final class Slot {
        final int index;
        Object pipeline;
        RenderTarget target;
        Object programKey;
        long lastFrame;
        int counter;
        boolean active;
        boolean resetHistory;

        Slot(int index) { this.index = index; }
    }

    private record BackoffKey(Object programKey, int depth, UUID outerLink) {}

    private final IrisPipelines parent = current;
    private final boolean smartCull = Minecraft.getInstance().smartCull;
    private final Object manager, previous, dimension;
    private final Map<Object, Object> dimensions;
    private final boolean hadMapping;
    private final Object mapped;
    private final boolean wasBound;
    private final int originalCount;
    private int stateSlot = -1;
    private final List<UUID> previousPathToken = currentPath;
    private final int slotIndex;
    private Slot slot;
    private boolean committed;
    private boolean closed;

    private IrisPipelines(Object manager, Object previous, int slotIndex) {
        this.manager = manager;
        this.previous = previous;
        this.slotIndex = slotIndex;
        this.dimension = IrisPipelineAccess.Handles.call(api.dimensionMh);
        this.dimensions = api.dimensions(manager);
        this.hadMapping = dimensions.containsKey(dimension);
        this.mapped = dimensions.get(dimension);
        this.wasBound = IrisPipelineAccess.Handles.getBool(api.mainBoundVh, previous);
        this.originalCount = IrisPipelineAccess.Handles.getInt(api.frameCountVh, api.counter);
        int slot = api.acquireStateSlot();
        try {
            api.saveScopeState(slot);
            this.stateSlot = slot;
        } catch (RuntimeException | Error failure) {
            api.releaseStateSlot(slot);
            throw failure;
        }
    }

    public static IrisPipelines open(ResourceKey<Level> target, UUID link, int depth) {
        lastOpenStatus = "ok";
        if (!IrisVersion.supported) { lastOpenStatus = "not-ready"; return null; }
        if (api == null) {
            long now = System.nanoTime();
            if (apiInitRetryAtNanos != 0L && now < apiInitRetryAtNanos) {
                lastOpenStatus = "init-backoff";
                return null;
            }
            try {
                api = new IrisPipelineAccess();
                apiInitRetryAtNanos = 0L;
            } catch (RuntimeException | Error initFailure) {
                lastOpenStatus = "failed";
                apiInitFailures++;
                // Negative-cache init failure for 30s and rate-limit full stack traces (first 3, then max 1 per 60s)
                // so a broken handle binding can never retry and log hundreds of thousands of times per session.
                apiInitRetryAtNanos = now + 30_000_000_000L;
                if (apiInitFailures <= 3 || now - lastApiInitLogNanos >= 60_000_000_000L) {
                    lastApiInitLogNanos = now;
                    LOGGER.error("IrisPipelineAccess init failed (failureCount=" + apiInitFailures
                            + ", next retry after 30s)", initFailure);
                }
                return null;
            }
        }
        Object manager = IrisPipelineAccess.Handles.call(api.managerMh);
        Object previous = IrisPipelineAccess.Handles.getObj(api.pipelineVh, manager);
        if (pendingRelease || !api.ready(previous)) {
            lastOpenStatus = "not-ready";
            return null;
        }
        if (current == null) {
            if (mainPipeline != previous) release();
            mainPipeline = previous;
        }
        refreshCreationBudget();
        Object programKey = api.resolveProgramKey(previous, target);
        List<UUID> pathToken = appendPath(currentPath, link);
        Vec3 eyeVec = Minecraft.getInstance().gameRenderer.getMainCamera().getPosition();
        double ex = eyeVec.x, ey = eyeVec.y, ez = eyeVec.z;
        BackoffKey backoffKey = new BackoffKey(programKey, depth, depth == 1 ? link : null);
        long now = BACKOFF.isEmpty() ? 0L : System.nanoTime();
        boolean budgetLeft = createsThisFrame < MAX_CREATES_PER_FRAME;
        boolean allowCreate = budgetLeft && BACKOFF.canAttempt(backoffKey, now);

        SlotLeasePolicy.Plan plan = POLICY.plan(programKey, depth, pathToken, ex, ey, ez, frame, allowCreate);
        if (plan.slotIndex < 0) {
            lastOpenStatus = !BACKOFF.canAttempt(backoffKey, System.nanoTime())
                    ? "backoff" : plan.unavailableReason();
            return null;
        }

        IrisPipelines scope = null;
        try {
            scope = new IrisPipelines(manager, previous, plan.slotIndex);
            current = scope;
            Slot physical = PHYSICAL[plan.slotIndex];
            scope.slot = physical;
            if (plan.createPipeline) {
                createsThisFrame++;
                // Construct the new pipeline BEFORE disposing an old mismatched pipeline in this slot:
                // if construction throws, the old working pipeline and policy entry remain intact.
                Object child = api.create(previous, programKey);
                Object oldPipeline = physical.pipeline;
                physical.pipeline = child;
                physical.target = Minecraft.getInstance().getMainRenderTarget();
                physical.programKey = programKey;
                if (oldPipeline != null && oldPipeline != child) {
                    api.dispose(oldPipeline);
                }
            } else {
                if (physical.pipeline == null) throw new IllegalStateException("Compatible Iris slot has no pipeline");
                RenderTarget targetFb = Minecraft.getInstance().getMainRenderTarget();
                if (physical.target != targetFb) {
                    api.markDepthTargetDirty(physical.pipeline);
                    physical.target = targetFb;
                }
            }
            POLICY.commit(plan, pathToken, ex, ey, ez, frame);
            scope.committed = true;
            scope.slot.active = true;
            scope.slot.resetHistory = plan.resetHistory;
            BACKOFF.onSuccess(backoffKey);

            // Bind the child into Iris's manager and LevelRenderer lookup for this pass.
            scope.dimensions.put(scope.dimension, physical.pipeline);
            IrisPipelineAccess.Handles.setObj(api.pipelineVh, manager, physical.pipeline);
            api.bindStorage(physical.pipeline);
            scope.slot.target.bindWrite(true);
            RenderSystem.enableDepthTest();
            RenderSystem.depthMask(true);

            // ProgramUniforms caches per frame. Siblings need distinct updates even on the same game tick.
            scope.slot.counter = (scope.slot.counter + 1) % 720720;
            IrisPipelineAccess.Handles.setInt(api.frameCountVh, api.counter, scope.slot.counter);
            if (plan.resetHistory && !plan.createPipeline) api.clearHistory(physical.pipeline);
            scope.slot.lastFrame = frame;
            currentPath = pathToken;
            lastOpenStatus = "ok";
            return scope;
        } catch (Throwable failure) {
            if (failure instanceof ThreadDeath death) throw death;
            RuntimeException closeFailure = null;
            if (scope != null) {
                try {
                    scope.close();
                } catch (RuntimeException cf) {
                    closeFailure = cf;
                    failure.addSuppressed(cf);
                }
            }
            // Creation/setup failure is scoped to this lease and pipeline, never a global permanent lock.
            // Never trust pre-failure history bookkeeping after an aborted pass: reset TAA once on next use.
            POLICY.invalidateContinuity(plan.slotIndex);
            BACKOFF.onFailure(backoffKey, System.nanoTime());
            int failureCount = BACKOFF.failureCount(backoffKey);
            boolean paused = BACKOFF.isPaused(backoffKey);
            lastOpenStatus = closeFailure != null ? "scope-restore-failed" : "failed";
            LOGGER.error("Iris portal pipeline init failed (status=" + lastOpenStatus + ", failures="
                    + failureCount + ", paused=" + paused + "), lease depth=" + depth
                    + " program=" + programKey + " link=" + link, failure);
            if (closeFailure != null) throw IrisPipelineAccess.Handles.failure(failure);
            return null;
        }
    }

    private static void refreshCreationBudget() {
        if (budgetFrame != frame) {
            budgetFrame = frame;
            createsThisFrame = 0;
        }
    }

    private static List<UUID> appendPath(List<UUID> parentPath, UUID link) {
        if (link == null) return parentPath;
        List<UUID> next = new ArrayList<>(parentPath.size() + 1);
        next.addAll(parentPath);
        next.add(link);
        return List.copyOf(next);
    }

    /** Diagnostics for PortalRenderHook: "ok", "throttled", "backoff", "no-slot", "not-ready", "failed". */
    public static String lastOpenStatus() {
        return lastOpenStatus;
    }

    /** Clears per-key creation failure backoff (F3+T / release also clears this via release()). */
    public static void resetFailureBackoff() {
        BACKOFF.clear();
    }

    @Override
    public void close() {
        if (closed) return;
        if (current != this) throw new IllegalStateException("Iris portal scopes closed out of order");
        closed = true;
        try {
            try {
                IrisPipelineAccess.Handles.call(api.clearUniformsMh);
                IrisPipelineAccess.Handles.call(api.clearSamplersMh);
                IrisPipelineAccess.Handles.call(api.restoreBlendMh);
                if (slot != null && slot.pipeline != null && IrisPipelineAccess.Handles.getBool(api.renderingVh, slot.pipeline)) {
                    // An exception prevented the child's finalize hook. Never reuse its incomplete frame.
                    dropPhysicalPipeline(slot);
                }
            } finally {
                if (hadMapping) dimensions.put(dimension, mapped);
                else dimensions.remove(dimension);
                IrisPipelineAccess.Handles.setObj(api.pipelineVh, manager, previous);
                IrisPipelineAccess.Handles.setInt(api.frameCountVh, api.counter, originalCount);
                IrisPipelineAccess.Handles.setBool(api.mainBoundVh, previous, wasBound);
                if (stateSlot >= 0) api.restoreScopeState(stateSlot);
                api.bindStorage(previous);
            }
        } finally {
            if (stateSlot >= 0) {
                api.releaseStateSlot(stateSlot);
                stateSlot = -1;
            }
            if (slot != null) slot.active = false;
            if (committed) POLICY.release(slotIndex);
            committed = false;
            Minecraft.getInstance().smartCull = smartCull;
            currentPath = previousPathToken;
            current = parent;
            if (current == null && pendingRelease) release();
        }
    }

    private static void dropPhysicalPipeline(Slot slot) {
        try {
            if (slot.pipeline != null) api.dispose(slot.pipeline);
        } finally {
            slot.pipeline = null;
            slot.target = null;
            slot.programKey = null;
            POLICY.notePipelineGone(slot.index);
        }
    }

    public static void beginFrame() {
        frame++;
        if (current != null || mainPipeline == null) return;
        Object manager = IrisPipelineAccess.Handles.call(api.managerMh);
        if (IrisPipelineAccess.Handles.getObj(api.pipelineVh, manager) != mainPipeline) {
            release();
            return;
        }
        List<Integer> retired = POLICY.retireIdle(frame, IDLE_FRAMES);
        for (int idx : retired) {
            Slot old = PHYSICAL[idx];
            if (old.pipeline == null) continue;
            try {
                dropPhysicalPipeline(old);
            } catch (RuntimeException failure) {
                old.pipeline = null;
                old.target = null;
                old.programKey = null;
                LOGGER.warn("Iris portal idle pipeline dispose failed for slot " + idx, failure);
            }
        }
    }

    public static void release() {
        apiInitRetryAtNanos = 0L;
        apiInitFailures = 0;
        if (current != null) {
            pendingRelease = true;
            return;
        }
        mainPipeline = null;
        pendingRelease = false;
        BACKOFF.clear();
        POLICY.clear();
        RuntimeException failure = null;
        for (Slot slot : PHYSICAL) {
            if (slot.pipeline == null) continue;
            try {
                api.dispose(slot.pipeline);
            } catch (RuntimeException e) {
                if (failure == null) failure = e;
                else failure.addSuppressed(e);
            } finally {
                slot.pipeline = null;
                slot.target = null;
                slot.programKey = null;
                slot.active = false;
            }
        }
        if (failure != null) LOGGER.error("Iris portal pipeline release had dispose failures", failure);
    }

    public static String phase() {
        if (current == null || current.slot == null) return "NONE";
        return api.phase(current.slot.pipeline);
    }

    public static boolean resetHistory() {
        return current != null && current.slot != null && current.slot.resetHistory;
    }

    public static void phase(String name) {
        if (current != null && current.slot != null && name != null) {
            api.phase(current.slot.pipeline, name);
        }
    }

    /** Remote snapshots do not enter LevelRenderer, so perform its Iris lifecycle explicitly. */
    public static void beginRemote(Matrix4f view, Matrix4f projection, float partialTick) {
        Object child = current.slot.pipeline;
        Object captured = api.captured;
        IrisPipelineAccess.Handles.setStaticBool(api.immediateVh, true);
        IrisPipelineAccess.Handles.setObj(api.modelViewVh, captured, new Matrix4f(view));
        IrisPipelineAccess.Handles.setObj(api.projectionVh, captured, new Matrix4f(projection));
        api.partialVh.set(captured, partialTick);
        float[] fog = RenderSystem.getShaderFogColor();
        IrisPipelineAccess.Handles.setObj(api.fogVh, captured, new Vector3d(fog[0], fog[1], fog[2]));
        IrisPipelineAccess.Handles.call(api.beginLevelMh, child);
        api.phase(child, "NONE");
        api.prepareRemote(child);
    }

    public static void translucentRemote() {
        Object child = current.slot.pipeline;
        api.phase(child, "NONE");
        IrisPipelineAccess.Handles.call(api.beginHandMh, child);
        IrisPipelineAccess.Handles.call(api.beginTranslucentsMh, child);
        IrisPipelineAccess.Handles.call(api.bindDefaultMh, child);
        api.phase(child, "TERRAIN_TRANSLUCENT");
    }

    public static void finishRemote() {
        Object child = current.slot.pipeline;
        try {
            api.phase(child, "NONE");
            IrisPipelineAccess.Handles.call(api.finishLevelMh, child);
        } finally {
            IrisPipelineAccess.Handles.setStaticBool(api.immediateVh, false);
        }
    }
}
