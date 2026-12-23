package com.aeroportal.client;

import com.aeroportal.AeroPortals;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import java.io.IOException;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.RegisterShadersEvent;

/**
 * 注册传送门门面屏幕空间 FBO 采样核心着色器 {@code aeroportal:portal_draw_fb_in_area}。
 */
@EventBusSubscriber(modid = AeroPortals.MODID, bus = EventBusSubscriber.Bus.MOD, value = Dist.CLIENT)
public final class PortalRenderShaders {

    private static volatile ShaderInstance portalFbShader;

    private PortalRenderShaders() {
    }

    @SubscribeEvent
    public static void onRegisterShaders(RegisterShadersEvent event) throws IOException {
        event.registerShader(
                new ShaderInstance(
                        event.getResourceProvider(),
                        ResourceLocation.fromNamespaceAndPath(AeroPortals.MODID, "portal_draw_fb_in_area"),
                        DefaultVertexFormat.POSITION_COLOR),
                shader -> {
                    if (portalFbShader != null) PortalRenderHook.releaseRenderResources();
                    portalFbShader = shader;
                });
    }

    public static ShaderInstance portalFbShader() {
        return portalFbShader;
    }
}
