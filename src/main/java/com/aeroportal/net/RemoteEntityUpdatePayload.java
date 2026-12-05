package com.aeroportal.net;

import com.aeroportal.AeroPortals;
import io.netty.buffer.ByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/**
 * 服务端 → 客户端：远端镜像的位置/朝向/姿态/血量变了。
 *
 * <h2>为什么不用原版 {@code ClientboundSetEntityDataPacket} / {@code ClientboundTeleportEntityPacket}</h2>
 * <p>原版这些包全部按 {@code ClientLevel#getEntity(id)} 寻址——它们只认玩家<b>当前</b>那个
 * {@code ClientLevel} 里的实体表。远端镜像根本不在那张表里（它挂在按维度分开的远端视图上），
 * 原版包发过去只会得到 {@code getEntity} 返回 null，然后被静默丢弃；就算侥幸命中一个 id 相同的
 * 本地实体（服务端 id 全局递增，本地实体也可能撞上），改的就是<b>本地实体</b>，表现为
 * "玩家的狗突然飘走"。所以这条包自带 {@code dimension}，由客户端先在远端视图里定位镜像，
 * 再按 {@code entityId} 取实体，两级键都是服务端权威值。
 *
 * <h2>为什么整包都发，而不是只发变化的字段</h2>
 * <p>远端镜像没有物理、没有 AI、没有本地预测，它唯一的作用是被画出来。位置与朝向每一 tick 都在变，
 * 分开"只发变化的字段"要多一套按字段的脏位与序号，而省下的只是几个字节（角度本来就是 3×4 字节）。
 * 这里选择定长整发：解码路径没有分支，畸形包的爆炸半径也被固定成"这一帧位置画错"。
 *
 * <h2>为什么坐标用 {@code double} 而角度用 {@code float}</h2>
 * <p>坐标要和 {@link RemoteEntitySpawnPayload} 里的一致（同一条链路两端写同一份位置），
 * 而远端视区常常离源点上千格，{@code float} 在这个量级上只剩厘米以下的抖动、会让镜像原地抽搐。
 * 角度在渲染里本来就按 {@code float} 使用（{@code EntityRenderDispatcher#render} 的形参类型），
 * 没有精度理由升级成 double。
 *
 * <h2>为什么用裸 {@link ByteBuf}</h2>
 * <p>本包没有任何注册表类型的字段（没有 ItemStack、没有 SoundEvent），裸 {@code ByteBuf} 足够；
 * 与 {@link PortalChunkPayload} / {@link RemoteBlockUpdatePayload} 的写法保持一致。
 */
public record RemoteEntityUpdatePayload(String dimension, int entityId,
                                        double x, double y, double z, float yRot, float xRot, float yHeadRot, float yBodyRot,
                                        int pose, byte flags, byte livingFlags, float health)
        implements CustomPacketPayload {

    public static final Type<RemoteEntityUpdatePayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath(AeroPortals.MODID, "remote_entity_update"));

    public static final StreamCodec<ByteBuf, RemoteEntityUpdatePayload> STREAM_CODEC = StreamCodec.of(
            (buf, payload) -> {
                ByteBufCodecs.STRING_UTF8.encode(buf, payload.dimension());
                ByteBufCodecs.VAR_INT.encode(buf, payload.entityId());
                buf.writeDouble(payload.x());
                buf.writeDouble(payload.y());
                buf.writeDouble(payload.z());
                buf.writeFloat(payload.yRot());
                buf.writeFloat(payload.xRot());
                buf.writeFloat(payload.yHeadRot());
                buf.writeFloat(payload.yBodyRot());
                ByteBufCodecs.VAR_INT.encode(buf, payload.pose());
                // 位集字段各占一字节，见类注释：定长比 varint 更省也更好读。
                buf.writeByte(payload.flags());
                buf.writeByte(payload.livingFlags());
                buf.writeFloat(payload.health());
            },
            buf -> new RemoteEntityUpdatePayload(
                    ByteBufCodecs.STRING_UTF8.decode(buf),
                    ByteBufCodecs.VAR_INT.decode(buf),
                    buf.readDouble(),
                    buf.readDouble(),
                    buf.readDouble(),
                    buf.readFloat(),
                    buf.readFloat(),
                    buf.readFloat(),
                    buf.readFloat(),
                    ByteBufCodecs.VAR_INT.decode(buf),
                    buf.readByte(),
                    buf.readByte(),
                    buf.readFloat()));

    /** 维度为 null 归一成空串：解码端会把它当"未知维度"整条丢弃，而不是抛 NPE。 */
    public RemoteEntityUpdatePayload {
        dimension = dimension == null ? "" : dimension;
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
