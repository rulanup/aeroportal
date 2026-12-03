package com.aeroportal.client;

import com.aeroportal.AeroPortals;
import com.aeroportal.teleport.PortalPerformanceDiagnostics;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RenderFrameEvent;

/**
 * Client diagnostic cadence only. Native wrappers measure frame/render wall and CPU
 * intervals with local tokens; these events never own a timer across event callbacks.
 */
@EventBusSubscriber(modid = AeroPortals.MODID, value = Dist.CLIENT)
public final class ClientPortalPerformanceEvents {
    private static long renderedFrames;
    private static long clientTicks;

    private ClientPortalPerformanceEvents() {
    }

    @SubscribeEvent
    public static void onRenderFramePost(RenderFrameEvent.Post event) {
        if (PortalPerformanceDiagnostics.enabled() && ++renderedFrames % 120L == 0L) {
            PortalPerformanceDiagnostics.report("client-render-post");
        }
    }

    @SubscribeEvent
    public static void onClientTickPost(ClientTickEvent.Post event) {
        if (PortalPerformanceDiagnostics.enabled() && ++clientTicks % 120L == 0L) {
            PortalPerformanceDiagnostics.report("client-tick-post");
        }
    }
}
