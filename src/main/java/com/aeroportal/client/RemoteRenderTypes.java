package com.aeroportal.client;

import java.util.Map;
import net.minecraft.client.renderer.RenderStateShard;
import net.minecraft.client.renderer.RenderType;

import static net.minecraft.client.renderer.RenderStateShard.*;

/** Chunk shaders that retain the portal FBO and the destination lightmap, including in Fabulous. */
final class RemoteRenderTypes {
    private static final Map<RenderType, RenderType> LAYERS = Map.of(
            RenderType.solid(), create("solid", RENDERTYPE_SOLID_SHADER, BLOCK_SHEET_MIPPED, false),
            RenderType.cutoutMipped(), create("cutout_mipped", RENDERTYPE_CUTOUT_MIPPED_SHADER, BLOCK_SHEET_MIPPED, false),
            RenderType.cutout(), create("cutout", RENDERTYPE_CUTOUT_SHADER, BLOCK_SHEET, false),
            RenderType.translucent(), create("translucent", RENDERTYPE_TRANSLUCENT_SHADER, BLOCK_SHEET_MIPPED, true),
            RenderType.tripwire(), create("tripwire", RENDERTYPE_TRIPWIRE_SHADER, BLOCK_SHEET_MIPPED, true));

    private RemoteRenderTypes() {
    }

    static RenderType forLayer(RenderType source) {
        RenderType remote = LAYERS.get(source);
        if (remote == null) {
            throw new IllegalArgumentException("unsupported remote chunk layer: " + source);
        }
        return remote;
    }

    private static RenderType create(String name, RenderStateShard.ShaderStateShard shader,
                                     RenderStateShard.EmptyTextureStateShard texture, boolean translucent) {
        return RenderType.create("aeroportal_remote_" + name,
                com.mojang.blaze3d.vertex.DefaultVertexFormat.BLOCK,
                com.mojang.blaze3d.vertex.VertexFormat.Mode.QUADS,
                RenderType.SMALL_BUFFER_SIZE, true, translucent,
                RenderType.CompositeState.builder()
                        .setShaderState(shader)
                        .setTextureState(texture)
                        .setTransparencyState(translucent ? TRANSLUCENT_TRANSPARENCY : NO_TRANSPARENCY)
                        .setLightmapState(NO_LIGHTMAP)
                        .setOutputState(MAIN_TARGET)
                        .createCompositeState(false));
    }
}
