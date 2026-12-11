package com.aeroportal.compat.create.bridge.mixin;

import com.aeroportal.client.ClientPortalApertureClip;
import com.aeroportal.client.PortalApertureClipMath;
import com.aeroportal.client.PortalApertureVertexConsumer;
import com.aeroportal.client.PortalRenderContext;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.simibubi.create.content.kinetics.base.KineticBlockEntity;
import com.simibubi.create.content.kinetics.simpleRelays.ShaftBlock;
import net.createmod.catnip.render.SuperByteBuffer;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3d;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Portal-plane clipping for Create kinetic renderers that use the BE renderer fallback. */
@Mixin(targets = "com.simibubi.create.content.kinetics.base.KineticBlockEntityRenderer", remap = false)
public abstract class KineticBlockEntityRendererMixin {

    @Inject(
            method = "renderSafe(Lcom/simibubi/create/content/kinetics/base/KineticBlockEntity;FLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;II)V",
            at = @At("HEAD"),
            cancellable = true,
            remap = false)
    private void aeroportal$skipBackFaceKineticBlockEntity(KineticBlockEntity blockEntity,
                                                           float partialTick,
                                                           PoseStack poseStack,
                                                           MultiBufferSource buffer,
                                                           int packedLight,
                                                           int packedOverlay,
                                                           CallbackInfo ci) {
        Level level = blockEntity.getLevel();
        if (level == null) {
            return;
        }

        // Shafts are clipped at the portal plane below. Never cancel the entire shaft renderer.
        if (ShaftBlock.isShaft(blockEntity.getBlockState())) {
            return;
        }

        Vec3 cameraPosition = PortalRenderContext.virtualCameraPos();
        if (cameraPosition == null) {
            Camera camera = Minecraft.getInstance().gameRenderer.getMainCamera();
            cameraPosition = camera.getPosition();
        }
        BlockPos pos = blockEntity.getBlockPos();
        if (!ClientPortalApertureClip.shouldRenderDynamic(level, pos, cameraPosition)) {
            ci.cancel();
        }
    }

    @WrapOperation(
            method = "renderSafe(Lcom/simibubi/create/content/kinetics/base/KineticBlockEntity;FLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;II)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/simibubi/create/content/kinetics/base/KineticBlockEntityRenderer;renderRotatingBuffer(Lcom/simibubi/create/content/kinetics/base/KineticBlockEntity;Lnet/createmod/catnip/render/SuperByteBuffer;Lcom/mojang/blaze3d/vertex/PoseStack;Lcom/mojang/blaze3d/vertex/VertexConsumer;I)V",
                    remap = false),
            remap = false)
    private void aeroportal$clipShaftAtPortalPlane(KineticBlockEntity blockEntity,
                                                   SuperByteBuffer rotatingBuffer,
                                                   PoseStack poseStack,
                                                   VertexConsumer vertexConsumer,
                                                   int packedLight,
                                                   Operation<Void> original) {
        if (!ShaftBlock.isShaft(blockEntity.getBlockState())) {
            original.call(blockEntity, rotatingBuffer, poseStack, vertexConsumer, packedLight);
            return;
        }

        Level level = blockEntity.getLevel();
        BlockPos pos = blockEntity.getBlockPos();
        PortalApertureClipMath.ShaftClip shaftClip = level == null
                ? null : ClientPortalApertureClip.shaftClip(level.dimension(), pos);
        if (shaftClip == null) {
            original.call(blockEntity, rotatingBuffer, poseStack, vertexConsumer, packedLight);
            return;
        }

        Vec3 cameraPosition = PortalRenderContext.virtualCameraPos();
        if (cameraPosition == null) {
            Camera camera = Minecraft.getInstance().gameRenderer.getMainCamera();
            cameraPosition = camera.getPosition();
        }
        // Create's SuperByteBuffer has already transformed vertices into camera-relative space.
        // The exact fractional camera origin reconstructs world positions for clipping and is
        // subtracted again when the surviving vertices are sent to the original consumer.
        PortalApertureVertexConsumer clipped = new PortalApertureVertexConsumer(vertexConsumer,
                shaftClip.plane(), new Vector3d(cameraPosition.x, cameraPosition.y, cameraPosition.z),
                shaftClip.seamOnly());
        try {
            original.call(blockEntity, rotatingBuffer, poseStack, clipped, packedLight);
        } finally {
            clipped.finish();
        }
    }
}
