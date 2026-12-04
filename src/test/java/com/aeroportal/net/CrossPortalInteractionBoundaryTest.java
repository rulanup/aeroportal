package com.aeroportal.net;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.codec.StreamCodec;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 跨门交互 / 挖掘包的<b>组合与边界矩阵</b>：只补「布尔/枚举/序号/可空字段被弄错时会静默走错服务端分支」
 * 这一类缺口。
 *
 * <h2>与 {@link CrossPortalPayloadCodecTest} 的分工（刻意不重复）</h2>
 * <p>那个类已经钉死了：命中点夹取到 {@code [0,1]}、NaN 兜底 0.5、四个 {@link DigPhase} 的往返、
 * 固定偏移上的原始字节与总字节数、越界 face/phase 回退、以及三个包的 {@code TYPE.id()}。
 * 本类不重测任何一条，只覆盖<b>与本次「放置/交互分支 + 朝向比对 + 会话序号」修复直接相关</b>的组合：
 *
 * <ol>
 *   <li>{@link #placeAndOffhandMatrix()}：{@code (place, offhand)} 四种组合。修复后 {@code place}
 *       决定服务端走「放置」还是「交互」两条完全不同的路径（{@code CrossPortalInteractionService}
 *       里 {@code payload.place()} 一真一假会分别进入 {@code useItemOn/place} 与
 *       {@code useWithoutItem/useOn} 分支），这个布尔被写反不会报错、只会静默走错分支——
 *       往返测试必须逐个组合验证，而不是只测「一个 true 的样本」。</li>
 *   <li>{@link #directionOrdinalRoundTrip()}：{@code Direction.values()} 全部 6 个值。
 *       服务端 {@code targetsPos} 现在会比对 {@code real.getDirection() == payload.face()}，
 *       面被编码/解码错一位就是「明明点到了却被直接拒绝」，而且日志里看不出原因。</li>
 *   <li>{@link #sequenceMustBeNonNegativeAfterDecode()}：负序号。服务端 {@code Session.accepts}
 *       用 {@code candidateSequence >= sequence} 比较，负数会被<b>静默拒</b>（既不断连也不报错），
 *       表现为「这一门从此挖不动」，因此负值必须在进入判据之前就被夹掉——构造与解码两条路都要夹。</li>
 *   <li>{@link #nullPosFallsBackWithoutThrowing()}：{@code pos == null}。</li>
 *   <li>{@link #nullUuidFallsBackWithoutThrowing()}：{@code portalId == null}。</li>
 * </ol>
 *
 * <p>后两条的价值不在「兜底值长什么样」，而在「兜底之后仍能往返」：服务端按 id 查门、按坐标反查几何，
 * 一旦 {@code null} 流到 lookup 阶段就是 NPE 断连；而兜底值如果只是本地补的、线上仍写 {@code null}，
 * 解码侧会再炸一次——所以每条兜底断言后面都必须跟一次真实的 encode/decode。
 *
 * <p><b>为什么能在纯 JUnit 下跑：</b>只碰 {@code UUID}/{@code BlockPos}/{@code Direction} 与裸
 * {@link ByteBuf}，不加载 {@code Level} 等会触发 Bootstrap 的类（同 {@link CrossPortalPayloadCodecTest}
 * 的注释：维度 key 必须现造，不能用 {@code Level.OVERWORLD}）。
 */
class CrossPortalInteractionBoundaryTest {

    /** 固定 UUID：随机值看不出「高低位写反」这类错误。 */
    private static final UUID PORTAL_ID = UUID.fromString("0f1e2d3c-4b5a-6978-8796-a5b4c3d2e1f0");

    // ---------------------------------------------------------------- 通用工具

    /**
     * 编码后立刻解码，并断言解码恰好消费完编码写出的全部字节。
     *
     * <p>照抄 {@link CrossPortalPayloadCodecTest} 的 {@code roundTrip} 范式：字段相等只能证明
     * 「读到的值对」，读满才能证明「下一条包从正确位置开始读」。少了后半句，一个少读若干字节的解码器
     * 也能让全部字段断言通过，而同一个连接上的下一个包会整条错位。
     */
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

    /**
     * 按真实字段顺序手写一个挖掘包，只让 {@code sequence} 取任意原始值。
     *
     * <p>构造器会把负序号夹到 0，所以「构造后再往返」只能证明夹取在构造器里生效；
     * 真正的攻击面是<b>线上字节里直接是负数</b>（改包 / 旧客户端）。解码侧的
     * {@code readInt()} 之后同样要经过构造器，这里就是验证那一段没有被绕过。
     */
    private static CrossPortalDigPayload decodeDigWithRawSequence(int rawSequence) {
        ByteBuf buf = Unpooled.buffer();
        try {
            buf.writeLong(PORTAL_ID.getMostSignificantBits());
            buf.writeLong(PORTAL_ID.getLeastSignificantBits());
            buf.writeBoolean(true);
            buf.writeLong(new BlockPos(1, 64, 1).asLong());
            buf.writeByte(Direction.NORTH.ordinal());
            buf.writeByte(DigPhase.PROGRESS.ordinal());
            buf.writeInt(rawSequence);
            int written = buf.writerIndex();
            buf.readerIndex(0);
            CrossPortalDigPayload decoded = assertDoesNotThrow(
                    () -> CrossPortalDigPayload.STREAM_CODEC.decode(buf),
                    "负序号只该被夹掉，不该抛异常把玩家踢下线");
            assertEquals(written, buf.readerIndex(), "夹取分支也必须读满整个包");
            assertFalse(buf.isReadable(), "夹取分支之后仍有未读字节");
            return decoded;
        } finally {
            buf.release();
        }
    }

    // ------------------------------------------------- 1. (place, offhand) 矩阵

    /**
     * {@code (place, offhand)} 四种组合各往返一次，逐字段相等。
     *
     * <p>{@code place} 与 {@code offhand} 在线上是<b>相邻的两个布尔</b>（偏移 38/39），
     * 编码端与解码端同时把这两个字段互换的话，往返测试依然全绿——但服务端会把「放置」当成
     * 「使用方块」、把手换成副手，表现为「隔门放台阶变成了空手右键」。所以这里不满足于
     * 「整条记录相等」，还要逐字段点名断言，并把四种组合的解码结果放进一个集合里断言<b>两两不同</b>：
     * 任一布尔被写成常量（永远 true / 永远 false），集合大小就会掉到 2，而不是 4。
     */
    @Test
    void placeAndOffhandMatrix() {
        // 每个组合给一组互不相同的命中点，顺便证明两个布尔之外的字段没有被这次改动带歪
        float[][] hits = {{0.25F, 0.5F, 0.75F}, {0.1F, 0.2F, 0.3F}, {1.0F, 0.0F, 0.5F}, {0.5F, 1.0F, 0.0F}};
        List<CrossPortalInteractPayload> decodedAll = new ArrayList<>();
        int index = 0;

        for (boolean place : new boolean[]{false, true}) {
            for (boolean offhand : new boolean[]{false, true}) {
                float hx = hits[index][0];
                float hy = hits[index][1];
                float hz = hits[index][2];
                CrossPortalInteractPayload payload = new CrossPortalInteractPayload(
                        PORTAL_ID, true, new BlockPos(64, -32, 1024), Direction.UP,
                        hx, hy, hz, offhand, place);

                CrossPortalInteractPayload decoded =
                        roundTrip(CrossPortalInteractPayload.STREAM_CODEC, payload);
                String combo = "place=" + place + " offhand=" + offhand;

                assertEquals(place, decoded.place(),
                        combo + "：place 往返后被改写，服务端会走错分支（放置 vs 交互）");
                assertEquals(offhand, decoded.offhand(),
                        combo + "：offhand 往返后被改写，服务端会去错的手上取物品");
                assertEquals(PORTAL_ID, decoded.portalId(), combo + "：UUID 被改动");
                assertEquals(new BlockPos(64, -32, 1024), decoded.pos(), combo + "：坐标被改动");
                assertEquals(Direction.UP, decoded.face(), combo + "：面被改动");
                assertEquals(hx, decoded.hitX(), 0.0F, combo + "：hitX 被改动");
                assertEquals(hy, decoded.hitY(), 0.0F, combo + "：hitY 被改动");
                assertEquals(hz, decoded.hitZ(), 0.0F, combo + "：hitZ 被改动");
                assertEquals(payload, decoded, combo + "：整条记录应完全相等");

                decodedAll.add(decoded);
                index++;
            }
        }

        assertEquals(4, decodedAll.size(), "四种组合必须各测一次");
        assertEquals(4, new LinkedHashSet<>(decodedAll).size(),
                "四种 (place, offhand) 组合解码后必须两两不同：出现重复说明某个布尔被写成了常量"
                        + "（永远 true / 永远 false），服务端会静默走错分支");
    }

    // ---------------------------------------------- 2. Direction 全部 ordinal

    /**
     * {@code Direction.values()} 全部 6 个值各往返一次，断言解出的枚举与原文相同。
     *
     * <p>服务端 {@code targetsPos} 现在会比对 {@code real.getDirection() == payload.face()}：
     * 面错一位不是「差一点」，而是「直接拒绝」。而 {@code face} 是单字节 ordinal，
     * 只测 {@code UP}（ordinal 1）会漏掉 {@code DOWN}(0) 与 {@code WEST/EAST}(4/5) 两端——
     * 这两个位置恰好是「写死 0」「写死 5」「读成 unsigned/signed 差异」最先暴露的地方。
     *
     * <p>两种包都测：交互包用 {@code face} 决定往哪个面放/用，挖掘包用 {@code face} 参与
     * 目标格校验，两者共用同一套 ordinal 约定，但各自的解码器是两份独立的代码。
     */
    @Test
    void directionOrdinalRoundTrip() {
        Direction[] all = Direction.values();
        assertEquals(6, all.length,
                "Direction 的线上契约是 ordinal：数量变了必须同步复核新旧端兼容性");

        Set<Direction> interactFaces = new LinkedHashSet<>();
        Set<Direction> digFaces = new LinkedHashSet<>();

        for (Direction face : all) {
            CrossPortalInteractPayload interact = new CrossPortalInteractPayload(
                    PORTAL_ID, true, new BlockPos(-2048, 320, 2047), face,
                    0.25F, 0.5F, 0.75F, false, true);
            CrossPortalInteractPayload decodedInteract =
                    roundTrip(CrossPortalInteractPayload.STREAM_CODEC, interact);
            assertEquals(face, decodedInteract.face(),
                    "交互包：面 " + face + "(ordinal " + face.ordinal() + ") 往返后变成了 "
                            + decodedInteract.face() + "，服务端 targetsPos 的 getDirection 比对会直接拒绝");
            assertEquals(interact, decodedInteract, "交互包：面 " + face + " 的整条记录应完全相等");
            interactFaces.add(decodedInteract.face());

            CrossPortalDigPayload dig = new CrossPortalDigPayload(
                    PORTAL_ID, true, new BlockPos(123, -45, 678), face, DigPhase.PROGRESS, 42);
            CrossPortalDigPayload decodedDig = roundTrip(CrossPortalDigPayload.STREAM_CODEC, dig);
            assertEquals(face, decodedDig.face(),
                    "挖掘包：面 " + face + "(ordinal " + face.ordinal() + ") 往返后变成了 "
                            + decodedDig.face());
            assertEquals(dig, decodedDig, "挖掘包：面 " + face + " 的整条记录应完全相等");
            digFaces.add(decodedDig.face());
        }

        assertEquals(all.length, interactFaces.size(),
                "6 个面解码后必须得到 6 个不同的值：数量偏少说明 face 被写成了常量（例如永远 NORTH）");
        assertEquals(all.length, digFaces.size(),
                "6 个面解码后必须得到 6 个不同的值：数量偏少说明 face 被写成了常量");
    }

    // ------------------------------------------------------ 3. 负序号必须被夹

    /**
     * 负序号在<b>构造</b>与<b>解码</b>两条路上都必须被夹到 {@code >= 0}。
     *
     * <p>服务端 {@code Session.accepts(pos, seq)} 是
     * {@code pos.equals(candidate) && candidateSequence >= sequence}：登记值恒 {@code >= 0}，
     * 于是任何负序号都会被判「旧包」而<b>静默丢弃</b>——不断连、不打日志、方块也不动，
     * 症状是「这个门突然挖不动了」。因此负值不能留到判据那里，必须在进入服务端状态机之前就夹掉。
     *
     * <p>三条断言对应三条独立的入口：
     * <ol>
     *   <li>本地构造（客户端自己造包）——构造器夹取；</li>
     *   <li>构造后往返——夹取是幂等的，线上写出的必须是夹取后的 0，不能是负数；</li>
     *   <li>线上字节里直接是负数（改包 / 旧客户端）——解码器读完 {@code readInt()} 后仍要过构造器，
     *       这一条是唯一能证明「夹取没有被放在只对本地生效的位置」的证据。</li>
     * </ol>
     * <p>{@code Integer.MIN_VALUE} 单独测一次：它是「取绝对值/取反」这类"夹取实现"最容易溢出的输入。
     */
    @Test
    void sequenceMustBeNonNegativeAfterDecode() {
        CrossPortalDigPayload negative = new CrossPortalDigPayload(
                PORTAL_ID, true, new BlockPos(8, 70, -8), Direction.WEST, DigPhase.PROGRESS, -9);
        assertTrue(negative.sequence() >= 0,
                "构造后 sequence 必须 >= 0（Session.accepts 用 >= 比较，负序号会被静默拒），实际 "
                        + negative.sequence());
        assertEquals(0, negative.sequence(), "负序号应被夹到 0");

        CrossPortalDigPayload decoded = roundTrip(CrossPortalDigPayload.STREAM_CODEC, negative);
        assertTrue(decoded.sequence() >= 0,
                "往返之后 sequence 仍必须 >= 0，实际 " + decoded.sequence());
        assertEquals(0, decoded.sequence(), "线上写出的应是夹取后的 0");
        assertEquals(negative, decoded, "夹取后的值往返必须稳定（夹取是幂等的）");

        // 边界：最小 int 不能因为「夹取实现里做了一次取反/取绝对值」而溢出成正数或异常
        CrossPortalDigPayload min = new CrossPortalDigPayload(
                PORTAL_ID, false, BlockPos.ZERO, Direction.NORTH, DigPhase.START, Integer.MIN_VALUE);
        assertTrue(min.sequence() >= 0,
                "Integer.MIN_VALUE 也必须夹到 >= 0，实际 " + min.sequence());
        assertEquals(0, min.sequence(), "Integer.MIN_VALUE 应被夹到 0");

        // 线上字节里直接是负数：解码侧同样不能把负值放进记录
        for (int raw : new int[]{-9, -1, Integer.MIN_VALUE}) {
            CrossPortalDigPayload wire = decodeDigWithRawSequence(raw);
            assertTrue(wire.sequence() >= 0,
                    "线上原始序号 " + raw + " 解码后仍为负（" + wire.sequence()
                            + "）：改包/旧客户端能让这一门从此挖不动，且日志里一个字都没有");
            assertEquals(0, wire.sequence(), "线上原始序号 " + raw + " 应被夹到 0");
            assertEquals(DigPhase.PROGRESS, wire.phase(), "夹取序号不应连累 phase");
            assertEquals(Direction.NORTH, wire.face(), "夹取序号不应连累 face");
        }

        // 对照组：合法序号不能被「防御」误伤——服务端要靠它区分新旧包
        assertEquals(Integer.MAX_VALUE,
                roundTrip(CrossPortalDigPayload.STREAM_CODEC, new CrossPortalDigPayload(
                        PORTAL_ID, true, BlockPos.ZERO, Direction.UP, DigPhase.FINISH,
                        Integer.MAX_VALUE)).sequence(),
                "合法的大序号必须原样保留：被夹掉就会让所有后续包都变成「新包」");
        assertEquals(1, roundTrip(CrossPortalDigPayload.STREAM_CODEC, new CrossPortalDigPayload(
                PORTAL_ID, true, BlockPos.ZERO, Direction.UP, DigPhase.START, 1)).sequence(),
                "最小的合法序号 1 必须原样保留");
    }

    // ------------------------------------------------------- 4. null pos 兜底

    /**
     * {@code pos == null} 时构造器回退 {@link BlockPos#ZERO}，且不抛异常、仍能往返。
     *
     * <p>服务端拿 {@code payload.pos()} 反查门几何并做 {@code level.getBlockState}：
     * {@code null} 会在 lookup 阶段 NPE 断连（玩家被踢），所以兜底必须发生在构造器里。
     * 兜底之后还要能编码：编码侧 {@code payload.pos().asLong()} 会直接解引用，
     * 若兜底只写在「解码分支」或调用点上，客户端本地构造的包仍会在编码时炸掉。
     */
    @Test
    void nullPosFallsBackWithoutThrowing() {
        CrossPortalInteractPayload payload = assertDoesNotThrow(
                () -> new CrossPortalInteractPayload(
                        PORTAL_ID, true, null, Direction.UP, 0.0F, 0.0F, 0.0F, false, true),
                "null 坐标只该回退，不该抛异常");
        assertNotNull(payload.pos(), "null 坐标必须回退成非 null 的哨兵值（否则服务端 lookup 阶段 NPE 断连）");
        assertEquals(BlockPos.ZERO, payload.pos(), "null 坐标应回退 BlockPos.ZERO");
        // 其余字段不能被兜底逻辑连累
        assertEquals(PORTAL_ID, payload.portalId(), "兜底坐标不应影响 UUID");
        assertEquals(Direction.UP, payload.face(), "兜底坐标不应影响面");
        assertTrue(payload.place(), "兜底坐标不应影响 place");

        CrossPortalInteractPayload decoded = assertDoesNotThrow(
                () -> roundTrip(CrossPortalInteractPayload.STREAM_CODEC, payload),
                "兜底后的坐标必须能编码（编码侧会解引用 pos）");
        assertEquals(BlockPos.ZERO, decoded.pos(), "兜底值往返必须稳定");
        assertEquals(payload, decoded, "兜底后的整条记录往返必须完全相等");

        // 挖掘包同一条约定：同一个兜底值不能只在一半的包里成立
        CrossPortalDigPayload dig = assertDoesNotThrow(
                () -> new CrossPortalDigPayload(PORTAL_ID, true, null, Direction.NORTH,
                        DigPhase.START, 0),
                "null 坐标只该回退，不该抛异常");
        assertEquals(BlockPos.ZERO, dig.pos(), "null 坐标应回退 BlockPos.ZERO");
        assertEquals(dig, roundTrip(CrossPortalDigPayload.STREAM_CODEC, dig),
                "挖掘包兜底后的坐标往返必须稳定");
    }

    // ---------------------------------------------------- 5. null UUID 兜底

    /**
     * {@code portalId == null} 时构造器回退全零 UUID，且不抛异常、仍能往返。
     *
     * <p>服务端第一步就是 {@code links.get(payload.portalId())}：{@code null} 在
     * {@code Map.get} 上不抛（返回 {@code null}），但随后的 {@code Optional} 解包/日志格式化
     * 会 NPE；更糟的是编码侧 {@code payload.portalId().getMostSignificantBits()} 一定 NPE。
     * 全零 UUID 是一个「查不到门」的合法 id，于是兜底之后服务端只是静默拒绝这次交互，
     * 而不是把玩家踢下线。
     */
    @Test
    void nullUuidFallsBackWithoutThrowing() {
        CrossPortalInteractPayload payload = assertDoesNotThrow(
                () -> new CrossPortalInteractPayload(
                        null, false, new BlockPos(0, 64, 0), Direction.NORTH,
                        0.5F, 0.5F, 0.5F, true, false),
                "null 门 id 只该回退，不该抛异常");
        assertNotNull(payload.portalId(), "null 门 id 必须回退成非 null 的哨兵值");
        assertEquals(new UUID(0L, 0L), payload.portalId(),
                "null 门 id 应回退全零 UUID（一个查不到门的合法 id，而不是断连）");
        assertEquals(new BlockPos(0, 64, 0), payload.pos(), "兜底 id 不应影响坐标");
        assertTrue(payload.offhand(), "兜底 id 不应影响 offhand");
        assertFalse(payload.place(), "兜底 id 不应影响 place");

        CrossPortalInteractPayload decoded = assertDoesNotThrow(
                () -> roundTrip(CrossPortalInteractPayload.STREAM_CODEC, payload),
                "兜底后的 id 必须能编码（编码侧会解引用 portalId）");
        assertEquals(new UUID(0L, 0L), decoded.portalId(), "兜底值往返必须稳定");
        assertEquals(payload, decoded, "兜底后的整条记录往返必须完全相等");

        CrossPortalDigPayload dig = assertDoesNotThrow(
                () -> new CrossPortalDigPayload(null, true, BlockPos.ZERO, Direction.NORTH,
                        DigPhase.ABORT, 0),
                "null 门 id 只该回退，不该抛异常");
        assertEquals(new UUID(0L, 0L), dig.portalId(), "null 门 id 应回退全零 UUID");
        assertEquals(dig, roundTrip(CrossPortalDigPayload.STREAM_CODEC, dig),
                "挖掘包兜底后的 id 往返必须稳定");
    }
}
