package com.aeroportal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.aeroportal.net.PortalRemovalPayload;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * 删除广播分批契约测试：每批 ≤4096（与 PortalRemovalPayload.decode 上限一致），
 * 合计 ID 与顺序和输入完全一致，且每批 encode/decode 后 ByteBuf 恰好读完、无残留字节（线上不再触发断连）。
 * 纯 ByteBuf + UUID/VarInt，无需任何 Minecraft 注册表或 Bootstrap。
 */
class Agent5RemovalBatchingTest {

    private static List<UUID> ids(int count) {
        List<UUID> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            out.add(new UUID(0xAE70L, i * 31L + 7L));
        }
        return out;
    }

    @Test
    void nullAndEmptyProduceNoBatches() {
        assertTrue(AeroPortalsNetwork.partitionRemovalIds(null).isEmpty());
        assertTrue(AeroPortalsNetwork.partitionRemovalIds(List.of()).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 4095, 4096, 4097, 8192, 9000})
    void everyBatchRoundTripsCleanlyAndAllIdsArriveInOrder(int count) {
        List<UUID> input = ids(count);
        List<List<UUID>> batches = AeroPortalsNetwork.partitionRemovalIds(input);
        assertFalse(batches.isEmpty());

        List<UUID> flattened = new ArrayList<>(input.size());
        for (List<UUID> batch : batches) {
            assertFalse(batch.isEmpty(), "不应产生空批");
            assertTrue(batch.size() <= 4096, "每批必须 ≤4096，实际 " + batch.size());

            ByteBuf buf = Unpooled.buffer();
            try {
                PortalRemovalPayload payload = new PortalRemovalPayload(batch);
                PortalRemovalPayload.STREAM_CODEC.encode(buf, payload);
                int written = buf.writerIndex();
                buf.readerIndex(0);
                PortalRemovalPayload decoded = PortalRemovalPayload.STREAM_CODEC.decode(buf);
                assertEquals(written, buf.readerIndex(), "decode 未读完 encode 字节（线上会因尾部残留断连）");
                assertEquals(0, buf.readableBytes(), "decode 后 ByteBuf.readableBytes() 必须为 0");
                assertEquals(batch, decoded.linkIds(), "每批解码 ID 必须与编码完全一致");
                flattened.addAll(decoded.linkIds());
            } finally {
                buf.release();
            }
        }
        assertEquals(input, flattened, "所有批次合计 ID 与顺序必须与输入完全一致");
    }

    @Test
    void exact4096BoundaryProducesSingleBatch() {
        List<List<UUID>> batches = AeroPortalsNetwork.partitionRemovalIds(ids(4096));
        assertEquals(1, batches.size());
        assertEquals(4096, batches.get(0).size());
    }
}
