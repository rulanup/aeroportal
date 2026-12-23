package com.aeroportal.compat.create.bridge.mixin;

import com.aeroportal.compat.create.bridge.CarriageSlots;
import com.aeroportal.compat.create.bridge.CreateRailPortals;
import com.simibubi.create.content.trains.entity.TravellingPoint;
import com.simibubi.create.content.trains.graph.TrackGraph;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.simibubi.create.content.trains.entity.Carriage;
import com.simibubi.create.content.trains.entity.Carriage.DimensionalCarriageEntity;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets = "com.simibubi.create.content.trains.entity.Carriage", remap = false)
abstract class CarriageSlotsMixin {
    @Shadow private Map<ResourceKey<Level>, DimensionalCarriageEntity> entities;

    @Inject(method = "getPresentDimensions", at = @At("RETURN"), cancellable = true)
    private void aeroportal$reportPhysicalWorlds(CallbackInfoReturnable<List<ResourceKey<Level>>> cir) {
        if (entities.containsKey(CarriageSlots.REAR)) {
            cir.setReturnValue(cir.getReturnValue().stream().filter(key -> key != CarriageSlots.REAR).toList());
        }
    }

    @Inject(method = "updateContraptionAnchors", at = @At("HEAD"), cancellable = true)
    private void aeroportal$project(CallbackInfo ci) {
        if (CarriageSlots.update((Carriage) (Object) this, entities)) {
            ci.cancel();
        }
    }

    // A train waiting for the arrival acknowledgement has zero target travel. Create still
    // applies wheel-spacing corrections on curves unless the entire step is held.
    @Inject(method = "travel", at = @At("HEAD"), cancellable = true)
    private void aeroportal$holdDeck(Level level, TrackGraph graph, double distance, TravellingPoint front,
            TravellingPoint back, int type, CallbackInfoReturnable<Double> cir) {
        var car = (Carriage) (Object) this;
        if (level != null && !level.isClientSide() && distance == 0 && CreateRailPortals.INSTANCE.waitingForRider(car.train)) {
            car.manageEntities(level);
            cir.setReturnValue(0.0);
        }
    }

    @Inject(method = "getAnchorDiff", at = @At("HEAD"), cancellable = true)
    private void aeroportal$avoidWorldDistance(CallbackInfoReturnable<Double> cir) {
        Carriage carriage = (Carriage) (Object) this;
        if (CarriageSlots.split(carriage)) {
            cir.setReturnValue((double) carriage.bogeySpacing);
        }
    }

    @WrapOperation(method = "manageEntities", at = @At(value = "INVOKE", target = "Ljava/util/Set;contains(Ljava/lang/Object;)Z"))
    private boolean aeroportal$retainRear(Set<?> dimensions, Object key, Operation<Boolean> original) {
        return key == CarriageSlots.REAR ? CarriageSlots.split((Carriage) (Object) this) : original.call(dimensions, key);
    }

    @WrapOperation(method = "manageEntities", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/MinecraftServer;getLevel(Lnet/minecraft/resources/ResourceKey;)Lnet/minecraft/server/level/ServerLevel;"))
    private ServerLevel aeroportal$physicalWorld(MinecraftServer server, ResourceKey<Level> key,
                                                   Operation<ServerLevel> original) {
        if (key == CarriageSlots.REAR) {
            var rear = entities.get(key);
            if (rear.pivot != null && rear.pivot.dimension != null) {
                key = rear.pivot.dimension;
            } else {
                var node = ((Carriage) (Object) this).getLeadingPoint().node1;
                if (node == null) {
                    return null;
                }
                key = node.getLocation().dimension;
            }
        }
        return original.call(server, key);
    }
}
