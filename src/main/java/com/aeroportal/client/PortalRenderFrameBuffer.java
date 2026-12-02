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
 *
 * <h2>为什么是"按递归深度分层的池"，而不是一个 FBO</h2>
 * <p>嵌套门（{@code nestedRenderDepth >= 2}）会在离屏通道<b>内部</b>再开一次离屏渲染。
 * 如果两层共用同一个 {@link TextureTarget}，内层那次 {@code renderLevel} 会把外层刚画好的
 * 内容整个覆盖掉——外层随后采样到的是内层的画面，表现为门里出现另一扇门的错位影像。
 * 单层时代（默认深度 1）这条路走不到，所以问题被掩盖了；默认深度提到 2 之后它必然发生。
 *
 * <p>所以按 {@code renderDepth} 分层：每一层拿自己的目标，退出时外层内容仍然完好。
 * 层数上限与配置上限（4）一致并留一格余量，越界时夹住索引而不是新建——宁可复用最深一层，
 * 也不要在渲染线程里无界分配 FBO。
 */
public final class PortalRenderFrameBuffer {

    /** 与 {@code nestedRenderDepth} 的配置上限 4 对齐，多留一格余量。 */
    public static final int MAX_DEPTH = 5;

    private final TextureTarget[] targets = new TextureTarget[MAX_DEPTH];

    /**
     * 取第 {@code depth} 层的离屏目标（0 = 最外层门）。
     *
     * @param mainTarget 主帧缓冲，用于对齐分辨率
     * @param depth      当前离屏递归深度（从 1 开始，调用方传 {@code renderDepth - 1}）
     */
    public TextureTarget prepare(RenderTarget mainTarget, int depth) {
        int index = Math.max(0, Math.min(MAX_DEPTH - 1, depth));
        int width = Math.max(1, mainTarget.width);
        int height = Math.max(1, mainTarget.height);
        TextureTarget target = this.targets[index];
        if (target == null) {
            target = new TextureTarget(width, height, true, Minecraft.ON_OSX);
            target.checkStatus();
            this.targets[index] = target;
        } else if (target.width != width || target.height != height) {
            target.resize(width, height, Minecraft.ON_OSX);
            target.checkStatus();
        }
        return target;
    }

    /** 最近一次 {@link #prepare} 用到的第 0 层（兼容旧调用点）。 */
    public TextureTarget current() {
        return this.targets[0];
    }

    public void destroy() {
        for (int i = 0; i < this.targets.length; i++) {
            if (this.targets[i] != null) {
                this.targets[i].destroyBuffers();
                this.targets[i] = null;
            }
        }
    }
}
