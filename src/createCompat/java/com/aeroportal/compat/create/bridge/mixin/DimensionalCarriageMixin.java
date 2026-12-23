package com.aeroportal.compat.create.bridge.mixin;

import com.aeroportal.compat.create.bridge.TrainRiders;
import com.aeroportal.compat.create.bridge.CreateRailPortals;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.simibubi.create.content.trains.entity.Carriage;
import com.simibubi.create.content.trains.entity.CarriageContraptionEntity;
import java.lang.ref.WeakReference;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(value = Carriage.DimensionalCarriageEntity.class, remap = false)
abstract class DimensionalCarriageMixin {
    @Shadow public WeakReference<CarriageContraptionEntity> entity;
    @Unique private long aeroportal$retryAt;

    @Inject(method = "createEntity", at = @At("HEAD"), cancellable = true)
    private void aeroportal$backoff(Level level, boolean loadPassengers, CallbackInfo ci) {
        if (level.getGameTime() < aeroportal$retryAt) ci.cancel();
    }

    // 6.0.10 installs the weak reference before addFreshEntity and ignores its return value.
    // Keep Create's actual return value. Only the original, registered instance may load seats.
    @WrapOperation(method = "createEntity", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerLevel;addFreshEntity(Lnet/minecraft/world/entity/Entity;)Z"))
    private boolean aeroportal$register(ServerLevel level, Entity candidate, Operation<Boolean> add) {
        var car = (CarriageContraptionEntity) candidate;
        Entity existing = level.getEntity(car.getUUID());
        boolean added = existing == null && add.call(level, candidate);
        if (added && TrainRiders.registered(level, car)) return true;

        // The same UUID on the opposite side is normal. Never adopt a different carriage
        // or a copy made by Entity.changeDimension (it has no server-side Carriage).
        if (existing instanceof CarriageContraptionEntity live && live.getCarriage() != null
                && live.getCarriage() == car.getCarriage() && TrainRiders.registered(level, live)
                && !TrainRiders.ownsSlot(live)) {
            entity = new WeakReference<>(live);
        } else {
            entity.clear();
            CreateRailPortals.INSTANCE.registrationFailed(level, car.getCarriage(),
                    (Carriage.DimensionalCarriageEntity) (Object) this);
            aeroportal$retryAt = level.getGameTime() + 20;
            // Leave non-player NBT intact for Create's retry. A player who already arrived
            // must be free to walk away without being pulled back into a later retry.
            var pending = ((CarriagePassengersAccessor) car.getCarriage()).aeroportal$pendingSeats();
            pending.values().removeIf(tag -> {
                if (!tag.hasUUID("PlayerPassenger")) return false;
                ServerPlayer player = level.getServer().getPlayerList().getPlayer(tag.getUUID("PlayerPassenger"));
                return player != null && player.level() == level && !player.isPassenger();
            });
        }
        return added;
    }

    @Inject(method = "updatePassengerLoadout", at = @At("HEAD"), cancellable = true)
    private void aeroportal$onlyRegistered(CallbackInfo ci) {
        var car = entity.get();
        if (car != null && car.level() instanceof ServerLevel level && !TrainRiders.registered(level, car)) {
            ci.cancel();
        }
    }
}
