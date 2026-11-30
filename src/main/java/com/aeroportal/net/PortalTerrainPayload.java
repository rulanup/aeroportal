package com.aeroportal.net;

import com.aeroportal.AeroPortals;
import io.netty.buffer.ByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/**
 * 服务端 → 客户端：目标维度的一片地表高度场。
 *
 * <p>为什么不是完整区块：跨维度透视只需要"能看出那边是另一片地形"，而区块 NBT 在客户端
 * 没有 ClientLevel 就无法使用（构造 ClientLevel 强制要求 ClientPacketListener）。
 * 高度场是纯数据，客户端可以直接用它画网格。
 */
public record PortalTerrainPayload(String dimension, int baseX, int baseY, int baseZ,
                                   int size, byte[] heights) implements CustomPacketPayload {

    public static final Type<PortalTerrainPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath(AeroPortals.MODID, "portal_terrain"));

    public static final StreamCodec<ByteBuf, PortalTerrainPayload> STREAM_CODEC = StreamCodec.of(
            (buf, p) -> {
                ByteBufCodecs.STRING_UTF8.encode(buf, p.dimension());
                buf.writeInt(p.baseX());
                buf.writeInt(p.baseY());
                buf.writeInt(p.baseZ());
                ByteBufCodecs.VAR_INT.encode(buf, p.size());
                ByteBufCodecs.BYTE_ARRAY.encode(buf, p.heights());
            },
            buf -> new PortalTerrainPayload(
                    ByteBufCodecs.STRING_UTF8.decode(buf),
                    buf.readInt(), buf.readInt(), buf.readInt(),
                    ByteBufCodecs.VAR_INT.decode(buf),
                    ByteBufCodecs.BYTE_ARRAY.decode(buf)));

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
