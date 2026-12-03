package com.aeroportal.net;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.util.UUID;
import net.minecraft.network.codec.StreamCodec;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link PortalPredictTeleportPayload} 的编解码往返。
 *
 * <p>与 {@code PayloadCodecTest} 同一个理由：手写的 {@code StreamCodec} 编/解各一遍，
 * 少读一个字段不会抛异常，只会让后面的包整体错位。这里额外钉住<b>字节数</b>——
 * 预测包每 tick 可能发一次，字段悄悄变宽会直接抬高带宽，而往返测试看不出这一点。
 */
class PortalPredictPayloadTest {

    private static final UUID LINK = new UUID(0x1122334455667788L, 0x99AABBCCDDEEFF00L);

    private static <T> T roundTrip(StreamCodec<ByteBuf, T> codec, T payload) {
        ByteBuf buf = Unpooled.buffer();
        try {
            codec.encode(buf, payload);
            int written = buf.writerIndex();
            buf.readerIndex(0);
            T decoded = codec.decode(buf);
            assertEquals(written, buf.readerIndex(),
                    "decode 没有消费完 encode 写出的字节：编码/解码字段不对称");
            assertFalse(buf.isReadable(), "decode 之后仍有未读字节");
            return decoded;
        } finally {
            buf.release();
        }
    }

    @Test
    void roundTripPreservesEveryField() {
        PortalPredictTeleportPayload original =
                new PortalPredictTeleportPayload(17L, LINK, true, 12.5, 64.0625, -3.25, 44.75, 65.0, -3.25);
        PortalPredictTeleportPayload decoded =
                roundTrip(PortalPredictTeleportPayload.STREAM_CODEC, original);
        assertEquals(original.linkId(), decoded.linkId(), "门 id");
        assertTrue(decoded.sideA(), "穿越方向");
        assertEquals(original.x(), decoded.x(), 0.0, "x");
        assertEquals(original.y(), decoded.y(), 0.0, "y");
        assertEquals(original.z(), decoded.z(), 0.0, "z");
        assertEquals(original.sequence(), decoded.sequence(), "sequence");
        assertEquals(original.exitX(), decoded.exitX(), 0.0, "claimed exit x");
        assertEquals(original.exitY(), decoded.exitY(), 0.0, "claimed exit y");
        assertEquals(original.exitZ(), decoded.exitZ(), 0.0, "claimed exit z");
    }

    @Test
    void negativeSideSurvivesRoundTrip() {
        // sideA=false 是反向门：曾经有过"只测 true 分支"的编码 bug，这里显式覆盖
        PortalPredictTeleportPayload decoded = roundTrip(PortalPredictTeleportPayload.STREAM_CODEC,
                new PortalPredictTeleportPayload(18L, LINK, false, -0.5, -64.0, 1.0e3, 80.0, -64.0, -2.0));
        assertFalse(decoded.sideA());
        assertEquals(1.0e3, decoded.z(), 0.0);
    }

    @Test
    void encodedSizeIsFixedAndSmall() {
        // 2×long + 1×boolean + 3×double = 16 + 1 + 24 = 41 字节
        ByteBuf buf = Unpooled.buffer();
        try {
            PortalPredictTeleportPayload.STREAM_CODEC.encode(buf,
                    new PortalPredictTeleportPayload(1L, LINK, true, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0));
            assertEquals(73, buf.writerIndex(),
                    "预测包的线上字节数变了：每 tick 都可能发一次，变宽等于直接抬高带宽");
        } finally {
            buf.release();
        }
    }
}
