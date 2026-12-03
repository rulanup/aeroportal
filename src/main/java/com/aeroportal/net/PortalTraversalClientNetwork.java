package com.aeroportal.net;

import com.aeroportal.AeroPortals;
import com.aeroportal.client.ClientTraversalHarness;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import net.neoforged.neoforge.network.registration.PayloadRegistrar;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;

/** Client-side registration for the isolated traversal controller protocol. */
@EventBusSubscriber(modid = AeroPortals.MODID, bus = EventBusSubscriber.Bus.MOD, value = Dist.CLIENT)
public final class PortalTraversalClientNetwork {
    private PortalTraversalClientNetwork() { }

    @SubscribeEvent
    public static void register(RegisterPayloadHandlersEvent event) {
        PayloadRegistrar registrar = event.registrar("traversal-controller-1").optional();
        registrar.playToClient(PortalTraversalSetupPayload.TYPE, PortalTraversalSetupPayload.STREAM_CODEC,
                (payload, context) -> context.enqueueWork(() -> ClientTraversalHarness.acceptSetup(payload)));
        // The client only sends this test-control message. It is never a teleport or position claim.
        registrar.playToServer(PortalTraversalAdvancePayload.TYPE, PortalTraversalAdvancePayload.STREAM_CODEC,
                (payload, context) -> { });
    }
}
