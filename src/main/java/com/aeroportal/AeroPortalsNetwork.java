package com.aeroportal;

import com.aeroportal.client.ClientPortalCache;
import com.aeroportal.net.PortalLinkSyncPayload;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import net.neoforged.neoforge.network.registration.PayloadRegistrar;

/** 网络注册与服务端广播。 */
@EventBusSubscriber(modid = AeroPortals.MODID, bus = EventBusSubscriber.Bus.MOD)
public final class AeroPortalsNetwork {

    private AeroPortalsNetwork() {
    }

    @SubscribeEvent
    public static void register(RegisterPayloadHandlersEvent event) {
        PayloadRegistrar registrar = event.registrar("1").optional();
        registrar.playToClient(PortalLinkSyncPayload.TYPE, PortalLinkSyncPayload.STREAM_CODEC,
                (payload, context) -> context.enqueueWork(
                        () -> ClientPortalCache.setSynced(payload.links())));
    }

    /** 把当前所有门同步给一名玩家。 */
    public static void syncTo(ServerPlayer player) {
        var links = AeroPortals.links();
        if (links == null) {
            return;
        }
        PacketDistributor.sendToPlayer(player, new PortalLinkSyncPayload(java.util.List.copyOf(links.all())));
    }

    /** 把当前所有门广播给全部玩家。 */
    public static void broadcast(MinecraftServer server) {
        var links = AeroPortals.links();
        if (links == null) {
            return;
        }
        PortalLinkSyncPayload payload = new PortalLinkSyncPayload(java.util.List.copyOf(links.all()));
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            PacketDistributor.sendToPlayer(player, payload);
        }
    }
}