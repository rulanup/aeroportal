package com.aeroportal.compat.sodium.mixin;

import com.aeroportal.client.ClientPortalApertureClip;
import com.aeroportal.client.PortalApertureClipContext;
import com.aeroportal.client.PortalApertureClipMath;
import com.aeroportal.compat.sodium.ApertureQuad;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.ChunkBuildBuffers;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.pipeline.BlockRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.material.Material;
import net.caffeinemc.mods.sodium.client.render.chunk.translucent_sorting.TranslucentGeometryCollector;
import net.caffeinemc.mods.sodium.client.render.frapi.mesh.MutableQuadViewImpl;
import net.caffeinemc.mods.sodium.client.world.LevelSlice;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import org.joml.Vector3f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Worker-local state. Clip after AO, before Sodium collects translucent quads or packs its vertices. */
@Mixin(value = BlockRenderer.class, remap = false)
public abstract class BlockRendererMixin {
    @Shadow @Final private Vector3f posOffset;
    @Shadow private void bufferQuad(MutableQuadViewImpl quad, float[] brightness, Material material) {
        throw new AssertionError();
    }

    @Unique private ResourceKey<Level> aeroportal$dimension;
    @Unique private PortalApertureClipMath.Plane aeroportal$plane;
    @Unique private int aeroportal$baseX, aeroportal$baseY, aeroportal$baseZ;

    @Inject(method = "prepare", at = @At("HEAD"))
    private void aeroportal$prepare(ChunkBuildBuffers buffers, LevelSlice slice,
                                    TranslucentGeometryCollector collector, CallbackInfo ci) {
        aeroportal$dimension = ((SliceAccess) (Object) slice).aeroportal$level().dimension();
        aeroportal$plane = null;
    }

    @Inject(method = "renderModel", at = @At("HEAD"))
    private void aeroportal$select(BakedModel model, BlockState state, BlockPos pos, BlockPos offset, CallbackInfo ci) {
        aeroportal$plane = ClientPortalApertureClip.hasApertures()
                && PortalApertureClipContext.shouldClipBakedModel(state.hasBlockEntity())
                ? ClientPortalApertureClip.planeAt(aeroportal$dimension, pos) : null;
        if (aeroportal$plane != null) {
            aeroportal$baseX = pos.getX() - offset.getX();
            aeroportal$baseY = pos.getY() - offset.getY();
            aeroportal$baseZ = pos.getZ() - offset.getZ();
        }
    }

    @Inject(method = "bufferQuad", at = @At("HEAD"), cancellable = true)
    private void aeroportal$clip(MutableQuadViewImpl quad, float[] brightness, Material material, CallbackInfo ci) {
        var plane = aeroportal$plane;
        if (plane == null) return;
        // Re-enter the original encoder only for this aperture cell. No render-thread world reads.
        aeroportal$plane = null;
        try {
            var clipped = ApertureQuad.clip(plane, quad, brightness, aeroportal$baseX + (double) posOffset.x,
                    aeroportal$baseY + (double) posOffset.y, aeroportal$baseZ + (double) posOffset.z);
            if (clipped == null) return;
            for (var part : clipped) {
                float[] ao = part.write(quad);
                bufferQuad(quad, ao, material);
            }
            ci.cancel();
        } finally {
            aeroportal$plane = plane;
        }
    }
}
