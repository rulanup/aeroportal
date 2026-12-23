package com.aeroportal.compat.create.bridge.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import com.aeroportal.compat.pipe.PipeLinks;
import net.createmod.catnip.math.BlockFace;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.LevelAccessor;

@Pseudo
@Mixin(targets = "com.simibubi.create.content.fluids.pump.PumpBlockEntity", remap = false)
abstract class PumpPortalMixin {
    @Inject(method = "hasReachedValidEndpoint", at = @At("HEAD"), cancellable = true)
    private void aeroportal$port(LevelAccessor level, BlockFace face, boolean pull, CallbackInfoReturnable<Boolean> cir) {
        if (level instanceof ServerLevel server && PipeLinks.reserved(server, face.getPos(), face.getFace())) {
            cir.setReturnValue(true);
        }
    }
}
