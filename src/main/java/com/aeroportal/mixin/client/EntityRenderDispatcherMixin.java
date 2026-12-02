package com.aeroportal.mixin.client;

import com.aeroportal.client.PortalRenderContext;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 轻量级实体可见性守卫：仅在离屏传送门 FBO 渲染期间生效，主画面通道零介入。
 *
 * <p>配合 {@link PortalRenderContext} 控制本地玩家第三人称入镜距离阈值（&gt; 1.0 格）
 * 与目的地背侧实体剔除，防止贴脸穿帮和斜裁剪边界实体闪烁。
 */
@Mixin(EntityRenderDispatcher.class)
public abstract class EntityRenderDispatcherMixin {

    @Inject(method = "shouldRender", at = @At("HEAD"), cancellable = true)
    private void aeroportal$filterPortalEntities(Entity entity,
                                                 Frustum frustum,
                                                 double camX,
                                                 double camY,
                                                 double camZ,
                                                 CallbackInfoReturnable<Boolean> cir) {
        if (PortalRenderContext.isRendering() && !PortalRenderContext.shouldRenderClientEntity(entity)) {
            cir.setReturnValue(false);
        }
    }
}
