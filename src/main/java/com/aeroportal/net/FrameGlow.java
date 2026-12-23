package com.aeroportal.net;

import com.aeroportal.AeroPortals;
import com.aeroportal.portal.PortalEndpoint;
import java.util.UUID;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/** Transient lighting only. A draft is never added to the client's teleport cache. */
public record FrameGlow(UUID id, ResourceLocation dimension, PortalEndpoint end, Phase phase)
        implements CustomPacketPayload {
    public enum Phase { WAITING, OPENING, CLEAR, SHRINK, RESTORE }
    public static final int TRACE = 18, OPEN = 8, REFRESH = 60;
    public static final Type<FrameGlow> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(AeroPortals.MODID, "frame_glow"));
    public static final StreamCodec<FriendlyByteBuf, FrameGlow> CODEC = StreamCodec.of(
            (buf, glow) -> {
                buf.writeUUID(glow.id);
                buf.writeResourceLocation(glow.dimension);
                PortalLinkSyncPayload.writeEndpoint(buf, glow.end);
                buf.writeEnum(glow.phase);
            },
            buf -> new FrameGlow(buf.readUUID(), buf.readResourceLocation(),
                    PortalLinkSyncPayload.readEndpoint(buf), buf.readEnum(Phase.class)));

    public static void transition(net.minecraft.server.MinecraftServer server,
                                  com.aeroportal.portal.PortalLink link, boolean restore) {
        var manager = AeroPortals.links();
        var g = link.a().resolveOrEmpty(manager.frameProvider()).orElse(null);
        if (g == null) return;
        var packet = new FrameGlow(link.id(), link.dimA().location(), link.a(), restore ? Phase.RESTORE : Phase.SHRINK);
        for (var p : server.getPlayerList().getPlayers()) {
            if (p.level().dimension().equals(link.dimA()) && p.connection.hasChannel(TYPE)
                    && g.origin().distanceSquared(p.getX(), p.getY(), p.getZ()) < 160*160)
                net.neoforged.neoforge.network.PacketDistributor.sendToPlayer(p, packet);
        }
    }

    @Override
    public Type<FrameGlow> type() { return TYPE; }
}
