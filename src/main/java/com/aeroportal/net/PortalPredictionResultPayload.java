package com.aeroportal.net;

import com.aeroportal.AeroPortals;
import io.netty.buffer.ByteBuf;
import java.util.Objects;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import org.joml.Vector3d;

/**
 * A sequence-scoped result. Only ACCEPTED uses correction as server exit minus
 * the client's claim; other statuses use zero and recover through vanilla's
 * position packet. teleportId identifies that transaction and is never an ACK.
 */
public record PortalPredictionResultPayload(long sequence, ResourceLocation dimension, Status status, Reason reason,
                                            Vector3d correction, int teleportId) implements CustomPacketPayload {
    // Ordinals are the v3 wire values: preserve these orders.
    public enum Status { ACCEPTED, REJECTED, DEFERRED, RECOVERED }
    public enum Reason { NONE, INVALID, STALE, GEOMETRY, COOLDOWN, UNREACHABLE, CLAIM, AWAITING, REPLAY, RECOVERY }

    private static final Status[] STATUSES = Status.values();
    private static final Reason[] REASONS = Reason.values();

    public static final Type<PortalPredictionResultPayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(AeroPortals.MODID, "prediction_result_v3"));

    public static final StreamCodec<ByteBuf, PortalPredictionResultPayload> STREAM_CODEC = StreamCodec.of(
            PortalPredictionResultPayload::write, PortalPredictionResultPayload::read);

    public PortalPredictionResultPayload {
        Objects.requireNonNull(dimension, "dimension");
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(reason, "reason");
        correction = new Vector3d(Objects.requireNonNull(correction, "correction"));
    }

    public Vector3d correction() {
        return new Vector3d(correction);
    }

    private static void write(ByteBuf buffer, PortalPredictionResultPayload payload) {
        buffer.writeLong(payload.sequence);
        PortalPredictSweepPayload.writeDimension(buffer, payload.dimension);
        buffer.writeByte(payload.status.ordinal());
        buffer.writeByte(payload.reason.ordinal());
        PortalPredictSweepPayload.writeVector(buffer, payload.correction);
        buffer.writeInt(payload.teleportId);
    }

    private static PortalPredictionResultPayload read(ByteBuf buffer) {
        PortalPredictSweepPayload.requireReadable(buffer, 8);
        long sequence = buffer.readLong();
        ResourceLocation dimension = PortalPredictSweepPayload.readDimension(buffer);
        PortalPredictSweepPayload.requireReadable(buffer, 30);
        int status = buffer.readUnsignedByte();
        int reason = buffer.readUnsignedByte();
        if (status >= STATUSES.length || reason >= REASONS.length) {
            throw new IllegalArgumentException("Unknown portal prediction result status or reason");
        }
        Vector3d correction = PortalPredictSweepPayload.readVector(buffer);
        int teleportId = buffer.readInt();
        return new PortalPredictionResultPayload(sequence, dimension, STATUSES[status], REASONS[reason],
                correction, teleportId);
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
