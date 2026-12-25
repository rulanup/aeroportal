package com.aeroportal.compat.iris.mixin;

import com.aeroportal.compat.iris.IrisPortal;
import com.aeroportal.compat.sodium.SodiumPortalPass;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import net.minecraft.client.Camera;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.culling.Frustum;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Keep Iris's pack-specific projection, depth copy, mipmaps and shadow composite. Only
 * substitute the geometry source where there is no local ClientLevel for the destination. */
@Pseudo
@Mixin(targets = "net.irisshaders.iris.shadows.ShadowRenderer", remap = false)
abstract class ShadowViewMixin {
    @Shadow public static Matrix4f MODELVIEW;
    @Shadow public static Matrix4f PROJECTION;
    @Shadow public static Frustum FRUSTUM;
    @Shadow @Final private boolean shouldRenderTerrain;
    @Shadow @Final private boolean shouldRenderTranslucent;

    @WrapWithCondition(method = "renderShadows", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/LevelRenderer;needsUpdate()V"))
    private boolean aeroportal$keepMainGraph(LevelRenderer renderer) {
        return !IrisPortal.inView();
    }

    @WrapWithCondition(method = "renderShadows", at = @At(value = "INVOKE",
            target = "Lnet/irisshaders/iris/mixin/LevelRendererAccessor;invokeSetupRender(Lnet/minecraft/client/Camera;Lnet/minecraft/client/renderer/culling/Frustum;ZZ)V"))
    private boolean aeroportal$setup(@Coerce Object renderer, Camera camera, Frustum frustum,
                                     boolean captured, boolean spectator) {
        if (IrisPortal.remote() != null) return false;
        if (IrisPortal.inView()) SodiumPortalPass.prepareShadow(frustum);
        return true;
    }

    @ModifyExpressionValue(method = "renderShadows", at = {
            @At(value = "FIELD", target = "Lnet/irisshaders/iris/shadows/ShadowRenderer;shouldRenderTerrain:Z"),
            @At(value = "FIELD", target = "Lnet/irisshaders/iris/shadows/ShadowRenderer;shouldRenderTranslucent:Z"),
            @At(value = "FIELD", target = "Lnet/irisshaders/iris/shadows/ShadowRenderer;shouldRenderEntities:Z"),
            @At(value = "FIELD", target = "Lnet/irisshaders/iris/shadows/ShadowRenderer;shouldRenderPlayer:Z"),
            @At(value = "FIELD", target = "Lnet/irisshaders/iris/shadows/ShadowRenderer;shouldRenderBlockEntities:Z"),
            @At(value = "FIELD", target = "Lnet/irisshaders/iris/shadows/ShadowRenderer;shouldRenderLightBlockEntities:Z")
    }, require = 6)
    private boolean aeroportal$nativeCasters(boolean enabled) {
        return enabled && IrisPortal.remote() == null;
    }

    @Inject(method = "renderShadows", at = @At(value = "INVOKE",
            target = "Lnet/irisshaders/iris/shadows/ShadowRenderer;copyPreTranslucentDepth(Lnet/irisshaders/iris/mixin/LevelRendererAccessor;)V"))
    private void aeroportal$solid(CallbackInfo ci) {
        if (shouldRenderTerrain) IrisPortal.drawShadow(false, MODELVIEW, PROJECTION, FRUSTUM);
    }

    @Inject(method = "renderShadows", at = @At(value = "INVOKE",
            target = "Lnet/irisshaders/iris/gl/IrisRenderSystem;restorePlayerProjection()V"))
    private void aeroportal$water(CallbackInfo ci) {
        if (shouldRenderTranslucent) IrisPortal.drawShadow(true, MODELVIEW, PROJECTION, FRUSTUM);
    }
}
