package com.aeroportal.client;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import java.util.HashMap;
import java.util.Map;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import org.joml.Vector3f;
import org.lwjgl.opengl.GL11;

/** Destination lightmaps never consult the active ClientLevel or its LightTexture. */
final class RemoteDimensionLightmap implements AutoCloseable {
    private static final ResourceLocation END_EFFECTS = ResourceLocation.withDefaultNamespace("the_end");
    private static final Map<ResourceKey<Level>, Texture> TEXTURES = new HashMap<>();
    private final int previousTexture = RenderSystem.getShaderTexture(2);

    private RemoteDimensionLightmap(int textureId) {
        RenderSystem.setShaderTexture(2, textureId);
    }

    static RemoteDimensionLightmap activate(RemoteDimensionState state, float gamma) {
        int previousBinding = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        try {
            Texture texture = TEXTURES.computeIfAbsent(state.dimension(), ignored -> new Texture());
            texture.update(state, gamma);
            return new RemoteDimensionLightmap(texture.image.getId());
        } finally {
            GlStateManager._bindTexture(previousBinding);
        }
    }

    /** Vanilla-style 16x16 lightmap pixel, in NativeImage's ABGR format. */
    static int pixel(RemoteDimensionState state, int blockLight, int skyLight, float gamma) {
        float daylight = RemoteDimensionEnvironmentRenderer.daylight(state.dayTime());
        float sky = state.hasSkyLight()
                ? brightness(state.ambientLight(), skyLight) * (daylight * 0.95F + 0.05F)
                        * RemoteDimensionEnvironmentRenderer.weatherBrightness(state.rainLevel(), state.thunderLevel())
                : 0.0F;
        float block = brightness(state.ambientLight(), blockLight) * 1.5F;
        Vector3f color = new Vector3f(block,
                block * ((block * 0.6F + 0.4F) * 0.6F + 0.4F),
                block * (block * block * 0.6F + 0.4F));
        if (END_EFFECTS.equals(state.effectsId())) {
            color.lerp(new Vector3f(0.99F, 1.12F, 1.0F), 0.25F);
        } else {
            color.add(new Vector3f(daylight, daylight, 1.0F)
                    .lerp(new Vector3f(1.0F), 0.35F).mul(sky));
            color.lerp(new Vector3f(0.75F), 0.04F);
        }
        color.set(clamp(color.x), clamp(color.y), clamp(color.z));
        color.lerp(new Vector3f(notGamma(color.x), notGamma(color.y), notGamma(color.z)), clamp(gamma));
        color.lerp(new Vector3f(0.75F), 0.04F);
        int red = (int) (clamp(color.x) * 255.0F);
        int green = (int) (clamp(color.y) * 255.0F);
        int blue = (int) (clamp(color.z) * 255.0F);
        return 0xFF000000 | blue << 16 | green << 8 | red;
    }

    private static float brightness(float ambient, int light) {
        float normalized = Math.max(0, Math.min(15, light)) / 15.0F;
        float curved = normalized / (4.0F - 3.0F * normalized);
        return curved + clamp(ambient) * (1.0F - curved);
    }

    private static float notGamma(float value) {
        float inverse = 1.0F - value;
        return 1.0F - inverse * inverse * inverse * inverse;
    }

    private static float clamp(float value) {
        return Math.max(0.0F, Math.min(1.0F, value));
    }

    static void clear() {
        TEXTURES.values().forEach(texture -> texture.image.close());
        TEXTURES.clear();
    }

    @Override
    public void close() {
        RenderSystem.setShaderTexture(2, previousTexture);
    }

    private static final class Texture {
        private final DynamicTexture image = new DynamicTexture(16, 16, false);
        private RemoteDimensionState state;
        private float gamma;

        private void update(RemoteDimensionState next, float nextGamma) {
            if (next.equals(state) && nextGamma == gamma) {
                return;
            }
            for (int sky = 0; sky < 16; sky++) {
                for (int block = 0; block < 16; block++) {
                    image.getPixels().setPixelRGBA(block, sky, pixel(next, block, sky, nextGamma));
                }
            }
            image.setFilter(true, false);
            image.upload();
            state = next;
            gamma = nextGamma;
        }
    }
}
