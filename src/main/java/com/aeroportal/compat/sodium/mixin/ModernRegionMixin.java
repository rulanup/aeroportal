package com.aeroportal.compat.sodium.mixin;

import com.aeroportal.compat.sodium.SodiumPortalPass;
import net.caffeinemc.mods.sodium.client.gl.device.MultiDrawBatch;
import net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegion;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** 0.8.12 caches face masks and draw ranges per region. Those depend on the eye. */
@Mixin(value = RenderRegion.class, remap = false)
public abstract class ModernRegionMixin {
    @Inject(method = "getCachedBatch", at = @At("HEAD"), cancellable = true)
    private void aeroportal$portalBatch(TerrainRenderPass layer, CallbackInfoReturnable<MultiDrawBatch> result) {
        var pass = SodiumPortalPass.current();
        if (pass != null && pass.uses((RenderRegion) (Object) this)) {
            result.setReturnValue(pass.scratchBatch());
        }
    }
}
