package com.aeroportal.compat.sodium.mixin;

import com.aeroportal.client.PortalRenderHook;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.spongepowered.asm.mixin.Dynamic;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * EntityCulling 1.10.5 augments both targets with the same Cullable methods. Its whitelist runs
 * on the async tracing thread. Override only the result read by this nested render, and do not
 * mark the entity as in the main camera when the secondary entity renderer sees it.
 */
@Mixin(value = {Entity.class, BlockEntity.class}, priority = 1100)
public abstract class EntityCullingViewMixin {
    @Dynamic("Provided by EntityCulling's CullableMixin")
    @ModifyReturnValue(method = "isCulled()Z", at = @At("RETURN"), remap = false)
    private boolean aeroportal$useViewOcclusion(boolean hidden) {
        return hidden && !(RenderSystem.isOnRenderThread() && PortalRenderHook.isRenderingPortalView());
    }

    @Dynamic("Provided by EntityCulling's CullableMixin")
    @Inject(method = "setOutOfCamera(Z)V", at = @At("HEAD"), cancellable = true, remap = false)
    private void aeroportal$preserveMainCamera(boolean out, CallbackInfo ci) {
        if (RenderSystem.isOnRenderThread() && PortalRenderHook.isRenderingPortalView()) ci.cancel();
    }
}
