package com.aeroportal.net;

import com.aeroportal.AeroPortals;
import io.netty.buffer.ByteBuf;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/**
 * 服务端 → 客户端：目标维度的一个区块（原版 ChunkSerializer 的 NBT）。
 *
 * <p>用原版序列化格式是为了让客户端将来能直接喂给远端维度缓存，不必自己发明编码。
 */
public record PortalChunkPayload(String dimension, int chunkX, int chunkZ, CompoundTag data)
        implements CustomPacketPayload {

    public static final Type<PortalChunkPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath(AeroPortals.MODID, "portal_chunk"));

    public static final StreamCodec<ByteBuf, PortalChunkPayload> STREAM_CODEC = StreamCodec.of(
            (buf, payload) -> {
                ByteBufCodecs.STRING_UTF8.encode(buf, payload.dimension());
                buf.writeInt(payload.chunkX());
                buf.writeInt(payload.chunkZ());
                ByteBufCodecs.COMPOUND_TAG.encode(buf, payload.data());
            },
            buf -> new PortalChunkPayload(
                    ByteBufCodecs.STRING_UTF8.decode(buf),
                    buf.readInt(),
                    buf.readInt(),
                    ByteBufCodecs.COMPOUND_TAG.decode(buf)));

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
