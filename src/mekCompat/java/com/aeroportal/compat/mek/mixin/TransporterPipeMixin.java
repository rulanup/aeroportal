package com.aeroportal.compat.mek.mixin;

import net.minecraft.core.Direction;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import com.aeroportal.compat.mek.PortalInventory;
import mekanism.api.text.EnumColor;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;

@Pseudo
@Mixin(targets = "mekanism.common.util.TransporterUtils", remap = false)
abstract class TransporterPipeMixin {
    @Inject(method = "canInsert(Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/entity/BlockEntity;Lmekanism/api/text/EnumColor;Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/core/Direction;Z)Z",
            at = @At("RETURN"), cancellable = true)
    private static void aeroportal$target(Level level, BlockPos pos, BlockEntity tile, EnumColor color,
                                            ItemStack stack, Direction side, boolean force, CallbackInfoReturnable<Boolean> cir) {
        if (!cir.getReturnValueZ() && tile == null && !force && PortalInventory.canInsert(level, pos, side, color, stack)) {
            cir.setReturnValue(true);
        }
    }
}
