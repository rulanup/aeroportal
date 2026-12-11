package com.aeroportal.compat.create.bridge.mixin;

import com.aeroportal.compat.create.bridge.FlywheelShaftModelMigration;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.engine_room.flywheel.api.backend.Engine;
import dev.engine_room.flywheel.api.backend.RenderContext;
import dev.engine_room.flywheel.api.task.Plan;
import dev.engine_room.flywheel.impl.visualization.VisualizationManagerImpl;
import dev.engine_room.flywheel.lib.task.SimplePlan;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

/** Runs shaft model migration after Flywheel has rebuilt visuals but before backend frame planning. */
@Pseudo
@Mixin(targets = "dev.engine_room.flywheel.impl.visualization.VisualizationManagerImpl$LateInit",
        remap = false)
public abstract class FlywheelLateInitMixin {

    @Shadow(remap = false) @Final private VisualizationManagerImpl this$0;

    @WrapOperation(
            method = "<init>(Ldev/engine_room/flywheel/impl/visualization/VisualizationManagerImpl;Lnet/minecraft/world/level/LevelAccessor;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Ldev/engine_room/flywheel/api/backend/Engine;createFramePlan()Ldev/engine_room/flywheel/api/task/Plan;",
                    remap = false),
            remap = false)
    private Plan<RenderContext> aeroportal$clipShaftsAfterVisualUpdates(
            Engine engine, Operation<Plan<RenderContext>> original) {
        Plan<RenderContext> enginePlan = original.call(engine);
        Plan<RenderContext> shaftPlan = SimplePlan.of(
                context -> FlywheelShaftModelMigration.prepare(this$0, context));
        return shaftPlan.then(enginePlan);
    }
}
