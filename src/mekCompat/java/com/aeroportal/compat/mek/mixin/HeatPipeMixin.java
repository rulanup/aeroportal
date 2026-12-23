package com.aeroportal.compat.mek.mixin;

import net.minecraft.core.Direction;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import com.aeroportal.compat.pipe.PipeLinks;
import mekanism.api.heat.IHeatHandler;
import mekanism.common.capabilities.Capabilities;
import mekanism.common.content.network.transmitter.ThermodynamicConductor;

@Pseudo
@Mixin(targets = "mekanism.common.content.network.transmitter.ThermodynamicConductor", remap = false)
abstract class HeatPipeMixin {
    @Inject(method = "getAdjacent", at = @At("RETURN"), cancellable = true)
    private void aeroportal$otherEnd(Direction side, CallbackInfoReturnable<IHeatHandler> cir) {
        if (cir.getReturnValue() != null) return;
        var tx = (ThermodynamicConductor) (Object) this;
        var other = PipeLinks.peer(tx.getLevel(), tx.getBlockPos(), side);
        if (other == null) return;
        var face = other.face();
        cir.setReturnValue(face.level().getCapability(Capabilities.HEAT, face.pos(), face.side()));
    }
}
