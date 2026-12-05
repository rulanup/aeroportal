package com.aeroportal.net;

import com.aeroportal.AeroPortals;
import io.netty.buffer.ByteBuf;
import java.util.Objects;
import java.util.UUID;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import org.joml.Vector3d;

/** Client evidence that a sampled crossing was refused by local exit preflight. */
public record PortalPredictPreflightAbortPayload(long sequence, UUID linkId, boolean sideA,
        ResourceLocation dimension, double previousTime, double currentTime, Vector3d previousFeet,
        Vector3d currentFeet, Vector3d intersectionLocal, int reason)
        implements CustomPacketPayload {
    public static final int DESTINATION_APERTURE_NOT_FIT = 0;
    public static final int EXIT_PLACEMENT_BLOCKED = 1;
    private static final int TRAILING_BYTES = 89;

    public static final Type<PortalPredictPreflightAbortPayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(AeroPortals.MODID, "predict_preflight_abort_v1"));
    public static final StreamCodec<ByteBuf, PortalPredictPreflightAbortPayload> STREAM_CODEC = StreamCodec.of(
            PortalPredictPreflightAbortPayload::write, PortalPredictPreflightAbortPayload::read);

    public PortalPredictPreflightAbortPayload {
        Objects.requireNonNull(linkId, "linkId");
        Objects.requireNonNull(dimension, "dimension");
        previousFeet = copy(previousFeet, "previousFeet");
        currentFeet = copy(currentFeet, "currentFeet");
        intersectionLocal = copy(intersectionLocal, "intersectionLocal");
        if (sequence <= 0 || !Double.isFinite(previousTime) || !Double.isFinite(currentTime)
                || reason < DESTINATION_APERTURE_NOT_FIT || reason > EXIT_PLACEMENT_BLOCKED) {
            throw new IllegalArgumentException("invalid preflight abort fields");
        }
    }

    @Override public Vector3d previousFeet() { return new Vector3d(previousFeet); }
    @Override public Vector3d currentFeet() { return new Vector3d(currentFeet); }
    @Override public Vector3d intersectionLocal() { return new Vector3d(intersectionLocal); }

    private static Vector3d copy(Vector3d vector, String name) {
        return new Vector3d(Objects.requireNonNull(vector, name));
    }

    private static void write(ByteBuf buffer, PortalPredictPreflightAbortPayload payload) {
        buffer.writeLong(payload.sequence());
        buffer.writeLong(payload.linkId().getMostSignificantBits());
        buffer.writeLong(payload.linkId().getLeastSignificantBits());
        buffer.writeBoolean(payload.sideA());
        PortalPredictSweepPayload.writeDimension(buffer, payload.dimension());
        buffer.writeDouble(payload.previousTime());
        buffer.writeDouble(payload.currentTime());
        PortalPredictSweepPayload.writeVector(buffer, payload.previousFeet());
        PortalPredictSweepPayload.writeVector(buffer, payload.currentFeet());
        PortalPredictSweepPayload.writeVector(buffer, payload.intersectionLocal());
        buffer.writeByte(payload.reason());
    }

    private static PortalPredictPreflightAbortPayload read(ByteBuf buffer) {
        PortalPredictSweepPayload.requireReadable(buffer, 25);
        long sequence = buffer.readLong();
        UUID linkId = new UUID(buffer.readLong(), buffer.readLong());
        boolean sideA = buffer.readBoolean();
        ResourceLocation dimension = PortalPredictSweepPayload.readDimension(buffer);
        PortalPredictSweepPayload.requireReadable(buffer, TRAILING_BYTES);
        double previousTime = buffer.readDouble();
        double currentTime = buffer.readDouble();
        Vector3d previousFeet = PortalPredictSweepPayload.readVector(buffer);
        Vector3d currentFeet = PortalPredictSweepPayload.readVector(buffer);
        Vector3d intersectionLocal = PortalPredictSweepPayload.readVector(buffer);
        int reason = buffer.readUnsignedByte();
        if (buffer.isReadable()) throw new IllegalArgumentException("preflight abort payload has trailing bytes");
        return new PortalPredictPreflightAbortPayload(sequence, linkId, sideA, dimension,
                previousTime, currentTime, previousFeet, currentFeet, intersectionLocal, reason);
    }

    @Override public Type<? extends CustomPacketPayload> type() { return TYPE; }
}
