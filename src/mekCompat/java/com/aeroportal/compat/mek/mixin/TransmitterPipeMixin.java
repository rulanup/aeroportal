package com.aeroportal.compat.mek.mixin;

import net.minecraft.core.Direction;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import com.aeroportal.compat.mek.MekPipes;
import com.aeroportal.compat.mek.PortalInventory;
import com.aeroportal.compat.pipe.PipeLinks;
import mekanism.common.content.network.transmitter.LogisticalTransporterBase;
import mekanism.common.content.network.transmitter.MechanicalPipe;
import mekanism.common.content.network.transmitter.Transmitter;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.entity.BlockEntity;

@Pseudo
@Mixin(targets = "mekanism.common.content.network.transmitter.Transmitter", remap = false)
abstract class TransmitterPipeMixin {
    @Inject(method = "isValidAcceptor", at = @At("RETURN"), cancellable = true)
    private void aeroportal$connected(BlockEntity tile, Direction side, CallbackInfoReturnable<Boolean> cir) {
        if (!cir.getReturnValueZ() && MekPipes.compatible((Transmitter<?, ?, ?>) (Object) this, side)) {
            cir.setReturnValue(true);
        }
    }

    @Inject(method = "getAcceptor", at = @At("RETURN"), cancellable = true)
    private void aeroportal$endpoint(Direction side, CallbackInfoReturnable<Object> cir) {
        var tx = (Transmitter<?, ?, ?>) (Object) this;
        if (cir.getReturnValue() != null || !(tx.getLevel() instanceof ServerLevel level)) return;
        var other = PipeLinks.peer(level, tx.getBlockPos(), side);
        if (other == null) return;
        if (tx instanceof LogisticalTransporterBase && MekPipes.compatible(tx, other)) {
            cir.setReturnValue(new PortalInventory(new PipeLinks.Face(level, tx.getBlockPos(), side)));
        } else if (tx instanceof MechanicalPipe && other.kind() == PipeLinks.Kind.CREATE) {
            cir.setReturnValue(other.adapter().fluid(other.face()));
        }
    }
}
