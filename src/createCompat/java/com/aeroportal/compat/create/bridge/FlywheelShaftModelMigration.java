package com.aeroportal.compat.create.bridge;

import com.aeroportal.client.ClientPortalApertureClip;
import com.aeroportal.client.ClientPortalCache;
import com.aeroportal.client.PortalApertureClipMath;
import com.aeroportal.client.PortalRenderContext;
import com.aeroportal.compat.create.bridge.mixin.AbstractVisualAccessor;
import com.aeroportal.compat.create.bridge.mixin.SingleAxisRotatingVisualAccessor;
import com.aeroportal.frame.WorldFrameProvider;
import com.aeroportal.portal.PortalApertureCells;
import com.aeroportal.portal.PortalFrameProvider;
import com.aeroportal.portal.PortalGeometry;
import com.simibubi.create.AllPartialModels;
import com.simibubi.create.content.kinetics.base.KineticBlockEntityVisual;
import com.simibubi.create.content.kinetics.base.RotatingInstance;
import com.simibubi.create.content.kinetics.base.SingleAxisRotatingVisual;
import com.simibubi.create.content.kinetics.simpleRelays.ShaftBlock;
import dev.engine_room.flywheel.api.backend.RenderContext;
import dev.engine_room.flywheel.api.instance.InstanceType;
import dev.engine_room.flywheel.api.instance.Instancer;
import dev.engine_room.flywheel.api.instance.InstancerProvider;
import dev.engine_room.flywheel.api.model.Model;
import dev.engine_room.flywheel.api.visual.Visual;
import dev.engine_room.flywheel.api.visualization.VisualizationManager;
import dev.engine_room.flywheel.impl.visualization.VisualManagerImpl;
import dev.engine_room.flywheel.impl.visualization.storage.BlockEntityStorage;
import dev.engine_room.flywheel.lib.model.Models;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Vec3i;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.joml.Vector3f;

/** Moves Create's same RotatingInstance between full and half-mesh instancers per portal pass. */
public final class FlywheelShaftModelMigration {

    private static final float AXIS_ALIGNMENT_EPSILON = 1.0e-4f;
    private static final PortalFrameProvider FRAME_PROVIDER = new WorldFrameProvider();

    private static final Map<Model, Model[]> SHAFT_MODELS =
            Collections.synchronizedMap(new WeakHashMap<>());

    private static final Map<VisualizationManager, ManagerState> MANAGERS = new IdentityHashMap<>();

    /**
     * 主画面通道下 planeAt(dim, pos) 非空位置的候选超集（按客户端 gameTime 缓存一次，渲染线程刷新）。
     * 与 PortalApertureClipMath.build 的端点来源一致，planeAt 在 prepare 中再做精确过滤。
     */
    private static volatile ResourceKey<Level> cachedPlaneDimension;
    private static volatile long cachedPlaneGameTime = Long.MIN_VALUE;
    private static volatile List<BlockPos> cachedPlaneCandidates = List.of();

    private FlywheelShaftModelMigration() {
    }

    /** Marks each manager frame so even a pass with no matching aperture balances its render hook. */
    public static void beginPass(VisualizationManager manager) {
        beginPass(manager, null);
    }

    /**
     * 渲染线程（Flywheel beginFrame HEAD）发布本 pass 的不可变快照。
     * Flywheel 的 framePlan 任务（含 prepare）在 worker 线程执行，不能读取 ThreadLocal 的
     * {@link PortalRenderContext}；因此由渲染线程在此捕获 {@code PortalRenderContext.current()}，
     * 通过 volatile {@code activeSnapshot} 交给 worker 只读。
     */
    public static void beginPass(VisualizationManager manager, Level level) {
        if (manager == null) {
            return;
        }
        ManagerState managerState = state(manager);
        PortalRenderContext.Layer layer = PortalRenderContext.current();
        List<BlockPos> candidates;
        if (layer != null && !layer.sameDimension()) {
            candidates = List.of();
        } else if (layer == null && !ClientPortalApertureClip.hasApertures()) {
            candidates = List.of();
        } else {
            Set<BlockPos> cells = new LinkedHashSet<>();
            if (layer != null) {
                cells.addAll(destinationApertureCells(layer.destination()));
            }
            if (level != null) {
                cells.addAll(planeCandidates(level));
            }
            candidates = List.copyOf(cells);
        }
        PassSnapshot snapshot = new PassSnapshot(layer, candidates, new ArrayList<>());
        managerState.passes.push(snapshot);
        managerState.activeSnapshot = snapshot;
    }

    /**
     * Called after Flywheel visual updates/recreation and immediately before its backend frame plan.
     * Runs inside Flywheel's task executor: reads only the render-thread-published immutable snapshot
     * and O(1) {@code storage.visualAtPos(worldPos)} lookups for aperture cells, never scanning all visuals.
     */
    @SuppressWarnings("unchecked")
    public static void prepare(VisualizationManager manager, RenderContext context) {
        if (manager == null || context == null || context.level() == null) {
            return;
        }
        ManagerState managerState = existingState(manager);
        if (managerState == null) {
            return;
        }
        PassSnapshot snapshot = managerState.activeSnapshot;
        if (snapshot == null || snapshot.candidateCells().isEmpty()) {
            return;
        }
        PortalRenderContext.Layer activePass = snapshot.layer();
        if (activePass != null && !activePass.sameDimension()) {
            return;
        }
        Level level = context.level();
        if (activePass == null && !ClientPortalApertureClip.hasApertures()) {
            return;
        }

        VisualManagerImpl<BlockEntity, BlockEntityStorage> visualManager =
                (VisualManagerImpl<BlockEntity, BlockEntityStorage>) manager.blockEntities();
        BlockEntityStorage storage = visualManager.getStorage();
        Vec3i renderOrigin = manager.renderOrigin();
        for (BlockPos candidate : snapshot.candidateCells()) {
            Visual visual = storage.visualAtPos(candidate.asLong());
            if (!(visual instanceof KineticBlockEntityVisual<?> kineticVisual)) {
                continue;
            }
            BlockPos position = kineticVisual.getVisualPosition().offset(renderOrigin);
            if (!position.equals(candidate) || !level.isLoaded(position)
                    || !ShaftBlock.isShaft(level.getBlockState(position))) {
                continue;
            }

            // planeAt 只读 volatile 不可变 Snapshot（不碰 PortalRenderContext.STACK）；
            // shaftClip 纯函数显式传入渲染线程捕获的 activePass，替代会隐式读 STACK 的 shaftClip(dim, pos)。
            PortalApertureClipMath.Plane localPlane =
                    ClientPortalApertureClip.planeAt(level.dimension(), position);
            PortalApertureClipMath.ShaftClip shaftClip =
                    PortalApertureClipMath.shaftClip(activePass, localPlane, position);
            if (shaftClip == null || !(visual instanceof SingleAxisRotatingVisual<?>)) {
                continue;
            }
            SingleAxisRotatingVisualAccessor shaftVisual = (SingleAxisRotatingVisualAccessor) visual;
            RotatingInstance instance = shaftVisual.aeroportal$getRotatingModel();
            if (instance == null || !isVisible(instance)) {
                continue;
            }

            Vector3f shaftAxis = instance.rotation.transform(new Vector3f(0.0f, 1.0f, 0.0f));
            PortalApertureClipMath.Plane keepPlane = shaftClip.plane();
            float alignment = shaftAxis.dot((float) keepPlane.nx(), (float) keepPlane.ny(), (float) keepPlane.nz());
            if (!Float.isFinite(alignment) || Math.abs(alignment) < 1.0f - AXIS_ALIGNMENT_EPSILON) {
                // The supported portal mechanism has the shaft axis parallel to the aperture normal.
                // Other orientations remain on their normal Flywheel model and are outside this gate.
                continue;
            }

            Model fullModel = Models.partial(AllPartialModels.SHAFT);
            Model clippedModel = clippedModel(fullModel, alignment > 0.0f, shaftClip.seamOnly());
            if (clippedModel == fullModel) {
                continue;
            }

            InstancerProvider provider = ((AbstractVisualAccessor) visual).aeroportal$getInstancerProvider();
            InstanceType<RotatingInstance> type = (InstanceType<RotatingInstance>) instance.type();
            Model previousModel = managerState.currentModels.getOrDefault(instance, fullModel);
            if (previousModel == clippedModel) {
                continue;
            }

            Instancer<RotatingInstance> target = provider.instancer(type, clippedModel);
            target.stealInstance(instance);
            managerState.currentModels.put(instance, clippedModel);
            snapshot.migrations().add(new Migration(provider, type, previousModel, instance));
        }
    }

    /** Restores the most recently submitted portal pass, preserving an enclosing Flywheel pass. */
    public static void restore(VisualizationManager manager) {
        ManagerState managerState = existingState(manager);
        if (managerState == null || managerState.passes.isEmpty()) {
            return;
        }
        PassSnapshot pass = managerState.passes.pop();
        for (int i = pass.migrations().size() - 1; i >= 0; i--) {
            Migration migration = pass.migrations().get(i);
            if (!isVisible(migration.instance())) {
                managerState.currentModels.remove(migration.instance());
                continue;
            }
            Instancer<RotatingInstance> target = migration.provider()
                    .instancer(migration.type(), migration.previousModel());
            target.stealInstance(migration.instance());
            if (migration.previousModel() == Models.partial(AllPartialModels.SHAFT)) {
                managerState.currentModels.remove(migration.instance());
            } else {
                managerState.currentModels.put(migration.instance(), migration.previousModel());
            }
        }
        managerState.activeSnapshot = managerState.passes.isEmpty()
                ? null : managerState.passes.peek();
        removeEmptyState(manager, managerState);
    }

    /** Exception recovery is only done when entering a new outer/main frame, never a nested portal. */
    public static void restoreStale(VisualizationManager manager) {
        if (PortalRenderContext.current() != null) {
            return;
        }
        ManagerState state = existingState(manager);
        if (state == null) {
            return;
        }
        while (!state.passes.isEmpty()) {
            restore(manager);
            state = existingState(manager);
            if (state == null) {
                return;
            }
        }
    }

    /**
     * 与 {@link PortalApertureClipMath#isCenteredApertureCell} 为真时的位置集合完全一致：
     * 仅当 destination 居中于方块层时，(u, v) 经 {@code blockAt(dest, u, v, 0.0)} 映射出的门洞格集合。
     */
    public static List<BlockPos> destinationApertureCells(PortalGeometry destination) {
        if (destination == null || !PortalApertureCells.isCenteredOnBlockLayer(destination)) {
            return List.of();
        }
        int width = (int) Math.round(destination.width());
        int height = (int) Math.round(destination.height());
        if (width <= 0 || height <= 0) {
            return List.of();
        }
        List<BlockPos> cells = new ArrayList<>(width * height);
        Set<BlockPos> seen = new LinkedHashSet<>();
        for (int u = 0; u < width; u++) {
            for (int v = 0; v < height; v++) {
                BlockPos pos = PortalApertureCells.blockAt(destination, u, v, 0.0);
                if (seen.add(pos)) {
                    cells.add(pos);
                }
            }
        }
        return List.copyOf(cells);
    }

    /** 与 PortalApertureClipMath.build 同源的门洞格候选超集（含歧义格，查询时由 planeAt 精确排除）。 */
    private static List<BlockPos> planeCandidates(Level level) {
        ResourceKey<Level> dimension = level.dimension();
        long gameTime = level.getGameTime();
        List<BlockPos> cached = cachedPlaneCandidates;
        if (dimension.equals(cachedPlaneDimension) && gameTime == cachedPlaneGameTime) {
            return cached;
        }
        Set<BlockPos> cells = new LinkedHashSet<>();
        for (var link : ClientPortalCache.links()) {
            if (link == null || !link.dimA().equals(dimension) || !link.dimB().equals(dimension)) {
                continue;
            }
            addEndpointCells(link.a(), dimension, cells);
            addEndpointCells(link.b(), dimension, cells);
        }
        List<BlockPos> result = List.copyOf(cells);
        cachedPlaneDimension = dimension;
        cachedPlaneCandidates = result;
        cachedPlaneGameTime = gameTime;
        return result;
    }

    private static void addEndpointCells(com.aeroportal.portal.PortalEndpoint endpoint,
                                         ResourceKey<Level> dimension, Set<BlockPos> out) {
        PortalGeometry geometry = endpoint.resolveOrEmpty(FRAME_PROVIDER).orElse(null);
        if (geometry == null || !PortalApertureCells.isCenteredOnBlockLayer(geometry)) {
            return;
        }
        int width = (int) Math.round(geometry.width());
        int height = (int) Math.round(geometry.height());
        for (int u = 0; u < width; u++) {
            for (int v = 0; v < height; v++) {
                out.add(PortalApertureCells.blockAt(geometry, u, v, 0.0));
            }
        }
    }

    private static Model clippedModel(Model fullModel, boolean keepUpper, boolean seamOnly) {
        Model[] variants;
        synchronized (SHAFT_MODELS) {
            variants = SHAFT_MODELS.get(fullModel);
            if (variants == null) {
                Model upper = ShaftHalfModel.clip(fullModel, true);
                Model lower = ShaftHalfModel.clip(fullModel, false);
                Model seam = ShaftHalfModel.seamOnly(fullModel);
                variants = new Model[]{upper == fullModel ? null : upper,
                        lower == fullModel ? null : lower,
                        seam == fullModel ? null : seam};
                SHAFT_MODELS.put(fullModel, variants);
            }
        }
        Model result = variants[seamOnly ? 2 : keepUpper ? 0 : 1];
        return result == null ? fullModel : result;
    }

    private static ManagerState state(VisualizationManager manager) {
        synchronized (MANAGERS) {
            return MANAGERS.computeIfAbsent(manager, ignored -> new ManagerState());
        }
    }

    private static ManagerState existingState(VisualizationManager manager) {
        synchronized (MANAGERS) {
            return MANAGERS.get(manager);
        }
    }

    private static void removeEmptyState(VisualizationManager manager, ManagerState state) {
        if (!state.passes.isEmpty() || !state.currentModels.isEmpty()) {
            return;
        }
        synchronized (MANAGERS) {
            MANAGERS.remove(manager, state);
        }
    }

    private static boolean isVisible(dev.engine_room.flywheel.api.instance.Instance instance) {
        var handle = instance.handle();
        if (handle instanceof dev.engine_room.flywheel.backend.engine.InstanceHandleImpl<?> impl) {
            Object state = impl.state;
            return state != null
                    && !(state instanceof dev.engine_room.flywheel.backend.engine.InstanceHandleImpl.Hidden<?>)
                    && !(state instanceof dev.engine_room.flywheel.backend.engine.InstanceHandleImpl.Deleted<?>);
        }
        return handle.isVisible();
    }

    private record Migration(InstancerProvider provider, InstanceType<RotatingInstance> type,
                             Model previousModel, RotatingInstance instance) {
    }

    private record PassSnapshot(PortalRenderContext.Layer layer, List<BlockPos> candidateCells,
                                List<Migration> migrations) {
    }

    private static final class ManagerState {
        private final Deque<PassSnapshot> passes = new ArrayDeque<>();
        private final Map<RotatingInstance, Model> currentModels = new IdentityHashMap<>();
        private volatile PassSnapshot activeSnapshot;
    }
}
