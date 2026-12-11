package com.aeroportal.mixin.client;

import com.aeroportal.client.PortalApertureClipContext;
import com.mojang.blaze3d.vertex.VertexSorting;
import java.util.List;
import net.minecraft.client.renderer.SectionBufferBuilderPack;
import net.minecraft.client.renderer.chunk.RenderChunkRegion;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import net.minecraft.core.SectionPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(SectionCompiler.class)
public abstract class SectionCompilerPortalClipMixin {

    @Inject(method = "compile(Lnet/minecraft/core/SectionPos;Lnet/minecraft/client/renderer/chunk/RenderChunkRegion;"
                    + "Lcom/mojang/blaze3d/vertex/VertexSorting;Lnet/minecraft/client/renderer/SectionBufferBuilderPack;"
                    + "Ljava/util/List;)Lnet/minecraft/client/renderer/chunk/SectionCompiler$Results;",
            at = @At("HEAD"))
    private void aeroportal$beginSectionClip(SectionPos sectionPos, RenderChunkRegion region,
                                             VertexSorting sorting, SectionBufferBuilderPack buffers,
                                             List<?> additionalRenderers,
                                             CallbackInfoReturnable<?> cir) {
        PortalApertureClipContext.beginSection(sectionPos, region);
    }

    @Inject(method = "compile(Lnet/minecraft/core/SectionPos;Lnet/minecraft/client/renderer/chunk/RenderChunkRegion;"
                    + "Lcom/mojang/blaze3d/vertex/VertexSorting;Lnet/minecraft/client/renderer/SectionBufferBuilderPack;"
                    + "Ljava/util/List;)Lnet/minecraft/client/renderer/chunk/SectionCompiler$Results;",
            at = @At("RETURN"))
    private void aeroportal$endSectionClip(SectionPos sectionPos, RenderChunkRegion region,
                                           VertexSorting sorting, SectionBufferBuilderPack buffers,
                                           List<?> additionalRenderers,
                                           CallbackInfoReturnable<?> cir) {
        PortalApertureClipContext.endSection();
    }
}
