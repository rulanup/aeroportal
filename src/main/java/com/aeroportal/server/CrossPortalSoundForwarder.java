package com.aeroportal.server;

import com.aeroportal.AeroPortals;
import com.aeroportal.net.CrossPortalSoundPayload;
import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.portal.PortalLinkManager;
import com.aeroportal.portal.PortalTransform;
import com.aeroportal.teleport.PortalChunkWarmer;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.core.Holder;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.PlayLevelSoundEvent;
import net.neoforged.neoforge.network.PacketDistributor;
import org.joml.Vector3d;

/**
 * 把「目标维度里响起的声音」转发给站在源门前的那一小撮玩家。
 *
 * <h2>它修的到底是什么</h2>
 * <p>隔着门挖对面方块、往对面放方块、拉对面的拉杆、开对面的箱子，源侧玩家<b>一声不响</b>。
 * 根因不在我们自己的代码里，而是原版两条服务端播放入口都按<b>维度</b>过滤：
 * <ul>
 *   <li>{@code ServerLevel#playSeededSound(Player, x, y, z, ...)}（:994-1004）最后走
 *       {@code PlayerList#broadcast(..., this.dimension(), ...)}——只发给声音所在维度的玩家，
 *       并且<b>排除传入的那个 player</b>；</li>
 *   <li>{@code ServerLevel#playSeededSound(Player, Entity, ...)}（:1017-1027）是同一个 broadcast、
 *       同一个维度参数。</li>
 * </ul>
 * <p>平时这件事被「客户端预测」掩盖着：{@code MultiPlayerGameMode#performUseItemOn}（:352）在客户端
 * 真跑一遍 {@code BlockItem#place}，所以放置的人自己听得到；{@code continueDestroyBlock}（:223-236）
 * 的敲击音也是客户端自己播的。而跨门链路里这两条客户端预测都已被我们关掉（不关就会双放/挖错方块），
 * 于是源维度<b>连"自己给自己播"的兜底都没了</b>，声音彻底消失。
 *
 * <h2>为什么用事件而不是 Mixin</h2>
 * <p>NeoForge 在两个 {@code playSeededSound} 的第一行就把 {@code PlayLevelSoundEvent.AtPosition}
 * （:988）与 {@code .AtEntity}（:1011）抛到 game bus 上，而且事件里的
 * {@code getSound()/getSource()/getNewVolume()/getNewPitch()} 就是原版接下来要用的最终值。
 * 所以一个普通的 {@code @EventBusSubscriber(bus = Bus.GAME)} 就够，不必去动
 * {@code PlayerList#broadcast}——那是全服最热的路径之一，Mixin 进去的代价远大于收益。
 *
 * <h2>为什么事件里绝不能再调 {@code level.playSound}</h2>
 * <p>{@code playSound}/{@code playSeededSound} 自己就会再抛一次本事件。在处理器里补一句
 * {@code targetLevel.playSound(...)} 会让同一个声音无限递归，最后 StackOverflowError 打崩服务端 tick。
 * 转发<b>只能</b>走 {@link PacketDistributor#sendToPlayer}，把"播"这件事留给客户端。
 * 同理这里也<b>不取消</b>事件：目标维度里本来该听到的玩家照旧要听到，本类只做加法。
 *
 * <h2>匹配规则：只认「有向记录的出口侧」</h2>
 * <p>{@link PortalLink} 是<b>有向</b>记录（{@code A→B}），一扇双向门在存档里是两条共享
 * {@code pairId} 的记录。声音发生在 B 维度时，只有 {@code dimB == 该维度}的那一条是"出口侧"，
 * 它的 {@code a} 才是要映射回去的源门。若改成"两端都匹配"，成对的门会<b>两条记录各转发一次</b>，
 * 玩家听到同一句声音播两遍（双播比静音更难排查）。
 *
 * <p>同维度的门对（{@code dimA == dimB}，冒烟环境与同维度演示门）直接跳过：那种声音原版
 * {@code broadcast} 本来就能送到玩家耳朵里，再转发就是双播。
 *
 * <h2>距离：映射保距，衰减交给客户端</h2>
 * <p>声音坐标经 {@link PortalTransform#mapPosition}（严格刚体变换）映到源维度后，映射点到玩家的
 * 距离恒等于「远端声音到虚拟相机的距离」——也就是玩家隔着门<b>看上去</b>的距离。因此这里只做
 * "要不要发"的粗筛（目标侧离出口门面不超过该声音自身的可听半径、源侧听众离源门面不超过
 * {@link PortalChunkWarmer#ACTIVATION_RANGE}），真正的远近衰减由客户端 {@code SoundEngine} 按
 * 映射后的坐标算，不需要我们再乘一遍音量。
 *
 * <h2>限流</h2>
 * <p>隔门挖掘每 4 tick 一次敲击音、成排拉杆/箱子一次触发多条、再加上生物叫声与爆炸，
 * 一条门对能在一 tick 内产出十几条声音。每玩家每 tick 只放 {@value #MAX_FORWARDS_PER_PLAYER_PER_TICK}
 * 条：正常游玩根本用不满，而一旦某个链路开始刷包，被丢的是"多余的那几条"，
 * 不会把玩家连接的发送队列顶爆。
 *
 * <h2>线程模型</h2>
 * <p>事件只在服务端主线程抛出（{@code playSeededSound} 的调用点全在主线程），因此
 * {@link #FORWARDS} 用普通 {@link HashMap}，不加锁、不用并发容器。若将来把声音转发搬到别的线程，
 * 必须先把这张表换成带同步的结构。
 *
 * <p><b>接线</b>：本类靠 {@code @EventBusSubscriber} 自动注册，无需在 {@link AeroPortals} 里手写
 * {@code register}；但 {@link #reset()} 需要由 {@code AeroPortals#onServerStopping} 调用，
 * 否则集成服务器重开世界时会带着上一局 tick 计数继续限流。
 */
@EventBusSubscriber(modid = AeroPortals.MODID, bus = EventBusSubscriber.Bus.GAME)
public final class CrossPortalSoundForwarder {

    /**
     * 每玩家每 tick 最多转发条数。
     *
     * <p>8 是"正常够用、异常能兜住"的折中：一次隔门放置 + 一次敲击 + 一次交互通常只有 1~3 条；
     * 而刷屏场景（连续挖掘、成排容器、爆炸）动辄几十条，全放出去等于给每个门口玩家灌包。
     */
    private static final int MAX_FORWARDS_PER_PLAYER_PER_TICK = 8;

    /**
     * 限流表的软上限：超过它才做一次过期清理。
     *
     * <p>清理是"惰性"的（只在新建 tick 窗口时触发），因为绝大多数 tick 里这张表只会有
     * 在线玩家数那么多条；每 tick 全表扫一遍纯属浪费。上限取 256：任何真实服务器在线人数都远小于它，
     * 一旦越过就说明表里积压了离线玩家的旧窗口。
     */
    private static final int THROTTLE_SOFT_LIMIT = 256;

    /**
     * 源侧听众半径（格）：玩家离源门面多近才值得收转发包。
     *
     * <p>刻意复用 {@link PortalChunkWarmer#ACTIVATION_RANGE}（24）：那个数决定"玩家走到门口时对侧
     * 区块开始预热"，也就是<b>他能透过门看见对面</b>的人口范围。听得见与看得见用同一把尺子，
     * 才不会出现"看得见门里的人在挖，却听不到"的割裂。
     */
    private static final double LISTENER_RANGE = PortalChunkWarmer.ACTIVATION_RANGE;

    /**
     * 每玩家在当前 tick 的转发窗口。
     *
     * <p>{@code tick} 变了就说明是上一 tick 的旧窗口，直接作废重建，不需要显式"每 tick 清零"的钩子。
     * 用不可变 record 而不是可变 {@code long[]}：这张表是纯计数，替换比就地改字段更难写错。
     */
    private record Window(long tick, int count) {
    }

    /** 玩家 UUID → 当前 tick 的转发窗口。仅服务端主线程访问。 */
    private static final Map<UUID, Window> FORWARDS = new HashMap<>();

    private CrossPortalSoundForwarder() {
    }

    /**
     * 位置音：方块敲击/破坏/放置、拉杆、按钮、爆炸、唱片机……（{@code ServerLevel#playSeededSound} :988）。
     *
     * <p>用 {@link EventPriority#LOWEST}：排在所有别的监听器之后，读到的是别的模组改过的
     * <b>最终</b>音量/音高（原版在事件返回后才读 {@code getNewVolume()}），转发出去才不会与
     * 目标维度里实际播放的声音对不上。本类不取消事件、也不改事件字段，排最后不影响任何人。
     */
    @SubscribeEvent(priority = EventPriority.LOWEST)
    public static void onSoundAtPosition(PlayLevelSoundEvent.AtPosition event) {
        if (event == null) {
            return;
        }
        Vec3 position = event.getPosition();
        if (position == null) {
            return;
        }
        forward(event, position.x, position.y, position.z);
    }

    /**
     * 实体音：生物叫声、脚步、受伤、装备音……（{@code ServerLevel#playSeededSound} :1011）。
     *
     * <p>这里只取实体的坐标、<b>不转发实体 id</b>：目标维度的实体在客户端根本不存在
     * （远端只有一份方块状态快照，没有实体表），发 {@code ClientboundSoundEntityPacket} 那样的包
     * 只会让客户端找不到实体而静默丢弃。按坐标发位置音是唯一能落地的方式。
     */
    @SubscribeEvent(priority = EventPriority.LOWEST)
    public static void onSoundAtEntity(PlayLevelSoundEvent.AtEntity event) {
        if (event == null) {
            return;
        }
        Entity entity = event.getEntity();
        if (entity == null) {
            return;
        }
        forward(event, entity.getX(), entity.getY(), entity.getZ());
    }

    /**
     * 服务端停止/集成服务器重开时清表。
     *
     * <p>表里只有"本 tick 已转发几条"，没有任何跨 tick 语义；不清的话，重开世界后
     * {@code getTickCount()} 会从 0 重新数，残留的旧窗口可能把新一局的头几条声音误判成超限。
     */
    public static void reset() {
        FORWARDS.clear();
    }

    /**
     * 两个事件共用的唯一实现：定位"声音发生在哪些门的出口侧"，逐门映射并发包。
     *
     * <p>整体包一层 {@code try/catch(RuntimeException)}：这是挂在服务端 tick 里的热路径，
     * 一条坏存档门或一次 {@code resolve} 抛错都不该让整 tick 崩掉。异常只落 debug——
     * 正常游玩里这条路径非常频繁，warn 会刷满日志。
     */
    private static void forward(PlayLevelSoundEvent event, double x, double y, double z) {
        try {
            // 被别的监听器取消的声音，原版在 :989 / :1012 会直接 return，目标维度里根本不会响；
            // 我们照发就是"幻听"。事件分发不会因取消而停止，必须自己判。
            if (event.isCanceled()) {
                return;
            }
            if (!(event.getLevel() instanceof ServerLevel targetLevel)) {
                return;
            }
            Holder<SoundEvent> sound = event.getSound();
            SoundSource source = event.getSource();
            if (sound == null || sound.value() == null || source == null) {
                return;
            }
            float volume = event.getNewVolume();
            float pitch = event.getNewPitch();
            // 音量为 0 的声音原版会照发包（getRange 兜底 16 格），但客户端放出来是静音；
            // 转发它只是白占限流额度，直接丢。
            if (!Float.isFinite(volume) || !(volume > 0.0F) || !Float.isFinite(pitch)) {
                return;
            }
            PortalLinkManager links = AeroPortals.links();
            if (links == null) {
                return;
            }
            Vector3d soundPos = new Vector3d(x, y, z);
            if (!isFinite(soundPos)) {
                return;
            }
            ResourceKey<Level> dstDim = targetLevel.dimension();
            // 声音自身的可听半径：原版就是拿它决定"这个包该发给谁"（:1001 / :1024）。
            // 反过来用它做"声音离出口门面够不够近"的粗筛，语义正好对称。
            float audibleRadius = sound.value().getRange(volume);
            for (PortalLink link : links.all()) {
                if (link == null || link.a() == null || link.b() == null
                        || link.dimA() == null || link.dimB() == null) {
                    continue;
                }
                // 只认出口侧：见类注释「匹配规则」。两端都匹配会让成对的门双播。
                if (!dstDim.equals(link.dimB())) {
                    continue;
                }
                ResourceKey<Level> srcDim = link.dimA();
                // 同维度**不能整段跳过**。原版 broadcast 会把传入的 player 当 except 排除
                // （ServerLevel#playSeededSound → PlayerList#broadcast），而隔门交互的方块音
                // （拉杆/门/活板门/栅栏门/按钮按下）传的 player 就是操作者本人——
                // 再加上 MinecraftUseItemMixin 在 HEAD 取消了客户端预测，
                // 操作者在「原版送达」与「客户端预测」两条路上同时被排除，必然静音。
                //
                // 所以改成**逐听众**判定：由 forwardThrough 里的距离守卫决定「原版是否已经发给他」，
                // 保证任意听众恰好被其中一条路径送达（划分，不是叠加）。
                boolean sameDimension = srcDim.equals(dstDim);
                try {
                    forwardThrough(links, link, srcDim, targetLevel, soundPos, audibleRadius,
                            sound, source, volume, pitch, sameDimension);
                } catch (RuntimeException broken) {
                    // 单条门的几何解析失败（子层级姿态缺失/坏存档）只跳过这一条：
                    // 一条坏记录不该让同维度其它门的声音一起消失。
                    AeroPortals.LOGGER.debug("{} cross-portal sound skipped link {}: {}",
                            AeroPortals.MODID, link.id(), broken.toString());
                }
            }
        } catch (RuntimeException failure) {
            AeroPortals.LOGGER.debug("{} cross-portal sound forward skipped at ({}, {}, {}): {}",
                    AeroPortals.MODID, x, y, z, failure.toString());
        }
    }

    /**
     * 单条门的转发：粗筛 → 刚体映射 → 逐听众限流发包。
     *
     * <p>几何每 tick 现算而不缓存：Sable 子层级的门会跟着载具动，缓存一 tick 就会让声音从上一帧的
     * 门位置发出来；而世界坐标的门 {@code resolve} 只是套一个恒等姿态，几乎没有开销。
     */
    private static void forwardThrough(PortalLinkManager links, PortalLink link, ResourceKey<Level> srcDim,
                                       ServerLevel targetLevel, Vector3d soundPos, float audibleRadius,
                                       Holder<SoundEvent> sound, SoundSource source, float volume, float pitch,
                                       boolean sameDimension) {
        MinecraftServer server = targetLevel.getServer();
        if (server == null) {
            return;
        }
        ServerLevel srcLevel = server.getLevel(srcDim);
        if (srcLevel == null) {
            return;
        }
        // 先看有没有听众再解析几何：绝大多数声音发生在没人守着的门口，这一步省掉全部几何计算。
        List<ServerPlayer> listeners = srcLevel.players();
        if (listeners.isEmpty()) {
            return;
        }
        PortalGeometry dstGate = link.b().resolve(links.frameProvider());
        PortalGeometry srcGate = link.a().resolve(links.frameProvider());
        // 出口侧粗筛：声音离出口门面比它自己的可听半径还远时，站在出口门前的人也听不到，
        // 透过门更听不到。用门面中心而不是 origin 角点——门高 3 格时 origin 在脚下，
        // 以它画圆会把"贴着门顶响的声音"整片漏掉（与 PortalTargeting.Gate#center 同一口径）。
        if (!withinRange(gateCenter(dstGate), soundPos, audibleRadius)) {
            return;
        }
        Vector3d mapped = PortalTransform.mapPosition(dstGate, srcGate, soundPos);
        if (!isFinite(mapped)) {
            return;
        }
        Vector3d srcCenter = gateCenter(srcGate);
        long nowTick = server.getTickCount();
        for (ServerPlayer listener : listeners) {
            // 冗余但便宜的二次确认：ServerLevel#players 只含该维度的玩家，这里再比一次维度，
            // 是为了让"听众必须真的在源维度"成为本方法自己的前提，而不是依赖上游不变量。
            if (!listener.level().dimension().equals(srcDim)) {
                continue;
            }
            if (!withinRange(srcCenter, eyePosition(listener), LISTENER_RANGE)) {
                continue;
            }
            // 同维度时，原版 broadcast 已经把这条声音发给了「除 except 之外、且距离够近」的听众。
            // 这里按同一把尺子（可听半径 audibleRadius，就是 PlayerList#broadcast 用的 getRange(volume)）
            // 把人减掉，保证任意听众恰好被一条路径送达：
            //   · 拉杆/门/活板门/栅栏门（except = 操作者本人）：操作者不在原版集合 → 由我们发，恰好 1 声；
            //   · 箱子（except = null）且距离 < 半径：原版已发 → 我们跳过，恰好 1 声；
            //   · 门口其他玩家：同上，二选一。
            // 跨维度（sameDimension == false）时原版一个都发不到，这个守卫不生效。
            if (sameDimension
                    && listener.getEyePosition().distanceToSqr(soundPos.x, soundPos.y, soundPos.z)
                    < (double) audibleRadius * audibleRadius) {
                continue;
            }
            // 协商判定必须排在领取限流额度**之前**：额度是 8 条/玩家/tick 的稀缺资源，
            // 让一个根本收不到包的连接先吃掉一格，会把真正能听的人挤掉。
            //
            // 另外这条判据还防一个更严重的问题：没装本模组的玩家没有这条通道，
            // {@code ServerGamePacketListenerImpl#send} 首行 {@code NetworkRegistry.checkPacket}
            // 会抛 {@code UnsupportedOperationException}；异常一旦冒到外层 catch，
            // 就会**中断整扇门的听众循环**——门口站一个没装模组的人，其他人也一起听不到。
            if (listener.connection == null
                    || !listener.connection.hasChannel(CrossPortalSoundPayload.TYPE)) {
                continue;
            }
            if (!takeForwardSlot(listener, nowTick)) {
                continue;
            }
            try {
                // 种子按玩家各取一次：它只影响客户端音高抖动（SoundInstance 的随机偏移），
                // 与位置/音量无关，取谁的随机数都不改变听感。
                PacketDistributor.sendToPlayer(listener, new CrossPortalSoundPayload(
                        mapped.x, mapped.y, mapped.z, sound, source, volume, pitch,
                        listener.level().getRandom().nextLong()));
            } catch (RuntimeException ignored) {
                // 单个玩家发不出去（正在断线、连接已关）不该影响同一扇门的其他听众。
            }
        }
    }

    /**
     * 领取一个转发额度；本 tick 已满 {@value #MAX_FORWARDS_PER_PLAYER_PER_TICK} 条时返回 {@code false}。
     *
     * <p>过期清理放在"新建 tick 窗口"这一步而不是每 tick 扫表：窗口是按 tick 自然淘汰的，
     * 只有表规模越过 {@link #THROTTLE_SOFT_LIMIT}（说明积压了离线玩家的旧窗口）才真正清一遍。
     */
    private static boolean takeForwardSlot(ServerPlayer player, long nowTick) {
        UUID id = player.getUUID();
        Window window = FORWARDS.get(id);
        if (window == null || window.tick() != nowTick) {
            if (FORWARDS.size() > THROTTLE_SOFT_LIMIT) {
                FORWARDS.entrySet().removeIf(entry -> entry.getValue().tick() != nowTick);
            }
            FORWARDS.put(id, new Window(nowTick, 1));
            return true;
        }
        if (window.count() >= MAX_FORWARDS_PER_PLAYER_PER_TICK) {
            return false;
        }
        FORWARDS.put(id, new Window(nowTick, window.count() + 1));
        return true;
    }

    /** 门面中心：与 {@code PortalTargeting.Gate#center()} 同一口径（origin 是门框下沿角点，不是中心）。 */
    private static Vector3d gateCenter(PortalGeometry gate) {
        return new Vector3d(gate.origin())
                .fma(gate.width() * 0.5, gate.axisW())
                .fma(gate.height() * 0.5, gate.axisH());
    }

    /** 用平方距离比较：这条路径每 tick 走很多次，开方没必要。 */
    private static boolean withinRange(Vector3d center, Vector3d point, double range) {
        return center.distanceSquared(point) <= range * range;
    }

    /** 耳朵的位置才是"听得到"的判据：脚位在门下方时会被门高放大距离。 */
    private static Vector3d eyePosition(ServerPlayer player) {
        Vec3 eye = player.getEyePosition();
        return new Vector3d(eye.x, eye.y, eye.z);
    }

    private static boolean isFinite(Vector3d vector) {
        return Double.isFinite(vector.x) && Double.isFinite(vector.y) && Double.isFinite(vector.z);
    }
}
