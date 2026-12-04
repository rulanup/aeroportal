package com.aeroportal.net;

import com.aeroportal.AeroPortals;
import io.netty.buffer.ByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/**
 * 服务端 → 客户端：远端维度里某个方块变了。
 *
 * <h2>为什么发的是全局 blockStateId 而不是 {@code BlockState} 对象</h2>
 * <p>客户端缓存的是"另一个维度"的方块状态，没有 {@code Level} 可以承载原版的
 * {@code ClientboundBlockUpdatePacket}（那条包按当前客户端 Level 的坐标解释）。
 * 用 {@code Block.getId(BlockState)} 得到的全局状态 id 与维度无关，两端注册表一致，
 * 客户端 {@code Block.stateById(int)} 就能还原出同一个状态，不必自定义编码。
 *
 * <h2>为什么带维度字符串而不是 {@code ResourceKey}</h2>
 * <p>与 {@link PortalChunkPayload} / {@link PortalTerrainPayload} 保持一致：维度一律走
 * {@code ResourceLocation} 文本，客户端用 {@code ResourceLocation.parse} 还原成
 * {@code ResourceKey<Level>}。好处是同一套缓存 key 在区块、地形、方块更新三条包之间可以直接复用，
 * 不会出现"区块缓存在 A key、方块更新写进 B key"的错配。
 *
 * <p>故意不带 {@code sequence}：方块更新是<b>幂等</b>的（最后写入者胜），
 * 而同一坐标的两次更新在网络上重排的后果只是"中间那一帧画错"，下一包就会纠正；
 * 相比之下，为每条方块更新维护序号会把包体撑大、还得在客户端存一张按坐标的序号表。
 */
public record RemoteBlockUpdatePayload(String dimension, int x, int y, int z, int blockStateId)
        implements CustomPacketPayload {

    public static final Type<RemoteBlockUpdatePayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath(AeroPortals.MODID, "remote_block_update"));

    public static final StreamCodec<ByteBuf, RemoteBlockUpdatePayload> STREAM_CODEC = StreamCodec.of(
            (buf, payload) -> {
                ByteBufCodecs.STRING_UTF8.encode(buf, payload.dimension());
                buf.writeInt(payload.x());
                buf.writeInt(payload.y());
                buf.writeInt(payload.z());
                buf.writeInt(payload.blockStateId());
            },
            buf -> new RemoteBlockUpdatePayload(
                    ByteBufCodecs.STRING_UTF8.decode(buf),
                    buf.readInt(),
                    buf.readInt(),
                    buf.readInt(),
                    buf.readInt()));

    /** 维度为 null 时给一个不可能命中的哨兵，让客户端把它丢进"未知维度"而不是 NPE。 */
    public RemoteBlockUpdatePayload {
        dimension = dimension == null ? "" : dimension;
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
