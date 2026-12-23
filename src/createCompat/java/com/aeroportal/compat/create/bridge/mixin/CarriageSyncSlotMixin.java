package com.aeroportal.compat.create.bridge.mixin;

import com.aeroportal.compat.create.bridge.CarriageSlots;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.simibubi.create.content.trains.entity.Carriage;
import com.simibubi.create.content.trains.entity.CarriageContraptionEntity;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "com.simibubi.create.content.trains.entity.CarriageSyncData", remap = false)
abstract class CarriageSyncSlotMixin {
    // One client can tick both physical entities, but they share a single set of wheels.
    // If only the rear is tracked, it still has to advance the carriage on its own.
    @Inject(method = "approach", at = @At("HEAD"), cancellable = true)
    private void aeroportal$advanceOnce(CarriageContraptionEntity entity, Carriage carriage,
                                        float partial, CallbackInfo ci) {
        var rear = carriage.getDimensionalIfPresent(CarriageSlots.REAR);
        if (rear == null || rear.entity.get() != entity || carriage.train.graph == null) {
            return;
        }
        var front = carriage.getDimensionalIfPresent(entity.level().dimension());
        var sibling = front == null ? null : front.entity.get();
        if (front != null && front.pointsInitialised && CarriageSlots.tracked(entity.level(), sibling)) {
            ci.cancel();
        }
    }

    @WrapOperation(method = {"update", "apply", "approach"}, at = @At(value = "INVOKE",
            target = "Lcom/simibubi/create/content/trains/entity/Carriage;getDimensional(Lnet/minecraft/world/level/Level;)Lcom/simibubi/create/content/trains/entity/Carriage$DimensionalCarriageEntity;"))
    private Carriage.DimensionalCarriageEntity aeroportal$local(Carriage carriage, Level level,
            Operation<Carriage.DimensionalCarriageEntity> original,
            @Local(argsOnly = true) CarriageContraptionEntity entity) {
        return CarriageSlots.forEntity(carriage, entity);
    }
}
