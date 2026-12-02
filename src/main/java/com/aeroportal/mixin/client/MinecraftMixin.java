package com.aeroportal.mixin.client;

import com.aeroportal.client.PortalMinecraftAccess;
import com.mojang.blaze3d.pipeline.RenderTarget;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;

/**
 * 为 {@link Minecraft} 暴露受控的 {@code mainRenderTarget} 读写切换，
 * 使传送门重入渲染可安全写入独立的离屏 FBO 而非覆盖主画面与主深度缓冲。
 */
@Mixin(Minecraft.class)
public abstract class MinecraftMixin implements PortalMinecraftAccess {

    @Shadow
    @Final
    @Mutable
    private RenderTarget mainRenderTarget;

    @Override
    public RenderTarget aeroportal$getMainRenderTarget() {
        return this.mainRenderTarget;
    }

    @Override
    public void aeroportal$setMainRenderTarget(RenderTarget target) {
        this.mainRenderTarget = target;
    }
}
