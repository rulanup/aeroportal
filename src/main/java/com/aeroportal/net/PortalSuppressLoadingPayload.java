package com.aeroportal.net;

import com.aeroportal.AeroPortals;
import io.netty.buffer.ByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/**
 * 服务端 → 客户端：通知客户端激活短时跨维度加载屏抑制窗口。
 *
 * <p>仅在 {@code PortalTeleportService} 执行传送门跨维度传送前发送，
 * 避免全局屏蔽原版地狱门/末地门的加载界面。
 */
public record PortalSuppressLoadingPayload(int durationTicks) implements CustomPacketPayload {

    public static final Type<PortalSuppressLoadingPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath(AeroPortals.MODID, "suppress_loading"));

    public static final StreamCodec<ByteBuf, PortalSuppressLoadingPayload> STREAM_CODEC =
            StreamCodec.composite(
                    ByteBufCodecs.VAR_INT, PortalSuppressLoadingPayload::durationTicks,
                    PortalSuppressLoadingPayload::new);

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
