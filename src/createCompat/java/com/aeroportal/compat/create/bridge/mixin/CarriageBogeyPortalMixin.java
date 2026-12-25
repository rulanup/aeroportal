package com.aeroportal.compat.create.bridge.mixin;

import com.aeroportal.compat.create.bridge.CarriageSlots;
import com.aeroportal.compat.create.bridge.CreateRailPortals;
import com.aeroportal.compat.create.bridge.PortalBogey;
import com.simibubi.create.content.trains.bogey.AbstractBogeyBlock;
import com.simibubi.create.content.trains.entity.CarriageBogey;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets = "com.simibubi.create.content.trains.entity.CarriageBogey", remap = false)
abstract class CarriageBogeyPortalMixin implements PortalBogey {
    @Shadow AbstractBogeyBlock<?> type;

    @Override
    public double aeroportal$wheelSpacing() {
        return type.getWheelPointSpacing();
    }

    // Create treats a null bogey dimension as straddling a portal and suppresses wheel stress.
    @Inject(method = "getDimension", at = @At("RETURN"), cancellable = true)
    private void aeroportal$splitAxle(CallbackInfoReturnable<ResourceKey<Level>> cir) {
        CarriageBogey bogey = (CarriageBogey) (Object) this;
        if (cir.getReturnValue() != null && bogey.carriage != null && bogey.carriage.train != null
                && CreateRailPortals.INSTANCE.hasCrossings()
                && CarriageSlots.between(bogey.carriage.train.graph, bogey.trailing(), bogey.leading(),
                        type.getWheelPointSpacing() + 1) != null) {
            cir.setReturnValue(null);
        }
    }
}
