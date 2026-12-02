package com.aeroportal.client;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.pipeline.TextureTarget;
import net.minecraft.client.Minecraft;

/**
 * 传送门离屏渲染帧缓冲（与主视口同分辨率，带深度附件）。
 *
 * <p>参照 Immersive Portals 的 {@code SecondaryFrameBuffer}：门内视角的 {@code renderLevel}
 * 全量绘制到本离屏 FBO 后，再于 3D 门面四边形上按屏幕空间坐标 {@code gl_FragCoord.xy / (w, h)}
 * 深度测试采样贴回主帧缓冲，从而天然保留前景黑曜石门框、遮挡方块与玩家手臂的深度遮挡。
 */
public final class PortalRenderFrameBuffer {

    private TextureTarget target;

    public TextureTarget prepare(RenderTarget mainTarget) {
        int width = Math.max(1, mainTarget.width);
        int height = Math.max(1, mainTarget.height);
        if (this.target == null) {
            this.target = new TextureTarget(width, height, true, Minecraft.ON_OSX);
            this.target.checkStatus();
        } else if (this.target.width != width || this.target.height != height) {
            this.target.resize(width, height, Minecraft.ON_OSX);
            this.target.checkStatus();
        }
        return this.target;
    }

    public TextureTarget current() {
        return this.target;
    }

    public void destroy() {
        if (this.target != null) {
            this.target.destroyBuffers();
            this.target = null;
        }
    }
}
