package com.aeroportal.net;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalLink;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.util.List;
import java.util.UUID;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

/**
 * PortalLinkSyncPayload 的 count 边界防护测试（纯无头：只用手造 ResourceKey，不引用 Level 常量、不跑 Bootstrap）。
 * 断言合法包字节数与解码字节消费完全不变，负数/超大 count 抛 RuntimeException 而非分配巨数组或抛 Error。
 */
class Agent5LinkSyncBoundsTest {

    private static final ResourceKey<Level> OVERWORLD =
            ResourceKey.create(Registries.DIMENSION, ResourceLocation.withDefaultNamespace("overworld"));
    private static final ResourceKey<Level> NETHER =
            ResourceKey.create(Registries.DIMENSION, ResourceLocation.withDefaultNamespace("the_nether"));

    @Test
    void countZeroRoundTripsAsSingleByte() {
        ByteBuf buf = Unpooled.buffer();
        try {
            PortalLinkSyncPayload.STREAM_CODEC.encode(buf, new PortalLinkSyncPayload(List.of()));
            assertEquals(1, buf.writerIndex(), "空列表线上格式必须仍是 1 字节 count");
            buf.readerIndex(0);
            PortalLinkSyncPayload decoded = PortalLinkSyncPayload.STREAM_CODEC.decode(buf);
            assertTrue(decoded.links().isEmpty());
            assertEquals(1, buf.readerIndex());
            assertFalse(buf.isReadable());
        } finally {
            buf.release();
        }
    }

    @Test
    void validSingleAndMultipleLinksRoundTripUnchanged() {
        UUID id1 = UUID.fromString("11111111-2222-3333-4444-555555555555");
        PortalEndpoint a = PortalEndpoint.world(new Vector3d(1.5, 64.0, -3.25),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2.5, 3.0);
        PortalEndpoint b = PortalEndpoint.world(new Vector3d(-9.0, 70.5, 12.75),
                new Vector3d(0, 0, 1), new Vector3d(0, 1, 0), 4.0, 5.5);
        PortalLink worldLink = new PortalLink(id1, a, b, OVERWORLD, NETHER);

        UUID id2 = UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee");
        PortalEndpoint sub = PortalEndpoint.onSubLevel(UUID.randomUUID(), new Vector3d(2, 3, 4),
                new Vector3d(0, 0, 1), new Vector3d(0, 1, 0), 2, 3);
        PortalLink subLink = new PortalLink(id2, id1, sub, a, NETHER, OVERWORLD);

        ByteBuf buf = Unpooled.buffer();
        try {
            PortalLinkSyncPayload original = new PortalLinkSyncPayload(List.of(worldLink, subLink));
            PortalLinkSyncPayload.STREAM_CODEC.encode(buf, original);
            int written = buf.writerIndex();
            buf.readerIndex(0);
            PortalLinkSyncPayload decoded = PortalLinkSyncPayload.STREAM_CODEC.decode(buf);
            assertEquals(written, buf.readerIndex());
            assertEquals(0, buf.readableBytes());
            assertEquals(2, decoded.links().size());
            assertEquals(id1, decoded.links().get(0).id());
            assertEquals(id2, decoded.links().get(1).id());
            assertEquals(OVERWORLD, decoded.links().get(0).dimA());
            assertEquals(NETHER, decoded.links().get(0).dimB());
            assertEquals(1.5, decoded.links().get(0).a().localOrigin().x, 0.0);
            assertEquals(2.5, decoded.links().get(0).a().width(), 0.0);
        } finally {
            buf.release();
        }
    }

    @Test
    void negativeCountIsRejectedBeforeListAllocation() {
        ByteBuf buf = Unpooled.buffer();
        try {
            ByteBufCodecs.VAR_INT.encode(buf, -1);
            assertThrows(IllegalArgumentException.class,
                    () -> PortalLinkSyncPayload.STREAM_CODEC.decode(buf));
        } finally {
            buf.release();
        }
    }

    @Test
    void hugeCountsWithTinyBuffersAreRejectedAsRuntimeExceptionNotOom() {
        for (int bad : new int[]{65_536, 1_000_000, 100_000_000, Integer.MAX_VALUE}) {
            ByteBuf buf = Unpooled.buffer();
            try {
                ByteBufCodecs.VAR_INT.encode(buf, bad);
                // 预留少量字节也不足以容纳 bad × 212B，必须在分配 ArrayList 前抛 IAE（不得 OOM）。
                buf.writeZero(16);
                buf.readerIndex(0);
                assertThrows(RuntimeException.class,
                        () -> PortalLinkSyncPayload.STREAM_CODEC.decode(buf),
                        "count=" + bad + " must throw RuntimeException, not OOM");
            } finally {
                buf.release();
            }
        }
    }

    @Test
    void countLargerThanRemainingMinimumWireBytesIsRejected() {
        ByteBuf buf = Unpooled.buffer();
        try {
            ByteBufCodecs.VAR_INT.encode(buf, 2);
            // 剩余 300B < 2 × 212B = 424B，物理上不可能装下 2 条 link。
            buf.writeZero(300);
            buf.readerIndex(0);
            assertThrows(IllegalArgumentException.class,
                    () -> PortalLinkSyncPayload.STREAM_CODEC.decode(buf));
        } finally {
            buf.release();
        }
    }
}
