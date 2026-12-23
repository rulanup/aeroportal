package com.aeroportal.compat.create.bridge.mixin;

import com.aeroportal.compat.create.bridge.LiftHost;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.simibubi.create.content.contraptions.elevator.ElevatorPulleyBlock;
import com.simibubi.create.content.contraptions.elevator.ElevatorPulleyBlockEntity;
import com.simibubi.create.content.processing.burner.ScrollInstance;
import dev.engine_room.flywheel.api.visualization.VisualizationContext;
import dev.engine_room.flywheel.lib.instance.TransformedInstance;
import dev.engine_room.flywheel.lib.visual.util.InstanceRecycler;
import net.createmod.catnip.math.AngleHelper;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "com.simibubi.create.content.contraptions.elevator.ElevatorPulleyVisual", remap = false)
abstract class LiftBeltVisualMixin {
    @Unique private ElevatorPulleyBlockEntity aeroportal$pulley;
    @Shadow private float lastOffset;
    @Shadow @Final private InstanceRecycler<ScrollInstance> belt;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void aeroportal$remember(VisualizationContext ctx, ElevatorPulleyBlockEntity be, float pt, CallbackInfo ci) {
        aeroportal$pulley = be;
        lastOffset = Float.NaN;
    }

    @WrapOperation(method = "animateBelt", at = @At(value = "INVOKE",
            target = "Lcom/simibubi/create/content/processing/burner/ScrollInstance;shift(FFF)Lcom/simibubi/create/content/processing/burner/ScrollInstance;"))
    private ScrollInstance aeroportal$belt(ScrollInstance part, float x, float y, float z, Operation<ScrollInstance> original,
                                          @Local(argsOnly = true) float offset) {
        if (aeroportal$pulley != null) {
            var path = LiftHost.of(aeroportal$pulley).path();
            if (path != null) {
                float angle = AngleHelper.horizontalAngle(aeroportal$pulley.getBlockState().getValue(ElevatorPulleyBlock.HORIZONTAL_FACING));
                var shaft = path.segment(-y);
                // Flywheel owns all allocation and deletion. At most one model per crossed
                // aperture needs a second transform, in a different physical shaft.
                var other = path.otherBeltShaft(-y);
                if (other != null) {
                    var delta = other.top().subtract(path.motor());
                    var projected = belt.get().position(part.x, part.y, part.z);
                    projected.rotation.rotationY((float) Math.toRadians(angle + other.angle()));
                    projected.shift(x + delta.getX(), y + delta.getY(), z + delta.getZ());
                    projected.offsetV = offset;
                    projected.setChanged();
                }
                part.rotation.rotationY((float) Math.toRadians(angle + shaft.angle()));
                if (shaft != path.shafts().getFirst()) {
                    var delta = shaft.top().subtract(path.motor());
                    return original.call(part, x + delta.getX(), y + delta.getY(), z + delta.getZ());
                }
            }
        }
        return original.call(part, x, y, z);
    }

    @WrapOperation(method = "animateMagnet", at = @At(value = "INVOKE",
            target = "Ldev/engine_room/flywheel/lib/instance/TransformedInstance;setChanged()V"))
    private void aeroportal$magnet(TransformedInstance part, Operation<Void> original,
                                    @Local(argsOnly = true) float offset) {
        if (aeroportal$pulley != null) {
            var path = LiftHost.of(aeroportal$pulley).path();
            if (path != null && path.remote(offset - 1)) {
                var shaft = path.segment(offset);
                var delta = shaft.top().subtract(path.motor());
                part.pose.translateLocal(delta.getX(), delta.getY(), delta.getZ())
                        .translate(.5f, 0, .5f).rotateY((float) Math.toRadians(shaft.angle())).translate(-.5f, 0, -.5f);
            }
        }
        original.call(part);
    }
}
