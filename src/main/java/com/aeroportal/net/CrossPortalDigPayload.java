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
 * 客户端 → 服务端：隔着门对"对侧"的方块做一次挖掘动作。
 *
 * <h2>为什么必须带 {@code portalId} 与 {@code fromSideA}</h2>
 * <p>目标方块在<b>另一侧维度</b>，光有坐标服务端无法判定"这次挖掘是不是合法的跨门行为"：
 * 同一个坐标在别的门后、或从门的反方向看，都不该被同一条记录授权。带上门 id + 进入侧，
 * 服务端就能用 {@code PortalGeometry} 反查"这条视线是否真的从这一面穿过去"，
 * 而不是被迫信任客户端上报的命中点。
 *
 * <h2>为什么坐标仍要发</h2>
 * <p>服务端虽然有门的几何，但它没有玩家的视线（跨门后的射线要在对侧坐标系里重算），
 * 客户端已经算过一次；服务端拿它当"客户端声称的目标"，再用自己的几何做一次独立校验，
 * 不一致就丢弃。这不是安全边界，但能让"客户端算错/被改包"退化成"什么都没发生"。
 *
 * <p>{@code sequence} 用于丢弃乱序的旧进度包：{@link DigPhase#PROGRESS} 是高频心跳，
 * UDP 风格的乱序/重发在弱网下很常见，服务端按 sequence 单调递增判断，旧包直接忽略。
 */
public record CrossPortalDigPayload(UUID portalId, boolean fromSideA, BlockPos pos, Direction face,
                                   DigPhase phase, int sequence) implements CustomPacketPayload {

    public static final Type<CrossPortalDigPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath(AeroPortals.MODID, "cross_portal_dig"));

    public static final StreamCodec<ByteBuf, CrossPortalDigPayload> STREAM_CODEC = StreamCodec.of(
            (buf, payload) -> {
                UUID id = payload.portalId();
                buf.writeLong(id.getMostSignificantBits());
                buf.writeLong(id.getLeastSignificantBits());
                buf.writeBoolean(payload.fromSideA());
                // BlockPos 用 asLong：与 FriendlyByteBuf#writeBlockPos 的线上格式完全一致，
                // 而这里拿到的是裸 ByteBuf（没有 writeBlockPos 方法）。
                buf.writeLong(payload.pos().asLong());
                buf.writeByte(payload.face().ordinal());
                buf.writeByte(payload.phase().ordinal());
                buf.writeInt(payload.sequence());
            },
            buf -> {
                UUID id = new UUID(buf.readLong(), buf.readLong());
                boolean sideA = buf.readBoolean();
                BlockPos pos = BlockPos.of(buf.readLong());
                Direction[] dirs = Direction.values();
                int faceOrd = buf.readUnsignedByte();
                // 越界回退 NORTH 而不是抛异常：畸形包只该让这次挖掘失效，不该断连。
                Direction face = faceOrd < dirs.length ? dirs[faceOrd] : Direction.NORTH;
                DigPhase[] phases = DigPhase.values();
                int phaseOrd = buf.readUnsignedByte();
                // 越界回退 ABORT：见 DigPhase 的类注释——未知阶段一律当"停下"。
                DigPhase phase = phaseOrd < phases.length ? phases[phaseOrd] : DigPhase.ABORT;
                int sequence = buf.readInt();
                return new CrossPortalDigPayload(id, sideA, pos, face, phase, sequence);
            });

    /** 空 id / 空坐标的防御：服务端按 id 查门，null 会让它在 lookup 阶段就 NPE 断连。 */
    public CrossPortalDigPayload {
        portalId = portalId == null ? new UUID(0L, 0L) : portalId;
        pos = pos == null ? BlockPos.ZERO : pos.immutable();
        face = face == null ? Direction.NORTH : face;
        phase = phase == null ? DigPhase.ABORT : phase;
        sequence = Math.max(0, sequence);
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
