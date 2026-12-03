package com.aeroportal.net;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.resources.ResourceLocation;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Real buffer contract tests: field loss, aliasing, and hostile lengths must fail. */
class PortalSweepPayloadTest {
    private static final UUID LINK = new UUID(0x1122334455667788L, 0x99AABBCCDDEEFF00L);
    private static final ResourceLocation DIMENSION = ResourceLocation.parse("minecraft:overworld");

    @Test
    void sweepRoundTripPreservesEveryField() {
        PortalPredictSweepPayload input = sweep(DIMENSION, true, false);
        PortalPredictSweepPayload output = roundTrip(PortalPredictSweepPayload.STREAM_CODEC, input);
        assertEquals(73L, output.sequence());
        assertEquals(LINK, output.linkId());
        assertTrue(output.sideA());
        assertEquals(DIMENSION, output.dimension());
        assertEquals(512.25, output.previousTime(), 0.0);
        assertEquals(513.75, output.currentTime(), 0.0);
        assertVector(new Vector3d(1.25, 64.5, -3.75), output.previousFeet());
        assertVector(new Vector3d(2.5, 65.75, -4.0), output.currentFeet());
        assertVector(new Vector3d(2.25, 65.25, -3.875), output.mappingFeet());
        assertVector(new Vector3d(1.0, 64.25, -3.5), output.renderPreviousFeet());
        assertVector(new Vector3d(0.875, 64.0, -3.25), output.entityPreviousFeet());
        assertEquals(0.75, output.partialTick(), 0.0);
        assertVector(new Vector3d(0.75, 1.25, 0.0), output.intersectionLocal());
        assertVector(new Vector3d(-100.5, 70.25, 200.875), output.claimedExit());
        assertFalse(output.recovery());
    }

    @Test
    void reverseAndRecoveryFlagsSurviveRoundTrip() {
        PortalPredictSweepPayload output = roundTrip(PortalPredictSweepPayload.STREAM_CODEC,
                sweep(DIMENSION, false, true));
        assertFalse(output.sideA());
        assertTrue(output.recovery());
    }

    @Test
    void sweepConstructionDetachesAllInputVectorsBeforeEncoding() {
        Vector3d previous = new Vector3d(1, 2, 3);
        Vector3d current = new Vector3d(4, 5, 6);
        Vector3d mapping = new Vector3d(7, 8, 9);
        Vector3d renderPrevious = new Vector3d(10, 11, 12);
        Vector3d entityPrevious = new Vector3d(13, 14, 15);
        Vector3d intersection = new Vector3d(16, 17, 18);
        Vector3d claim = new Vector3d(19, 20, 21);
        PortalPredictSweepPayload input = new PortalPredictSweepPayload(9L, LINK, true, DIMENSION,
                10.0, 11.0, previous, current, mapping, renderPrevious, entityPrevious, 0.25,
                intersection, claim, false);
        previous.set(90, 90, 90);
        current.set(91, 91, 91);
        mapping.set(92, 92, 92);
        renderPrevious.set(93, 93, 93);
        entityPrevious.set(94, 94, 94);
        intersection.set(95, 95, 95);
        claim.set(96, 96, 96);
        PortalPredictSweepPayload output = roundTrip(PortalPredictSweepPayload.STREAM_CODEC, input);
        assertVector(new Vector3d(1, 2, 3), output.previousFeet());
        assertVector(new Vector3d(4, 5, 6), output.currentFeet());
        assertVector(new Vector3d(7, 8, 9), output.mappingFeet());
        assertVector(new Vector3d(10, 11, 12), output.renderPreviousFeet());
        assertVector(new Vector3d(13, 14, 15), output.entityPreviousFeet());
        assertVector(new Vector3d(16, 17, 18), output.intersectionLocal());
        assertVector(new Vector3d(19, 20, 21), output.claimedExit());
        assertEquals(0.25, output.partialTick(), 0.0);
    }

    @Test
    void sweepHasBoundedFixedNumericShapeAndDedicatedType() {
        assertEquals(ResourceLocation.parse("aeroportal:predict_sweep_v3"),
                PortalPredictSweepPayload.TYPE.id());
        assertEquals(239, encodedSize(PortalPredictSweepPayload.STREAM_CODEC,
                sweep(DIMENSION, true, false)));
        ResourceLocation longest = ResourceLocation.parse("a:" + "p".repeat(254));
        assertEquals(476, encodedSize(PortalPredictSweepPayload.STREAM_CODEC,
                sweep(longest, false, true)));
        assertEquals(longest, roundTrip(PortalPredictSweepPayload.STREAM_CODEC,
                sweep(longest, false, true)).dimension());
    }

    @Test
    void sweepEncoderRejectsOversizedDimension() {
        ResourceLocation oversized = ResourceLocation.parse("a:" + "p".repeat(255));
        assertThrows(IllegalArgumentException.class,
                () -> encodedSize(PortalPredictSweepPayload.STREAM_CODEC, sweep(oversized, true, false)));
    }

    @Test
    void sweepDecoderRejectsEmptyOversizedAndUnsignedHostileLengths() {
        for (int length : new int[]{0, 257, 65535}) {
            ByteBuf buffer = Unpooled.buffer();
            try {
                writeSweepPrefix(buffer);
                writeDimensionLength(buffer, length);
                assertThrows(IllegalArgumentException.class,
                        () -> PortalPredictSweepPayload.STREAM_CODEC.decode(buffer), "length=" + length);
            } finally {
                buffer.release();
            }
        }
    }

    @Test
    void sweepDecoderRejectsDimensionLengthLargerThanRemainingBytes() {
        ByteBuf buffer = Unpooled.buffer();
        try {
            writeSweepPrefix(buffer);
            writeDimensionLength(buffer, 256);
            buffer.writeByte('a');
            assertThrows(IllegalArgumentException.class,
                    () -> PortalPredictSweepPayload.STREAM_CODEC.decode(buffer));
        } finally {
            buffer.release();
        }
    }

    @Test
    void sweepAccessorsCannotChangeSubsequentWireData() {
        PortalPredictSweepPayload input = sweep(DIMENSION, true, false);
        input.previousFeet().set(90, 90, 90);
        input.currentFeet().set(90, 90, 90);
        input.mappingFeet().set(90, 90, 90);
        input.renderPreviousFeet().set(90, 90, 90);
        input.entityPreviousFeet().set(90, 90, 90);
        input.intersectionLocal().set(90, 90, 90);
        input.claimedExit().set(90, 90, 90);
        PortalPredictSweepPayload output = roundTrip(PortalPredictSweepPayload.STREAM_CODEC, input);
        assertVector(new Vector3d(1.25, 64.5, -3.75), output.previousFeet());
        assertVector(new Vector3d(2.5, 65.75, -4.0), output.currentFeet());
        assertVector(new Vector3d(2.25, 65.25, -3.875), output.mappingFeet());
        assertVector(new Vector3d(1.0, 64.25, -3.5), output.renderPreviousFeet());
        assertVector(new Vector3d(0.875, 64.0, -3.25), output.entityPreviousFeet());
        assertVector(new Vector3d(0.75, 1.25, 0.0), output.intersectionLocal());
        assertVector(new Vector3d(-100.5, 70.25, 200.875), output.claimedExit());
    }

    @Test
    void dimensionDecoderRejectsMalformedUtf8AndInvalidResourceLocation() {
        for (byte[] dimension : new byte[][]{
                {(byte) 0xc3, 0x28}, "Minecraft:overworld".getBytes(StandardCharsets.UTF_8)}) {
            ByteBuf sweepBuffer = Unpooled.buffer();
            ByteBuf resultBuffer = Unpooled.buffer();
            try {
                writeSweepPrefix(sweepBuffer);
                resultBuffer.writeLong(71L);
                writeDimensionLength(sweepBuffer, dimension.length);
                writeDimensionLength(resultBuffer, dimension.length);
                sweepBuffer.writeBytes(dimension);
                resultBuffer.writeBytes(dimension);
                assertThrows(IllegalArgumentException.class,
                        () -> PortalPredictSweepPayload.STREAM_CODEC.decode(sweepBuffer));
                assertThrows(IllegalArgumentException.class,
                        () -> PortalPredictionResultPayload.STREAM_CODEC.decode(resultBuffer));
            } finally {
                sweepBuffer.release();
                resultBuffer.release();
            }
        }
    }

    @Test
    void resultRoundTripPreservesAllStatusesAndReasons() {
        for (PortalPredictionResultPayload.Status status : PortalPredictionResultPayload.Status.values()) {
            for (PortalPredictionResultPayload.Reason reason : PortalPredictionResultPayload.Reason.values()) {
                Vector3d correction = status == PortalPredictionResultPayload.Status.ACCEPTED
                        ? new Vector3d(0.125, -0.25, 0.0625) : new Vector3d();
                PortalPredictionResultPayload input = new PortalPredictionResultPayload(71L, DIMENSION,
                        status, reason, correction, -1);
                PortalPredictionResultPayload output = roundTrip(PortalPredictionResultPayload.STREAM_CODEC, input);
                assertEquals(71L, output.sequence());
                assertEquals(DIMENSION, output.dimension());
                assertEquals(status, output.status());
                assertEquals(reason, output.reason());
                assertVector(correction, output.correction());
                assertEquals(-1, output.teleportId());
            }
        }
    }

    @Test
    void resultConstructionDetachesCorrectionBeforeEncoding() {
        Vector3d correction = new Vector3d(0.125, -0.25, 0.0625);
        PortalPredictionResultPayload input = new PortalPredictionResultPayload(72L, DIMENSION,
                PortalPredictionResultPayload.Status.ACCEPTED, PortalPredictionResultPayload.Reason.NONE,
                correction, Integer.MAX_VALUE);
        correction.set(900, 901, 902);
        PortalPredictionResultPayload output = roundTrip(PortalPredictionResultPayload.STREAM_CODEC, input);
        assertVector(new Vector3d(0.125, -0.25, 0.0625), output.correction());
        assertEquals(Integer.MAX_VALUE, output.teleportId());
    }

    @Test
    void resultAccessorCannotChangeSubsequentWireData() {
        PortalPredictionResultPayload input = new PortalPredictionResultPayload(72L, DIMENSION,
                PortalPredictionResultPayload.Status.ACCEPTED, PortalPredictionResultPayload.Reason.NONE,
                new Vector3d(0.125, -0.25, 0.0625), 123);
        input.correction().set(900, 901, 902);
        PortalPredictionResultPayload output = roundTrip(PortalPredictionResultPayload.STREAM_CODEC, input);
        assertVector(new Vector3d(0.125, -0.25, 0.0625), output.correction());
    }

    @Test
    void resultHasBoundedFixedNumericShapeAndDedicatedType() {
        assertEquals(ResourceLocation.parse("aeroportal:prediction_result_v3"),
                PortalPredictionResultPayload.TYPE.id());
        assertEquals(59, encodedSize(PortalPredictionResultPayload.STREAM_CODEC, result(DIMENSION)));
        ResourceLocation longest = ResourceLocation.parse("a:" + "p".repeat(254));
        assertEquals(296, encodedSize(PortalPredictionResultPayload.STREAM_CODEC, result(longest)));
        assertEquals(longest, roundTrip(PortalPredictionResultPayload.STREAM_CODEC, result(longest)).dimension());
    }

    @Test
    void resultEncoderRejectsOversizedDimension() {
        ResourceLocation oversized = ResourceLocation.parse("a:" + "p".repeat(255));
        assertThrows(IllegalArgumentException.class,
                () -> encodedSize(PortalPredictionResultPayload.STREAM_CODEC, result(oversized)));
    }

    @Test
    void resultDecoderRejectsHostileOrTruncatedDimensionLengths() {
        for (int length : new int[]{0, 257, 65535, 256}) {
            ByteBuf buffer = Unpooled.buffer();
            try {
                buffer.writeLong(71L);
                writeDimensionLength(buffer, length);
                assertThrows(IllegalArgumentException.class,
                        () -> PortalPredictionResultPayload.STREAM_CODEC.decode(buffer), "length=" + length);
            } finally {
                buffer.release();
            }
        }
    }

    @Test
    void resultDecoderRejectsUnknownStatusAndReasonOrdinals() {
        for (boolean invalidStatus : new boolean[]{true, false}) {
            ByteBuf buffer = Unpooled.buffer();
            try {
                buffer.writeLong(71L);
                byte[] dimension = "minecraft:overworld".getBytes(StandardCharsets.UTF_8);
                writeDimensionLength(buffer, 19);
                buffer.writeBytes(dimension);
                buffer.writeByte(invalidStatus ? 255 : 0);
                buffer.writeByte(invalidStatus ? 0 : 255);
                buffer.writeDouble(0.0);
                buffer.writeDouble(0.0);
                buffer.writeDouble(0.0);
                buffer.writeInt(-1);
                assertThrows(IllegalArgumentException.class,
                        () -> PortalPredictionResultPayload.STREAM_CODEC.decode(buffer));
            } finally {
                buffer.release();
            }
        }
    }

    @Test
    void v2RetainsItsOriginalSeventyThreeByteLayout() {
        PortalPredictTeleportPayload legacy = new PortalPredictTeleportPayload(17L, LINK, true,
                12.5, 64.0625, -3.25, 44.75, 65.0, -3.25);
        assertEquals(ResourceLocation.parse("aeroportal:predict_teleport_v2"), legacy.type().id());
        ByteBuf buffer = Unpooled.buffer();
        try {
            PortalPredictTeleportPayload.STREAM_CODEC.encode(buffer, legacy);
            assertEquals(73, buffer.writerIndex());
            assertEquals(17L, buffer.readLong());
            assertEquals(0x1122334455667788L, buffer.readLong());
            assertEquals(0x99AABBCCDDEEFF00L, buffer.readLong());
            assertTrue(buffer.readBoolean());
            assertEquals(12.5, buffer.readDouble(), 0.0);
            assertEquals(64.0625, buffer.readDouble(), 0.0);
            assertEquals(-3.25, buffer.readDouble(), 0.0);
            assertEquals(44.75, buffer.readDouble(), 0.0);
            assertEquals(65.0, buffer.readDouble(), 0.0);
            assertEquals(-3.25, buffer.readDouble(), 0.0);
            assertFalse(buffer.isReadable());
        } finally {
            buffer.release();
        }
    }

    private static PortalPredictSweepPayload sweep(ResourceLocation dimension, boolean sideA, boolean recovery) {
        return new PortalPredictSweepPayload(73L, LINK, sideA, dimension, 512.25, 513.75,
                new Vector3d(1.25, 64.5, -3.75), new Vector3d(2.5, 65.75, -4.0),
                new Vector3d(2.25, 65.25, -3.875), new Vector3d(1.0, 64.25, -3.5),
                new Vector3d(0.875, 64.0, -3.25), 0.75, new Vector3d(0.75, 1.25, 0.0),
                new Vector3d(-100.5, 70.25, 200.875), recovery);
    }

    private static PortalPredictionResultPayload result(ResourceLocation dimension) {
        return new PortalPredictionResultPayload(71L, dimension, PortalPredictionResultPayload.Status.REJECTED,
                PortalPredictionResultPayload.Reason.GEOMETRY, new Vector3d(), 123);
    }

    private static void writeSweepPrefix(ByteBuf buffer) {
        buffer.writeLong(73L);
        buffer.writeLong(0x1122334455667788L);
        buffer.writeLong(0x99AABBCCDDEEFF00L);
        buffer.writeBoolean(true);
    }

    private static void writeDimensionLength(ByteBuf buffer, int length) {
        buffer.writeByte((length >>> 8) & 255);
        buffer.writeByte(length & 255);
    }

    private static <T> T roundTrip(StreamCodec<ByteBuf, T> codec, T payload) {
        ByteBuf buffer = Unpooled.buffer();
        try {
            codec.encode(buffer, payload);
            int written = buffer.writerIndex();
            T result = codec.decode(buffer);
            assertEquals(written, buffer.readerIndex(), "decoder must consume exactly one encoded payload");
            assertFalse(buffer.isReadable());
            return result;
        } finally {
            buffer.release();
        }
    }

    private static <T> int encodedSize(StreamCodec<ByteBuf, T> codec, T payload) {
        ByteBuf buffer = Unpooled.buffer();
        try {
            codec.encode(buffer, payload);
            return buffer.writerIndex();
        } finally {
            buffer.release();
        }
    }

    private static void assertVector(Vector3d expected, Vector3d actual) {
        assertEquals(expected.x, actual.x, 0.0);
        assertEquals(expected.y, actual.y, 0.0);
        assertEquals(expected.z, actual.z, 0.0);
    }
}
