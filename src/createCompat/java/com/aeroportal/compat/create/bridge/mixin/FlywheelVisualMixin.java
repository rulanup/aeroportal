package com.aeroportal.compat.create.bridge.mixin;

import com.aeroportal.client.ClientPortalApertureClip;
import com.aeroportal.client.PortalApertureClipMath;
import com.aeroportal.client.PortalRenderContext;
import com.aeroportal.compat.create.bridge.FlywheelShaftModelMigration;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.simibubi.create.content.kinetics.base.KineticBlockEntityVisual;
import com.simibubi.create.content.kinetics.simpleRelays.ShaftBlock;
import dev.engine_room.flywheel.api.backend.Engine;
import dev.engine_room.flywheel.api.backend.RenderContext;
import dev.engine_room.flywheel.api.instance.Instance;
import dev.engine_room.flywheel.api.instance.InstanceHandle;
import dev.engine_room.flywheel.api.visual.Visual;
import dev.engine_room.flywheel.api.visualization.VisualizationManager;
import dev.engine_room.flywheel.backend.engine.InstanceHandleImpl;
import dev.engine_room.flywheel.impl.visualization.VisualManagerImpl;
import dev.engine_room.flywheel.impl.visualization.storage.BlockEntityStorage;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Vec3i;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Clips Create's single-cell shafts to the portal half-space without changing the rotating instance.
 *
 * <p>Half-model migration runs after Flywheel has updated/recreated visuals and before its backend frame plan.
 * The same {@code RotatingInstance} is transferred between backend-native instancers, preserving kinetic state.
 * Unrelated kinetic instances keep their existing back-side policy.
 * <ul>
 *   <li>{@code beginFrame} HEAD：恢复异常遗留状态并筛选普通 kinetic instances；</li>
 *   <li>Flywheel frame plan 之前：同一 RotatingInstance 迁入所需半轴 mesh；</li>
 *   <li>{@code Engine#render} finally：恢复进入本 pass 前的 shaft model。</li>
 * </ul>
 */
@Pseudo
@Mixin(targets = "dev.engine_room.flywheel.impl.visualization.VisualizationManagerImpl", remap = false)
public abstract class FlywheelVisualMixin {

    @Shadow(remap = false) @Final private VisualManagerImpl<BlockEntity, BlockEntityStorage> blockEntities;

    /** 当前 Pass 被本 Mixin 隐藏的实例（identity 语义，同一个 Instance 只记一次）。 */
    @Unique private Set<Instance> aeroportal$hiddenInstances;

    /** {@code -Daeroportal.flywheel.debug=true} 时输出每帧隐藏数量，默认静默。 */
    @Unique private Boolean aeroportal$debug;

    @Unique private int aeroportal$lastLoggedHiddenCount;

    @Unique private String aeroportal$observedBackendState;

    @Unique private static Logger aeroportal$loggerInstance;

    @Inject(
            method = "beginFrame(Ldev/engine_room/flywheel/api/backend/RenderContext;)V",
            at = @At("HEAD"),
            remap = false)
    private void aeroportal$hideBacksideBeforeFramePlan(RenderContext context, CallbackInfo ci) {
        // Previous passes may have exited exceptionally before Engine.render's finally callback.
        FlywheelShaftModelMigration.restoreStale((VisualizationManager) this);
        FlywheelShaftModelMigration.beginPass((VisualizationManager) this, context.level());
        aeroportal$restoreHiddenInstances();
        aeroportal$hideNonShaftBacksideInstances(context);
    }

    @WrapOperation(
            method = "render(Ldev/engine_room/flywheel/api/backend/RenderContext;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Ldev/engine_room/flywheel/api/backend/Engine;render(Ldev/engine_room/flywheel/api/backend/RenderContext;)V",
                    remap = false),
            remap = false)
    private void aeroportal$renderWithPortalVisibility(Engine engine, RenderContext context,
                                                        Operation<Void> original) {
        try {
            original.call(engine, context);
        } finally {
            FlywheelShaftModelMigration.restore((VisualizationManager) this);
            aeroportal$restoreHiddenInstances();
        }
    }

    @Unique
    private void aeroportal$hideNonShaftBacksideInstances(RenderContext context) {
        Level clientLevel = context.level();
        PortalRenderContext.Layer activePass = PortalRenderContext.current();
        if (clientLevel == null || activePass != null && !activePass.sameDimension()) {
            return;
        }
        // Shaft geometry is handled by FlywheelShaftModelMigration; main-view non-shaft behavior stays untouched.
        if (activePass == null || !ClientPortalApertureClip.hasApertures()) {
            return;
        }

        Vec3i renderOrigin = ((VisualizationManager) (Object) this).renderOrigin();
        Vec3 portalCameraPosition = PortalRenderContext.virtualCameraPos();
        Vec3 cameraPosition = portalCameraPosition == null
                ? context.camera().getPosition()
                : portalCameraPosition;

        Set<Instance> hidden = aeroportal$hiddenSet();
        // 原循环只有满足 isCenteredApertureCell(activePass.destination(), pos) 的格子才会隐藏，
        // 用 O(W*H) 门洞格 + visualAtPos 世界坐标 O(1) 反查替代遍历全图 getAllVisuals()。
        for (BlockPos candidate : FlywheelShaftModelMigration.destinationApertureCells(activePass.destination())) {
            Visual visual = this.blockEntities.getStorage().visualAtPos(candidate.asLong());
            if (!(visual instanceof KineticBlockEntityVisual<?> kineticVisual)) {
                continue;
            }

            BlockPos pos = kineticVisual.getVisualPosition().offset(renderOrigin);
            // Never infer a block type from a stale visual after its chunk unloads.
            if (!clientLevel.isLoaded(pos)) {
                continue;
            }
            if (ShaftBlock.isShaft(clientLevel.getBlockState(pos))) {
                continue;
            }

            // Preserve the existing whole-instance policy for unrelated kinetics in active portal passes.
            boolean apertureCell = PortalApertureClipMath.isCenteredApertureCell(
                    activePass.destination(), pos);
            if (!apertureCell || ClientPortalApertureClip.shouldRenderDynamic(
                    clientLevel, pos, cameraPosition)) {
                continue;
            }

            kineticVisual.collectCrumblingInstances(instance -> {
                if (!aeroportal$isVisible(instance)) {
                    return;
                }
                if (aeroportal$debugEnabled() && aeroportal$observedBackendState == null) {
                    aeroportal$observedBackendState = aeroportal$stateName(instance);
                }
                if (hidden.add(instance)) {
                    instance.setVisible(false);
                }
            });
        }

        aeroportal$logHiddenCount(hidden.size());
    }

    @Unique
    private void aeroportal$restoreHiddenInstances() {
        Set<Instance> hidden = this.aeroportal$hiddenInstances;
        if (hidden == null || hidden.isEmpty()) {
            return;
        }
        try {
            for (Instance instance : hidden) {
                // Hidden -> 重新入列；Deleted / 已可见 -> Flywheel 自身的 setVisible(true) 为 no-op。
                instance.setVisible(true);
            }
        } finally {
            hidden.clear();
        }
    }

    /**
     * Flywheel 的 {@code InstanceHandleImpl#isVisible()} 只判断 {@code state instanceof AbstractInstancer}，
     * indirect 后端的 state 是包私有的 {@code IndirectInstancer$InstancePage}，会被恒判为不可见。
     * 这里改成“排除 Hidden / Deleted”的判定，对两种后端都成立。
     */
    @Unique
    private static boolean aeroportal$isVisible(Instance instance) {
        InstanceHandle handle = instance.handle();
        if (handle instanceof InstanceHandleImpl<?> impl) {
            Object state = impl.state;
            if (state == null) {
                return false;
            }
            return !(state instanceof InstanceHandleImpl.Hidden<?>)
                    && !(state instanceof InstanceHandleImpl.Deleted<?>);
        }
        return handle.isVisible();
    }

    @Unique
    private static String aeroportal$stateName(Instance instance) {
        InstanceHandle handle = instance.handle();
        if (handle instanceof InstanceHandleImpl<?> impl) {
            Object state = impl.state;
            return state == null ? "null" : state.getClass().getSimpleName();
        }
        return handle.getClass().getSimpleName();
    }

    @Unique
    private Set<Instance> aeroportal$hiddenSet() {
        Set<Instance> hidden = this.aeroportal$hiddenInstances;
        if (hidden == null) {
            hidden = Collections.newSetFromMap(new IdentityHashMap<>());
            this.aeroportal$hiddenInstances = hidden;
        }
        return hidden;
    }

    @Unique
    private boolean aeroportal$debugEnabled() {
        Boolean cached = this.aeroportal$debug;
        if (cached == null) {
            cached = Boolean.getBoolean("aeroportal.flywheel.debug");
            this.aeroportal$debug = cached;
        }
        return cached;
    }

    @Unique
    private void aeroportal$logHiddenCount(int hiddenCount) {
        if (!aeroportal$debugEnabled() || hiddenCount == this.aeroportal$lastLoggedHiddenCount) {
            return;
        }
        this.aeroportal$lastLoggedHiddenCount = hiddenCount;
        aeroportal$logger().info(
                "[aeroportal] flywheel backside hide: {} instance(s), backendState={}",
                hiddenCount, aeroportal$observedBackendState);
    }

    @Unique
    private static Logger aeroportal$logger() {
        Logger logger = aeroportal$loggerInstance;
        if (logger == null) {
            logger = LoggerFactory.getLogger("aeroportal/flywheel");
            aeroportal$loggerInstance = logger;
        }
        return logger;
    }
}
