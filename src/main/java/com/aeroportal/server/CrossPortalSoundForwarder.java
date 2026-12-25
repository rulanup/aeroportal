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
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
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
 * <h2>第二条通道：{@code levelEvent} 根本不经过 {@code playSeededSound}</h2>
 * <p>骨粉（{@code BoneMealItem:43}）、蜜脾（{@code HoneycombItem:92}）、锹灭火（{@code ShovelItem:54}）
 * 这几类方块音一个 {@link SoundEvent} 都没往服务端播放入口递过：它们只调
 * {@code Level#levelEvent(player, type, pos, data)}，真正的 SoundEvent 是<b>客户端</b>在
 * {@code LevelRenderer#levelEvent}（:2741 / :3073 / :3259）里按 type 自己挑的。
 * 服务端这一侧从头到尾没有 {@link SoundEvent} 对象，{@link PlayLevelSoundEvent} 因此
 * <b>永远不会被抛出</b>，本类的两个订阅方法对它们完全无效。
 *
 * <p>而 {@code ServerLevel#levelEvent}（:8684）自己也按维度过滤：
 * {@code PlayerList#broadcast(player, x, y, z, 64.0, this.dimension(), ...)}——只发给目标维度的玩家，
 * 并且排除传入的那个 player（蜜脾传的正是操作者本人）。于是跨维度时<b>谁都听不到</b>，
 * 同维度时操作者本人也听不到。
 *
 * <p>既然没有事件可挂，就只能由「刚刚替他执行了这次交互」的那一处显式补发：
 * {@link #forwardLevelEvent} 把已知的 type 白名单映射回对应的 {@link SoundEvent}，再走与事件通道
 * <b>完全相同</b>的路由（{@link #forwardAt}）——路由规则只能有一份，两份迟早会走偏。
 *
 * <h2>匹配规则：只认「有向记录的出口侧」</h2>
 * <p>{@link PortalLink} 是<b>有向</b>记录（{@code A→B}），一扇双向门在存档里是两条共享
 * {@code pairId} 的记录。声音发生在 B 维度时，只有 {@code dimB == 该维度}的那一条是"出口侧"，
 * 它的 {@code a} 才是要映射回去的源门。若改成"两端都匹配"，成对的门会<b>两条记录各转发一次</b>，
 * 玩家听到同一句声音播两遍（双播比静音更难排查）。
 *
 * <p>同维度的门对（{@code dimA == dimB}，冒烟环境与同维度演示门）不能整段跳过：那种情况下
 * {@code broadcast} 的"排除操作者"会把操作者本人漏掉，必须由本类按听众逐个补位。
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
 * <p>事件只在服务端主线程抛出（{@code playSeededSound} 的调用点全在主线程），
 * {@link #forwardLevelEvent} 也由服务端包处理链路（已 enqueue 到主线程）调用。因此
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
     * {@code levelEvent} 的 type：锹灭火（{@code ShovelItem:54} 传 {@code (null, 1009, pos, 0)}）。
     *
     * <p>取值与 {@code LevelRenderer#levelEvent}（:2741）的分支一一对应，见 {@link #cueFor}。
     */
    private static final int LEVEL_EVENT_EXTINGUISH = 1009;

    /**
     * {@code levelEvent} 的 type：骨粉（{@code BoneMealItem:43/53} 传 {@code (1505, pos, 15)}，
     * 走 {@code LevelAccessor#levelEvent(int, BlockPos, int)} 这个默认方法，player 为 {@code null}）。
     */
    private static final int LEVEL_EVENT_BONE_MEAL = 1505;

    /**
     * {@code levelEvent} 的 type：蜜脾上蜡（{@code HoneycombItem:92} 传 {@code (player, 3003, pos, 0)}）。
     *
     * <p>它是三条里<b>唯一</b>会把操作者当 {@code except} 传给 {@code broadcast} 的，
     * 因此同维度时操作者本人必须由本类补发，见 {@link #forwardThrough} 的划分守卫。
     */
    private static final int LEVEL_EVENT_WAX_ON = 3003;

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

    /** 异常限频日志时间戳：保留降级行为但不静默吞错、不刷爆日志。 */
    private static volatile long lastForwardWarnMs;

    /**
     * 一次 {@code levelEvent} 折算出来的声音参数：路由需要的四个量 + "原版排除了谁"。
     *
     * <p>刻意压成一个 record 而不是在 {@link #forwardLevelEvent} 里写一长串 {@code switch}：
     * 白名单与参数是<b>数据</b>，路由是<b>逻辑</b>，混在一起以后加一条 type 就要动一遍路由代码。
     *
     * @param sound               客户端在 {@code LevelRenderer#levelEvent} 里会播的那个 SoundEvent
     * @param source              {@code SoundSource}，这三条原版全是 {@code BLOCKS}
     * @param volume              原版客户端写死的音量
     * @param pitch               原版客户端写死的音高；1009 原版是随机抖动，这里取分布中心（见 {@link #cueFor}）
     * @param vanillaExcludedActor 原版 {@code broadcast} 是否把操作者当 {@code except} 排除了
     */
    private record Cue(SoundEvent sound, SoundSource source, float volume, float pitch,
                       boolean vanillaExcludedActor) {
    }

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
     * 显式补发一次 {@code levelEvent} 对应的声音——供 {@code CrossPortalInteractionService}
     * 在 {@code useOnBlock(...)} 返回 {@code consumesAction()} 之后调用。
     *
     * <p>这是本类的<b>第二条通道</b>：{@code levelEvent} 不经过 {@code playSeededSound}，
     * {@link PlayLevelSoundEvent} 不会被抛出（理由见类注释）。因此"该不该响"这件事只能由
     * 调用方告诉我们——它刚刚亲手执行了这次交互，知道 {@code consumesAction()} 为真。
     *
     * <h2>覆盖的 type（白名单，其余一律不发）</h2>
     * <table>
     *   <tr><th>type</th><th>来源</th><th>SoundEvent</th><th>音量/音高</th></tr>
     *   <tr><td>1505</td><td>骨粉 {@code BoneMealItem}</td><td>{@code BONE_MEAL_USE}</td><td>1.0 / 1.0</td></tr>
     *   <tr><td>3003</td><td>蜜脾上蜡 {@code HoneycombItem}</td><td>{@code HONEYCOMB_WAX_ON}</td><td>1.0 / 1.0</td></tr>
     *   <tr><td>1009 data=0</td><td>锹灭火 {@code ShovelItem}</td><td>{@code FIRE_EXTINGUISH}</td><td>0.5 / 2.6</td></tr>
     *   <tr><td>1009 data=1</td><td>同一分支的另一种熄灭</td><td>{@code GENERIC_EXTINGUISH_FIRE}</td><td>0.7 / 1.6</td></tr>
     * </table>
     *
     * <h2>不覆盖的 type（刻意留空，不猜）</h2>
     * <ul>
     *   <li><b>3004 / 3005</b>（斧刮蜡/去皮）：{@code LevelRenderer:3263-3267} 只生成
     *       {@code WAX_OFF}/{@code SCRAPE} 粒子，<b>没有任何 SoundEvent</b>——斧头那声
     *       {@code AXE_STRIP}/{@code AXE_SCRAPE} 是 {@code AxeItem} 自己 {@code level.playSound} 播的，
     *       早已被事件通道抓到，这里再补就是双播；</li>
     *   <li>其余全部 type（活塞、药水、唱片机、传送门、凋灵生成、刷怪笼……）：与跨门交互无关，
     *       猜一个 SoundEvent 出来只会得到"音效对了但语义错了"的幻听。找不到对应 SoundEvent 的
     *       type 直接 {@code return}。</li>
     * </ul>
     *
     * @param targetLevel <b>声音所在</b>的维度（远端，不是玩家所在的源维度）。必须是它：
     *                    出口侧匹配靠 {@code link.dimB() == targetLevel.dimension()}，
     *                    传源维度会把方向搞反，包会发给站在对侧的人。
     * @param actor       刚做完这次交互的玩家；只用来判定"原版把谁排除了"（见 {@link Cue}）
     * @param type        {@code levelEvent} 的 type
     * @param pos         {@code levelEvent} 的方块坐标，<b>已在 targetLevel 的坐标系里</b>
     * @param data        {@code levelEvent} 的 data，仅 1009 用它区分两种熄灭
     */
    public static void forwardLevelEvent(ServerLevel targetLevel, ServerPlayer actor, int type, BlockPos pos,
                                         int data) {
        try {
            if (targetLevel == null || actor == null || pos == null) {
                return;
            }
            Cue cue = cueFor(type, data);
            if (cue == null) {
                return;
            }
            // wrapAsHolder 对已注册的 SoundEvent 返回真正的 Holder.Reference（MappedRegistry 按 value
            // 反查），所以跨网编码走的是"注册表 id"这条与事件通道完全相同的路径；
            // 手写 Holder.direct 会让 STREAM_CODEC 走内联分支，白白多几十字节且客户端要重新解析。
            Holder<SoundEvent> sound = BuiltInRegistries.SOUND_EVENT.wrapAsHolder(cue.sound());
            // 方块中心：原版客户端是 playLocalSound(BlockPos, ...)，0.5 的偏置由那一层加。
            // 直接用方块角点会让声音从方块的一角发出来，贴脸时左右声道会明显偏。
            Vector3d soundPos = new Vector3d(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
            forwardAt(targetLevel, soundPos, sound, cue.source(), cue.volume(), cue.pitch(),
                    cue.vanillaExcludedActor() ? actor.getUUID() : null);
        } catch (RuntimeException failure) {
            warnForwardThrottled("cross-portal level event " + type + " failed at " + pos, failure);
        }
    }

    /**
     * 同上，但由本类自己猜「声音发生在哪个维度」。
     *
     * <p><b>只有在"源维度只通向唯一一个目标维度"时才能猜对</b>：候选集是
     * {@code dimA == actor 所在维度} 的那些出口侧记录，它们的 {@code dimB} 若出现第二个取值就说明
     * 这位玩家脚下同时有通往多个维度的门（主世界同时开了下界门与末地门），此时无法判断这一下
     * 骨粉撒在哪个维度——<b>宁可不发，也不发错维度</b>（发错的表现是"隔壁那扇门里也响了一声"，
     * 比静音更难归因）。
     *
     * <p>所以调用方只要手上已经有目标 {@link ServerLevel}（{@code CrossPortalInteractionService#execute}
     * 里的 {@code resolved.level()} 就是），<b>请优先用带 level 的那个重载</b>：它零歧义、也不多花
     * 一次链接表遍历。这个重载只为"手上只有玩家"的调用点留一条退路。
     */
    public static void forwardLevelEvent(ServerPlayer actor, int type, BlockPos pos, int data) {
        ServerLevel targetLevel;
        try {
            targetLevel = resolveTargetLevel(actor);
        } catch (RuntimeException broken) {
            AeroPortals.LOGGER.debug("{} cross-portal level event {} dropped: target level unresolved: {}",
                    AeroPortals.MODID, type, broken.toString());
            return;
        }
        if (targetLevel == null) {
            AeroPortals.LOGGER.debug("{} cross-portal level event {} dropped: target dimension not resolvable",
                    AeroPortals.MODID, type);
            return;
        }
        forwardLevelEvent(targetLevel, actor, type, pos, data);
    }

    /**
     * 猜「这位玩家隔着的门通向哪个维度」，猜不出来返回 {@code null}。
     *
     * <p>判据只有一条：候选目标维度必须<b>唯一</b>。返回 {@code null} 的两种情形（没有门 / 多目标维度）
     * 调用方一律按"不发"处理——见 {@link #forwardLevelEvent(ServerPlayer, int, BlockPos, int)}。
     */
    private static ServerLevel resolveTargetLevel(ServerPlayer actor) {
        if (actor == null || actor.server == null) {
            return null;
        }
        PortalLinkManager links = AeroPortals.links();
        if (links == null) {
            return null;
        }
        ResourceKey<Level> srcDim = actor.level().dimension();
        ResourceKey<Level> only = null;
        for (PortalLink link : links.all()) {
            if (link == null || link.dimA() == null || link.dimB() == null) {
                continue;
            }
            // 只认出口侧：actor 站在 A 维度，声音才可能发生在 B 维度。
            if (!srcDim.equals(link.dimA())) {
                continue;
            }
            if (only == null) {
                only = link.dimB();
            } else if (!only.equals(link.dimB())) {
                return null;
            }
        }
        return only == null ? null : actor.server.getLevel(only);
    }

    /**
     * 把 {@code levelEvent} 的 {@code (type, data)} 折算成 {@link Cue}；白名单外返回 {@code null}。
     *
     * <p>每条数值都抄自 {@code LevelRenderer#levelEvent} 的客户端分支（:2741-2762 / :3073-3076 /
     * :3259-3262），不是估的：
     * <ul>
     *   <li>1505 → {@code BONE_MEAL_USE}, BLOCKS, 1.0, 1.0（:3075，与 data 无关）；</li>
     *   <li>3003 → {@code HONEYCOMB_WAX_ON}, BLOCKS, 1.0, 1.0（:3261）；</li>
     *   <li>1009 → data 0: {@code FIRE_EXTINGUISH}, BLOCKS, 0.5,
     *       {@code 2.6 + (rand-rand)*0.8}（:2746-2751）；data 1: {@code GENERIC_EXTINGUISH_FIRE},
     *       BLOCKS, 0.7, {@code 1.6 + (rand-rand)*0.4}（:2756-2761）；其它 data 什么都不播。</li>
     * </ul>
     *
     * <p>1009 的音高原版是<b>每个听众各摇一次</b>的随机抖动，我们转发时只能给一个定值，
     * 取分布的<b>中心</b>（2.6 / 1.6，即 {@code rand-rand} 期望为 0）而不是区间端点：
     * 端点上每次熄灭听起来都会偏尖或偏闷，中心值是唯一"不引入系统性偏差"的选择。
     * 客户端仍会按 payload 里的 seed 加自己的音高抖动，所以同一次熄灭在不同玩家耳朵里依旧有差异。
     */
    private static Cue cueFor(int type, int data) {
        return switch (type) {
            // 骨粉：BoneMealItem 走的是 LevelAccessor 的 3 参默认方法，player 传 null，
            // 因此原版 broadcast 没有 except —— 同维度时操作者本人也能收到，不需要我们补。
            case LEVEL_EVENT_BONE_MEAL -> new Cue(SoundEvents.BONE_MEAL_USE, SoundSource.BLOCKS, 1.0F, 1.0F,
                    false);
            // 蜜脾：唯一传了 player 的一条，同维度时操作者被排除，必须由我们补那一声。
            case LEVEL_EVENT_WAX_ON -> new Cue(SoundEvents.HONEYCOMB_WAX_ON, SoundSource.BLOCKS, 1.0F, 1.0F,
                    true);
            case LEVEL_EVENT_EXTINGUISH -> switch (data) {
                case 0 -> new Cue(SoundEvents.FIRE_EXTINGUISH, SoundSource.BLOCKS, 0.5F, 2.6F, false);
                case 1 -> new Cue(SoundEvents.GENERIC_EXTINGUISH_FIRE, SoundSource.BLOCKS, 0.7F, 1.6F, false);
                // 其它 data 客户端不播任何声音（LevelRenderer:2741-2762 只有 0/1 两个分支）。
                default -> null;
            };
            // 3004/3005 是纯粒子；其余 type 与跨门交互无关。见方法注释与公开入口的「不覆盖」表。
            default -> null;
        };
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
     * 事件通道的入口：只做"事件是否还算数"的判定，其余全部交给 {@link #forwardAt}。
     *
     * <p>整体包一层 {@code try/catch(RuntimeException)}：这是挂在服务端 tick 里的热路径，
     * 一条坏存档门或一次 {@code resolve} 抛错都不该让整 tick 崩掉。异常只落 debug——
     * 正常游玩里这条路径非常频繁，warn 会刷满日志。
     */
    private static void forward(PlayLevelSoundEvent event, double x, double y, double z) {
        try {
            // 零门时没有任何出口侧可匹配：全服每次声音事件直接 O(1) 早退，连 Vector3d 都不分配。
            PortalLinkManager links = AeroPortals.links();
            if (links == null || links.isEmpty()) {
                return;
            }
            // 被别的监听器取消的声音，原版在 :989 / :1012 会直接 return，目标维度里根本不会响；
            // 我们照发就是"幻听"。事件分发不会因取消而停止，必须自己判。
            if (event.isCanceled()) {
                return;
            }
            if (!(event.getLevel() instanceof ServerLevel targetLevel)) {
                return;
            }
            // 事件里拿不到"原版 broadcast 把谁当 except 排除了"（PlayLevelSoundEvent 没有这个字段），
            // 所以这条通道一律按"原版已经送达"处理；只有显式 levelEvent 通道知道是谁被排除。
            forwardAt(targetLevel, new Vector3d(x, y, z), event.getSound(), event.getSource(),
                    event.getNewVolume(), event.getNewPitch(), null);
        } catch (RuntimeException failure) {
            warnForwardThrottled("cross-portal sound forward failed", failure);
        }
    }

    private static void warnForwardThrottled(String message, RuntimeException failure) {
        long now = System.currentTimeMillis();
        if (now - lastForwardWarnMs >= 10_000L || now < lastForwardWarnMs) {
            lastForwardWarnMs = now;
            AeroPortals.LOGGER.warn("{} ({})", message, failure.toString(), failure);
        }
    }

    /**
     * 两条通道（声音事件 / 显式 {@code levelEvent} 补发）共用的唯一路由。
     *
     * <p>把「一条声音」压缩成 {@code (sound, source, volume, pitch, pos)} 五个量是刻意的：
     * 两条通道除了"怎么拿到这五个量"之外没有任何区别，出口侧匹配、同维度划分、限流、协商
     * 这四件事必须只有一份实现。这也是新增 levelEvent 通道时唯一被抽出来的方法——
     * {@link #forward} 从原来的"全流程"缩成"事件判定 + 调用本方法"，{@link #forwardLevelEvent}
     * 则是"type 折算 + 调用本方法"。
     *
     * @param sound           声音本身；为 {@code null} 或 {@code value()} 为 {@code null} 时直接返回
     * @param volume          音量；非有限或 ≤ 0 直接返回（原版照发包，客户端却是静音）
     * @param vanillaExcluded 原版 {@code broadcast} 这次<b>排除掉</b>的玩家 UUID（没有就 {@code null}）。
     *                        只在同维度划分守卫里用到，见 {@link #forwardThrough}。
     */
    private static void forwardAt(ServerLevel targetLevel, Vector3d soundPos, Holder<SoundEvent> sound,
                                  SoundSource source, float volume, float pitch, UUID vanillaExcluded) {
        if (targetLevel == null || sound == null || sound.value() == null || source == null) {
            return;
        }
        // 音量为 0 的声音原版会照发包（getRange 兜底 16 格），但客户端放出来是静音；
        // 转发它只是白占限流额度，直接丢。
        if (!Float.isFinite(volume) || !(volume > 0.0F) || !Float.isFinite(pitch)) {
            return;
        }
        if (!isFinite(soundPos)) {
            return;
        }
        PortalLinkManager links = AeroPortals.links();
        if (links == null || links.isEmpty()) {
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
            // （ServerLevel#playSeededSound / ServerLevel#levelEvent → PlayerList#broadcast），
            // 而隔门交互的方块音（拉杆/门/活板门/栅栏门/按钮/蜜脾）传的 player 就是操作者本人——
            // 再加上 MinecraftUseItemMixin 在 HEAD 取消了客户端预测，
            // 操作者在「原版送达」与「客户端预测」两条路上同时被排除，必然静音。
            //
            // 所以改成**逐听众**判定：由 forwardThrough 里的距离守卫决定「原版是否已经发给他」，
            // 保证任意听众恰好被其中一条路径送达（划分，不是叠加）。
            boolean sameDimension = srcDim.equals(dstDim);
            try {
                forwardThrough(links, link, srcDim, targetLevel, soundPos, audibleRadius,
                        sound, source, volume, pitch, sameDimension, vanillaExcluded);
            } catch (RuntimeException broken) {
                // 单条门的几何解析失败（子层级姿态缺失/坏存档）只跳过这一条：
                // 一条坏记录不该让同维度其它门的声音一起消失；限频 WARN 保留可排查线索。
                warnForwardThrottled("cross-portal sound skipped link " + link.id(), broken);
            }
        }
    }

    /**
     * 单条门的转发：粗筛 → 刚体映射 → 逐听众限流发包。
     *
     * <p>几何每 tick 现算而不缓存：Sable 子层级的门会跟着载具动，缓存一 tick 就会让声音从上一帧的
     * 门位置发出来；而世界坐标的门 {@code resolve} 只是套一个恒等姿态，几乎没有开销。
     *
     * @param vanillaExcluded 原版 {@code broadcast} 这次排除掉的玩家（{@code null} 表示没排除任何人）；
     *                        只影响同维度时的那道减法，见下面注释。
     */
    private static void forwardThrough(PortalLinkManager links, PortalLink link, ResourceKey<Level> srcDim,
                                       ServerLevel targetLevel, Vector3d soundPos, float audibleRadius,
                                       Holder<SoundEvent> sound, SoundSource source, float volume, float pitch,
                                       boolean sameDimension, UUID vanillaExcluded) {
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
        // 出口侧粗筛放在 srcGate resolve 之前：远离出口门的声音不必再解析源侧门几何。
        // 用门面中心而不是 origin 角点——门高 3 格时 origin 在脚下（与 PortalTargeting.Gate#center 同一口径）。
        if (!withinRange(gateCenter(dstGate), soundPos, audibleRadius)) {
            return;
        }
        PortalGeometry srcGate = link.a().resolve(links.frameProvider());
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
            //   · except 为 null（骨粉、锹灭火、箱子）：半径内的听众原版已发 → 我们跳过，恰好 1 声；
            //   · except 是操作者（蜜脾；事件通道里的拉杆/门/按钮同理，但那条通道拿不到 except 是谁）：
            //     操作者不在原版集合里，必须由我们补——所以 vanillaExcluded 命中的那一位要**越过**
            //     这道减法，否则他在两条路上都被排除，正是"隔门操作有动作没声音"的老症状。
            // 跨维度（sameDimension == false）时原版一个都发不到，这个守卫不生效。
            if (sameDimension
                    && !listener.getUUID().equals(vanillaExcluded)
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
            } catch (RuntimeException sendFailure) {
                // 单个玩家发不出去（正在断线、连接已关）不该影响同一扇门的其他听众；限频 WARN 不静默吞错。
                warnForwardThrottled("cross-portal sound delivery failed to " + listener.getUUID(), sendFailure);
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
