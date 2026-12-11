package com.aeroportal.compat.create.bridge;

import com.aeroportal.client.ClientPortalApertureClip;
import com.aeroportal.client.PortalApertureClipMath;
import com.aeroportal.client.PortalRenderContext;
import com.aeroportal.compat.create.bridge.mixin.AbstractVisualAccessor;
import com.aeroportal.compat.create.bridge.mixin.SingleAxisRotatingVisualAccessor;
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
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Vec3i;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.joml.Vector3f;

/** Moves Create's same RotatingInstance between full and half-mesh instancers per portal pass. */
public final class FlywheelShaftModelMigration {

    private static final float AXIS_ALIGNMENT_EPSILON = 1.0e-4f;

    private static final Map<Model, Model[]> SHAFT_MODELS =
            Collections.synchronizedMap(new WeakHashMap<>());

    private static final Map<VisualizationManager, ManagerState> MANAGERS = new IdentityHashMap<>();

    private FlywheelShaftModelMigration() {
    }

    /** Marks each manager frame so even a pass with no matching aperture balances its render hook. */
    public static void beginPass(VisualizationManager manager) {
        if (manager != null) {
            state(manager).passes.push(new PassState(new ArrayList<>()));
        }
    }

    /** Called after Flywheel visual updates/recreation and immediately before its backend frame plan. */
    @SuppressWarnings("unchecked")
    public static void prepare(VisualizationManager manager, RenderContext context) {
        if (manager == null || context == null || context.level() == null) {
            return;
        }
        Level level = context.level();
        PortalRenderContext.Layer activePass = PortalRenderContext.current();
        if (activePass != null && !activePass.sameDimension()) {
            return;
        }
        if (activePass == null && !ClientPortalApertureClip.hasApertures()) {
            return;
        }

        VisualManagerImpl<BlockEntity, BlockEntityStorage> visualManager =
                (VisualManagerImpl<BlockEntity, BlockEntityStorage>) manager.blockEntities();
        BlockEntityStorage storage = visualManager.getStorage();
        Vec3i renderOrigin = manager.renderOrigin();
        ManagerState managerState = existingState(manager);
        if (managerState == null || managerState.passes.isEmpty()) {
            beginPass(manager);
            managerState = state(manager);
        }
        PassState passState = managerState.passes.peek();
        for (Visual visual : storage.getAllVisuals()) {
            if (!(visual instanceof KineticBlockEntityVisual<?> kineticVisual)) {
                continue;
            }
            BlockPos position = kineticVisual.getVisualPosition().offset(renderOrigin);
            if (!level.isLoaded(position) || !ShaftBlock.isShaft(level.getBlockState(position))) {
                continue;
            }

            var shaftClip = ClientPortalApertureClip.shaftClip(level.dimension(), position);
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
            passState.migrations().add(new Migration(provider, type, previousModel, instance));
        }
    }

    /** Restores the most recently submitted portal pass, preserving an enclosing Flywheel pass. */
    public static void restore(VisualizationManager manager) {
        ManagerState managerState = existingState(manager);
        if (managerState == null || managerState.passes.isEmpty()) {
            return;
        }
        PassState pass = managerState.passes.pop();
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

    private record PassState(List<Migration> migrations) {
    }

    private static final class ManagerState {
        private final Deque<PassState> passes = new ArrayDeque<>();
        private final Map<RotatingInstance, Model> currentModels = new IdentityHashMap<>();
    }
}
