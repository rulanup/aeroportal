package com.aeroportal.net;

import com.aeroportal.AeroPortals;
import io.netty.buffer.ByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/** Opt-in test-controller request to advance after one observed v3 result and ten verified ticks. */
public record PortalTraversalAdvancePayload(int stage, int leg, long acceptedSequence)
        implements CustomPacketPayload {
    public static final Type<PortalTraversalAdvancePayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(AeroPortals.MODID, "traversal_advance_v1"));
    public static final StreamCodec<ByteBuf, PortalTraversalAdvancePayload> STREAM_CODEC = StreamCodec.of(
            (buf, value) -> {
                buf.writeByte(value.stage());
                buf.writeByte(value.leg());
                buf.writeLong(value.acceptedSequence());
            },
            buf -> {
                if (buf.readableBytes() != 10) {
                    throw new IllegalArgumentException("traversal advance payload must be exactly 10 bytes");
                }
                return new PortalTraversalAdvancePayload(buf.readUnsignedByte(), buf.readUnsignedByte(), buf.readLong());
            });

    public PortalTraversalAdvancePayload {
        if (stage < 0 || stage > PortalTraversalSetupPayload.LAST_STAGE || leg < 0 || leg > 1
                || acceptedSequence <= 0L) {
            throw new IllegalArgumentException("invalid traversal advance fields");
        }
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
