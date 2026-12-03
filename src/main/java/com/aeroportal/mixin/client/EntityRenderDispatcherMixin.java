package com.aeroportal.mixin.client;

import com.aeroportal.client.PortalRenderContext;
import com.aeroportal.client.PortalRenderHook;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 轻量级实体可见性守卫：仅在离屏传送门 FBO 渲染期间生效，主画面通道零介入。
 *
 * <p>配合 {@link PortalRenderContext}：
 * <ul>
 *   <li>使用未斜切的 {@link PortalRenderContext#standardFrustum()}（外扩 {@code 0.25} 格）做视锥裁剪，
 *       禁止斜近平面把门前 {@code LocalPlayer} 包围盒切掉导致间歇闪烁；</li>
 *   <li>放宽贴脸距离阈值（仅 &le; 0.15 格隐藏）并确保远距离门对仍能在虚拟视锥内渲染门前玩家镜像。</li>
 * </ul>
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
        if (!PortalRenderContext.isRendering()) {
            return;
        }
        Minecraft minecraft = Minecraft.getInstance();
        if (entity == minecraft.player) {
            PortalRenderContext.LocalPlayerDecision decision = PortalRenderContext.evaluateCurrentLocalPlayer(entity);
            if (PortalRenderHook.currentRenderDepth() == 1 && decision != null) {
                boolean sectionCompiled = minecraft.level != null
                        && (minecraft.level.isOutsideBuildHeight(entity.blockPosition().getY())
                                || minecraft.levelRenderer.isSectionCompiled(entity.blockPosition()));
                PortalRenderContext.recordOuterLocalPlayerProbe(decision, sectionCompiled);
            }
            if (decision != null) {
                cir.setReturnValue(decision.shouldRender());
                return;
            }
        }
        if (!PortalRenderContext.shouldRenderClientEntity(entity)) {
            cir.setReturnValue(false);
            return;
        }
        Frustum standard = PortalRenderContext.standardFrustum();
        if (standard != null) {
            if (!PortalRenderContext.shouldPassOffscreenFrustum(
                    standard, entity.getBoundingBoxForCulling(), entity.noCulling)) {
                cir.setReturnValue(false);
                return;
            }
            if (entity == minecraft.player || entity.shouldRender(camX, camY, camZ)) {
                cir.setReturnValue(true);
            }
        }
    }

    /**
     * 离屏通道渲染本地玩家前，临时把投影换成标准透视。
     *
     * <p>斜投影的近平面贴在出口门面上；玩家半身探过门面时，探过去的那半截落在近平面后方会被裁掉。
     * 实体不需要靠近平面做门面遮挡，因此这里单独用标准投影渲染它，返回时立即恢复斜投影。
     */
    @Inject(method = "render", at = @At("HEAD"))
    private void aeroportal$beginUnclippedLocalPlayerRender(Entity entity, double x, double y, double z,
                                                            float yRot, float partialTick,
                                                            com.mojang.blaze3d.vertex.PoseStack poseStack,
                                                            net.minecraft.client.renderer.MultiBufferSource bufferSource,
                                                            int packedLight, CallbackInfo ci) {
        if (entity == Minecraft.getInstance().player) {
            PortalRenderHook.beginUnclippedLocalPlayerProjection();
        }
    }

    @Inject(method = "render", at = @At("RETURN"))
    private void aeroportal$endUnclippedLocalPlayerRender(Entity entity, double x, double y, double z,
                                                          float yRot, float partialTick,
                                                          com.mojang.blaze3d.vertex.PoseStack poseStack,
                                                          net.minecraft.client.renderer.MultiBufferSource bufferSource,
                                                          int packedLight, CallbackInfo ci) {
        if (entity == Minecraft.getInstance().player) {
            PortalRenderHook.endUnclippedLocalPlayerProjection();
        }
    }
}
