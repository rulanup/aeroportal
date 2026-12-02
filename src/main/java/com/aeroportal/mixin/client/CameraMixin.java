package com.aeroportal.mixin.client;

import com.aeroportal.client.PortalRenderContext;
import net.minecraft.client.Camera;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 离屏传送门渲染期间（{@code PortalRenderContext.isRendering()} 为真）放开第一人称视角下的
 * {@code LocalPlayer} 自剔除限制：使 {@link Camera#isDetached()} 仅在离屏通道内返回 {@code true}，
 * 从而在门内（及递归套娃层中）完整渲染本地玩家模型，同时主画面第一人称与手臂渲染完全不受影响。
 */
@Mixin(Camera.class)
public abstract class CameraMixin {

    @Inject(method = "isDetached", at = @At("HEAD"), cancellable = true)
    private void aeroportal$forceDetachedDuringPortalPass(CallbackInfoReturnable<Boolean> cir) {
        if (PortalRenderContext.shouldForceDetachedCamera()) {
            cir.setReturnValue(true);
        }
    }
}
