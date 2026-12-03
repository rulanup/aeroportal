package com.aeroportal.net;

import com.aeroportal.AeroPortals;
import com.aeroportal.gametest.PortalTraversalHarness;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import net.neoforged.neoforge.network.registration.PayloadRegistrar;

/** Dedicated-server registrations for the opt-in traversal controller. */
@EventBusSubscriber(modid = AeroPortals.MODID, bus = EventBusSubscriber.Bus.MOD, value = Dist.DEDICATED_SERVER)
public final class PortalTraversalServerNetwork {
    private PortalTraversalServerNetwork() { }

    @SubscribeEvent
    public static void register(RegisterPayloadHandlersEvent event) {
        PayloadRegistrar registrar = event.registrar("traversal-controller-1").optional();
        registrar.playToClient(PortalTraversalSetupPayload.TYPE, PortalTraversalSetupPayload.STREAM_CODEC,
                (payload, context) -> { });
        registrar.playToServer(PortalTraversalAdvancePayload.TYPE, PortalTraversalAdvancePayload.STREAM_CODEC,
                (payload, context) -> context.enqueueWork(() -> {
                    if (context.player() instanceof ServerPlayer player) {
                        PortalTraversalHarness.advance(player, payload);
                    }
                }));
    }
}
