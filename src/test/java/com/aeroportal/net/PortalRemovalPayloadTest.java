package com.aeroportal.net;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 移除同步包的编解码往返。
 *
 * <p>手写 {@code StreamCodec} 的编码/解码各写一遍，字段错位不会抛异常，只会让客户端
 * 把 id 的前半段当成后半段——删掉的门对不上，于是"服务端删了、客户端还在画"。
 * 断言"decode 恰好消费完 encode 的字节"是唯一能在单测阶段发现不对称的办法。
 */
class PortalRemovalPayloadTest {

    private static <T> T roundTrip(net.minecraft.network.codec.StreamCodec<ByteBuf, T> codec, T payload) {
        ByteBuf buf = Unpooled.buffer();
        try {
            codec.encode(buf, payload);
            int written = buf.writerIndex();
            buf.readerIndex(0);
            T decoded = codec.decode(buf);
            assertEquals(written, buf.readerIndex(), "decode 没有消费完 encode 写出的字节");
            assertFalse(buf.isReadable(), "decode 之后仍有未读字节");
            return decoded;
        } finally {
            buf.release();
        }
    }

    @Test
    void roundTripPreservesEveryIdInOrder() {
        List<UUID> ids = List.of(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        PortalRemovalPayload decoded = roundTrip(PortalRemovalPayload.STREAM_CODEC,
                new PortalRemovalPayload(ids));
        assertEquals(ids, decoded.linkIds());
    }

    @Test
    void emptyRemovalIsAValidPacket() {
        PortalRemovalPayload decoded = roundTrip(PortalRemovalPayload.STREAM_CODEC,
                new PortalRemovalPayload(List.of()));
        assertTrue(decoded.linkIds().isEmpty());
    }

    @Test
    void nullListEncodesAsEmptyInsteadOfThrowing() {
        PortalRemovalPayload decoded = roundTrip(PortalRemovalPayload.STREAM_CODEC,
                new PortalRemovalPayload(null));
        assertTrue(decoded.linkIds().isEmpty());
    }
}
