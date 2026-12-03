package com.aeroportal.net;

import com.aeroportal.AeroPortals;
import io.netty.buffer.ByteBuf;
import java.util.Objects;
import java.util.UUID;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/** Opt-in, test-only server setup for the dedicated-client traversal harness. */
public record PortalTraversalSetupPayload(int stage, int leg, boolean reusePosition, UUID pairId,
                                          double x, double y, double z, float yaw,
                                          float flyingSpeed, int ticksPerRender)
        implements CustomPacketPayload {
    public static final int STRAIGHT = 0;
    public static final int DIAGONAL_HIGH_SPEED = 1;
    public static final int LOW_FPS_ONE_TICK = 2;
    public static final int LOW_FPS_TWO_TICKS = 3;
    public static final int LOW_FPS_FIVE_TICKS = 4;
    public static final int LOW_FPS_TEN_TICKS = 5;
    public static final int ROUND_TRIP = 6;
    public static final int LAST_STAGE = ROUND_TRIP;

    public static final Type<PortalTraversalSetupPayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(AeroPortals.MODID, "traversal_setup_v1"));
    public static final StreamCodec<ByteBuf, PortalTraversalSetupPayload> STREAM_CODEC = StreamCodec.of(
            (buf, value) -> {
                buf.writeByte(value.stage());
                buf.writeByte(value.leg());
                buf.writeBoolean(value.reusePosition());
                buf.writeLong(value.pairId().getMostSignificantBits());
                buf.writeLong(value.pairId().getLeastSignificantBits());
                buf.writeDouble(value.x());
                buf.writeDouble(value.y());
                buf.writeDouble(value.z());
                buf.writeFloat(value.yaw());
                buf.writeFloat(value.flyingSpeed());
                buf.writeByte(value.ticksPerRender());
            },
            buf -> {
                if (buf.readableBytes() != 52) {
                    throw new IllegalArgumentException("traversal setup payload must be exactly 52 bytes");
                }
                int stage = buf.readUnsignedByte();
                int leg = buf.readUnsignedByte();
                boolean reuse = buf.readBoolean();
                UUID pairId = new UUID(buf.readLong(), buf.readLong());
                double x = buf.readDouble();
                double y = buf.readDouble();
                double z = buf.readDouble();
                float yaw = buf.readFloat();
                float speed = buf.readFloat();
                int ticksPerRender = buf.readUnsignedByte();
                return new PortalTraversalSetupPayload(stage, leg, reuse, pairId, x, y, z,
                        yaw, speed, ticksPerRender);
            });

    public PortalTraversalSetupPayload {
        Objects.requireNonNull(pairId, "pairId");
        if (stage < 0 || stage > LAST_STAGE || leg < 0 || leg > 1
                || !Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)
                || !Float.isFinite(yaw) || !(flyingSpeed > 0.0f) || !Float.isFinite(flyingSpeed)
                || ticksPerRender < 1 || ticksPerRender > 10) {
            throw new IllegalArgumentException("invalid traversal setup fields");
        }
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
