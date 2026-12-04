package com.aeroportal.net;

import com.aeroportal.AeroPortals;
import io.netty.buffer.ByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/** 服务端 → 客户端：远端维度的建造范围、维度类型与动态天空环境。 */
public record PortalDimensionStatePayload(
        String dimension,
        int minBuildHeight,
        int height,
        String dimensionType,
        String effects,
        boolean hasSkyLight,
        boolean hasCeiling,
        boolean ultraWarm,
        float ambientLight,
        long gameTime,
        long dayTime,
        float rainLevel,
        float thunderLevel) implements CustomPacketPayload {

    public static final Type<PortalDimensionStatePayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath(AeroPortals.MODID, "portal_dimension_state"));

    public static final StreamCodec<ByteBuf, PortalDimensionStatePayload> STREAM_CODEC = StreamCodec.of(
            (buf, payload) -> {
                ByteBufCodecs.STRING_UTF8.encode(buf, payload.dimension());
                ByteBufCodecs.VAR_INT.encode(buf, payload.minBuildHeight());
                ByteBufCodecs.VAR_INT.encode(buf, payload.height());
                ByteBufCodecs.STRING_UTF8.encode(buf, payload.dimensionType());
                ByteBufCodecs.STRING_UTF8.encode(buf, payload.effects());
                buf.writeBoolean(payload.hasSkyLight());
                buf.writeBoolean(payload.hasCeiling());
                buf.writeBoolean(payload.ultraWarm());
                buf.writeFloat(payload.ambientLight());
                buf.writeLong(payload.gameTime());
                buf.writeLong(payload.dayTime());
                buf.writeFloat(payload.rainLevel());
                buf.writeFloat(payload.thunderLevel());
            },
            buf -> new PortalDimensionStatePayload(
                    ByteBufCodecs.STRING_UTF8.decode(buf),
                    ByteBufCodecs.VAR_INT.decode(buf),
                    ByteBufCodecs.VAR_INT.decode(buf),
                    ByteBufCodecs.STRING_UTF8.decode(buf),
                    ByteBufCodecs.STRING_UTF8.decode(buf),
                    buf.readBoolean(),
                    buf.readBoolean(),
                    buf.readBoolean(),
                    buf.readFloat(),
                    buf.readLong(),
                    buf.readLong(),
                    buf.readFloat(),
                    buf.readFloat()));

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
