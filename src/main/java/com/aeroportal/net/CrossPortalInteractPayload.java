package com.aeroportal.net;

import com.aeroportal.AeroPortals;
import io.netty.buffer.ByteBuf;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/**
 * 客户端 → 服务端：隔着门对"对侧"方块做一次右键交互（使用方块 / 放置方块）。
 *
 * <h2>为什么一次右键要拆成 {@code place} 一个布尔</h2>
 * <p>原版的右键在服务端只有一条路：{@code ServerPlayerGameMode#useItemOn}。但它内部
 * 同时覆盖"对已有方块调用 {@code useItemOn}"与"对方块相邻位置放置手持方块"两种结果，
 * 而跨门场景里这两件事的<b>校验目标不同</b>：交互看的是被点方块，放置看的是相邻空位
 * （门后可能是虚空/未加载区块，必须单独判断能不能放）。客户端在本地已经知道原版会走哪条，
 * 上报出来让服务端只跑对应那一条，避免"服务端重跑一遍原版分支后得出不同结论"。
 *
 * <h2>{@code hitX/Y/Z} 为什么要发</h2>
 * <p>方块内部命中点决定台阶半砖朝向、告示牌朝向、拉杆朝向等细节；只发方块坐标的话，
 * 服务端会退化成"永远按方块中心处理"，表现为过门后放置朝向总偏一格。
 * 三个 float 共 12 字节，换掉一类难查的朝向 bug 是值的。
 *
 * <p>与 {@link CrossPortalDigPayload} 一样，坐标与命中点都只是"客户端声称"，
 * 服务端仍要用门的几何独立校验一次（见 {@code CrossPortalInteractionService}）。
 */
public record CrossPortalInteractPayload(UUID portalId, boolean fromSideA, BlockPos pos, Direction face,
                                        float hitX, float hitY, float hitZ, boolean offhand, boolean place)
        implements CustomPacketPayload {

    public static final Type<CrossPortalInteractPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath(AeroPortals.MODID, "cross_portal_interact"));

    public static final StreamCodec<ByteBuf, CrossPortalInteractPayload> STREAM_CODEC = StreamCodec.of(
            (buf, payload) -> {
                UUID id = payload.portalId();
                buf.writeLong(id.getMostSignificantBits());
                buf.writeLong(id.getLeastSignificantBits());
                buf.writeBoolean(payload.fromSideA());
                // 裸 ByteBuf 没有 writeBlockPos，asLong 与原版该方法的线上格式一致。
                buf.writeLong(payload.pos().asLong());
                buf.writeByte(payload.face().ordinal());
                buf.writeFloat(payload.hitX());
                buf.writeFloat(payload.hitY());
                buf.writeFloat(payload.hitZ());
                buf.writeBoolean(payload.offhand());
                buf.writeBoolean(payload.place());
            },
            buf -> {
                UUID id = new UUID(buf.readLong(), buf.readLong());
                boolean sideA = buf.readBoolean();
                BlockPos pos = BlockPos.of(buf.readLong());
                Direction[] dirs = Direction.values();
                int faceOrd = buf.readUnsignedByte();
                // 越界回退 NORTH：畸形包只该让这次交互失效，不该断连。
                Direction face = faceOrd < dirs.length ? dirs[faceOrd] : Direction.NORTH;
                float hx = buf.readFloat();
                float hy = buf.readFloat();
                float hz = buf.readFloat();
                boolean offhand = buf.readBoolean();
                boolean place = buf.readBoolean();
                return new CrossPortalInteractPayload(id, sideA, pos, face, hx, hy, hz, offhand, place);
            });

    /**
     * 命中点夹到方块内部的 {@code [0,1]}，并把可能为 null 的字段换成安全默认值。
     *
     * <p>夹取放在构造器而不是解码器：客户端本地构造的对象也走这里，两端语义因此完全一致；
     * 而 NaN 一旦流进 {@code BlockPos.containing} 之类的地方会抛出极难定位的异常。
     */
    public CrossPortalInteractPayload {
        portalId = portalId == null ? new UUID(0L, 0L) : portalId;
        pos = pos == null ? BlockPos.ZERO : pos.immutable();
        face = face == null ? Direction.NORTH : face;
        hitX = clampHit(hitX);
        hitY = clampHit(hitY);
        hitZ = clampHit(hitZ);
    }

    private static float clampHit(float value) {
        // NaN 的比较恒为 false，所以先单独拦掉，否则 NaN 会穿过 Math.max/min。
        if (Float.isNaN(value)) {
            return 0.5F;
        }
        return Math.max(0.0F, Math.min(1.0F, value));
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
