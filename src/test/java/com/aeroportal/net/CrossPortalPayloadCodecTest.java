package com.aeroportal.net;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 跨门交互 / 跨门挖掘 / 远端方块更新三个包的编解码往返。
 *
 * <p>与 {@code PayloadCodecTest}、{@code PortalRemovalPayloadTest} 同一个理由：这三个包都是手写字段
 * 顺序的 {@code StreamCodec}，编码与解码各写一遍。少读一个字段不会抛异常，只会让客户端把 face
 * 当成命中点、把 sequence 当成 phase——症状是"隔门点一下，对侧那块方块莫名其妙变成朝北的台阶"，
 * 而且只在联机时复现。断言"decode 恰好消费完 encode 写出的字节"是单测阶段唯一能发现不对称的办法。
 *
 * <p>本类额外钉三件事：
 * <ul>
 *   <li><b>字节数与字段偏移</b>：往返测试对"编码和解码一起改错"是瞎的（两边同时把 hitX 和 hitY
 *       写反，往返依然相等），所以固定偏移上的原始字节必须单独复核一次。</li>
 *   <li><b>越界枚举回退</b>：face / phase 都是单字节 ordinal，解码端承诺"回退而不是断连"。
 *       这条承诺只有拿手工构造的畸形字节流去 decode 才能验证。</li>
 *   <li><b>构造器夹取</b>：命中点夹到 {@code [0,1]}、NaN 兜底 0.5 都发生在记录构造器里，
 *       客户端本地构造的对象也走同一条路，因此它必须对"客户端算错/被改包"同样生效。</li>
 * </ul>
 *
 * <p>为什么能在纯 JUnit 下跑：维度 id 用 {@code ResourceKey.create + ResourceLocation} 现造，
 * 不碰 {@code Level.OVERWORLD} 这类会触发 Bootstrap 的常量；{@code RemoteBlockUpdatePayload}
 * 走的是维度<b>字符串</b>，这里只把同一个 key 的 {@code location()} 转成文本当输入，
 * 顺带锁住"线上传的是 {@code minecraft:the_nether} 这个字符串"。
 */
class CrossPortalPayloadCodecTest {

    /** 固定 UUID：换一个随机值就看不出"高低位被写反"这类错误。 */
    private static final UUID PORTAL_ID = UUID.fromString("0f1e2d3c-4b5a-6978-8796-a5b4c3d2e1f0");

    // 不能用 Level.OVERWORLD：纯 JUnit 不跑 Bootstrap，加载 Level 会触发静态初始化
    private static final ResourceKey<Level> NETHER_KEY =
            ResourceKey.create(Registries.DIMENSION, ResourceLocation.withDefaultNamespace("the_nether"));

    // ---------------------------------------------------------------- 通用工具

    /**
     * 编码后立刻解码，并断言解码恰好消费完编码写出的全部字节。
     *
     * <p>照抄 {@code PortalRemovalPayloadTest} 的范式：那条"读满"断言是本类的核心——
     * 只比对字段相等，会漏掉"解码少读若干字节"的情况：字段本身可能仍是对的，
     * 但字节流已经错位，同一个连接上的下一个包会从错误位置开始读。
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

    /** 只编码不 Decode，用来钉住线上字节数（定宽编码改宽了就说明协议变了）。 */
    private static <T> int encodedSize(StreamCodec<ByteBuf, T> codec, T payload) {
        ByteBuf buf = Unpooled.buffer();
        try {
            codec.encode(buf, payload);
            return buf.writerIndex();
        } finally {
            buf.release();
        }
    }

    /**
     * 按<b>真实字段顺序</b>手写一个交互包的前缀，再塞进指定的 face 字节。
     *
     * <p>顺序必须与 {@code STREAM_CODEC} 的编码侧逐字段对齐（两个 UUID long、fromSideA、
     * BlockPos 的 long、然后才是 face）。前缀写错的话，被测的就不是"越界回退"，
     * 而是"任意错位之后碰巧读到了什么"——那样的断言毫无意义。
     */
    private static CrossPortalInteractPayload decodeInteractWithFaceByte(byte faceByte) {
        ByteBuf buf = Unpooled.buffer();
        try {
            buf.writeLong(PORTAL_ID.getMostSignificantBits());
            buf.writeLong(PORTAL_ID.getLeastSignificantBits());
            buf.writeBoolean(true);
            buf.writeLong(new BlockPos(123, -45, 678).asLong());
            buf.writeByte(faceByte);
            buf.writeFloat(0.25F);
            buf.writeFloat(0.5F);
            buf.writeFloat(0.75F);
            buf.writeBoolean(false);
            buf.writeBoolean(true);
            int written = buf.writerIndex();
            buf.readerIndex(0);
            CrossPortalInteractPayload decoded = assertDoesNotThrow(
                    () -> CrossPortalInteractPayload.STREAM_CODEC.decode(buf),
                    "畸形 face 只该回退，不该抛异常把玩家踢下线");
            assertEquals(written, buf.readerIndex(), "回退分支也必须读满整个包");
            assertFalse(buf.isReadable(), "回退分支之后仍有未读字节");
            return decoded;
        } finally {
            buf.release();
        }
    }

    /** 同上，构造挖掘包：face 与 phase 各占一个字节，后面还有 sequence。 */
    private static CrossPortalDigPayload decodeDigWithFaceAndPhaseBytes(byte faceByte, byte phaseByte) {
        ByteBuf buf = Unpooled.buffer();
        try {
            buf.writeLong(PORTAL_ID.getMostSignificantBits());
            buf.writeLong(PORTAL_ID.getLeastSignificantBits());
            buf.writeBoolean(true);
            buf.writeLong(new BlockPos(123, -45, 678).asLong());
            buf.writeByte(faceByte);
            buf.writeByte(phaseByte);
            buf.writeInt(7);
            int written = buf.writerIndex();
            buf.readerIndex(0);
            CrossPortalDigPayload decoded = assertDoesNotThrow(
                    () -> CrossPortalDigPayload.STREAM_CODEC.decode(buf),
                    "畸形 phase 只该回退，不该抛异常把玩家踢下线");
            assertEquals(written, buf.readerIndex(), "回退分支也必须读满整个包");
            assertFalse(buf.isReadable(), "回退分支之后仍有未读字节");
            return decoded;
        } finally {
            buf.release();
        }
    }

    // ------------------------------------------- CrossPortalInteractPayload

    @Test
    void interactRoundTripPreservesEveryField() {
        CrossPortalInteractPayload payload = new CrossPortalInteractPayload(
                PORTAL_ID, true, new BlockPos(123, -45, 678), Direction.UP,
                0.25F, 0.5F, 0.75F, false, true);

        CrossPortalInteractPayload decoded = roundTrip(CrossPortalInteractPayload.STREAM_CODEC, payload);

        assertEquals(PORTAL_ID, decoded.portalId(), "门 UUID（高低位写反会变成另一个 UUID）");
        assertTrue(decoded.fromSideA(), "进入侧");
        assertEquals(new BlockPos(123, -45, 678), decoded.pos(), "方块坐标：y 为负，覆盖 BlockPos 的符号位打包");
        assertEquals(Direction.UP, decoded.face(), "被点面：UP 的 ordinal 是 1，不是 0，能抓出「写死 DOWN」这种错误");
        assertEquals(0.25F, decoded.hitX(), 0.0F, "命中点 x");
        assertEquals(0.5F, decoded.hitY(), 0.0F, "命中点 y");
        assertEquals(0.75F, decoded.hitZ(), 0.0F, "命中点 z");
        assertFalse(decoded.offhand(), "主手");
        assertTrue(decoded.place(), "放置意图");
        // 整条记录相等：任何字段漏测都会在这里兜住
        assertEquals(payload, decoded, "整条记录应完全相等");
    }

    @Test
    void interactHitCoordinatesAreClampedIntoUnitCube() {
        // 命中点决定台阶半砖/告示牌/拉杆的朝向，越界值必须夹在方块内部；
        // NaN 尤其重要——它能一路穿过 Math.max/Math.min 流进 BlockPos.containing 抛异常。
        CrossPortalInteractPayload payload = new CrossPortalInteractPayload(
                PORTAL_ID, true, new BlockPos(0, 64, 0), Direction.NORTH,
                -5.0F, 2.0F, Float.NaN, false, true);

        assertEquals(0.0F, payload.hitX(), 0.0F, "负的命中点应夹到 0");
        assertEquals(1.0F, payload.hitY(), 0.0F, "超过 1 的命中点应夹到 1");
        assertEquals(0.5F, payload.hitZ(), 0.0F, "NaN 应兜底成方块中心 0.5");

        // 夹取发生在构造器里，所以编码写出的一定是夹取后的值；
        // 这条断言能抓出"把夹取误放到客户端调用点、服务端解码路径没夹"的半边修改。
        ByteBuf buf = Unpooled.buffer();
        try {
            CrossPortalInteractPayload.STREAM_CODEC.encode(buf, payload);
            assertEquals(0.0F, buf.getFloat(26), 0.0F, "线上 hitX 应是夹取后的 0");
            assertEquals(1.0F, buf.getFloat(30), 0.0F, "线上 hitY 应是夹取后的 1");
            assertEquals(0.5F, buf.getFloat(34), 0.0F, "线上 hitZ 应是夹取后的 0.5");
        } finally {
            buf.release();
        }

        CrossPortalInteractPayload decoded = roundTrip(CrossPortalInteractPayload.STREAM_CODEC, payload);
        assertEquals(payload, decoded, "夹取后的值往返必须稳定（夹取是幂等的）");
    }

    @Test
    void interactReverseSideAndOffhandRoundTrip() {
        // fromSideA=false 是反向门、offhand=true 是副手：曾经有过"只测 true 分支"的编码 bug
        CrossPortalInteractPayload payload = new CrossPortalInteractPayload(
                PORTAL_ID, false, new BlockPos(-2048, -64, 2047), Direction.DOWN,
                0.0F, 1.0F, 1.0F, true, false);

        CrossPortalInteractPayload decoded = roundTrip(CrossPortalInteractPayload.STREAM_CODEC, payload);

        assertFalse(decoded.fromSideA(), "反向门");
        assertTrue(decoded.offhand(), "副手");
        assertFalse(decoded.place(), "使用方块而不是放置");
        assertEquals(Direction.DOWN, decoded.face(), "DOWN 的 ordinal 是 0，是「回退值 NORTH 之外」的边界值");
        assertEquals(new BlockPos(-2048, -64, 2047), decoded.pos(), "x/z 取 26 位打包的两端");
        assertEquals(payload, decoded);
    }

    // ------------------------------------------------ CrossPortalDigPayload

    @Test
    void digPayloadRoundTripsEveryPhase() {
        // 线上格式是单字节 ordinal，四个阶段必须各自独立往返一次：
        // 只测 START 会漏掉"某阶段被写成常量"或"phase 与 face 写反"这类错误。
        assertEquals(4, DigPhase.values().length,
                "DigPhase 的线上契约是 ordinal 且只能追加：新增阶段必须同步复核新旧端兼容性");

        for (DigPhase phase : DigPhase.values()) {
            CrossPortalDigPayload payload = new CrossPortalDigPayload(
                    PORTAL_ID, true, new BlockPos(-7, 128, 42), Direction.WEST, phase, 1234);

            CrossPortalDigPayload decoded = roundTrip(CrossPortalDigPayload.STREAM_CODEC, payload);

            assertEquals(phase, decoded.phase(), "阶段 " + phase + " 往返后不应变成别的阶段");
            assertEquals(payload, decoded, "阶段 " + phase + " 的整条记录应完全相等");
        }
    }

    @Test
    void digPayloadEncodesPhaseByteRightAfterFace() {
        // 阶段是"挖了两下突然中断"这类分歧的唯一来源：ordinal 字节必须紧贴 face 之后，
        // 中间多插一个字段就会让旧客户端把 phase 读成 sequence 的低位。
        CrossPortalDigPayload payload = new CrossPortalDigPayload(
                PORTAL_ID, true, new BlockPos(1, 2, 3), Direction.EAST, DigPhase.FINISH, 65535);

        ByteBuf buf = Unpooled.buffer();
        try {
            CrossPortalDigPayload.STREAM_CODEC.encode(buf, payload);
            assertEquals((byte) Direction.EAST.ordinal(), buf.getByte(25), "偏移 25 应是 face 的 ordinal");
            assertEquals((byte) DigPhase.FINISH.ordinal(), buf.getByte(26), "偏移 26 应是 phase 的 ordinal");
            assertEquals(65535, buf.getInt(27), "偏移 27 应是定宽 int 的 sequence");
        } finally {
            buf.release();
        }
    }

    // -------------------------------------------- RemoteBlockUpdatePayload

    @Test
    void remoteBlockUpdateRoundTripsNetherAndNegativeCoordinates() {
        // 维度在线上是 ResourceLocation 文本；这里用同一个 key 的 location() 当输入，
        // 顺带断言"传的确实是 minecraft:the_nether 这个字符串"，防止将来改成维度序号。
        String dimension = NETHER_KEY.location().toString();
        assertEquals("minecraft:the_nether", dimension, "维度文本形态");

        RemoteBlockUpdatePayload payload =
                new RemoteBlockUpdatePayload(dimension, -2048, 320, 7, 32767);

        RemoteBlockUpdatePayload decoded = roundTrip(RemoteBlockUpdatePayload.STREAM_CODEC, payload);

        assertEquals("minecraft:the_nether", decoded.dimension(), "维度字符串");
        assertEquals(-2048, decoded.x(), "负的 x");
        assertEquals(320, decoded.y(), "y 上界附近（下界高度 320 是合法建造高度）");
        assertEquals(7, decoded.z(), "z");
        assertEquals(32767, decoded.blockStateId(), "全局 blockStateId 是定宽 int，不能被窄化成 short");
        assertEquals(payload, decoded, "整条记录应完全相等");
    }

    @Test
    void remoteBlockUpdateNullDimensionRoundTripsAsSentinel() {
        // 构造器把 null 维度换成空串，让客户端把它当"未知维度"丢掉而不是 NPE。
        // 空串本身是合法的 STRING_UTF8 输入（1 字节长度前缀 0），因此往返也必须成立。
        RemoteBlockUpdatePayload decoded = roundTrip(RemoteBlockUpdatePayload.STREAM_CODEC,
                new RemoteBlockUpdatePayload(null, 1, 2, 3, 4));

        assertEquals("", decoded.dimension(), "null 维度应变成空串哨兵");
        assertEquals(1 + 16, encodedSize(RemoteBlockUpdatePayload.STREAM_CODEC,
                new RemoteBlockUpdatePayload(null, 1, 2, 3, 4)),
                "空维度只该剩 1 字节 VAR_INT 长度 + 4 个 int");
    }

    // ------------------------------------------------- 线上布局（字节数钉死）

    @Test
    void encodedSizesArePinned() {
        // 这三个包都是定宽布局，字节数本身就是协议契约：字段悄悄变宽不会让往返测试失败，
        // 只会抬高带宽，或者让新旧端读到错位的数据。
        CrossPortalInteractPayload interact = new CrossPortalInteractPayload(
                PORTAL_ID, true, new BlockPos(123, -45, 678), Direction.UP, 0.25F, 0.5F, 0.75F, false, true);
        // 16（UUID）+ 1（fromSideA）+ 8（BlockPos.asLong）+ 1（face）+ 12（三个 float）+ 2（两个布尔）
        assertEquals(40, encodedSize(CrossPortalInteractPayload.STREAM_CODEC, interact),
                "交互包的线上字节数变了：字段顺序或宽度被改动");

        CrossPortalDigPayload dig = new CrossPortalDigPayload(
                PORTAL_ID, true, new BlockPos(1, 2, 3), Direction.WEST, DigPhase.PROGRESS, 1234);
        // 16 + 1 + 8 + 1（face）+ 1（phase）+ 4（sequence）
        assertEquals(31, encodedSize(CrossPortalDigPayload.STREAM_CODEC, dig),
                "挖掘包的线上字节数变了");

        RemoteBlockUpdatePayload remote =
                new RemoteBlockUpdatePayload("minecraft:the_nether", -2048, 320, 7, 32767);
        // 1（VAR_INT 字节长度）+ 20（"minecraft:the_nether" 的 UTF-8 字节）+ 4 个 int
        assertEquals(37, encodedSize(RemoteBlockUpdatePayload.STREAM_CODEC, remote),
                "方块更新包的线上字节数变了：维度字符串或坐标宽度被改动");

        ByteBuf buf = Unpooled.buffer();
        try {
            RemoteBlockUpdatePayload.STREAM_CODEC.encode(buf, remote);
            // STRING_UTF8 = VAR_INT（UTF-8 字节长度）+ 原始字节；20 个 ASCII 字符只占 1 字节长度前缀
            assertEquals((byte) 20, buf.getByte(0), "维度字符串前应是 1 字节 VAR_INT 的字节长度");
            assertEquals(-2048, buf.getInt(21), "偏移 21 起应是定宽 int 的 x");
        } finally {
            buf.release();
        }
    }

    @Test
    void interactFieldOrderIsPinnedAtFixedOffsets() {
        // 往返测试对"编码和解码一起改错"是瞎的：把 offhand 和 place 两边同时写反，往返依然相等。
        // 因此固定偏移上的原始字节必须单独复核一次。
        CrossPortalInteractPayload payload = new CrossPortalInteractPayload(
                PORTAL_ID, true, new BlockPos(123, -45, 678), Direction.UP, 0.25F, 0.5F, 0.75F, false, true);

        ByteBuf buf = Unpooled.buffer();
        try {
            CrossPortalInteractPayload.STREAM_CODEC.encode(buf, payload);
            assertEquals(40, buf.writerIndex(), "写入总长");
            assertEquals(PORTAL_ID.getMostSignificantBits(), buf.getLong(0), "偏移 0 是 UUID 高位");
            assertEquals(PORTAL_ID.getLeastSignificantBits(), buf.getLong(8), "偏移 8 是 UUID 低位");
            assertEquals((byte) 1, buf.getByte(16), "偏移 16 是 fromSideA");
            assertEquals(new BlockPos(123, -45, 678).asLong(), buf.getLong(17), "偏移 17 是 BlockPos.asLong");
            assertEquals((byte) Direction.UP.ordinal(), buf.getByte(25), "偏移 25 是 face 的 ordinal");
            assertEquals(0.25F, buf.getFloat(26), 0.0F, "偏移 26 是 hitX");
            assertEquals(0.5F, buf.getFloat(30), 0.0F, "偏移 30 是 hitY");
            assertEquals(0.75F, buf.getFloat(34), 0.0F, "偏移 34 是 hitZ");
            assertEquals((byte) 0, buf.getByte(38), "偏移 38 是 offhand");
            assertEquals((byte) 1, buf.getByte(39), "偏移 39 是 place");
        } finally {
            buf.release();
        }
    }

    // ------------------------------------------------------------ 畸形包防御

    @Test
    void outOfRangeFaceAndPhaseFallBackInsteadOfThrowing() {
        // face 越界：回退 NORTH 而不是抛异常——畸形包只该让这次交互失效，不该断连。
        CrossPortalInteractPayload badFace = decodeInteractWithFaceByte((byte) 200);
        assertEquals(Direction.NORTH, badFace.face(), "越界 face 必须回退 NORTH");
        // 前缀字段不能被回退逻辑连累：读错一个字节就会全错位
        assertEquals(PORTAL_ID, badFace.portalId(), "回退 face 不应影响 UUID");
        assertEquals(new BlockPos(123, -45, 678), badFace.pos(), "回退 face 不应影响坐标");
        assertEquals(0.25F, badFace.hitX(), 0.0F, "回退 face 不应影响命中点");
        assertTrue(badFace.place(), "回退 face 不应影响 place");

        // face 恰好等于 Direction 数量（6）也是越界：判据是严格小于，不是小于等于
        assertEquals(Direction.NORTH,
                decodeInteractWithFaceByte((byte) Direction.values().length).face(),
                "ordinal == 6 同样越界，必须回退 NORTH");
        // 对照组：合法 ordinal 不能被"防御"误伤
        assertEquals(Direction.UP, decodeInteractWithFaceByte((byte) Direction.UP.ordinal()).face(),
                "合法 face 不应被回退逻辑改写");

        // phase 越界：回退 ABORT——语义上最保守的那个（任何可疑阶段都当"停下"），
        // 不让服务端在错误阶段里继续扣耐久或继续发进度。
        CrossPortalDigPayload badPhase = decodeDigWithFaceAndPhaseBytes((byte) 200, (byte) 200);
        assertEquals(Direction.NORTH, badPhase.face(), "越界 face 必须回退 NORTH");
        assertEquals(DigPhase.ABORT, badPhase.phase(), "越界 phase 必须回退 ABORT");
        assertEquals(7, badPhase.sequence(), "回退 phase 不应吃掉 sequence 字段");

        assertEquals(DigPhase.ABORT,
                decodeDigWithFaceAndPhaseBytes((byte) Direction.values().length,
                        (byte) DigPhase.values().length).phase(),
                "ordinal == 4 同样越界，必须回退 ABORT");
        // 对照组：四个合法 phase 都能原样读出来
        for (DigPhase phase : DigPhase.values()) {
            assertEquals(phase, decodeDigWithFaceAndPhaseBytes((byte) Direction.WEST.ordinal(), (byte) phase.ordinal()).phase(),
                    "合法 phase " + phase + " 不应被回退逻辑改写");
        }
    }

    @Test
    void nullFieldsFallBackToSafeDefaults() {
        // 服务端按 id 查门、按坐标反查几何：null 会在 lookup 阶段 NPE 断连，
        // 所以构造器必须把它们换成哨兵值。这里确认"换完之后往返仍然稳定"。
        CrossPortalDigPayload dig = new CrossPortalDigPayload(null, true, null, null, null, -9);
        assertEquals(new UUID(0L, 0L), dig.portalId(), "null 门 id 应变成全零 UUID");
        assertEquals(BlockPos.ZERO, dig.pos(), "null 坐标应变成原点");
        assertEquals(Direction.NORTH, dig.face(), "null face 应变成 NORTH");
        assertEquals(DigPhase.ABORT, dig.phase(), "null phase 应变成 ABORT");
        assertEquals(0, dig.sequence(), "负的 sequence 应夹到 0（乱序判据不接受负数）");
        assertEquals(dig, roundTrip(CrossPortalDigPayload.STREAM_CODEC, dig), "兜底后的值往返必须稳定");

        CrossPortalInteractPayload interact = new CrossPortalInteractPayload(
                null, false, null, null, Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY, 0.5F, true, false);
        assertEquals(new UUID(0L, 0L), interact.portalId(), "null 门 id 应变成全零 UUID");
        assertEquals(BlockPos.ZERO, interact.pos(), "null 坐标应变成原点");
        assertEquals(Direction.NORTH, interact.face(), "null face 应变成 NORTH");
        assertEquals(0.0F, interact.hitX(), 0.0F, "-Infinity 应夹到 0");
        assertEquals(1.0F, interact.hitY(), 0.0F, "+Infinity 应夹到 1");
        assertEquals(interact, roundTrip(CrossPortalInteractPayload.STREAM_CODEC, interact),
                "兜底后的值往返必须稳定");
    }

    // ------------------------------------------------------------ 协议 id

    @Test
    void payloadTypeIdsAreStable() {
        // 注册 id 是线上契约：改了以后新旧端不会报错，只会互相忽略对方的包（静默失联），
        // 表现为"隔着门点一下，什么都没发生"，且日志里一个字都没有。
        assertEquals(ResourceLocation.fromNamespaceAndPath("aeroportal", "cross_portal_interact"),
                CrossPortalInteractPayload.TYPE.id(), "CrossPortalInteractPayload 注册 id");
        assertEquals(ResourceLocation.fromNamespaceAndPath("aeroportal", "cross_portal_dig"),
                CrossPortalDigPayload.TYPE.id(), "CrossPortalDigPayload 注册 id");
        assertEquals(ResourceLocation.fromNamespaceAndPath("aeroportal", "remote_block_update"),
                RemoteBlockUpdatePayload.TYPE.id(), "RemoteBlockUpdatePayload 注册 id");
    }
}
