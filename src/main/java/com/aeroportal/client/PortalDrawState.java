package com.aeroportal.client;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.shaders.FogShape;
import com.mojang.blaze3d.shaders.ProgramManager;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.renderer.ShaderInstance;
import org.joml.Vector3f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL32;

/**
 * One snapshot per active composition stage (shared by sibling portals). Take it before allocating or
 * resizing any targets, which itself changes the current bindings. Read vanilla's cached state wherever
 * possible. The driver owns the two FBOs, current program, stencil/depth clamp and active scissor box.
 */
final class PortalDrawState implements AutoCloseable {
    private final int draw = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
    private final int read = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
    private final int program = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
    private final int x = GlStateManager.Viewport.x(), y = GlStateManager.Viewport.y();
    private final int width = GlStateManager.Viewport.width(), height = GlStateManager.Viewport.height();
    private final boolean clamp = GL11.glIsEnabled(GL32.GL_DEPTH_CLAMP);
    private final boolean stencil = GL11.glIsEnabled(GL11.GL_STENCIL_TEST);
    private final int[] scissor = GlStateManager.SCISSOR.mode.enabled ? new int[4] : null;
    private final boolean depth = GlStateManager.DEPTH.mode.enabled, mask = GlStateManager.DEPTH.mask;
    private final int function = GlStateManager.DEPTH.func;
    private final boolean red = GlStateManager.COLOR_MASK.red, green = GlStateManager.COLOR_MASK.green;
    private final boolean blue = GlStateManager.COLOR_MASK.blue, alpha = GlStateManager.COLOR_MASK.alpha;
    private final boolean cull = GlStateManager.CULL.enable.enabled, blend = GlStateManager.BLEND.mode.enabled;
    private final int src = GlStateManager.BLEND.srcRgb, dst = GlStateManager.BLEND.dstRgb;
    private final int srcAlpha = GlStateManager.BLEND.srcAlpha, dstAlpha = GlStateManager.BLEND.dstAlpha;
    private final ShaderInstance shader = RenderSystem.getShader();
    private final float[] color = RenderSystem.getShaderColor().clone(), fog = RenderSystem.getShaderFogColor().clone();
    private final float start = RenderSystem.getShaderFogStart(), end = RenderSystem.getShaderFogEnd();
    private final FogShape shape = RenderSystem.getShaderFogShape();
    private final Vector3f light0 = RenderSystem.shaderLightDirections[0], light1 = RenderSystem.shaderLightDirections[1];
    private final int active = GlStateManager._getActiveTexture();
    private final int[] bindings = new int[GlStateManager.TEXTURES.length], textures = new int[12];

    PortalDrawState() {
        if (scissor != null) GL11.glGetIntegerv(GL11.GL_SCISSOR_BOX, scissor);
        for (int i = 0; i < bindings.length; i++) bindings[i] = GlStateManager.TEXTURES[i].binding;
        for (int i = 0; i < textures.length; i++) textures[i] = RenderSystem.getShaderTexture(i);
    }

    void prepareOffscreen() {
        RenderSystem.disableScissor();
        if (stencil) GL11.glDisable(GL11.GL_STENCIL_TEST);
        RenderSystem.colorMask(true, true, true, true);
        RenderSystem.depthMask(true);
        RenderSystem.enableDepthTest();
        RenderSystem.depthFunc(GL11.GL_LEQUAL);
    }

    /** Restore the parent target before sampling the offscreen texture, including early exits. */
    void restoreTarget() {
        GlStateManager._glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, draw);
        GlStateManager._glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, read);
        RenderSystem.viewport(x, y, width, height);
        if (scissor == null) RenderSystem.disableScissor();
        else RenderSystem.enableScissor(scissor[0], scissor[1], scissor[2], scissor[3]);
        if (stencil) GL11.glEnable(GL11.GL_STENCIL_TEST);
        else GL11.glDisable(GL11.GL_STENCIL_TEST);
    }

    @Override
    public void close() {
        restoreTarget();
        if (depth) RenderSystem.enableDepthTest();
        else RenderSystem.disableDepthTest();
        RenderSystem.depthFunc(function);
        RenderSystem.depthMask(mask);
        RenderSystem.colorMask(red, green, blue, alpha);
        if (blend) RenderSystem.enableBlend();
        else RenderSystem.disableBlend();
        RenderSystem.blendFuncSeparate(src, dst, srcAlpha, dstAlpha);
        if (cull) RenderSystem.enableCull();
        else RenderSystem.disableCull();
        if (clamp) GL11.glEnable(GL32.GL_DEPTH_CLAMP);
        else GL11.glDisable(GL32.GL_DEPTH_CLAMP);
        RenderSystem.setShaderColor(color[0], color[1], color[2], color[3]);
        RenderSystem.setShaderFogColor(fog[0], fog[1], fog[2], fog[3]);
        RenderSystem.setShaderFogStart(start);
        RenderSystem.setShaderFogEnd(end);
        RenderSystem.setShaderFogShape(shape);
        RenderSystem.setShaderLights(light0, light1);
        RenderSystem.setShader(() -> shader);
        ProgramManager.glUseProgram(program);
        for (int i = 0; i < textures.length; i++) {
            if (RenderSystem.getShaderTexture(i) != textures[i]) RenderSystem.setShaderTexture(i, textures[i]);
        }
        for (int i = 0; i < bindings.length; i++) {
            if (GlStateManager.TEXTURES[i].binding == bindings[i]) continue;
            GlStateManager._activeTexture(GL13.GL_TEXTURE0 + i);
            GlStateManager._bindTexture(bindings[i]);
        }
        GlStateManager._activeTexture(active);
    }
}
