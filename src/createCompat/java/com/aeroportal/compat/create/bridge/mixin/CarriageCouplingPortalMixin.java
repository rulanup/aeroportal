package com.aeroportal.compat.create.bridge.mixin;

import com.aeroportal.compat.create.bridge.CarriageSlots;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.simibubi.create.content.trains.entity.Carriage;
import net.minecraft.core.Position;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

/** Do not stretch a cable across a virtual edge or to a hidden sibling from another pass. */
@Pseudo
@Mixin(targets = "com.simibubi.create.content.trains.entity.CarriageCouplingRenderer", remap = false)
abstract class CarriageCouplingPortalMixin {
    @WrapOperation(method = "renderAll", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/phys/Vec3;closerThan(Lnet/minecraft/core/Position;D)Z"))
    private static boolean aeroportal$localCoupling(Vec3 anchor, Position camera, double distance,
            Operation<Boolean> original, @Local(ordinal = 0) Carriage first, @Local(ordinal = 1) Carriage second,
            @Local(ordinal = 2) Vec3 other) {
        return original.call(anchor, camera, distance) && CarriageSlots.localCoupling(first, second, anchor, other);
    }
}
