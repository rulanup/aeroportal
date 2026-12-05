package com.aeroportal.net;

import com.aeroportal.portal.FrameSpace;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalLink;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.util.List;
import java.util.UUID;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 网络包编解码往返测试。
 *
 * <p>为什么单独测这些 payload：每个包都是手写字段顺序的 {@code StreamCodec}，编码侧和解码侧
 * 各写一遍。一旦某一侧多写/少读一个字段，线上表现不是抛异常，而是客户端静默收到错位数据
 * （门 id 变成坐标、NBT 长度吃掉下一个字段）。只有在同一份 ByteBuf 上往返一次、并断言
 * "decode 正好读完 encode 写出的字节"，才能把这类不对称在单元测试阶段抓出来。
 *
 * <p>为什么能在纯 JUnit 下跑：维度 id 一律用 {@code ResourceKey.create + ResourceLocation}，
 * 不用 {@code Level.OVERWORLD} 这类会触发 Bootstrap 的常量；NBT 用 {@code CompoundTag} 的
 * 原始读写（不经过带注册表的 Codec），也不需要 Bootstrap。
 */
class PayloadCodecTest {

    // 不能用 Level.OVERWORLD：纯 JUnit 不跑 Bootstrap，加载 Level 会触发静态初始化
    private static final ResourceKey<Level> OVERWORLD_KEY =
            ResourceKey.create(Registries.DIMENSION, ResourceLocation.withDefaultNamespace("overworld"));
    private static final ResourceKey<Level> NETHER_KEY =
            ResourceKey.create(Registries.DIMENSION, ResourceLocation.withDefaultNamespace("the_nether"));
    private static final ResourceKey<Level> END_KEY =
            ResourceKey.create(Registries.DIMENSION, ResourceLocation.withDefaultNamespace("the_end"));

    // ---------------------------------------------------------------- 通用工具

    /**
     * 编码后立刻解码，并断言解码恰好消费完编码写出的全部字节。
     *
     * <p>那条长度断言是本类的核心：只比对字段相等，会漏掉"解码少读若干字节"的情况——
     * 字段本身可能仍是对的，但字节流已经错位，下一个包会从错误位置开始读。
     */
    private static <T> T roundTrip(StreamCodec<ByteBuf, T> codec, T payload) {
        ByteBuf buf = Unpooled.buffer();
        try {
            codec.encode(buf, payload);
            // 先记下 encode 的真实长度，再把读指针归零；不 flip 而是 readerIndex(0)，
            // 因为后面还要用 writerIndex 做"是否读完"的判据。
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

    /** 只编码不 Decode，用来钉住线上字节数（变长/定宽编码改了就说明协议变了）。 */
    private static <T> int encodedSize(StreamCodec<ByteBuf, T> codec, T payload) {
        ByteBuf buf = Unpooled.buffer();
        try {
            codec.encode(buf, payload);
            return buf.writerIndex();
        } finally {
            buf.release();
        }
    }

    private static PortalEndpoint worldEndpoint(Vector3d origin, Vector3d axisW, Vector3d axisH,
                                                double width, double height) {
        return new PortalEndpoint(FrameSpace.World.INSTANCE, origin, axisW, axisH, width, height);
    }

    private static void assertVectorEquals(String label, Vector3d expected, Vector3d actual) {
        assertEquals(expected.x, actual.x, 0.0, label + " x");
        assertEquals(expected.y, actual.y, 0.0, label + " y");
        assertEquals(expected.z, actual.z, 0.0, label + " z");
    }

    /** 逐字段比对一扇门的一侧：坐标系、原点、两条轴、宽高，一个都不省。 */
    private static void assertEndpointEquals(String label, PortalEndpoint expected, PortalEndpoint actual) {
        assertEquals(expected.space(), actual.space(), label + " 坐标系");
        assertVectorEquals(label + " 原点", expected.localOrigin(), actual.localOrigin());
        assertVectorEquals(label + " 宽度轴", expected.axisW(), actual.axisW());
        assertVectorEquals(label + " 高度轴", expected.axisH(), actual.axisH());
        assertEquals(expected.width(), actual.width(), 0.0, label + " 门宽");
        assertEquals(expected.height(), actual.height(), 0.0, label + " 门高");
    }

    // ------------------------------------------------- PortalLinkSyncPayload

    @Test
    void emptyLinkListRoundTrip() {
        PortalLinkSyncPayload payload = new PortalLinkSyncPayload(List.of());

        // 0 扇门时协议里只剩一个 VAR_INT count，必须只占 1 字节
        assertEquals(1, encodedSize(PortalLinkSyncPayload.STREAM_CODEC, payload),
                "空门列表应只写出 1 字节的 count");

        PortalLinkSyncPayload decoded = roundTrip(PortalLinkSyncPayload.STREAM_CODEC, payload);
        assertTrue(decoded.links().isEmpty(), "空列表往返后不应凭空多出门");
    }

    @Test
    void singleWorldLinkRoundTrip() {
        UUID id = UUID.fromString("11111111-2222-3333-4444-555555555555");
        PortalEndpoint a = worldEndpoint(new Vector3d(1.5, 64.0, -3.25),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2.5, 3.0);
        PortalEndpoint b = worldEndpoint(new Vector3d(-9.0, 70.5, 12.75),
                new Vector3d(0, 0, 1), new Vector3d(0, 1, 0), 4.0, 5.5);
        PortalLink link = new PortalLink(id, a, b, OVERWORLD_KEY, NETHER_KEY);

        PortalLinkSyncPayload decoded =
                roundTrip(PortalLinkSyncPayload.STREAM_CODEC, new PortalLinkSyncPayload(List.of(link)));

        assertEquals(1, decoded.links().size(), "门数量");
        PortalLink out = decoded.links().get(0);
        assertEquals(id, out.id(), "门 UUID");
        assertEquals(OVERWORLD_KEY, out.dimA(), "A 侧维度 key");
        assertEquals(NETHER_KEY, out.dimB(), "B 侧维度 key");
        // 维度在线上是字符串 id：单独断言字符串形态，防止将来改成 ResourceLocation 变长编码时静默变协议
        assertEquals("minecraft:overworld", out.dimA().location().toString(), "A 侧维度 id 字符串");
        assertEquals("minecraft:the_nether", out.dimB().location().toString(), "B 侧维度 id 字符串");
        assertEndpointEquals("A 侧", a, out.a());
        assertEndpointEquals("B 侧", b, out.b());
        assertEquals(link, out, "整条记录应完全相等");
    }

    @Test
    void subLevelEndpointRoundTrip() {
        UUID ship = UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee");
        // 船载门是非轴对齐的：轴带 1/sqrt(2) 分量，能顺带验证 double 没被截断成 float/int
        PortalEndpoint a = PortalEndpoint.onSubLevel(ship, new Vector3d(0.25, 1.0, -0.5),
                new Vector3d(0.7071067811865476, 0.0, 0.7071067811865476),
                new Vector3d(0.0, 1.0, 0.0), 2.0, 3.0);
        PortalEndpoint b = worldEndpoint(new Vector3d(100.0, 64.0, -100.0),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2.0, 3.0);
        PortalLink link = new PortalLink(UUID.fromString("00000000-0000-0000-0000-0000000000aa"),
                a, b, OVERWORLD_KEY, NETHER_KEY);

        PortalLinkSyncPayload decoded =
                roundTrip(PortalLinkSyncPayload.STREAM_CODEC, new PortalLinkSyncPayload(List.of(link)));

        PortalLink out = decoded.links().get(0);
        FrameSpace spaceA = out.a().space();
        assertInstanceOf(FrameSpace.SubLevel.class, spaceA, "带 UUID 的子层级标记必须往返回来");
        assertEquals(ship, ((FrameSpace.SubLevel) spaceA).id(), "子层级 UUID");
        assertEndpointEquals("子层级侧", a, out.a());

        // 世界侧不带 id：解码应落回单例，而不是造出一个 SubLevel
        assertSame(FrameSpace.World.INSTANCE, out.b().space(), "世界侧不应被写成子层级");
        assertEndpointEquals("世界侧", b, out.b());
    }

    @Test
    void threeLinksPreserveOrderAndFields() {
        PortalLink first = new PortalLink(UUID.fromString("00000000-0000-0000-0000-000000000001"),
                worldEndpoint(new Vector3d(0, 64, 0), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2.0, 3.0),
                worldEndpoint(new Vector3d(0, 64, 100), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2.0, 3.0),
                OVERWORLD_KEY, NETHER_KEY);
        PortalLink second = new PortalLink(UUID.fromString("00000000-0000-0000-0000-000000000002"),
                worldEndpoint(new Vector3d(10, 70, 10), new Vector3d(0, 0, 1), new Vector3d(0, 1, 0), 4.0, 6.0),
                worldEndpoint(new Vector3d(20, 70, 20), new Vector3d(0, 0, 1), new Vector3d(0, 1, 0), 4.0, 6.0),
                NETHER_KEY, END_KEY);
        PortalLink third = new PortalLink(UUID.fromString("00000000-0000-0000-0000-000000000003"),
                PortalEndpoint.onSubLevel(UUID.fromString("00000000-0000-0000-0000-0000000000ff"),
                        new Vector3d(-5, 0, -5), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 3.0, 4.0),
                worldEndpoint(new Vector3d(-5, 80, -5), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 3.0, 4.0),
                END_KEY, OVERWORLD_KEY);
        List<PortalLink> links = List.of(first, second, third);

        PortalLinkSyncPayload decoded =
                roundTrip(PortalLinkSyncPayload.STREAM_CODEC, new PortalLinkSyncPayload(links));

        assertEquals(3, decoded.links().size(), "门数量");
        for (int i = 0; i < links.size(); i++) {
            PortalLink expected = links.get(i);
            PortalLink actual = decoded.links().get(i);
            // 顺序本身就是语义：客户端缓存按遍历顺序建表，错位会让两扇门互换目标
            assertEquals(expected.id(), actual.id(), "第 " + i + " 扇门的顺序错位");
            assertEquals(expected.dimA(), actual.dimA(), "第 " + i + " 扇门 A 侧维度");
            assertEquals(expected.dimB(), actual.dimB(), "第 " + i + " 扇门 B 侧维度");
            assertEndpointEquals("第 " + i + " 扇门 A 侧", expected.a(), actual.a());
            assertEndpointEquals("第 " + i + " 扇门 B 侧", expected.b(), actual.b());
            assertEquals(expected, actual, "第 " + i + " 扇门整条记录");
        }
        assertEquals(links, decoded.links(), "门列表整体相等");
    }

    @Test
    void pairedLinksPreserveDistinctIdsAndSharedPairId() {
        UUID pairId = UUID.fromString("aaaaaaaa-1111-2222-3333-444444444444");
        PortalEndpoint a = worldEndpoint(new Vector3d(0.5, 64.0, 0.5),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2.0, 3.0);
        PortalEndpoint b = worldEndpoint(new Vector3d(10.5, 70.0, 0.5),
                new Vector3d(-1, 0, 0), new Vector3d(0, 1, 0), 2.0, 3.0);
        PortalLink forward = PortalLink.of(UUID.fromString("11111111-0000-0000-0000-000000000001"),
                pairId, a, b, OVERWORLD_KEY, NETHER_KEY);
        PortalLink reverse = PortalLink.of(UUID.fromString("22222222-0000-0000-0000-000000000002"),
                pairId, b, a, NETHER_KEY, OVERWORLD_KEY);

        PortalLinkSyncPayload decoded = roundTrip(PortalLinkSyncPayload.STREAM_CODEC,
                new PortalLinkSyncPayload(List.of(forward, reverse)));
        assertEquals(2, decoded.links().size());
        assertEquals(pairId, decoded.links().get(0).pairId());
        assertEquals(pairId, decoded.links().get(1).pairId());
        assertNotEquals(decoded.links().get(0).id(), decoded.links().get(1).id());
    }

    // ---------------------------------------------------- PortalChunkPayload

    @Test
    void chunkPayloadRoundTrip() {
        CompoundTag data = new CompoundTag();
        data.putInt("DataVersion", 3955);
        data.putString("Status", "minecraft:full");

        PortalChunkPayload payload = new PortalChunkPayload(
                ResourceLocation.withDefaultNamespace("the_nether").toString(), -37, 214, data);

        PortalChunkPayload decoded = roundTrip(PortalChunkPayload.STREAM_CODEC, payload);

        assertEquals("minecraft:the_nether", decoded.dimension(), "维度字符串");
        assertEquals(-37, decoded.chunkX(), "负数区块 X");
        assertEquals(214, decoded.chunkZ(), "区块 Z");
        assertEquals(3955, decoded.data().getInt("DataVersion"), "NBT 里的 int");
        assertEquals("minecraft:full", decoded.data().getString("Status"), "NBT 里的 string");
        assertEquals(data, decoded.data(), "NBT 整体相等");
    }

    @Test
    void chunkCoordinatesAtIntExtremes() {
        // 坐标是定宽 writeInt：取 int 两端确认没有被当成变长数或窄化类型
        CompoundTag data = new CompoundTag();
        data.putInt("v", 0);
        PortalChunkPayload payload = new PortalChunkPayload(
                "minecraft:overworld", Integer.MIN_VALUE, Integer.MAX_VALUE, data);

        PortalChunkPayload decoded = roundTrip(PortalChunkPayload.STREAM_CODEC, payload);

        assertEquals(Integer.MIN_VALUE, decoded.chunkX(), "int 下界坐标");
        assertEquals(Integer.MAX_VALUE, decoded.chunkZ(), "int 上界坐标");
    }

    @Test
    void portalDimensionStatePayloadRoundTripsAllEnvironmentFields() {
        PortalDimensionStatePayload payload = new PortalDimensionStatePayload(
                "minecraft:the_nether", 0, 256, "minecraft:the_nether", "minecraft:the_nether",
                false, true, true, 0.1F, 1234L, 5678L, 0.75F, 0.5F);

        PortalDimensionStatePayload decoded = roundTrip(PortalDimensionStatePayload.STREAM_CODEC, payload);

        assertEquals(payload, decoded);
    }

    // -------------------------------------------------- PortalTerrainPayload

    @Test
    void terrainPayloadPreservesEveryByte() {
        // 16x16 高度场，取值铺满 -128..127，天然覆盖任务要求的 -16..16 负值段
        byte[] heights = new byte[16 * 16];
        for (int i = 0; i < heights.length; i++) {
            heights[i] = (byte) (i - 128);
        }

        PortalTerrainPayload payload =
                new PortalTerrainPayload("minecraft:the_nether", -32, 64, -17, 16, heights);

        PortalTerrainPayload decoded = roundTrip(PortalTerrainPayload.STREAM_CODEC, payload);

        assertEquals("minecraft:the_nether", decoded.dimension(), "维度字符串");
        assertEquals(-32, decoded.baseX(), "负的 baseX");
        assertEquals(64, decoded.baseY(), "baseY");
        assertEquals(-17, decoded.baseZ(), "负的 baseZ");
        assertEquals(16, decoded.size(), "size 走 VAR_INT");
        assertEquals(16 * 16, decoded.heights().length, "高度场长度应为 size*size");
        assertArrayEquals(heights, decoded.heights(), "高度场逐字节一致");

        // 单点复核：byte 是带符号的，若哪一侧误按无符号读写，这几处会立刻变成 240/16 之类
        assertEquals((byte) -128, decoded.heights()[0], "下界负值");
        assertEquals((byte) -16, decoded.heights()[112], "任务要求的负值段下沿");
        assertEquals((byte) 0, decoded.heights()[128], "零值");
        assertEquals((byte) 16, decoded.heights()[144], "任务要求的负值段上沿");
        assertEquals((byte) 127, decoded.heights()[255], "上界正值");

        // 解码必须产出独立数组，否则客户端缓存会和服务端 payload 共享同一份引用
        assertNotSame(heights, decoded.heights(), "解码结果不应与编码方共享同一个数组");
    }

    // ----------------------------------------------- PortalViewSubscribePayload

    @Test
    void subscribeRadiusOneRoundTrip() {
        UUID portalId = UUID.fromString("deadbeef-0000-0000-0000-000000000001");
        PortalViewSubscribePayload payload = new PortalViewSubscribePayload(portalId, 1);

        // 16 字节 UUID + 1 字节 VAR_INT（半径 1 落在单字节区间）
        assertEquals(17, encodedSize(PortalViewSubscribePayload.STREAM_CODEC, payload),
                "半径 1 的订阅包应为 16 字节 UUID + 1 字节 VAR_INT");

        PortalViewSubscribePayload decoded = roundTrip(PortalViewSubscribePayload.STREAM_CODEC, payload);
        assertEquals(portalId, decoded.portalId(), "门 UUID");
        assertEquals(1, decoded.radiusChunks(), "半径下界 1");
    }

    @Test
    void subscribeRadiusSixteenRoundTrip() {
        UUID portalId = UUID.fromString("deadbeef-0000-0000-0000-000000000010");
        PortalViewSubscribePayload payload = new PortalViewSubscribePayload(portalId, 16);

        assertEquals(17, encodedSize(PortalViewSubscribePayload.STREAM_CODEC, payload),
                "半径 16 仍在 VAR_INT 单字节区间");

        PortalViewSubscribePayload decoded = roundTrip(PortalViewSubscribePayload.STREAM_CODEC, payload);
        assertEquals(portalId, decoded.portalId(), "门 UUID");
        assertEquals(16, decoded.radiusChunks(), "半径上界 16");
    }

    @Test
    void subscribeRadiusIsVarIntNotFixedWidth() {
        UUID portalId = UUID.fromString("deadbeef-0000-0000-0000-0000000000ff");
        // 300 需要 2 字节 VAR_INT：这条钉住"半径是变长编码"，
        // 防止有人把 encode 改成 writeInt/writeByte 而 decode 仍是 VAR_INT 的半边修改
        assertEquals(18, encodedSize(PortalViewSubscribePayload.STREAM_CODEC,
                        new PortalViewSubscribePayload(portalId, 300)),
                "半径 300 应占 2 字节 VAR_INT");

        PortalViewSubscribePayload decoded = roundTrip(PortalViewSubscribePayload.STREAM_CODEC,
                new PortalViewSubscribePayload(portalId, 300));
        assertEquals(300, decoded.radiusChunks(), "超出单字节的半径也要往返一致");
    }

    // ------------------------------------------- PortalSelectPointPayload

    /**
     * 选点包往返。
     *
     * <p>这个包是自由点建门唯一的客户端 → 服务端通道，字段顺序（confirm, offhand, x, y, z）
     * 一侧写错就会让服务端把"是否潜行"读成"哪只手"，症状是"潜行点了一下结果放了个点"。
     */
    @Test
    void selectPointRoundTrip() {
        PortalSelectPointPayload payload = new PortalSelectPointPayload(false, true, 1.5, 64.0, -3.25);

        // 2 个 boolean + 3 个 double：全部定宽，字节数本身就是协议契约
        assertEquals(2 + 8 * 3, encodedSize(PortalSelectPointPayload.STREAM_CODEC, payload),
                "选点包应为 2 字节布尔 + 24 字节坐标");

        PortalSelectPointPayload decoded = roundTrip(PortalSelectPointPayload.STREAM_CODEC, payload);
        assertFalse(decoded.confirm(), "非潜行是选点而不是确认");
        assertTrue(decoded.offhand(), "副手标志");
        assertEquals(1.5, decoded.x(), 0.0, "半格坐标必须原样过线（不能被量化成整数）");
        assertEquals(64.0, decoded.y(), 0.0, "y");
        assertEquals(-3.25, decoded.z(), 0.0, "负坐标");
    }

    @Test
    void selectPointConfirmFlagRoundTrip() {
        // 确认包里坐标没有意义，但协议仍然对称编码：只测标志位，防止有人"优化"掉坐标字段
        PortalSelectPointPayload payload = new PortalSelectPointPayload(true, false, 0.0, 0.0, 0.0);

        assertEquals(2 + 8 * 3, encodedSize(PortalSelectPointPayload.STREAM_CODEC, payload),
                "确认包与选点包必须是同一份字段布局");

        PortalSelectPointPayload decoded = roundTrip(PortalSelectPointPayload.STREAM_CODEC, payload);
        assertTrue(decoded.confirm(), "潜行右键是确认配对");
        assertFalse(decoded.offhand(), "主手");
    }

    // ----------------------------------------- PortalSuppressLoadingPayload

    @Test
    void suppressLoadingRoundTrip() {
        PortalSuppressLoadingPayload payload = new PortalSuppressLoadingPayload(40);
        PortalSuppressLoadingPayload decoded = roundTrip(PortalSuppressLoadingPayload.STREAM_CODEC, payload);
        assertEquals(40, decoded.durationTicks());
    }

    @Test
    void connectorActionRoundTrip() {
        PortalConnectorActionPayload drag = PortalConnectorActionPayload.startDrag(
                true, 1.5, 64.0, -3.5, 0.0, 0.0, 1.0);
        PortalConnectorActionPayload dragDecoded = roundTrip(PortalConnectorActionPayload.STREAM_CODEC, drag);
        assertEquals(drag, dragDecoded);

        PortalConnectorActionPayload obs = PortalConnectorActionPayload.activateObsidian(
                false, new net.minecraft.core.BlockPos(-10, 65, 22), net.minecraft.core.Direction.EAST);
        PortalConnectorActionPayload obsDecoded = roundTrip(PortalConnectorActionPayload.STREAM_CODEC, obs);
        assertEquals(obs, obsDecoded);
    }

    @Test
    void remoteEntityUpdateRoundTripsIndependentBodyYaw() {
        RemoteEntityUpdatePayload payload = new RemoteEntityUpdatePayload(
                "minecraft:the_nether", 37, 100.0, 64.0, -20.0, 15.0F, -8.0F, 75.0F, 21.0F,
                0, (byte) 0, (byte) 0, 20.0F);
        RemoteEntityUpdatePayload decoded = roundTrip(RemoteEntityUpdatePayload.STREAM_CODEC, payload);
        assertEquals(75.0F, decoded.yHeadRot(), 0.0F);
        assertEquals(21.0F, decoded.yBodyRot(), 0.0F, "头部与身体朝向必须分开编码");
    }

    // ------------------------------------------------------------ 协议 id

    @Test
    void payloadTypeIdsAreStable() {
        // 注册 id 是线上契约：改了以后新旧端不会报错，只会互相忽略对方的包（静默失联）
        assertEquals(ResourceLocation.fromNamespaceAndPath("aeroportal", "link_sync"),
                PortalLinkSyncPayload.TYPE.id(), "PortalLinkSyncPayload 注册 id");
        assertEquals(ResourceLocation.fromNamespaceAndPath("aeroportal", "portal_chunk"),
                PortalChunkPayload.TYPE.id(), "PortalChunkPayload 注册 id");
        assertEquals(ResourceLocation.fromNamespaceAndPath("aeroportal", "portal_terrain"),
                PortalTerrainPayload.TYPE.id(), "PortalTerrainPayload 注册 id");
        assertEquals(ResourceLocation.fromNamespaceAndPath("aeroportal", "view_subscribe"),
                PortalViewSubscribePayload.TYPE.id(), "PortalViewSubscribePayload 注册 id");
        assertEquals(ResourceLocation.fromNamespaceAndPath("aeroportal", "select_point"),
                PortalSelectPointPayload.TYPE.id(), "PortalSelectPointPayload 注册 id");
        assertEquals(ResourceLocation.fromNamespaceAndPath("aeroportal", "suppress_loading"),
                PortalSuppressLoadingPayload.TYPE.id(), "PortalSuppressLoadingPayload 注册 id");
        assertEquals(ResourceLocation.fromNamespaceAndPath("aeroportal", "connector_action"),
                PortalConnectorActionPayload.TYPE.id(), "PortalConnectorActionPayload 注册 id");
    }
}
