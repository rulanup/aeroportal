package com.aeroportal.net;

import com.aeroportal.AeroPortals;
import io.netty.buffer.ByteBuf;
import java.util.UUID;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/** 客户端 → 服务端：订阅某扇门目标侧的区块。 */
public record PortalViewSubscribePayload(UUID portalId, int radiusChunks) implements CustomPacketPayload {

    public static final Type<PortalViewSubscribePayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath(AeroPortals.MODID, "view_subscribe"));

    public static final StreamCodec<ByteBuf, PortalViewSubscribePayload> STREAM_CODEC = StreamCodec.of(
            (buf, payload) -> {
                buf.writeLong(payload.portalId().getMostSignificantBits());
                buf.writeLong(payload.portalId().getLeastSignificantBits());
                ByteBufCodecs.VAR_INT.encode(buf, payload.radiusChunks());
            },
            buf -> new PortalViewSubscribePayload(
                    new UUID(buf.readLong(), buf.readLong()),
                    ByteBufCodecs.VAR_INT.decode(buf)));

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
