package com.aeroportal.compat.sodium.mixin;

import com.aeroportal.compat.sodium.SodiumPortalPass;
import net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer;
import net.caffeinemc.mods.sodium.client.render.viewport.Viewport;
import net.minecraft.client.Camera;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value = SodiumWorldRenderer.class, remap = false)
public abstract class SodiumWorldRendererMixin {
    // Upload, task scheduling, graph traversal and translucent sort triggers belong to the main frame.
    @Inject(method = "setupTerrain", at = @At("HEAD"), cancellable = true)
    private void aeroportal$keepMainCamera(Camera camera, Viewport viewport, boolean spectator,
                                            boolean immediate, CallbackInfo ci) {
        if (SodiumPortalPass.current() != null) ci.cancel();
    }

    @Inject(method = "isBoxVisible", at = @At("HEAD"), cancellable = true)
    private void aeroportal$virtualVisibility(double x0, double y0, double z0, double x1, double y1, double z1,
                                              CallbackInfoReturnable<Boolean> result) {
        var pass = SodiumPortalPass.current();
        if (pass != null) result.setReturnValue(pass.visible(new AABB(x0, y0, z0, x1, y1, z1)));
    }
}
