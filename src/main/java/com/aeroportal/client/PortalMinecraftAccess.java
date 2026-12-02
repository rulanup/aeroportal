package com.aeroportal.client;

import com.mojang.blaze3d.pipeline.RenderTarget;

/**
 * 允许 {@link PortalRenderHook} 在重入渲染传送门内容期间把 {@code Minecraft#mainRenderTarget}
 * 临时替换为离屏 {@link PortalRenderFrameBuffer}，并在 {@code finally} 中严格还原。
 */
public interface PortalMinecraftAccess {

    RenderTarget aeroportal$getMainRenderTarget();

    void aeroportal$setMainRenderTarget(RenderTarget target);
}
