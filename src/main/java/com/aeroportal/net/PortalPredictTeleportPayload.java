package com.aeroportal.net;

import com.aeroportal.AeroPortals;
import io.netty.buffer.ByteBuf;
import java.util.UUID;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/**
 * 客户端 → 服务端：玩家已经在本地预测穿过了一扇<b>同维度</b>门，请求服务端按同一落点做权威传送。
 *
 * <p>包携带单调递增的会话序号、门对/入口脚位和客户端预测落点。服务端仍重解门几何，
 * 检查入口距离、同维度、孔径、冷却、序号与落点和服务端重算值的一致性；客户端落点不是权威坐标。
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
public record PortalPredictTeleportPayload(long sequence, UUID linkId, boolean sideA,
                                            double x, double y, double z,
                                            double exitX, double exitY, double exitZ)
        implements CustomPacketPayload {

    public static final Type<PortalPredictTeleportPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath(AeroPortals.MODID, "predict_teleport_v2"));

    public static final StreamCodec<ByteBuf, PortalPredictTeleportPayload> STREAM_CODEC = StreamCodec.of(
            (buf, payload) -> {
                buf.writeLong(payload.sequence());
                buf.writeLong(payload.linkId().getMostSignificantBits());
                buf.writeLong(payload.linkId().getLeastSignificantBits());
                buf.writeBoolean(payload.sideA());
                buf.writeDouble(payload.x());
                buf.writeDouble(payload.y());
                buf.writeDouble(payload.z());
                buf.writeDouble(payload.exitX());
                buf.writeDouble(payload.exitY());
                buf.writeDouble(payload.exitZ());
            },
            buf -> new PortalPredictTeleportPayload(
                    buf.readLong(),
                    new UUID(buf.readLong(), buf.readLong()),
                    buf.readBoolean(),
                    buf.readDouble(),
                    buf.readDouble(),
                    buf.readDouble(),
                    buf.readDouble(),
                    buf.readDouble(),
                    buf.readDouble()));

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
