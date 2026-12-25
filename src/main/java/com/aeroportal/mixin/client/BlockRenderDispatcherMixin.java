package com.aeroportal.mixin.client;

import com.aeroportal.client.PortalApertureClipContext;
import com.aeroportal.client.PortalApertureVertexConsumer;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.block.BlockRenderDispatcher;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.client.model.data.ModelData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(BlockRenderDispatcher.class)
public abstract class BlockRenderDispatcherMixin {

    private static final String AEROPORTAL$RENDER_BATCHED = "renderBatched(Lnet/minecraft/world/level/block/state/BlockState;"
            + "Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/BlockAndTintGetter;"
            + "Lcom/mojang/blaze3d/vertex/PoseStack;Lcom/mojang/blaze3d/vertex/VertexConsumer;Z"
            + "Lnet/minecraft/util/RandomSource;Lnet/neoforged/neoforge/client/model/data/ModelData;"
            + "Lnet/minecraft/client/renderer/RenderType;)V";

    @Inject(method = AEROPORTAL$RENDER_BATCHED, at = @At("HEAD"))
    private void aeroportal$selectAperturePlane(BlockState state, BlockPos position,
                                                 BlockAndTintGetter level, PoseStack poseStack,
                                                 VertexConsumer consumer, boolean checkSides,
                                                 RandomSource random, ModelData modelData,
                                                 RenderType renderType, CallbackInfo ci) {
        PortalApertureClipContext.beginBlock(position, state.hasBlockEntity());
    }

    @ModifyArg(method = AEROPORTAL$RENDER_BATCHED,
            at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/block/ModelBlockRenderer;"
                    + "tesselateBlock(Lnet/minecraft/world/level/BlockAndTintGetter;"
                    + "Lnet/minecraft/client/resources/model/BakedModel;"
                    + "Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/core/BlockPos;"
                    + "Lcom/mojang/blaze3d/vertex/PoseStack;Lcom/mojang/blaze3d/vertex/VertexConsumer;"
                    + "ZLnet/minecraft/util/RandomSource;JILnet/neoforged/neoforge/client/model/data/ModelData;"
                    + "Lnet/minecraft/client/renderer/RenderType;)V"),
            index = 5)
    private VertexConsumer aeroportal$clipBakedModel(VertexConsumer consumer) {
        PortalApertureClipContext.Target target = PortalApertureClipContext.currentTarget();
        if (target == null) {
            return consumer;
        }
        PortalApertureVertexConsumer clipped = new PortalApertureVertexConsumer(
                consumer, target.plane(), target.sectionOrigin());
        PortalApertureClipContext.setConsumer(clipped);
        return clipped;
    }

    @Inject(method = AEROPORTAL$RENDER_BATCHED, at = @At("RETURN"))
    private void aeroportal$clearAperturePlane(BlockState state, BlockPos position,
                                                BlockAndTintGetter level, PoseStack poseStack,
                                                VertexConsumer consumer, boolean checkSides,
                                                RandomSource random, ModelData modelData,
                                                RenderType renderType, CallbackInfo ci) {
        PortalApertureClipContext.endBlock(position);
    }
}
