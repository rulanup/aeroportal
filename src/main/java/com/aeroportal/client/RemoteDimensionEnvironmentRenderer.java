package com.aeroportal.client;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.shaders.FogShape;
import com.mojang.blaze3d.systems.RenderSystem;
import java.nio.FloatBuffer;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;

/** Applies destination sky and fog to the portal FBO without consulting the active ClientLevel. */
final class RemoteDimensionEnvironmentRenderer {

    private static final ResourceLocation NETHER_EFFECTS = ResourceLocation.withDefaultNamespace("the_nether");
    private static final ResourceLocation END_EFFECTS = ResourceLocation.withDefaultNamespace("the_end");

    record Colors(int skyRgb, int fogRgb) {
    }

    private RemoteDimensionEnvironmentRenderer() {
    }

    static Colors colorsFor(RemoteDimensionState state, int biomeSkyColor, int biomeFogColor) {
        float daylight = daylight(state.dayTime());
        float weather = weatherBrightness(state.rainLevel(), state.thunderLevel());
        float ambient = clamp(state.ambientLight());
        boolean endEffects = END_EFFECTS.equals(state.effectsId());
        float fogBrightness;
        if (endEffects) {
            fogBrightness = 0.15F * weather;
        } else if (!state.hasSkyLight()) {
            fogBrightness = weather * (1.0F - ambient * 0.5F);
        } else {
            fogBrightness = (0.8F + daylight * 0.2F) * weather * (1.0F - ambient * 0.5F);
        }

        int fogRgb = scaleRgb(biomeFogColor, fogBrightness);
        if (!state.hasSkyLight() || endEffects) {
            return new Colors(endEffects ? 0 : fogRgb, fogRgb);
        }
        return new Colors(scaleRgb(biomeSkyColor, daylight * weather * (1.0F - ambient)), fogRgb);
    }

    static EnvironmentScope activate(RemoteDimensionState state, RemoteBlockView view, BlockPos samplePosition,
                                     float viewDistance) {
        var biome = view.biomeAt(samplePosition);
        Colors colors = colorsFor(state, biome.getSkyColor(), biome.getFogColor());
        EnvironmentScope scope = new EnvironmentScope(state, colors, viewDistance);
        try {
            scope.clearBackground(colors.skyRgb());
            return scope;
        } catch (RuntimeException | Error failure) {
            scope.close();
            throw failure;
        }
    }

    static float daylight(long dayTime) {
        long timeOfDay = Math.floorMod(dayTime, 24000L);
        double sunAngle = (timeOfDay / 24000.0 - 0.25) * Math.PI * 2.0;
        return clamp((float) ((Math.cos(sunAngle) + 0.2) / 1.2));
    }

    static float weatherBrightness(float rainLevel, float thunderLevel) {
        return clamp(1.0F - clamp(rainLevel) * 0.5F - clamp(thunderLevel) * 0.5F);
    }

    private static float clamp(float value) {
        return Math.max(0.0F, Math.min(1.0F, value));
    }

    private static int scaleRgb(int rgb, float brightness) {
        int red = Math.round(((rgb >> 16) & 0xFF) * brightness);
        int green = Math.round(((rgb >> 8) & 0xFF) * brightness);
        int blue = Math.round((rgb & 0xFF) * brightness);
        return red << 16 | green << 8 | blue;
    }

    static final class EnvironmentScope implements AutoCloseable {
        private final float previousFogStart = RenderSystem.getShaderFogStart();
        private final float previousFogEnd = RenderSystem.getShaderFogEnd();
        private final float[] previousFogColor = RenderSystem.getShaderFogColor().clone();
        private final FogShape previousFogShape = RenderSystem.getShaderFogShape();

        private EnvironmentScope(RemoteDimensionState state, Colors colors, float viewDistance) {
            float red = ((colors.fogRgb() >> 16) & 0xFF) / 255.0F;
            float green = ((colors.fogRgb() >> 8) & 0xFF) / 255.0F;
            float blue = (colors.fogRgb() & 0xFF) / 255.0F;
            RenderSystem.setShaderFogColor(red, green, blue);

            float weather = weatherBrightness(state.rainLevel(), state.thunderLevel());
            float ambient = clamp(state.ambientLight());
            float maximumDistance = Math.max(16.0F, viewDistance);
            float fogEnd;
            if (NETHER_EFFECTS.equals(state.effectsId())) {
                fogEnd = Math.min(maximumDistance, 32.0F);
            } else if (END_EFFECTS.equals(state.effectsId())) {
                fogEnd = Math.min(maximumDistance, 96.0F);
            } else {
                fogEnd = maximumDistance;
            }
            fogEnd = Math.max(8.0F, fogEnd * weather * (1.0F - ambient * 0.5F));
            float fogStart = NETHER_EFFECTS.equals(state.effectsId()) ? 0.0F : fogEnd * 0.65F;
            RenderSystem.setShaderFogStart(fogStart);
            RenderSystem.setShaderFogEnd(fogEnd);
            RenderSystem.setShaderFogShape(FogShape.SPHERE);
        }

        /** 仅渲染线程懒初始化复用（不在 <clinit> 分配，保证无头 JUnit 加载本类时不触碰 LWJGL BufferUtils）。 */
        private static FloatBuffer clearColorScratch;

        void clearBackground(int skyRgb) {
            // 保存与恢复外层 GL clearColor 属于真实渲染状态恢复（不是诊断读数），必须保留 glGetFloatv 与 finally 恢复；
            // 本方法为叶子同步段、内部无回调重入，读取 4 个分量后立即用完，复用一块 scratch 即可安全去分配。
            FloatBuffer scratch = clearColorScratch;
            if (scratch == null) {
                scratch = BufferUtils.createFloatBuffer(4);
                clearColorScratch = scratch;
            }
            scratch.clear();
            GL11.glGetFloatv(GL11.GL_COLOR_CLEAR_VALUE, scratch);
            float prevR = scratch.get(0), prevG = scratch.get(1), prevB = scratch.get(2), prevA = scratch.get(3);
            RenderSystem.clearColor(((skyRgb >> 16) & 0xFF) / 255.0F,
                    ((skyRgb >> 8) & 0xFF) / 255.0F, (skyRgb & 0xFF) / 255.0F, 1.0F);
            try {
                // glClear 天然尊重当前 GL_SCISSOR_TEST（若外层离屏 pass 已设 scissor，本清屏自动只在 scissor 内执行）。
                GlStateManager._clear(GL11.GL_COLOR_BUFFER_BIT, Minecraft.ON_OSX);
            } finally {
                RenderSystem.clearColor(prevR, prevG, prevB, prevA);
            }
        }

        @Override
        public void close() {
            RenderSystem.setShaderFogStart(previousFogStart);
            RenderSystem.setShaderFogEnd(previousFogEnd);
            RenderSystem.setShaderFogColor(previousFogColor[0], previousFogColor[1],
                    previousFogColor[2], previousFogColor[3]);
            RenderSystem.setShaderFogShape(previousFogShape);
        }
    }
}
