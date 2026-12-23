package com.aeroportal.compat.create.bridge.mixin;

import com.aeroportal.compat.create.bridge.CarriageSlots;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.simibubi.create.content.trains.entity.Carriage;
import com.simibubi.create.content.trains.entity.CarriageContraptionEntity;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "com.simibubi.create.content.trains.entity.CarriageContraptionEntity", remap = false)
abstract class CarriageEntitySlotMixin {
    @Inject(method = "setCarriage", at = @At("HEAD"))
    private void aeroportal$uniqueEntity(Carriage carriage, CallbackInfo ci) {
        var entity = (CarriageContraptionEntity) (Object) this;
        if (CarriageSlots.split(carriage) && entity.level() instanceof ServerLevel level
                && level.getEntity(entity.getUUID()) instanceof CarriageContraptionEntity sibling
                && sibling != entity && sibling.getCarriage() == carriage) {
            // Only the two concurrent, separately owned halves of a same-world train
            // need distinct identities. Never rename a failed or unregistered duplicate.
            var primary = carriage.getDimensionalIfPresent(level.dimension());
            var rear = carriage.getDimensionalIfPresent(CarriageSlots.REAR);
            if (primary == null || rear == null) return;
            if (!(primary.entity.get() == sibling && rear.entity.get() == entity
                    || rear.entity.get() == sibling && primary.entity.get() == entity)) return;
            String key = "aeroportal:split/" + carriage.train.id + "/" + carriage.train.carriages.indexOf(carriage);
            UUID other = UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8));
            if (other.equals(sibling.getUUID())) {
                other = UUID.nameUUIDFromBytes((key + "/other").getBytes(StandardCharsets.UTF_8));
            }
            entity.setUUID(other);
        }
    }

    @WrapOperation(method = {"setCarriage", "bindCarriage", "tickContraption", "onClientRemoval"},
            at = @At(value = "INVOKE", target = "Lcom/simibubi/create/content/trains/entity/Carriage;getDimensional(Lnet/minecraft/world/level/Level;)Lcom/simibubi/create/content/trains/entity/Carriage$DimensionalCarriageEntity;"))
    private Carriage.DimensionalCarriageEntity aeroportal$local(Carriage carriage, Level level,
            Operation<Carriage.DimensionalCarriageEntity> original) {
        return CarriageSlots.forEntity(carriage, (CarriageContraptionEntity) (Object) this);
    }
}
