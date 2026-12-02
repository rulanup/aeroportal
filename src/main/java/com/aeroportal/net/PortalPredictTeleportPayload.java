package com.aeroportal.net;

import com.aeroportal.AeroPortals;
import io.netty.buffer.ByteBuf;
import java.util.UUID;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/**
 * 客户端 → 服务端：玩家已经在本地预测穿过了一扇<b>同维度</b>门，请求服务端按同一落点做权威传送。
 *
 * <p><b>为什么不带目标坐标：</b>落点由服务端用 {@code PortalTransform.mapPosition} 从
 * {@code feetBefore} 自己算。客户端只说"我从哪儿穿过去的"，说不了"我要去哪儿"——
 * 后者等于把任意瞬移交给客户端。这与原版 {@code ServerboundMovePlayerPacket} 的信任边界一致。
 *
 * <p><b>为什么只带脚位不带眼位：</b>{@code PortalTeleportService} 的既有映射是脚位→脚位，
 * 预测侧必须用同一套语义，否则两侧落点会差一个眼高（1.62 格），表现为过门后回拉一下。
 *
 * <p><b>为什么只有同维度：</b>跨维度时客户端没有目标维度的 {@code ClientLevel}，
 * 无法本地预测；那条路径仍走服务端权威传送 + 加载屏抑制。
 *
 * @param linkId  穿过的 {@link com.aeroportal.portal.PortalLink} id
 * @param sideA   true 表示从 A 侧穿向 B 侧
 * @param x       穿门<b>之前</b>的脚位（世界坐标）
 */
public record PortalPredictTeleportPayload(UUID linkId, boolean sideA, double x, double y, double z)
        implements CustomPacketPayload {

    public static final Type<PortalPredictTeleportPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath(AeroPortals.MODID, "predict_teleport"));

    public static final StreamCodec<ByteBuf, PortalPredictTeleportPayload> STREAM_CODEC = StreamCodec.of(
            (buf, payload) -> {
                buf.writeLong(payload.linkId().getMostSignificantBits());
                buf.writeLong(payload.linkId().getLeastSignificantBits());
                buf.writeBoolean(payload.sideA());
                buf.writeDouble(payload.x());
                buf.writeDouble(payload.y());
                buf.writeDouble(payload.z());
            },
            buf -> new PortalPredictTeleportPayload(
                    new UUID(buf.readLong(), buf.readLong()),
                    buf.readBoolean(),
                    buf.readDouble(),
                    buf.readDouble(),
                    buf.readDouble()));

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
