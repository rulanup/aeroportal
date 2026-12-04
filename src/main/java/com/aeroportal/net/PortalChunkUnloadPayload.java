package com.aeroportal.net;

import com.aeroportal.AeroPortals;
import io.netty.buffer.ByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/**
 * 服务端 → 客户端：释放某个远端门周围的区块缓存。
 *
 * <p>与 {@link PortalChunkPayload} 成对：玩家离开门口、门被解链或换维度时下发，
 * 避免远端区块在客户端无限累积。按「维度 + 区块中心 + 半径」而不是逐块 id 发送，
 * 因为一次流式推送本身就是一片区域。与仍需保留的其它门区域重叠时用半径 0 只释放未共享区块。
 */
public record PortalChunkUnloadPayload(String dimension, int centerChunkX, int centerChunkZ, int radiusChunks)
        implements CustomPacketPayload {

    public static final Type<PortalChunkUnloadPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath(AeroPortals.MODID, "chunk_unload"));

    public static final StreamCodec<ByteBuf, PortalChunkUnloadPayload> STREAM_CODEC = StreamCodec.of(
            (buf, payload) -> {
                ByteBufCodecs.STRING_UTF8.encode(buf, payload.dimension());
                ByteBufCodecs.VAR_INT.encode(buf, payload.centerChunkX());
                ByteBufCodecs.VAR_INT.encode(buf, payload.centerChunkZ());
                ByteBufCodecs.VAR_INT.encode(buf, payload.radiusChunks());
            },
            buf -> new PortalChunkUnloadPayload(
                    ByteBufCodecs.STRING_UTF8.decode(buf),
                    ByteBufCodecs.VAR_INT.decode(buf),
                    ByteBufCodecs.VAR_INT.decode(buf),
                    ByteBufCodecs.VAR_INT.decode(buf)));

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
