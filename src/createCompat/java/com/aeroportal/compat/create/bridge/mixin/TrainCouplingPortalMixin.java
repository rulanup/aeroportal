package com.aeroportal.compat.create.bridge.mixin;

import com.aeroportal.compat.create.bridge.CarriageSlots;
import com.aeroportal.compat.create.bridge.CreateRailPortals;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.simibubi.create.content.trains.entity.Carriage;
import com.simibubi.create.content.trains.entity.Train;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "com.simibubi.create.content.trains.entity.Train", remap = false)
abstract class TrainCouplingPortalMixin {
    // As for a cross-dimensional coupler, leave actual=target while the coupling straddles
    // the jump. Once both bogeys are local, measure the previous car's trailing side.
    @WrapOperation(method = "tick", at = @At(value = "INVOKE", ordinal = 1,
            target = "Lcom/simibubi/create/content/trains/entity/Carriage;getDimensionalIfPresent(Lnet/minecraft/resources/ResourceKey;)Lcom/simibubi/create/content/trains/entity/Carriage$DimensionalCarriageEntity;"))
    private Carriage.DimensionalCarriageEntity aeroportal$trailingSide(Carriage previous, ResourceKey<Level> key,
            Operation<Carriage.DimensionalCarriageEntity> original) {
        Train train = (Train) (Object) this;
        int index = train.carriages.indexOf(previous);
        if (CreateRailPortals.INSTANCE.hasCrossings()
                && index >= 0 && index < train.carriageSpacing.size() && CarriageSlots.between(train.graph,
                train.carriages.get(index + 1).getLeadingPoint(), previous.getTrailingPoint(),
                train.carriageSpacing.get(index) + 2) != null) {
            return null;
        }
        return original.call(previous, CarriageSlots.split(previous) ? CarriageSlots.REAR : key);
    }

    // A second train performing its own collision scan must not hit a phantom line
    // between the split carriage's wheels, nor a coupler spanning a portal.
    @WrapOperation(method = "findCollidingTrain", at = @At(value = "INVOKE", ordinal = 0,
            target = "Ljava/lang/Object;equals(Ljava/lang/Object;)Z"))
    private boolean aeroportal$continuousSegment(Object a, Object b, Operation<Boolean> original,
            @Local Carriage other, @Local boolean betweenBits) {
        if (!original.call(a, b) || CarriageSlots.split(other)) {
            return false;
        }
        if (!betweenBits || other.train.graph == null) {
            return true;
        }
        int index = other.train.carriages.indexOf(other);
        if (index <= 0) {
            return true;
        }
        Carriage previous = other.train.carriages.get(index - 1);
        return !CarriageSlots.split(previous) && (!CreateRailPortals.INSTANCE.hasCrossings()
                || CarriageSlots.between(other.train.graph,
                other.getLeadingPoint(), previous.getTrailingPoint(), other.train.carriageSpacing.get(index - 1) + 2) == null);
    }

    // Vanilla Create also skips collision rays spanning two dimensions.
    @Inject(method = "collideWithOtherTrains", at = @At("HEAD"), cancellable = true)
    private void aeroportal$localCollisions(Level level, Carriage carriage, CallbackInfo ci) {
        if (CarriageSlots.split(carriage)) {
            ci.cancel();
        }
    }
}
