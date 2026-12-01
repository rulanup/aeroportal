package com.aeroportal.net;

import com.aeroportal.AeroPortals;
import io.netty.buffer.ByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/**
 * 客户端 → 服务端：把准星算出来的世界点交给服务端，或者请求"确认配对"。
 *
 * <h2>为什么要带坐标</h2>
 * <p>1.21.1 里 {@code Item#use（右键空气）}拿不到命中点：原版只发
 * {@code ServerboundUseItemPacket}，里面没有射线结果。而自由点建门要的正是"准星指向哪个世界坐标"。
 * 服务端虽然可以从玩家朝向自己再投一次射线，但那样得到的结果和玩家屏幕上看到的不一定是同一个
 * （客户端按自己渲染的区块裁剪，服务端按已加载区块裁剪，边界处会差一格）。
 * 与其让玩家"点这儿却建到那儿"，不如让客户端把它当时<strong>真正看到</strong>的点发过来，
 * 服务端只负责校验与推进状态——参考实现（Immersive Portals 的 portal_wand）也是这个结构。
 *
 * <h2>为什么确认也走同一个包</h2>
 * <p>确认（潜行右键）在客户端与选点共用同两个入口（{@code Item#use} / {@code Item#useOn}），
 * 只是潜行时改成"确认"。用一个包的 {@code confirm} 标志区分，服务端就只有
 * 「{@link com.aeroportal.item.PortalPointSelection}」这一条入口，
 * 不会出现"方块路径由 useOn 处理、空气路径由包处理"这种两侧判断不一致的分裂。
 *
 * <h2>为什么带 hand</h2>
 * <p>连接器可以拿在主手也可以拿在副手，两只手各有一份独立的选点状态
 * （状态存在 ItemStack 的组件上）。包不带手，服务端就只能猜主手，
 * 副手选择时表现为"点到了主手那把连接器上"。
 */
public record PortalSelectPointPayload(boolean confirm, boolean offhand, double x, double y, double z)
        implements CustomPacketPayload {

    public static final Type<PortalSelectPointPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath(AeroPortals.MODID, "select_point"));

    public static final StreamCodec<ByteBuf, PortalSelectPointPayload> STREAM_CODEC = StreamCodec.of(
            (buf, payload) -> {
                buf.writeBoolean(payload.confirm());
                buf.writeBoolean(payload.offhand());
                // 用 writeDouble 而不是整型量化：半格对齐后的坐标仍可能是 x.5，而且
                // 一次选点只发生一次，五个字节的差异在总带宽里可以忽略。
                buf.writeDouble(payload.x());
                buf.writeDouble(payload.y());
                buf.writeDouble(payload.z());
            },
            buf -> new PortalSelectPointPayload(
                    buf.readBoolean(), buf.readBoolean(),
                    buf.readDouble(), buf.readDouble(), buf.readDouble()));

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
