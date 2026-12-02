package com.aeroportal.mixin.client;

import com.aeroportal.client.PortalFrustumGuard;
import com.aeroportal.client.PortalRenderHook;
import net.minecraft.client.renderer.culling.Frustum;
import org.joml.FrustumIntersection;
import org.joml.Vector4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 阻断 {@link Frustum#offsetToFullyIncludeCameraCube(int)} 在斜投影/近距离/退化视锥下的无限循环。
 */
@Mixin(Frustum.class)
public abstract class FrustumMixin {

    @Shadow
    @Final
    private FrustumIntersection intersection;

    @Shadow
    private Vector4f viewVector;

    @Shadow
    private double camX;

    @Shadow
    private double camY;

    @Shadow
    private double camZ;

    @Inject(method = "offsetToFullyIncludeCameraCube", at = @At("HEAD"), cancellable = true)
    private void aeroportal$guardOffsetToFullyIncludeCameraCube(int step, CallbackInfoReturnable<Frustum> cir) {
        int maxSteps = PortalRenderHook.isRenderingPortalView()
                ? PortalFrustumGuard.MAX_PORTAL_OFFSET_STEPS
                : PortalFrustumGuard.MAX_DEFAULT_OFFSET_STEPS;
        PortalFrustumGuard.Result adjusted = PortalFrustumGuard.offsetBounded(
                this.intersection, this.camX, this.camY, this.camZ, this.viewVector, step, maxSteps);
        this.camX = adjusted.camX();
        this.camY = adjusted.camY();
        this.camZ = adjusted.camZ();
        cir.setReturnValue((Frustum) (Object) this);
    }
}
