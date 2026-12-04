package com.aeroportal.net;

import com.mojang.serialization.Lifecycle;
import io.netty.buffer.Unpooled;
import java.util.List;
import net.minecraft.core.Holder;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link CrossPortalSoundPayload} 的编解码往返与边界防御。
 *
 * <p>与 {@code CrossPortalPayloadCodecTest} 同一个理由：手写字段顺序的 {@code StreamCodec}
 * 编码与解码各写一遍，少读一个字段不会抛异常，只会让后面所有字段整体错位。断言的骨架因此不是
 * "字段相等"，而是三件套：
 * <ul>
 *   <li><b>字段逐一相等</b>——记录相等会在某个字段漏写时兜住，但看不出错在哪个字段；</li>
 *   <li><b>decode 恰好消费完 encode 写出的字节</b>——只比对字段相等，会漏掉"解码少读若干字节"：
 *       字段本身可能仍是对的，但字节流已经错位，同一条连接上的下一个包会从错误位置开始读；</li>
 *   <li><b>固定偏移上的原始字节</b>——往返测试对"编码和解码一起改错"是瞎的（两边同时把 volume
 *       和 pitch 写反，往返依然相等），所以布局必须单独复核一次。</li>
 * </ul>
 *
 * <h2>本包的特殊之处：{@code sound} 字段是 {@code Holder<SoundEvent>}</h2>
 * <p>这是全仓第一个 {@code RegistryFriendlyByteBuf} 包。{@code SoundEvent.STREAM_CODEC} 是
 * {@code ByteBufCodecs.holder(Registries.SOUND_EVENT, DIRECT_STREAM_CODEC)}，它有两种线上形态：
 * <ul>
 *   <li>{@code Holder.Reference}（服务端从注册表拿到的正常情况）：写 {@code VarInt(registryId + 1)}；</li>
 *   <li>{@code Holder.direct}（音效未注册，只有名字）：写 {@code VarInt(0)} + 名字 + 可选定距，
 *       不需要注册表。</li>
 * </ul>
 * 因此本类既不能像其它包那样用裸 {@code ByteBuf}（REFERENCE 分支要按注册表 id 编码），
 * 也不能用 {@code RegistryAccess.EMPTY}——空注册表下 encode 直接抛
 * {@code IllegalStateException: Missing registry}。
 *
 * <h2>为什么自建注册表，而不是 {@code Bootstrap.bootStrap()} + {@code BuiltInRegistries}</h2>
 * <p>引导原版注册表要跑 {@code Bootstrap.bootStrap()}，它在纯 JUnit 下会连带初始化
 * {@code FeatureFlags} → NeoForge 的 {@code FeatureFlagLoader} → 要求 {@code LoadingModList}
 * 已经就绪（那是 FML 的测试启动器才有的环境）。本仓多数测试刻意不碰 Bootstrap，
 * 这里延续同一约定：现造一个只含一个音效的 {@link MappedRegistry}，用它构造
 * {@link RegistryAccess}。好处不止是"能跑"：
 * <ul>
 *   <li>注册表 id 恒为 0，{@code sound} 字段的 {@code VarInt} 恒为 1 字节，线上总长可钉死；</li>
 *   <li>走的仍是 REFERENCE 分支——也就是服务端真实发出去的那一支，不是绕过注册表的 direct 分支；</li>
 *   <li>不依赖原版注册表的内容，换 MC 版本也不会因为"某个音效被改名"而莫名其妙变红。</li>
 * </ul>
 * direct 分支另有一条独立用例，见 {@link #unregisteredSoundTravelsByNameAsDirectHolder()}。
 */
class CrossPortalSoundPayloadCodecTest {

    // ------------------------------------------------------------ 夹具：一条注册过的音效

    private static final ResourceLocation PLING_ID =
            ResourceLocation.fromNamespaceAndPath("aeroportal", "test_cross_portal_pling");

    /**
     * 只含一个音效的注册表。{@code MappedRegistry} 是纯数据结构，不碰 Bootstrap；
     * {@code freeze()} 之后 holder 才会绑定，{@code asHolderIdMap()} 也才可用。
     */
    private static final MappedRegistry<SoundEvent> SOUND_REGISTRY =
            new MappedRegistry<>(Registries.SOUND_EVENT, Lifecycle.stable());

    /** 注册后拿到的 {@code Holder.Reference}——正是 {@code SoundEvent.STREAM_CODEC} 的 REFERENCE 分支。 */
    private static final Holder.Reference<SoundEvent> PLING = SOUND_REGISTRY.register(
            ResourceKey.create(Registries.SOUND_EVENT, PLING_ID),
            SoundEvent.createVariableRangeEvent(PLING_ID),
            RegistrationInfo.BUILT_IN);

    /** 包体解码时取注册表用的就是它；只含上面那一个注册表，因此 id 恒为 0。 */
    private static final RegistryAccess REGISTRIES;

    static {
        SOUND_REGISTRY.freeze();
        REGISTRIES = new RegistryAccess.ImmutableRegistryAccess(List.of(SOUND_REGISTRY));
    }

    // 线上布局（见 CrossPortalSoundPayload#STREAM_CODEC 的编码侧，逐字段对齐）：
    //   0..7   x        double
    //   8..15  y        double
    //   16..23 z        double
    //   24     sound    VarInt(id + 1)   —— id=0，所以是 1 字节
    //   25     source   单字节 ordinal
    //   26..29 volume   float
    //   30..33 pitch    float
    //   34..41 seed     long（定长 8 字节）
    private static final int OFFSET_SOUND = 24;
    private static final int OFFSET_SOURCE = 25;
    private static final int OFFSET_VOLUME = 26;
    private static final int OFFSET_PITCH = 30;
    private static final int OFFSET_SEED = 34;
    private static final int PAYLOAD_BYTES = 42;

    // ---------------------------------------------------------------- 通用工具

    /** 每个用例都用新 buffer：{@code RegistryFriendlyByteBuf} 有状态（读写指针、注册表引用）。 */
    private static RegistryFriendlyByteBuf buffer() {
        return new RegistryFriendlyByteBuf(Unpooled.buffer(), REGISTRIES);
    }

    private static CrossPortalSoundPayload sample() {
        // BLOCKS 的 ordinal 是 4，不是 0：能抓出"写死 MASTER/写死 0"这类错误。
        return new CrossPortalSoundPayload(1.5, -64.25, 3.0E7, PLING, SoundSource.BLOCKS,
                1.75F, 0.5F, 123456789L);
    }

    /** 编码后立刻解码，并断言解码恰好消费完编码写出的全部字节。 */
    private static CrossPortalSoundPayload roundTrip(CrossPortalSoundPayload payload) {
        RegistryFriendlyByteBuf buf = buffer();
        try {
            CrossPortalSoundPayload.STREAM_CODEC.encode(buf, payload);
            int written = buf.writerIndex();
            buf.readerIndex(0);
            CrossPortalSoundPayload decoded = CrossPortalSoundPayload.STREAM_CODEC.decode(buf);
            assertEquals(written, buf.readerIndex(),
                    "decode 没有消费完 encode 写出的字节：编码/解码字段不对称");
            assertFalse(buf.isReadable(), "decode 之后仍有未读字节");
            return decoded;
        } finally {
            buf.release();
        }
    }

    /** 只编码不解码，用来钉住线上字节数。 */
    private static int encodedSize(CrossPortalSoundPayload payload) {
        RegistryFriendlyByteBuf buf = buffer();
        try {
            CrossPortalSoundPayload.STREAM_CODEC.encode(buf, payload);
            return buf.writerIndex();
        } finally {
            buf.release();
        }
    }

    /**
     * 编码一条合法包，再把 {@code source} 那一个字节改成 {@code sourceByte}，然后解码。
     *
     * <p>偏移由编码结果本身反推（{@code 24 + sound 的 VarInt 长度}），而不是写死 25：
     * 将来注册表变大、sound id 需要 2 字节时，这里不会静默地去改错字节、把测试变成
     * "随便错位之后碰巧读到了什么"。
     */
    private static CrossPortalSoundPayload decodeWithSourceByte(int sourceByte) {
        RegistryFriendlyByteBuf buf = buffer();
        try {
            CrossPortalSoundPayload.STREAM_CODEC.encode(buf, sample());
            int written = buf.writerIndex();
            // 24（三个 double）+ sound VarInt + 1（source）+ 4 + 4 + 8
            int soundVarIntLen = written - (24 + 1 + 4 + 4 + 8);
            assertEquals(1, soundVarIntLen, "夹具的音效 id 应为 0，VarInt 只占 1 字节");
            buf.setByte(OFFSET_SOUND + soundVarIntLen, sourceByte);
            buf.readerIndex(0);
            CrossPortalSoundPayload decoded = assertDoesNotThrow(
                    () -> CrossPortalSoundPayload.STREAM_CODEC.decode(buf),
                    "畸形 source 只该回退，不该抛异常把玩家踢下线");
            assertEquals(written, buf.readerIndex(), "回退分支也必须读满整个包");
            assertFalse(buf.isReadable(), "回退分支之后仍有未读字节");
            return decoded;
        } finally {
            buf.release();
        }
    }

    // ------------------------------------------------- ① 全字段往返

    @Test
    void fullRoundTripPreservesEveryField() {
        CrossPortalSoundPayload payload = sample();

        CrossPortalSoundPayload decoded = roundTrip(payload);

        assertEquals(1.5, decoded.x(), "声源 x：客户端按这个坐标算到耳朵的距离，错了就是静音");
        assertEquals(-64.25, decoded.y(), "声源 y（负值，覆盖符号位）");
        assertEquals(3.0E7, decoded.z(), "声源 z（跨维度映射后可能上千格，double 不能窄化成 float）");
        assertEquals(SoundSource.BLOCKS, decoded.source(), "声道：ordinal 是 4，不是 0");
        assertEquals(1.75F, decoded.volume(), 0.0F, "音量（> 1 是合法的，用来放大可听半径）");
        assertEquals(0.5F, decoded.pitch(), 0.0F, "音高");
        assertEquals(123456789L, decoded.seed(), "seed 决定所有监听者听到的抖动一致");
        // 音效按注册表 id 编码，解回来必须是同一个 holder，不能只是"名字相同的新对象"
        assertSame(PLING, decoded.sound(), "音效 holder 应是注册表里那一个 Reference，而不是新造的 direct");
        assertEquals(Holder.Kind.REFERENCE, decoded.sound().kind(), "正常路径走的是 REFERENCE 分支");
        assertEquals(PLING_ID, decoded.sound().value().getLocation(), "音效 id");
        // 整条记录相等：任何字段漏测都会在这里兜住
        assertEquals(payload, decoded, "整条记录应完全相等");
    }

    @Test
    void everySoundSourceOrdinalRoundTrips() {
        // source 在线上是单字节 ordinal，而"回退值 MASTER"恰好是 ordinal 0——
        // 如果解码端写死了 MASTER，单测 MASTER 是抓不出来的。逐个 ordinal 往返才能钉住映射。
        for (SoundSource source : SoundSource.values()) {
            CrossPortalSoundPayload payload = new CrossPortalSoundPayload(
                    0.0, 0.0, 0.0, PLING, source, 1.0F, 1.0F, 0L);
            assertEquals(source, roundTrip(payload).source(),
                    "声道 " + source + "（ordinal " + source.ordinal() + "）往返后不应变成别的声道");
        }
        assertEquals(0, SoundSource.MASTER.ordinal(),
                "MASTER 必须是 ordinal 0：解码端的越界回退值依赖这一点");
    }

    // ------------------------------------------------- ② sound == null

    @Test
    void nullSoundIsRejectedAtConstruction() {
        // 回退 SoundEvents.EMPTY 需要构造 Holder（依赖注册表绑定），在网络解码阶段甚至
        // 注册表未就绪时都会引入额外依赖。所以 null 直接炸——这里把"炸"钉成契约。
        IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class,
                () -> new CrossPortalSoundPayload(0.0, 0.0, 0.0, null, SoundSource.MASTER, 1.0F, 1.0F, 0L),
                "sound 为 null 必须抛 IllegalArgumentException，不能静默构造出一个无声包");
        assertNotNull(thrown.getMessage(), "异常消息不能为空，否则线上日志里只剩一行空 NPE");
        assertTrue(thrown.getMessage().contains("sound"),
                "异常消息应点明是 sound 字段缺失，实际是：" + thrown.getMessage());
    }

    @Test
    void nullSourceFallsBackToMasterInsteadOfThrowing() {
        // source 与 sound 的待遇不同：声道缺失只影响"哪个音量滑杆"，不值得断连。
        assertEquals(SoundSource.MASTER,
                new CrossPortalSoundPayload(0.0, 0.0, 0.0, PLING, null, 1.0F, 1.0F, 0L).source(),
                "null 声道应回退 MASTER");
    }

    // ------------------------------------------------- ③ 音量/音高夹取

    @Test
    void volumeAndPitchAreClampedIntoAllowedRange() {
        // 夹取发生在记录构造器里，服务端本地构造的对象也走这里，两端语义因此完全一致。
        CrossPortalSoundPayload payload = new CrossPortalSoundPayload(
                0.0, 0.0, 0.0, PLING, SoundSource.MASTER, -5.0F, 99.0F, 0L);

        assertEquals(0.0F, payload.volume(), 0.0F, "负音量应夹到 0（负增益在 OpenAL 里是未定义行为）");
        assertEquals(4.0F, payload.pitch(), 0.0F, "99 倍音高应夹到上限 4（接近 0 或极大都只会爆音）");

        // 夹取若被误放到"客户端调用点"或"只夹服务端发送侧"，线上字节就会带着原始值出去。
        RegistryFriendlyByteBuf buf = buffer();
        try {
            CrossPortalSoundPayload.STREAM_CODEC.encode(buf, payload);
            assertEquals(0.0F, buf.getFloat(OFFSET_VOLUME), 0.0F, "线上 volume 应是夹取后的 0");
            assertEquals(4.0F, buf.getFloat(OFFSET_PITCH), 0.0F, "线上 pitch 应是夹取后的 4");
        } finally {
            buf.release();
        }

        // 夹取必须幂等，否则"解出来再发一次"会越夹越偏
        assertEquals(payload, roundTrip(payload), "夹取后的值往返必须稳定");

        // 无穷大也要落进区间：Math.min/max 对 ±Infinity 有效，但这条路径容易被"只判 NaN"的写法漏掉
        assertEquals(0.0F, new CrossPortalSoundPayload(0.0, 0.0, 0.0, PLING, SoundSource.MASTER,
                Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY, 0L).volume(), 0.0F, "-Infinity 音量 → 0");
        assertEquals(4.0F, new CrossPortalSoundPayload(0.0, 0.0, 0.0, PLING, SoundSource.MASTER,
                Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY, 0L).pitch(), 0.0F, "+Infinity 音高 → 4");
    }

    @Test
    void maliciousGainBytesAreClampedOnTheReceivingSide() {
        // 构造器的夹取对"被改包"同样生效：解码走的也是同一个构造器。
        RegistryFriendlyByteBuf buf = buffer();
        try {
            CrossPortalSoundPayload.STREAM_CODEC.encode(buf, sample());
            buf.setFloat(OFFSET_VOLUME, -5.0F);
            buf.setFloat(OFFSET_PITCH, 99.0F);
            int written = buf.writerIndex();
            buf.readerIndex(0);
            CrossPortalSoundPayload decoded = CrossPortalSoundPayload.STREAM_CODEC.decode(buf);
            assertEquals(0.0F, decoded.volume(), 0.0F, "线上负音量解码后应夹到 0");
            assertEquals(4.0F, decoded.pitch(), 0.0F, "线上 99 倍音高解码后应夹到 4");
            assertEquals(written, buf.readerIndex(), "夹取不应吃掉或吐出字节");
        } finally {
            buf.release();
        }
    }

    // ------------------------------------------------- ④ NaN

    @Test
    void nanGainFallsBackInsteadOfPoisoningTheMixer() {
        // NaN 的比较恒为 false，会直接穿过 Math.max/Math.min 流到 OpenAL，
        // 表现成难以定位的静音或爆音。所以单独拦：音量 NaN 视为静音，音高 NaN 视为原样。
        CrossPortalSoundPayload payload = new CrossPortalSoundPayload(
                0.0, 0.0, 0.0, PLING, SoundSource.MASTER, Float.NaN, Float.NaN, 0L);

        assertEquals(0.0F, payload.volume(), 0.0F, "NaN 音量应兜底成 0（最不打扰玩家）");
        assertEquals(1.0F, payload.pitch(), 0.0F, "NaN 音高应兜底成 1（原速）");
        assertFalse(Float.isNaN(payload.volume()), "兜底之后线上不应再出现 NaN");
        assertFalse(Float.isNaN(payload.pitch()), "兜底之后线上不应再出现 NaN");

        RegistryFriendlyByteBuf buf = buffer();
        try {
            CrossPortalSoundPayload.STREAM_CODEC.encode(buf, payload);
            assertEquals(0.0F, buf.getFloat(OFFSET_VOLUME), 0.0F, "线上 volume 应是 0 而不是 NaN 位型");
            assertEquals(1.0F, buf.getFloat(OFFSET_PITCH), 0.0F, "线上 pitch 应是 1 而不是 NaN 位型");
        } finally {
            buf.release();
        }
    }

    @Test
    void nanGainOnTheWireIsAlsoNeutralised() {
        // 被改包/旧客户端可能真的发来 NaN 位型：解码端必须同样兜底，而不是只在发送侧兜。
        RegistryFriendlyByteBuf buf = buffer();
        try {
            CrossPortalSoundPayload.STREAM_CODEC.encode(buf, sample());
            buf.setFloat(OFFSET_VOLUME, Float.NaN);
            buf.setFloat(OFFSET_PITCH, Float.NaN);
            int written = buf.writerIndex();
            buf.readerIndex(0);
            CrossPortalSoundPayload decoded = CrossPortalSoundPayload.STREAM_CODEC.decode(buf);
            assertEquals(0.0F, decoded.volume(), 0.0F, "线上 NaN 音量解码后应是 0");
            assertEquals(1.0F, decoded.pitch(), 0.0F, "线上 NaN 音高解码后应是 1");
            assertEquals(written, buf.readerIndex(), "NaN 兜底不应吃掉或吐出字节");
        } finally {
            buf.release();
        }
    }

    // ------------------------------------------------- ⑤ source ordinal 越界

    @Test
    void outOfRangeSourceOrdinalFallsBackToMaster() {
        // 承诺是"畸形包只该让这一次声音失效，不该断连"。这条承诺只有拿手工构造的畸形
        // 字节流去 decode 才能验证。
        CrossPortalSoundPayload decoded = decodeWithSourceByte(200);

        assertEquals(SoundSource.MASTER, decoded.source(), "越界 source 必须回退 MASTER");
        // 回退逻辑不能连累后面的字段：少读/多读一个字节就会全错位
        assertEquals(1.5, decoded.x(), "回退 source 不应影响 x");
        assertEquals(3.0E7, decoded.z(), "回退 source 不应影响 z");
        assertEquals(1.75F, decoded.volume(), 0.0F, "回退 source 不应吃掉 volume");
        assertEquals(0.5F, decoded.pitch(), 0.0F, "回退 source 不应吃掉 pitch");
        assertEquals(123456789L, decoded.seed(), "回退 source 不应吃掉 seed");
        assertSame(PLING, decoded.sound(), "回退 source 不应影响 sound");

        // 判据是严格小于，不是小于等于：ordinal == values().length 同样越界
        assertEquals(SoundSource.MASTER, decodeWithSourceByte(SoundSource.values().length).source(),
                "ordinal == " + SoundSource.values().length + " 同样越界，必须回退 MASTER");
        // 255 是单字节能表示的最后一个值，也是"忘了按 unsigned 读"最容易翻车的地方
        assertEquals(SoundSource.MASTER, decodeWithSourceByte(255).source(),
                "255 必须被当作越界（readUnsignedByte，而不是 readByte 读出 -1）");
        // 对照组：合法 ordinal 不能被"防御"误伤
        for (SoundSource source : SoundSource.values()) {
            assertEquals(source, decodeWithSourceByte(source.ordinal()).source(),
                    "合法 source " + source + " 不应被回退逻辑改写");
        }
    }

    // ------------------------------------------------- ⑥ seed 边界

    @Test
    void extremeSeedValuesRoundTripBitExact() {
        // seed 是随机 long，编码侧刻意用定长 writeLong（ByteBufCodecs 只有 VAR_LONG，
        // 变长编码对随机 long 几乎总是 9-10 字节）。定长的判据是：不同 seed 的字节数必须相同。
        long[] seeds = {Long.MIN_VALUE, Long.MAX_VALUE, 0L, -1L, 1L};

        for (long seed : seeds) {
            CrossPortalSoundPayload payload = new CrossPortalSoundPayload(
                    0.0, 0.0, 0.0, PLING, SoundSource.VOICE, 1.0F, 1.0F, seed);
            CrossPortalSoundPayload decoded = roundTrip(payload);

            assertEquals(seed, decoded.seed(), "seed " + seed + " 必须原样往返（有符号 64 位，不能丢符号位）");
            assertEquals(PAYLOAD_BYTES, encodedSize(payload),
                    "seed=" + seed + " 时线上长度变了：说明 seed 被改成了变长编码（VAR_LONG）");
        }
    }

    // ------------------------------------------------- 线上布局（字节数与偏移钉死）

    @Test
    void wireLayoutIsPinnedAtFixedOffsets() {
        // 往返测试对"编码和解码一起改错"是瞎的：把 volume 和 pitch 两边同时写反，往返依然相等。
        assertEquals(0, SOUND_REGISTRY.getId(PLING.value()),
                "夹具的音效必须是 id 0，否则下面 sound 字段的 1 字节假设不成立");

        CrossPortalSoundPayload payload = sample();
        RegistryFriendlyByteBuf buf = buffer();
        try {
            CrossPortalSoundPayload.STREAM_CODEC.encode(buf, payload);

            assertEquals(PAYLOAD_BYTES, buf.writerIndex(),
                    "线上字节数变了：24（三个 double）+ 1（sound VarInt）+ 1（source）+ 8（两个 float）+ 8（seed）");
            assertEquals(1.5, buf.getDouble(0), "偏移 0 是 x");
            assertEquals(-64.25, buf.getDouble(8), "偏移 8 是 y");
            assertEquals(3.0E7, buf.getDouble(16), "偏移 16 是 z");
            assertEquals(1, buf.getByte(OFFSET_SOUND),
                    "偏移 24 是 sound 的 VarInt：id 0 → 写 id + 1，所以是 1 而不是 0（0 是 direct holder 的哨兵）");
            assertEquals((byte) SoundSource.BLOCKS.ordinal(), buf.getByte(OFFSET_SOURCE), "偏移 25 是 source 的 ordinal");
            assertEquals(1.75F, buf.getFloat(OFFSET_VOLUME), 0.0F, "偏移 26 是 volume");
            assertEquals(0.5F, buf.getFloat(OFFSET_PITCH), 0.0F, "偏移 30 是 pitch");
            assertEquals(123456789L, buf.getLong(OFFSET_SEED), "偏移 34 是定长 long 的 seed");
        } finally {
            buf.release();
        }
    }

    @Test
    void payloadTypeIdIsStable() {
        // 注册 id 是线上契约：改了以后新旧端不报错，只会互相忽略对方的包（静默失联）——
        // 表现为"隔着门挖方块，方块碎了但一声都没有"，日志里一个字都没有。
        assertEquals(ResourceLocation.fromNamespaceAndPath("aeroportal", "cross_portal_sound"),
                CrossPortalSoundPayload.TYPE.id(), "CrossPortalSoundPayload 注册 id");
        assertEquals(CrossPortalSoundPayload.TYPE, sample().type(), "type() 必须返回同一个 Type 实例");
    }

    // ------------------------------------------------- 第二种线上形态：未注册音效

    @Test
    void unregisteredSoundTravelsByNameAsDirectHolder() {
        // 服务端也可能拿到一个没进注册表的 SoundEvent（例如 mod 之间用名字现造的音效）。
        // 那时 holder 是 direct：线上写 VarInt(0) + 名字 + 可选定距，比 id 形态长，但同样能解回来。
        ResourceLocation unregisteredId = ResourceLocation.fromNamespaceAndPath("aeroportal", "not_registered");
        Holder<SoundEvent> direct = Holder.direct(SoundEvent.createVariableRangeEvent(unregisteredId));

        CrossPortalSoundPayload payload = new CrossPortalSoundPayload(
                -1.0, 70.0, 32.0, direct, SoundSource.PLAYERS, 2.0F, 1.25F, 42L);
        CrossPortalSoundPayload decoded = roundTrip(payload);

        assertEquals(Holder.Kind.DIRECT, decoded.sound().kind(), "未注册音效应走 direct 分支");
        assertEquals(unregisteredId, decoded.sound().value().getLocation(), "direct 分支按名字传，名字必须一致");
        assertNotEquals(PAYLOAD_BYTES, encodedSize(payload),
                "direct 形态比 id 形态长（多了名字），字节数相同就说明分支被写错了");
        // 这里不能断言整条记录相等：SoundEvent 没有覆写 equals，而 Holder.Direct 是按值比较的
        // record，于是 direct 形态解码出来是"同名不同对象"，整条记录必然不相等。
        // 已注册音效走 Holder.Reference（解码时从注册表 id 表里取回同一个实例），那条路径才允许
        // 整条记录比较（见 fullRoundTripPreservesEveryField）。此处改为逐字段比较。
        assertEquals(payload.x(), decoded.x());
        assertEquals(payload.y(), decoded.y());
        assertEquals(payload.z(), decoded.z());
        assertEquals(payload.source(), decoded.source());
        assertEquals(payload.volume(), decoded.volume());
        assertEquals(payload.pitch(), decoded.pitch());
        assertEquals(payload.seed(), decoded.seed());
    }

    // ------------------------------------------------- 空注册表是硬错误（不是静默丢音）

    @Test
    void emptyRegistryCannotEncodeReferenceHolders() {
        // 这条用例记录一个真实踩过的坑：本包不能像其它包那样用 RegistryAccess.EMPTY 跑单测。
        // 它同时说明"为什么测试必须自带注册表"，避免后来者把它改成 EMPTY 又白查一轮。
        RegistryFriendlyByteBuf buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), RegistryAccess.EMPTY);
        try {
            assertThrows(IllegalStateException.class,
                    () -> CrossPortalSoundPayload.STREAM_CODEC.encode(buf, sample()),
                    "空注册表下 REFERENCE holder 无法解析 id，必须显式失败而不是写出垃圾字节");
        } finally {
            buf.release();
        }
    }
}
