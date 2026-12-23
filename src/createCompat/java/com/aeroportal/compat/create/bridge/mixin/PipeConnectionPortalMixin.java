package com.aeroportal.compat.create.bridge.mixin;

import net.minecraft.core.Direction;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import com.aeroportal.compat.create.bridge.CreatePipes;
import com.aeroportal.compat.pipe.PipeLinks;
import com.simibubi.create.content.fluids.FlowSource;
import com.simibubi.create.content.fluids.OpenEndedPipe;
import net.neoforged.neoforge.fluids.capability.IFluidHandler;
import java.util.Optional;
import net.createmod.catnip.math.BlockFace;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Shadow;

@Pseudo
@Mixin(targets = "com.simibubi.create.content.fluids.PipeConnection", remap = false)
abstract class PipeConnectionPortalMixin implements CreatePipes.Outlet {
    @Shadow public Direction side;
    @Shadow private Optional<FlowSource> source;

    // Borrow the actual pipe's serialized open-end tank, including its partial
    // bucket. The portal itself never owns or duplicates fluid.
    @Override
    public IFluidHandler aeroportal$openOutlet() {
        return source.orElse(null) instanceof OpenEndedPipe end && end.getWorld() != null
                ? end.provideHandler().getCapability() : null;
    }

    @Inject(method = "determineSource", at = @At("HEAD"), cancellable = true)
    private void aeroportal$source(Level level, BlockPos pos, CallbackInfoReturnable<Boolean> cir) {
        if (level instanceof ServerLevel server && PipeLinks.reserved(server, pos, side)) {
            source = Optional.of(new CreatePipes.Source(server, new BlockFace(pos, side)));
            cir.setReturnValue(true);
        }
    }
}
