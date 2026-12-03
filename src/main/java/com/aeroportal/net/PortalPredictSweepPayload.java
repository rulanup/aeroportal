package com.aeroportal.net;

import com.aeroportal.AeroPortals;
import io.netty.buffer.ByteBuf;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.UUID;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import org.joml.Vector3d;

/**
 * Client sweep evidence. Geometry and history selection remain server authoritative.
 * Times identify logical-pose ticks plus frame phase; the explicit old endpoints
 * describe interpolation phase and never replace the server's own old positions.
 * The dimension has a two-byte unsigned UTF-8 byte length, limited to 256 bytes.
 */
public record PortalPredictSweepPayload(long sequence, UUID linkId, boolean sideA, ResourceLocation dimension,
                                       double previousTime, double currentTime,
                                       Vector3d previousFeet, Vector3d currentFeet, Vector3d mappingFeet,
                                       Vector3d renderPreviousFeet, Vector3d entityPreviousFeet, double partialTick,
                                       Vector3d intersectionLocal, Vector3d claimedExit, boolean recovery)
        implements CustomPacketPayload {
    private static final int MAX_DIMENSION_BYTES = 256;
    private static final int FIXED_TRAILING_BYTES = 193;

    public static final Type<PortalPredictSweepPayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(AeroPortals.MODID, "predict_sweep_v3"));

    public static final StreamCodec<ByteBuf, PortalPredictSweepPayload> STREAM_CODEC = StreamCodec.of(
            PortalPredictSweepPayload::write, PortalPredictSweepPayload::read);

    public PortalPredictSweepPayload {
        Objects.requireNonNull(linkId, "linkId");
        Objects.requireNonNull(dimension, "dimension");
        previousFeet = copy(previousFeet, "previousFeet");
        currentFeet = copy(currentFeet, "currentFeet");
        mappingFeet = copy(mappingFeet, "mappingFeet");
        renderPreviousFeet = copy(renderPreviousFeet, "renderPreviousFeet");
        entityPreviousFeet = copy(entityPreviousFeet, "entityPreviousFeet");
        intersectionLocal = copy(intersectionLocal, "intersectionLocal");
        claimedExit = copy(claimedExit, "claimedExit");
    }

    public Vector3d previousFeet() {
        return new Vector3d(previousFeet);
    }

    public Vector3d currentFeet() {
        return new Vector3d(currentFeet);
    }

    public Vector3d mappingFeet() {
        return new Vector3d(mappingFeet);
    }

    public Vector3d renderPreviousFeet() {
        return new Vector3d(renderPreviousFeet);
    }

    public Vector3d entityPreviousFeet() {
        return new Vector3d(entityPreviousFeet);
    }

    public Vector3d intersectionLocal() {
        return new Vector3d(intersectionLocal);
    }

    public Vector3d claimedExit() {
        return new Vector3d(claimedExit);
    }

    private static Vector3d copy(Vector3d vector, String name) {
        return new Vector3d(Objects.requireNonNull(vector, name));
    }

    private static void write(ByteBuf buffer, PortalPredictSweepPayload payload) {
        buffer.writeLong(payload.sequence);
        buffer.writeLong(payload.linkId.getMostSignificantBits());
        buffer.writeLong(payload.linkId.getLeastSignificantBits());
        buffer.writeBoolean(payload.sideA);
        writeDimension(buffer, payload.dimension);
        buffer.writeDouble(payload.previousTime);
        buffer.writeDouble(payload.currentTime);
        writeVector(buffer, payload.previousFeet);
        writeVector(buffer, payload.currentFeet);
        writeVector(buffer, payload.mappingFeet);
        writeVector(buffer, payload.renderPreviousFeet);
        writeVector(buffer, payload.entityPreviousFeet);
        buffer.writeDouble(payload.partialTick);
        writeVector(buffer, payload.intersectionLocal);
        writeVector(buffer, payload.claimedExit);
        buffer.writeBoolean(payload.recovery);
    }

    private static PortalPredictSweepPayload read(ByteBuf buffer) {
        requireReadable(buffer, 25);
        long sequence = buffer.readLong();
        UUID linkId = new UUID(buffer.readLong(), buffer.readLong());
        boolean sideA = buffer.readBoolean();
        ResourceLocation dimension = readDimension(buffer);
        requireReadable(buffer, FIXED_TRAILING_BYTES);
        double previousTime = buffer.readDouble();
        double currentTime = buffer.readDouble();
        Vector3d previousFeet = readVector(buffer);
        Vector3d currentFeet = readVector(buffer);
        Vector3d mappingFeet = readVector(buffer);
        Vector3d renderPreviousFeet = readVector(buffer);
        Vector3d entityPreviousFeet = readVector(buffer);
        double partialTick = buffer.readDouble();
        Vector3d intersectionLocal = readVector(buffer);
        Vector3d claimedExit = readVector(buffer);
        boolean recovery = buffer.readBoolean();
        return new PortalPredictSweepPayload(sequence, linkId, sideA, dimension, previousTime, currentTime,
                previousFeet, currentFeet, mappingFeet, renderPreviousFeet, entityPreviousFeet, partialTick,
                intersectionLocal, claimedExit, recovery);
    }

    // Shared with the result codec so both directions enforce the same allocation bound.
    static void writeDimension(ByteBuf buffer, ResourceLocation dimension) {
        String text = dimension.toString();
        if (text.isEmpty() || text.length() > MAX_DIMENSION_BYTES) {
            throw new IllegalArgumentException("Dimension identifier exceeds 256 UTF-8 bytes");
        }
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_DIMENSION_BYTES) {
            throw new IllegalArgumentException("Dimension identifier exceeds 256 UTF-8 bytes");
        }
        buffer.writeByte((bytes.length >>> 8) & 255);
        buffer.writeByte(bytes.length & 255);
        for (byte value : bytes) {
            buffer.writeByte(value);
        }
    }

    static ResourceLocation readDimension(ByteBuf buffer) {
        requireReadable(buffer, 2);
        int length = (buffer.readUnsignedByte() << 8) | buffer.readUnsignedByte();
        if (length < 1 || length > MAX_DIMENSION_BYTES) {
            throw new IllegalArgumentException("Dimension identifier length must be within 1..256 bytes");
        }
        requireReadable(buffer, length);
        byte[] bytes = new byte[length];
        for (int i = 0; i < length; i++) {
            bytes[i] = (byte) buffer.readUnsignedByte();
        }
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException malformed) {
            throw new IllegalArgumentException("Malformed dimension UTF-8", malformed);
        }
        try {
            return ResourceLocation.parse(text);
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("Invalid dimension identifier", invalid);
        }
    }

    static void requireReadable(ByteBuf buffer, int bytes) {
        if (buffer.readableBytes() < bytes) {
            throw new IllegalArgumentException("Truncated portal prediction payload");
        }
    }

    static void writeVector(ByteBuf buffer, Vector3d vector) {
        buffer.writeDouble(vector.x);
        buffer.writeDouble(vector.y);
        buffer.writeDouble(vector.z);
    }

    static Vector3d readVector(ByteBuf buffer) {
        return new Vector3d(buffer.readDouble(), buffer.readDouble(), buffer.readDouble());
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
