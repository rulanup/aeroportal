package com.aeroportal.net;

import com.aeroportal.AeroPortals;
import com.aeroportal.portal.PortalLink;
import net.minecraft.core.UUIDUtil;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.neoforged.neoforge.network.PacketDistributor;

import java.util.UUID;

/** A single transient event per successful crossing, keyed by pair, never by block. */
public record FramePulse(UUID pair) implements CustomPacketPayload {
    public static final Type<FramePulse> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(AeroPortals.MODID, "frame_pulse"));
    public static final StreamCodec<FriendlyByteBuf, FramePulse> CODEC =
            UUIDUtil.STREAM_CODEC.map(FramePulse::new, FramePulse::pair).cast();

    @Override
    public Type<FramePulse> type() {
        return TYPE;
    }

    public static void send(MinecraftServer server, PortalLink link) {
        var manager = AeroPortals.links();
        if (manager == null) return;
        var frames = manager.frameProvider();
        var a = link.a().resolveOrEmpty(frames).orElse(null);
        var b = link.b().resolveOrEmpty(frames).orElse(null);
        var packet = new FramePulse(link.pairId());
        for (var player : server.getPlayerList().getPlayers()) {
            var dim = player.level().dimension();
            if (!player.connection.hasChannel(TYPE)) continue;
            double x = player.getX(), y = player.getY(), z = player.getZ();
            if ((dim.equals(link.dimA()) && a != null && a.origin().distanceSquared(x,y,z) <= 160*160)
                    || (dim.equals(link.dimB()) && b != null && b.origin().distanceSquared(x,y,z) <= 160*160)) {
                PacketDistributor.sendToPlayer(player, packet);
            }
        }
    }
}
