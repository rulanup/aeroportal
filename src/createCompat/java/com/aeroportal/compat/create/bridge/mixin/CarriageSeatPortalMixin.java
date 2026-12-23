package com.aeroportal.compat.create.bridge.mixin;

import com.aeroportal.compat.create.bridge.CreateRailPortals;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.simibubi.create.content.trains.entity.CarriageContraptionEntity;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;

@Pseudo
@Mixin(targets = "com.simibubi.create.content.trains.entity.Carriage$DimensionalCarriageEntity")
abstract class CarriageSeatPortalMixin {
    @WrapMethod(method = "dismountPlayer", remap = false)
    private void aeroportal$rememberSeat(ServerLevel level, ServerPlayer player, Integer seat, boolean crossing,
                                         Operation<Void> original) {
        if (crossing && seat != null && player.getVehicle() instanceof CarriageContraptionEntity source
                && CreateRailPortals.INSTANCE.beginSeatTransfer(level, player, source, seat)) {
            return;
        }
        original.call(level, player, seat, crossing);
    }
}
