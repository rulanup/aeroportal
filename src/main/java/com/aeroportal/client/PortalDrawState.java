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
    /** 自上次恢复父目标后是否已进入过离屏绘制阶段（用于消除重复 restoreTarget 的 FBO/viewport 重绑）。 */
    private boolean offscreenTargetActive;

    PortalDrawState() {
        if (scissor != null) GL11.glGetIntegerv(GL11.GL_SCISSOR_BOX, scissor);
        for (int i = 0; i < bindings.length; i++) bindings[i] = GlStateManager.TEXTURES[i].binding;
        for (int i = 0; i < textures.length; i++) textures[i] = RenderSystem.getShaderTexture(i);
    }

    void prepareOffscreen() {
        offscreenTargetActive = true;
        RenderSystem.disableScissor();
        if (stencil) GL11.glDisable(GL11.GL_STENCIL_TEST);
        RenderSystem.colorMask(true, true, true, true);
        RenderSystem.depthMask(true);
        RenderSystem.enableDepthTest();
        RenderSystem.depthFunc(GL11.GL_LEQUAL);
    }

    /** 若外部代码在 prepareOffscreen 之外额外绑定了离屏 FBO，可显式标记目标已切离父目标。 */
    void markOffscreenTargetActive() {
        this.offscreenTargetActive = true;
    }

    /**
     * Restore the parent target before sampling the offscreen texture, including early exits.
     *
     * <p>GlStateManager 不缓存 DRAW/READ FBO 绑定且 {@code _viewport} 无条件发 {@code glViewport}，
     * 所以这里用 {@link #offscreenTargetActive} 跳过"已经恢复过且期间没再切走"的重复 FBO/viewport 恢复；
     * scissor/stencil 每次照常恢复（门面四边形外层的 withScissor 可能刚关过 scissor）。
     * 调用方须保证在退出当前 {@code PortalDrawState} 的 try-with-resources 之前不再绑定其它 FBO 绘制。
     */
    void restoreTarget() {
        if (offscreenTargetActive) {
            GlStateManager._glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, draw);
            GlStateManager._glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, read);
            RenderSystem.viewport(x, y, width, height);
            offscreenTargetActive = false;
        }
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

    /**
     * 非 Iris 离屏 FBO 的片元 scissor 窗口（纯静态纯函数，不触碰 GL/RenderSystem，可在无头 JUnit 测试）。
     *
     * <h2>数学依据</h2>
     * <p>离屏 FBO 与主目标同分辨率，颜色纹理过滤参数为 {@code GL_NEAREST}（见 {@link PortalTextureFilter}），
     * 合成片元着色器只读 {@code uv = gl_FragCoord.xy / (w, h)}。因此只有当合成四边形覆盖屏幕像素 {@code (px, py)}
     * 时，它才可能读取 FBO 的纹素 {@code (px, py)}。合成四边形在 {@code PortalRenderHook} 中通过
     * {@code withScissor(parentScissor, ...)} 绘制，故所有可被采样的纹素必然落在：
     * <pre>SampleSet ⊆ intersect(parentScissor, projectedPortalBounds) ⊆ [0, fbWidth]×[0, fbHeight]</pre>
     * 本函数返回的矩形 {@code R} 满足：
     * <ul>
     *   <li>若 {@code R == null}：调用方必须<b>关闭/不启用</b> FBO scissor（表示窗口信息不可用或空，回退原全屏路径）；</li>
     *   <li>若 {@code R != null}：{@code R} 一定非空且严格位于 FBO 与 {@code parent}（若非 null）交集之内，
     *       并包含 {@code intersect(self, parent)}（当 self 非空有效时）的全部像素 —— 即不会裁掉任何可被采样的纹素。</li>
     * </ul>
     *
     * <p>安全边 {@code margin}（调用方传 8 像素）在跟 {@code parent} 相交之前加在 {@code self} 外，
     * 用于吸收四角投影的 floor/ceil 取整、模型视图矩阵与 camera.rotation() 浮点差等亚像素到像素级误差。
     */
    static PortalScreenBounds.Bounds offscreenScissorBounds(PortalScreenBounds.Bounds parent,
                                                           PortalScreenBounds.Bounds self,
                                                           int fbWidth, int fbHeight, int margin) {
        if (fbWidth <= 0 || fbHeight <= 0) {
            return null;
        }
        boolean selfValid = self != null && self.width() > 0 && self.height() > 0;
        boolean parentValid = parent != null && parent.width() > 0 && parent.height() > 0;
        if (!selfValid) {
            if (!parentValid) {
                return null;
            }
            // self 缺失时退到父窗口本身（不额外外扩超出父窗口）。
            int px0 = Math.max(0, parent.x());
            int py0 = Math.max(0, parent.y());
            int px1 = Math.min(fbWidth, parent.x() + parent.width());
            int py1 = Math.min(fbHeight, parent.y() + parent.height());
            if (px1 <= px0 || py1 <= py0) {
                return null;
            }
            return new PortalScreenBounds.Bounds(px0, py0, px1 - px0, py1 - py0);
        }
        int m = Math.max(0, margin);
        long ex0 = (long) self.x() - m;
        long ey0 = (long) self.y() - m;
        long ex1 = (long) self.x() + self.width() + m;
        long ey1 = (long) self.y() + self.height() + m;
        // 先夹在 FBO 范围内。
        int x0 = (int) Math.max(0L, Math.min((long) fbWidth, ex0));
        int y0 = (int) Math.max(0L, Math.min((long) fbHeight, ey0));
        int x1 = (int) Math.max(0L, Math.min((long) fbWidth, ex1));
        int y1 = (int) Math.max(0L, Math.min((long) fbHeight, ey1));
        if (parent != null) {
            int px0 = (int) Math.max(0L, Math.min((long) fbWidth, (long) parent.x()));
            int py0 = (int) Math.max(0L, Math.min((long) fbHeight, (long) parent.y()));
            int px1 = (int) Math.max(0L, Math.min((long) fbWidth, (long) parent.x() + parent.width()));
            int py1 = (int) Math.max(0L, Math.min((long) fbHeight, (long) parent.y() + parent.height()));
            x0 = Math.max(x0, px0);
            y0 = Math.max(y0, py0);
            x1 = Math.min(x1, px1);
            y1 = Math.min(y1, py1);
        }
        if (x1 <= x0 || y1 <= y0) {
            return null;
        }
        return new PortalScreenBounds.Bounds(x0, y0, x1 - x0, y1 - y0);
    }
}
