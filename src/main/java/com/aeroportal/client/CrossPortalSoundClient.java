package com.aeroportal.client;

import com.aeroportal.AeroPortals;
import com.aeroportal.net.CrossPortalSoundPayload;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.RandomSource;

/**
 * 跨门音效包的客户端落点。
 *
 * <h2>为什么需要这一层</h2>
 * <p>隔门操作的全部执行都发生在<b>目标维度</b>的 {@code ServerLevel} 上，而原版的
 * {@code ServerLevel#playSeededSound} 最终走 {@code PlayerList#broadcast(..., this.dimension(), ...)}，
 * 收件人必须同时满足「与声音同维度」且「不是传入的那个 player」。于是：
 * <ul>
 *   <li>跨维度时，站在源维度的操作者<b>永远</b>收不到目标维度的音效包；</li>
 *   <li>同维度时，原版把操作者本人当 {@code except} 排除，本来靠<b>客户端预测</b>自己播——
 *       而我们在 {@code MinecraftUseItemMixin} 的 HEAD 取消了 {@code startUseItem}，
 *       预测整段不执行，于是操作者一声都听不到。</li>
 * </ul>
 * <p>服务端 {@link com.aeroportal.server.CrossPortalSoundForwarder} 监听
 * {@code PlayLevelSoundEvent} 把目标维度的每一次音效映射回源侧坐标后用
 * {@link CrossPortalSoundPayload} 定向发过来，这里负责真正落音。
 *
 * <h2>为什么用 {@link SimpleSoundInstance} 而不是 {@code level.playLocalSound}</h2>
 * <p>{@code ClientLevel#playLocalSound} 内部自造随机种子，会把包里带的 {@code seed} 丢掉；
 * 多个监听者听到的音高就会不一致。直接用 {@code SimpleSoundInstance} 的 8 参构造器
 * （形参是 {@code SoundEvent}，所以要 {@code .value()} 拆掉 {@code Holder}）配
 * {@code RandomSource.create(seed)}，才能兑现包里那个种子。
 *
 * <h2>为什么坐标不在这里换算</h2>
 * <p>包里的 {@code x/y/z} 在服务端就已经用 {@code PortalTransform#mapPosition} 映射回源侧了。
 * 客户端只负责按当前维度坐标播放——原样拿目标维度坐标去播会被 {@code SimpleSoundInstance}
 * 的距离衰减按几千格算成 0 音量，等于没发。
 */
public final class CrossPortalSoundClient {

    // 客户端落音失败的累计次数与最近原因，供调试行/实机排查读取。
    private static int failures;
    private static String lastFailureReason = "";

    private CrossPortalSoundClient() {
    }

    /** 已被丢弃的跨门音效条数（累计）。恒为 0 说明客户端侧没有异常路径。 */
    public static int failures() {
        return failures;
    }

    /** 收到服务端转发的跨门音效。只做播放，绝不回发任何包。 */
    public static void play(CrossPortalSoundPayload payload) {
        if (payload == null || payload.sound() == null) {
            return;
        }
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft == null || minecraft.level == null || minecraft.getSoundManager() == null) {
            return;
        }
        try {
            minecraft.getSoundManager().play(new SimpleSoundInstance(
                    payload.sound().value(),
                    payload.source() == null ? SoundSource.MASTER : payload.source(),
                    payload.volume(),
                    payload.pitch(),
                    RandomSource.create(payload.seed()),
                    payload.x(),
                    payload.y(),
                    payload.z()));
        } catch (RuntimeException broken) {
            // 一条音效播不出来绝不该把客户端 tick 带走（音效注册表在极端 mod 组合下可能缺项）。
            //
            // 但**不能完全静默**：本模组这一轮修的正是「隔门操作没有声音」，若这条路径吞掉异常
            // 而不留痕迹，实机上「还是没声音」就无法与「包没到」「服务端没转发」区分开。
            // 计数 + 只在原因变化时打一条，避免每帧刷屏。
            failures++;
            String reason = broken.getClass().getSimpleName();
            if (!reason.equals(lastFailureReason)) {
                lastFailureReason = reason;
                AeroPortals.LOGGER.info(
                        "{} cross-portal sound dropped on client: {} (total {}) sound={} pos=({}, {}, {})",
                        AeroPortals.MODID, broken.toString(), failures,
                        payload.sound().value().getLocation(), payload.x(), payload.y(), payload.z());
            }
        }
    }
}
