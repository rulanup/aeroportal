package com.aeroportal.net;

import com.aeroportal.AeroPortals;
import com.aeroportal.portal.FrameSpace;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalLink;
import io.netty.buffer.ByteBuf;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import org.joml.Vector3d;

/** 服务端 → 客户端：全量门列表。M4 起客户端不再靠本地注入。 */
public record PortalLinkSyncPayload(List<PortalLink> links) implements CustomPacketPayload {

    public static final Type<PortalLinkSyncPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath(AeroPortals.MODID, "link_sync"));

    public static final StreamCodec<ByteBuf, PortalLinkSyncPayload> STREAM_CODEC =
            new StreamCodec<>() {
                @Override
                public PortalLinkSyncPayload decode(ByteBuf buf) {
                    int count = ByteBufCodecs.VAR_INT.decode(buf);
                    List<PortalLink> links = new ArrayList<>(count);
                    for (int i = 0; i < count; i++) {
                        links.add(readLink(buf));
                    }
                    return new PortalLinkSyncPayload(links);
                }

                @Override
                public void encode(ByteBuf buf, PortalLinkSyncPayload payload) {
                    ByteBufCodecs.VAR_INT.encode(buf, payload.links().size());
                    for (PortalLink link : payload.links()) {
                        writeLink(buf, link);
                    }
                }
            };

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }

    private static void writeLink(ByteBuf buf, PortalLink link) {
        buf.writeLong(link.id().getMostSignificantBits());
        buf.writeLong(link.id().getLeastSignificantBits());
        buf.writeLong(link.pairId().getMostSignificantBits());
        buf.writeLong(link.pairId().getLeastSignificantBits());
        writeEndpoint(buf, link.a());
        writeEndpoint(buf, link.b());
        ByteBufCodecs.STRING_UTF8.encode(buf, link.dimA().location().toString());
        ByteBufCodecs.STRING_UTF8.encode(buf, link.dimB().location().toString());
    }

    private static PortalLink readLink(ByteBuf buf) {
        UUID id = new UUID(buf.readLong(), buf.readLong());
        UUID pairId = new UUID(buf.readLong(), buf.readLong());
        PortalEndpoint a = readEndpoint(buf);
        PortalEndpoint b = readEndpoint(buf);
        ResourceKey<Level> dimA = ResourceKey.create(Registries.DIMENSION,
                ResourceLocation.parse(ByteBufCodecs.STRING_UTF8.decode(buf)));
        ResourceKey<Level> dimB = ResourceKey.create(Registries.DIMENSION,
                ResourceLocation.parse(ByteBufCodecs.STRING_UTF8.decode(buf)));
        return new PortalLink(id, pairId, a, b, dimA, dimB);
    }

    private static void writeEndpoint(ByteBuf buf, PortalEndpoint endpoint) {
        if (endpoint.space() instanceof FrameSpace.SubLevel subLevel) {
            buf.writeBoolean(true);
            buf.writeLong(subLevel.id().getMostSignificantBits());
            buf.writeLong(subLevel.id().getLeastSignificantBits());
        } else {
            buf.writeBoolean(false);
        }
        buf.writeDouble(endpoint.localOrigin().x);
        buf.writeDouble(endpoint.localOrigin().y);
        buf.writeDouble(endpoint.localOrigin().z);
        buf.writeDouble(endpoint.axisW().x);
        buf.writeDouble(endpoint.axisW().y);
        buf.writeDouble(endpoint.axisW().z);
        buf.writeDouble(endpoint.axisH().x);
        buf.writeDouble(endpoint.axisH().y);
        buf.writeDouble(endpoint.axisH().z);
        buf.writeDouble(endpoint.width());
        buf.writeDouble(endpoint.height());
    }

    private static PortalEndpoint readEndpoint(ByteBuf buf) {
        FrameSpace space;
        if (buf.readBoolean()) {
            space = new FrameSpace.SubLevel(new UUID(buf.readLong(), buf.readLong()));
        } else {
            space = FrameSpace.World.INSTANCE;
        }
        Vector3d origin = new Vector3d(buf.readDouble(), buf.readDouble(), buf.readDouble());
        Vector3d axisW = new Vector3d(buf.readDouble(), buf.readDouble(), buf.readDouble());
        Vector3d axisH = new Vector3d(buf.readDouble(), buf.readDouble(), buf.readDouble());
        return new PortalEndpoint(space, origin, axisW, axisH, buf.readDouble(), buf.readDouble());
    }
}
