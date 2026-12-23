package com.aeroportal.compat.create.bridge.mixin;

import com.aeroportal.compat.create.bridge.CreateRailPortals;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.simibubi.create.content.trains.entity.Carriage;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

@Pseudo
@Mixin(targets = "com.simibubi.create.content.trains.entity.Carriage")
abstract class CarriagePivotPortalMixin {
    @WrapOperation(method = "pivoted", remap = false, at = @At(value = "INVOKE",
            target = "Lnet/createmod/catnip/math/VecHelper;lerp(FLnet/minecraft/world/phys/Vec3;Lnet/minecraft/world/phys/Vec3;)Lnet/minecraft/world/phys/Vec3;"))
    private Vec3 aeroportal$projectAtPivot(float fraction, Vec3 wheel, Vec3 pivot, Operation<Vec3> original,
            @Local(argsOnly = true) Carriage.DimensionalCarriageEntity side,
            @Local(argsOnly = true) double offset) {
        // At exactly zero distance Create's offset / distance becomes infinite. The limiting
        // projection follows this mouth's inward track tangent, on either side of the portal.
        if (!Float.isFinite(fraction) && wheel.distanceToSqr(pivot) < 1.0e-12) {
            var inward = CreateRailPortals.INSTANCE.pivotDirection(side);
            if (inward != null) {
                return pivot.add(Vec3.atLowerCornerOf(inward.getNormal()).scale(offset));
            }
        }
        return original.call(fraction, wheel, pivot);
    }
}
