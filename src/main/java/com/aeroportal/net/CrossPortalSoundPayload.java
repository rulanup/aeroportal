package com.aeroportal.net;

import com.aeroportal.AeroPortals;
import net.minecraft.core.Holder;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;

/**
 * 服务端 → 客户端：把一次"本该在门对侧响起"的声音，补发给源维度的玩家。
 *
 * <h2>为什么需要这条包</h2>
 * <p>原版所有方块音（放置、挖掘敲击、拉杆/按钮/箱子/门/活板门/栅栏门）最终都落到目标维度
 * {@code ServerLevel#playSeededSound}，再经 {@code PlayerList#broadcast} 分发——那一步<b>按维度过滤</b>，
 * 且排除传入的 player。跨门场景里目标维度往往没有别的玩家，于是声音只在"对侧世界"里响，
 * 站在门这一侧的玩家什么都听不到。原版本来靠客户端预测自己播一遍（放置走
 * {@code MultiPlayerGameMode#performUseItemOn} 在客户端真跑一次 place），而跨门链路已经把
 * 客户端预测整个取消了，于是这条"自己播给自己"的退路也没了。
 *
 * <h2>坐标必须是已经映射到源侧的世界坐标</h2>
 * <p>这是本包<b>唯一容易踩的坑</b>：客户端播放用的是 {@code SimpleSoundInstance}，它按
 * "声源位置到监听者（玩家耳朵）的距离"做衰减，一般几十格之外就衰减到听不见。
 * 如果把目标维度的原始坐标原样转发，源侧玩家的耳朵离那组坐标往往有<b>上千格</b>（跨维度坐标
 * 根本没有可比性，下界→主世界还要乘 8），衰减后音量恒为 0——表现为"包发了、服务端日志也对，
 * 但玩家什么都没听见"。所以构造前必须先用 {@code PortalTransform} 把声源位置映射回源维度，
 * 再发本包；本包只负责搬运，不做任何坐标换算。
 *
 * <h2>为什么带 {@code seed}</h2>
 * <p>原版 {@code playSeededSound} 的 seed 决定同一次事件在所有监听者那里得到<b>一致</b>的音高抖动
 * （{@code SoundEvent} 的变体选择、{@code AbstractSoundInstance} 的随机 pitch）。客户端重放时
 * 如果自己随机，同一个声音在不同玩家耳朵里会音高不一；带上服务端的 seed 就与原版监听者听到的
 * 完全一致，也让同一次事件的重复重放可复现。
 *
 * <h2>为什么 {@code sound} 为 null 直接抛异常，而不是回退 {@code SoundEvents.EMPTY}</h2>
 * <p>回退需要构造 {@code Holder}（{@code SoundEvents.EMPTY} 的 holder 依赖注册表绑定），
 * 在网络解码阶段、甚至注册表尚未就绪的时机都会引入额外依赖；而服务端只会在<b>确实有声音</b>时才
 * 构造本包，null 到这里说明是代码缺陷或畸形包，早点炸出来比静默丢音更容易定位。
 *
 * <h2>为什么这条包用 {@link RegistryFriendlyByteBuf}</h2>
 * <p>本仓其它包都是裸 {@code ByteBuf}，但 {@code SoundEvent.STREAM_CODEC} 的类型是
 * {@code StreamCodec<RegistryFriendlyByteBuf, Holder<SoundEvent>>}——它按<b>声音事件注册表 id</b>
 * 编码 holder，必须有注册表访问权，裸 {@code ByteBuf} 上根本调不动。这也是全仓第一条
 * {@code RegistryFriendlyByteBuf} 包，注册时用 {@code registrar.playToClient} 即可，
 * 与其它包的写法没有区别。
 */
public record CrossPortalSoundPayload(double x, double y, double z,
                                      Holder<SoundEvent> sound, SoundSource source,
                                      float volume, float pitch, long seed)
        implements CustomPacketPayload {

    public static final Type<CrossPortalSoundPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath(AeroPortals.MODID, "cross_portal_sound"));

    public static final StreamCodec<RegistryFriendlyByteBuf, CrossPortalSoundPayload> STREAM_CODEC =
            StreamCodec.of(
                    (buf, payload) -> {
                        ByteBufCodecs.DOUBLE.encode(buf, payload.x());
                        ByteBufCodecs.DOUBLE.encode(buf, payload.y());
                        ByteBufCodecs.DOUBLE.encode(buf, payload.z());
                        // 唯一一条按注册表 id 编码的字段：必须走 RegistryFriendlyByteBuf。
                        SoundEvent.STREAM_CODEC.encode(buf, payload.sound());
                        // SoundSource 是纯枚举，没有现成的 StreamCodec；按 ordinal 写一个字节最省。
                        buf.writeByte(payload.source().ordinal());
                        ByteBufCodecs.FLOAT.encode(buf, payload.volume());
                        ByteBufCodecs.FLOAT.encode(buf, payload.pitch());
                        // 1.21.1 的 ByteBufCodecs 只有 VAR_LONG（varint 变长），没有定长 LONG；
                        // 而 seed 是随机 long，变长编码几乎总是 9-10 字节，比定长 8 字节更差，
                        // 所以这里直接写裸 long。
                        buf.writeLong(payload.seed());
                    },
                    buf -> {
                        double x = ByteBufCodecs.DOUBLE.decode(buf);
                        double y = ByteBufCodecs.DOUBLE.decode(buf);
                        double z = ByteBufCodecs.DOUBLE.decode(buf);
                        Holder<SoundEvent> sound = SoundEvent.STREAM_CODEC.decode(buf);
                        SoundSource[] sources = SoundSource.values();
                        int sourceOrd = buf.readUnsignedByte();
                        // 越界回退 MASTER 而不是抛异常：畸形包只该让这一次声音失效，不该断连。
                        SoundSource source = sourceOrd < sources.length ? sources[sourceOrd] : SoundSource.MASTER;
                        float volume = ByteBufCodecs.FLOAT.decode(buf);
                        float pitch = ByteBufCodecs.FLOAT.decode(buf);
                        long seed = buf.readLong();
                        return new CrossPortalSoundPayload(x, y, z, sound, source, volume, pitch, seed);
                    });

    /**
     * 夹取音量/音高，并拦掉空声音。
     *
     * <p>夹取放在构造器而不是解码器：服务端本地构造的对象也走这里，两端语义因此完全一致。
     * 上限取 4 而不是 1：原版允许音量 &gt; 1（用来扩大可听半径），而远超 4 的音量或接近 0 的音高
     * 在混音器里只会得到刺耳的爆音或长时间卡顿，属于"被改包就能炸客户端"的输入。
     *
     * <p>NaN 单独拦：NaN 的比较恒为 false，会直接穿过 {@code Math.max/min}，流到 OpenAL 层
     * 就变成难以定位的静音或爆音。音量 NaN 视为静音（0），音高 NaN 视为原样（1），
     * 两者都是"最不打扰玩家"的取值。
     */
    public CrossPortalSoundPayload {
        if (sound == null) {
            throw new IllegalArgumentException("cross-portal sound payload requires a sound event");
        }
        source = source == null ? SoundSource.MASTER : source;
        volume = clampGain(volume, 0.0F);
        pitch = clampGain(pitch, 1.0F);
    }

    private static float clampGain(float value, float nanFallback) {
        if (Float.isNaN(value)) {
            return nanFallback;
        }
        return Math.max(0.0F, Math.min(4.0F, value));
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
