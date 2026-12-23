package com.aeroportal.compat.create.bridge.mixin;

import net.minecraft.core.Direction;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import com.aeroportal.compat.pipe.PipeLinks;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.block.state.BlockState;

@Pseudo
@Mixin(targets = "com.simibubi.create.content.fluids.pipes.FluidPipeBlock", remap = false)
abstract class FluidPipePortalMixin {
    @Inject(method = "canConnectTo", at = @At("RETURN"), cancellable = true)
    private static void aeroportal$join(BlockAndTintGetter world, BlockPos pos, BlockState state, Direction side,
                                        CallbackInfoReturnable<Boolean> cir) {
        if (!cir.getReturnValueZ() && world instanceof ServerLevel level
                && PipeLinks.peer(level, pos.relative(side.getOpposite()), side) != null) {
            cir.setReturnValue(true);
        }
    }
}
