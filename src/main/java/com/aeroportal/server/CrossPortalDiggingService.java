package com.aeroportal.server;

import com.aeroportal.AeroPortals;
import com.aeroportal.net.CrossPortalDigPayload;
import com.aeroportal.net.CrossPortalSoundPayload;
import com.aeroportal.portal.CrossPortalRay;
import com.aeroportal.portal.CrossPortalReach;
import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.portal.PortalLinkManager;
import com.aeroportal.portal.PortalTransform;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.network.PacketDistributor;
import org.joml.Vector3d;

/**
 * 「透过传送门挖对面的方块」的服务端唯一实现：会话登记、裂纹动画同步、破坏执行与全部反作弊校验。
 *
 * <h2>为什么必须由服务端代劳</h2>
 * <p>出口侧的区块对客户端是<b>只读副本</b>（{@code RemoteChunkStorage} 里那份是服务端序列化下发的快照），
 * 客户端在那个世界里既没有真实的方块实体也没有破坏权限，{@code PlayerController#destroyBlock}
 * 打过去只会改到本地副本，下一秒被服务端的数据覆盖。所以客户端只上报「我在挖哪一格、挖到第几段」，
 * 真正的 {@code destroyBlock} 只能在这里发生。
 *
 * <h2>为什么破坏走 {@code gameMode.destroyBlock}</h2>
 * <p>原版 {@code ServerPlayerGameMode#destroyBlock} 一手包办了掉落物、工具耐久、统计、
 * {@code playerWillDestroy} 回调、音效与粒子。换成 {@code level.destroyBlock(pos, false)} 会静默丢掉
 * 这些语义：门框方块被拆时 {@code PortalFrameBlock#playerWillDestroy} 就不会联动注销传送门，
 * 而"透过门把对面的门框挖掉"正是最需要它生效的场景。
 *
 * <h2>为什么每个包都重新校验一次</h2>
 * <p>客户端上报的坐标一律不可信：一次伪造包就能隔着半张地图挖掉任意方块。这里的做法是
 * 「用服务端自己算的穿门射线反推该格」——射线必须真的穿过门洞（{@link CrossPortalRay}）、
 * 出口侧的剩余距离必须在预算内（{@link CrossPortalReach}）、并且在目标维度里用原版方块射线
 * 再打一次必须正好命中这一格。三者同时成立才允许登记会话；{@code FINISH} 时<b>再验一遍</b>，
 * 因为登记到真正破坏之间玩家可能已经转身、走远或换维度。
 *
 * <h2>线程模型</h2>
 * <p>本类的所有方法<b>只在服务端主线程</b>调用（网络包处理与 tick 都在主线程），因此
 * {@link #SESSIONS} 用普通 {@link HashMap} 即可，不加锁、不做并发容器。若将来要把挖掘结算搬到
 * 别的线程，必须先把这张表换成带同步的结构，否则会读到撕裂的会话。
 */
public final class CrossPortalDiggingService {

    /** 原版裂纹动画的阶段数：{@code 0..9} 共 10 段，{@code -1} 表示清除。 */
    private static final int MAX_STAGE = 9;

    /** 估算挖掘时长的下限/上限（tick）：上限压住"黑曜石徒手"这类极端值，免得裂纹永远停在第一段。 */
    private static final int MIN_BREAK_TICKS = 1;
    private static final int MAX_BREAK_TICKS = 200;

    /**
     * 时间闸的容差（tick）：{@code elapsed + 5 < breakTicks} 才判"挖得还不够久"。
     *
     * <p>为什么不能是 0 或 1：客户端算 {@code getDestroyProgress} 时读的是出口侧的
     * {@code RemoteBlockView}（只有服务端下发的方块状态快照），服务端读的是真实 {@link ServerLevel}；
     * 两边喂给 {@code Player#getDigSpeed} 的输入（{@code onGround}、工具属性同步时机、脚下方块）并不一致，
     * 差几 tick 是常态而不是作弊。容差只放宽"多久算够"，不碰"能挖多远/能不能看见"——
     * 防瞬破的那道闸仍然有效：5 tick 远小于黑曜石的上百 tick，也不足以让一个伪造包在 1 tick 内挖穿石头。
     */
    private static final int TIME_GATE_TOLERANCE_TICKS = 5;

    /**
     * 诊断开关：{@code -Daeroportal.crossPortalDebug=true}。
     *
     * <p>实机排查"门对面的方块不碎"时，光看代码判断不出是哪一道闸挡住的（会话没登记？时间闸？
     * 重校验失败？还是 {@code destroyBlock} 被保护插件拒了）。这个开关把每一步的结论都打成 info，
     * 常态关闭——拒绝路径在真实游玩里非常频繁（空手乱点、瞄歪），不能让它们进日志。
     */
    private static final boolean DEBUG = Boolean.getBoolean("aeroportal.crossPortalDebug");

    /**
     * 一次跨门挖掘会话。
     *
     * <p>{@code breakTicks} 在 START 时算好存进来，而不是每次 PROGRESS 重算：
     * {@code getDestroyProgress} 要读主手工具与附魔，玩家中途换手或工具即将损坏都会让它抖动，
     * 每 tick 重算的结果就是裂纹忽快忽慢；整段会话固定一个值才和原版"同一个方块一条进度"的表现一致。
     */
    private record Session(BlockPos pos, ResourceKey<Level> dimension, UUID linkId, int sequence,
                           long startedTick, int breakTicks) {

        /**
         * 位置必须一致，序号必须不早于登记时的那一个。
         *
         * <p>不要求"完全相同"是有意的：客户端既可能整段挖掘复用同一个序号，也可能每包自增。
         * 放宽成"不早于"两种实现都能跑通，而网络乱序/重放回来的旧包仍然会被丢掉。
         */
        boolean accepts(BlockPos candidate, int candidateSequence) {
            return pos.equals(candidate) && candidateSequence >= sequence;
        }
    }

    /**
     * 一次完整校验的结果：目标维度 + 两侧门几何 + 「这次挖掘是否真的跨维度」。
     *
     * <p><b>几何必须和「校验通过」一起返回，不能在 {@link #finish} 里再 resolve 一遍。</b>
     * {@code resolve} 要读门框方块、Sable 子层级还要查姿态，是一次实打实的几何推导；
     * 两次调用之间门可能刚好被拆掉或重新配对，于是第二次 resolve 抛异常、或者给出另一对几何，
     * 破坏音的映射位置就会落到一个跟这次挖掘毫无关系的地方。一次校验只解一次几何，
     * 校验通过时用的那一对就是结算时用的那一对。
     *
     * <p>{@code crossDimension} 在这里就定死（{@code srcDim != dstDim}），而不是结算时拿
     * {@code player.level()} 现比：{@code destroyBlock} 内部可能让玩家换维度（原版
     * {@code ServerPlayer#setServerLevel} 会同时改 {@code player.level} 与 {@code gameMode.level}），
     * 那时再比就会把一次跨维度挖掘误判成同维度，破坏音被整条漏掉。
     */
    private record Resolved(ServerLevel target, PortalGeometry srcGeometry, PortalGeometry dstGeometry,
                            boolean crossDimension) {
    }

    /** 每个玩家最多一条未完成会话（按 UUID 索引：跨维度后实体 id 会变，UUID 不会）。 */
    private static final Map<UUID, Session> SESSIONS = new HashMap<>();

    private CrossPortalDiggingService() {
    }

    /**
     * 诊断日志的唯一出口：只有 {@link #DEBUG} 打开时才真正写 info。
     *
     * <p>用系统属性而不是 {@code LOGGER.debug}：日志级别归玩家的日志配置管，排查时常常被别的模组
     * 一起淹没；这里要的是"开关一开就只看跨门挖掘这一条链路"。参数是 {@code Object...} 而非
     * 预先拼接的字符串——开关关着时不做字符串拼接，只在参数数组上有一点可忽略的分配。
     */
    private static void debug(String format, Object... args) {
        if (DEBUG) {
            AeroPortals.LOGGER.info(format, args);
        }
    }

    /** 网络包入口：按阶段分派。任何校验失败都静默丢弃，绝不向网络线程抛异常。 */
    public static void handle(ServerPlayer player, CrossPortalDigPayload payload) {
        if (player == null || payload == null || payload.pos() == null || payload.phase() == null) {
            return;
        }
        if (player.isRemoved() || player.isSpectator()) {
            return;
        }
        switch (payload.phase()) {
            case START -> start(player, payload);
            case PROGRESS -> progress(player, payload);
            case ABORT -> abort(player, payload);
            case FINISH -> finish(player, payload);
        }
    }

    /**
     * 玩家登出 / 切维度时清理会话。
     *
     * <p>清理必须带 {@link ServerPlayer}：只有它能给出维度与实体 id，从而把最后一次广播出去的
     * 裂纹按 {@code -1} 收回去。丢下不管的后果是那一格对<b>其他玩家</b>永远停在半裂状态
     * （裂纹是按 breakerId 记在 {@link ServerLevel} 里的，只有显式 {@code -1} 才会被抹掉）。
     */
    public static void onPlayerRemoved(ServerPlayer player) {
        if (player == null) {
            return;
        }
        Session session = SESSIONS.remove(player.getUUID());
        if (session != null) {
            clearCracks(player, session);
        }
    }

    /**
     * 只有玩家 id 时的降级清理：丢掉会话，但清不掉裂纹。
     *
     * <p>裂纹需要 {@code ServerLevel} 才能收回，这里没有玩家对象就拿不到它。调用方若手上还有
     * {@link ServerPlayer}，应当优先用 {@link #onPlayerRemoved}；本方法留给"只有 UUID 的兜底路径"。
     */
    public static void clearPlayer(UUID playerId) {
        if (playerId == null) {
            return;
        }
        SESSIONS.remove(playerId);
    }

    /** 服务端停止时清空会话表（进程内唯一状态，没有需要持久化的东西）。 */
    public static void reset() {
        SESSIONS.clear();
    }

    /** 诊断/测试：当前有多少条未完成会话。 */
    public static int activeSessions() {
        return SESSIONS.size();
    }

    /**
     * START：校验通过才登记；同一玩家已有旧会话时先按 ABORT 收尾。
     *
     * <p>旧会话必须先收尾：玩家连点两下、或在两个方块之间来回换目标时，旧位置那条裂纹
     * 只有收到 {@code -1} 才会消失，漏一次就永久留在那个方块上。
     */
    private static void start(ServerPlayer player, CrossPortalDigPayload payload) {
        Resolved resolved = validate(player, payload);
        if (resolved == null) {
            return;
        }
        ServerLevel target = resolved.target();
        Session previous = SESSIONS.remove(player.getUUID());
        if (previous != null) {
            clearCracks(player, previous);
        }
        BlockPos pos = payload.pos().immutable();
        // 创造模式没有"进度"这回事：ServerPlayerGameMode#destroyBlock 的创造分支是
        // removeBlock(pos, state, false); return true;（:263-265），与破坏进度完全无关；
        // 而 BlockBehaviour#getDestroyProgress / Player#getDigSpeed 里都没有 isCreative 分支，
        // 照搬公式会算出"石头徒手 150 tick"这种生存值——创造玩家隔门挖一下要等 7.5 秒，
        // 裂纹还会一格一格爬。这里直接记 1：裂纹一帧满段，FINISH 立刻可结算。
        int breakTicks = player.isCreative() ? 1 : estimateBreakTicks(target.getBlockState(pos), player, target, pos);
        SESSIONS.put(player.getUUID(), new Session(pos, target.dimension(), payload.portalId(),
                payload.sequence(), player.server.getTickCount(), breakTicks));
        debug("{} cross-portal START accepted: player={} pos={} dim={} breakTicks={} creative={} seq={}",
                AeroPortals.MODID, player.getUUID(), pos, target.dimension().location(), breakTicks,
                player.isCreative(), payload.sequence());
    }

    /**
     * PROGRESS：只做裂纹同步，不动方块。
     *
     * <p>进度按<b>经过的 tick 数</b>推，而不是信任客户端上报的阶段值：客户端自报进度的话，
     * 一个改过的客户端可以让任意方块在 1 tick 内裂到第 9 段，服务端这边至少还留着
     * 「按真实工具估算出来的时长」这道闸。
     */
    private static void progress(ServerPlayer player, CrossPortalDigPayload payload) {
        Session session = SESSIONS.get(player.getUUID());
        if (session == null || !session.accepts(payload.pos(), payload.sequence())) {
            return;
        }
        if (!stillValid(player, session)) {
            // 门在挖掘途中被拆掉、或玩家已经换了维度：会话立刻失效，否则会对着不存在的门继续裂方块
            SESSIONS.remove(player.getUUID());
            clearCracks(player, session);
            debug("{} cross-portal PROGRESS dropped: link-gone player={} pos={}",
                    AeroPortals.MODID, player.getUUID(), session.pos());
            return;
        }
        ServerLevel level = player.server.getLevel(session.dimension());
        if (level == null) {
            // 维度卸载（存档被换掉/维度消失）时静默收摊，否则每次 PROGRESS 都白跑一趟
            SESSIONS.remove(player.getUUID());
            debug("{} cross-portal PROGRESS dropped: dimension-unloaded player={} dim={}",
                    AeroPortals.MODID, player.getUUID(), session.dimension().location());
            return;
        }
        long elapsed = player.server.getTickCount() - session.startedTick();
        level.destroyBlockProgress(player.getId(), session.pos(), stage(elapsed, session.breakTicks()));
    }

    /** ABORT：收回裂纹并丢会话。序号不参与判定，位置必须一致（否则是旧目标的迟到包）。 */
    private static void abort(ServerPlayer player, CrossPortalDigPayload payload) {
        Session session = SESSIONS.get(player.getUUID());
        if (session == null || !session.pos().equals(payload.pos())) {
            return;
        }
        SESSIONS.remove(player.getUUID());
        clearCracks(player, session);
    }

    /**
     * FINISH：会话匹配 → 时间闸 → 收回裂纹 → <b>重新完整校验</b> → 交给原版破坏逻辑。
     *
     * <h2>为什么时间闸没过时要"拒绝但保留会话"</h2>
     * <p>客户端发完 FINISH 就会 {@code clear()} 本地进度，但它在 {@code breakTicks + 40} 的窗口内
     * <b>每 4 tick 重发一次 FINISH</b>。所以"保留会话 + 接受重发"这条组合才能收敛：这一发没过闸，
     * 下一发自然就过了。反过来，若在这里把会话删掉，所有重发都会落进 no-session 分支——
     * 两端 {@code breakTicks} 只要差 1 tick 以上（网络延迟、{@code onGround} 抖动），方块就永远不碎，
     * 这正是"门对面挖了半天没反应"的根因。会话真正出表的时机只有"闸过之后"
     * （以及 {@link #onPlayerRemoved} / {@link #abort} 这两条清理路径）。
     *
     * <p>闸一过就先出表、先收裂纹：即使后面的重校验失败或破坏抛异常，玩家也不会被卡在
     * "有一条永远结束不了的会话"的状态里（那种状态下新的 START 会被旧会话顶掉，表现为挖不动）。
     */
    private static void finish(ServerPlayer player, CrossPortalDigPayload payload) {
        Session session = SESSIONS.get(player.getUUID());
        if (session == null) {
            debug("{} cross-portal FINISH ignored: no-session player={} pos={} seq={}",
                    AeroPortals.MODID, player.getUUID(), payload.pos(), payload.sequence());
            return;
        }
        if (!session.accepts(payload.pos(), payload.sequence())) {
            // 与 no-session 分开：会话还在、但这一发是旧目标的迟到包（换了方块挖/网络乱序）
            debug("{} cross-portal FINISH ignored: stale-session player={} claimed={} "
                            + "sessionPos={} seq={} sessionSeq={}",
                    AeroPortals.MODID, player.getUUID(), payload.pos(), session.pos(), payload.sequence(),
                    session.sequence());
            return;
        }
        // 时间闸：START 时算好的 breakTicks 必须真的过完才能结算。
        // 少了它，客户端估算错误（例如用本地维度取方块状态，对侧是空气 ⇒ 1 tick）
        // 或直接改包都能把黑曜石瞬破——距离校验管不到"挖了多久"。
        // 容差见 TIME_GATE_TOLERANCE_TICKS：两端 getDestroyProgress 的输入并不一致，
        // 差几 tick 是常态，不该判失败。
        long elapsed = player.server.getTickCount() - session.startedTick();
        // 创造模式原版就是一击即碎（ServerPlayerGameMode:263-265 直接 removeBlock 并 return true），
        // 对它做时间闸只会把创造玩家挡在门外；防瞬破针对的是生存模式的方块硬度。
        if (!player.isCreative() && elapsed + TIME_GATE_TOLERANCE_TICKS < session.breakTicks()) {
            // 会话**不**清掉：客户端在 breakTicks+40 内每 4 tick 重发 FINISH，让它自然过闸。
            debug("{} cross-portal FINISH deferred by time-gate: player={} pos={} elapsed={} breakTicks={}",
                    AeroPortals.MODID, player.getUUID(), session.pos(), elapsed, session.breakTicks());
            return;
        }
        // START 之后玩家可能已经转身、走远、切维度，或者门被拆掉/重新配对：
        // 只有在这里再验一遍，才能保证"真正挖穿的那一刻"仍然满足穿门视线与距离预算。
        //
        // <p><b>会话必须留到重校验通过之后才出表。</b>先出表再校验，一旦这次校验失败
        // （准星这一 tick 恰好偏了一格、出口侧 clip 命中别的方块、isLoaded 抖动），
        // 客户端剩下的每一次 FINISH 重发都会落进 no-session 分支，本次挖掘彻底作废、
        // 只能重新起手——这跟"时间闸把会话删掉"是同一类故障，只是换了道门。
        // 校验失败时保留会话，让重发在下一 tick 自然重试；真正出表的时机是
        // 「重校验通过」或「方块已经是空气（别人挖了/被顶替）」。
        Resolved resolved = validate(player, payload);
        if (resolved == null) {
            debug("{} cross-portal FINISH deferred by validate-null: player={} pos={}",
                    AeroPortals.MODID, player.getUUID(), session.pos());
            return;
        }
        ServerLevel target = resolved.target();
        BlockPos pos = session.pos();
        if (target.getBlockState(pos).isAir()) {
            SESSIONS.remove(player.getUUID());
            clearCracks(player, session);
            debug("{} cross-portal FINISH dropped: already-air player={} pos={} dim={}",
                    AeroPortals.MODID, player.getUUID(), pos, target.dimension().location());
            return;
        }
        SESSIONS.remove(player.getUUID());
        clearCracks(player, session);
        if (player.gameMode == null) {
            // 没有 gameMode 就没有任何合法的破坏入口（下面换 level 的前提也是它存在）。
            // 会话已在上方出表，这里直接收摊，不留半条会话。
            debug("{} cross-portal FINISH dropped: no-gameMode player={} pos={}",
                    AeroPortals.MODID, player.getUUID(), pos);
            return;
        }
        // **破坏前先把方块状态抓下来**：destroyBlock 之后这一格已经是空气，
        // 而破坏音的全部参数（SoundType 的音量/音高/音效 id）只能从破坏前的状态取。
        // 在 validate 里取的那份没有带出来，因为 validate 的返回值已被几何与维度占满，
        // 多一个字段只会让「哪一份状态才是被破坏的那一份」变得含糊；这里紧贴破坏点取，
        // 语义上就是「马上要被拆掉的这个状态」。
        BlockState broken = target.getBlockState(pos);
        boolean destroyed = false;
        try {
            // **必须临时把 gameMode 的 level 切到目标维度**：
            // ServerPlayerGameMode#destroyBlock 作用在它自己持有的 `level` 上，而那个字段
            // 始终等于玩家所在维度。跨维度挖掘时若直接调用，挖掉的是**源维度同一坐标**的方块
            // （撞上主世界门框还会级联删门），目标维度的方块反而不碎——而且该方法照样返回 true，
            // 连下面的兜底都不会触发。表现为「门对面的石头没动，自己脚下的地板没了」。
            // 换 level 而不是改用 Level#destroyBlock：后者用空工具结算掉落，
            // 隔着门挖石头会一块都不掉，且拿不到工具耐久与统计。
            //
            // 目标维度就是玩家当前维度时也照走一遍 setLevel：让"跨维度/同维度"只有一条路径，
            // 少一个分支就少一处可能漏还原的地方（还原读的是玩家真实所在维度，见 finally）。
            player.gameMode.setLevel(target);
            try {
                destroyed = player.gameMode.destroyBlock(pos);
            } finally {
                // **现场重读**，不用 setLevel 之前缓存的 previous：destroyBlock 内部若真的导致玩家
                // 换维度（ServerPlayer#setServerLevel:1947-1949 会同时改 player.level 与
                // gameMode.level），拿陈旧值还原会把 gameMode.level 覆盖回旧维度，
                // 之后原版挖掘就作用在错的维度上。
                player.gameMode.setLevel(player.serverLevel());
            }
        } catch (RuntimeException failure) {
            AeroPortals.LOGGER.warn("{} cross-portal destroy threw at {} in {}: {}",
                    AeroPortals.MODID, pos, target.dimension().location(), failure.toString());
        }
        if (destroyed) {
            AeroPortals.LOGGER.debug("{} cross-portal destroy ok at {} in {}",
                    AeroPortals.MODID, pos, target.dimension().location());
            debug("{} cross-portal destroy ok: player={} pos={} dim={} elapsed={} breakTicks={}",
                    AeroPortals.MODID, player.getUUID(), pos, target.dimension().location(),
                    elapsed, session.breakTicks());
            // 破坏音不在 playSound 链上（走 levelEvent(2001)），PlayLevelSoundEvent 抓不到，只能手动补。
            forwardBreakSound(player, resolved, pos, broken);
            debug("{} cross-portal break-sound: player={} pos={} dim={} elapsed={} breakTicks={} forwarded={}",
                    AeroPortals.MODID, player.getUUID(), pos, target.dimension().location(), elapsed,
                    session.breakTicks(), resolved.crossDimension());
        } else {
            // **不做强制兜底**。`destroyBlock` 返回 false 的真实来源几乎只有
            // `CommonHooks.fireBlockBreak` 被取消（领地/保护模组明确拒绝），
            // 或方块本身不可破坏（基岩、GameMasterBlock、blockActionRestricted）。
            // 这些情况下再用 `target.destroyBlock(pos, false)` 强拆，等于把保护静默绕过，
            // 而且没有掉落、没有日志——比「什么都没发生」危险得多。
            // 这里补上 breakTicks/elapsed：实机上"挖了很久却不碎"必须先分清是闸算错还是保护拒绝。
            AeroPortals.LOGGER.debug("{} cross-portal destroy refused at {} in {} (breakTicks={}, elapsed={})",
                    AeroPortals.MODID, pos, target.dimension().location(), session.breakTicks(), elapsed);
            debug("{} cross-portal FINISH dropped: destroy-refused player={} pos={} dim={} elapsed={} breakTicks={}",
                    AeroPortals.MODID, player.getUUID(), pos, target.dimension().location(), elapsed,
                    session.breakTicks());
        }
    }

    /**
     * 把「这一格真的碎了」的音效补发给挖穿门的那名玩家（只在跨维度时做）。
     *
     * <h2>为什么必须手动转发</h2>
     * <p>1.21.1 的方块破坏音<b>不走 {@code playSound}</b>，走的是 {@code levelEvent(2001)}：
     * {@code Block#playerWillDestroy} → {@code spawnDestroyParticles} → {@code Level#levelEvent(2001, pos, id)}，
     * 客户端 {@code LevelRenderer} 收到包后自己 {@code playLocalSound}（音效与音高都在客户端定）。
     * 服务端这一段是 {@code ServerLevel#levelEvent} → {@code PlayerList#broadcast(..., this.dimension(), ...)}：
     * <b>按维度过滤、并且排除传入的 player</b>。跨维度挖掘时破坏发生在目标维度，源维度一个包都收不到，
     * 而目标维度里没有别人——于是全程静音，客户端还以为是"没挖穿"。
     * 它也不经过 {@code ServerLevel#playSeededSound}，所以 {@code PlayLevelSoundEvent} 同样抓不到，
     * 只能在结算成功的这一刻手动补一发。
     *
     * <h2>参数为什么是这个值</h2>
     * <p>{@code (volume + 1) / 2} 与 {@code pitch * 0.8} 是原版 {@code LevelRenderer} 处理 2001 事件时的
     * 原样取值（{@code LevelRenderer#levelEvent} 的 {@code case 2001}），照抄才能让"隔门挖石头"
     * 听起来和"直接挖石头"一模一样；自己另取一组数就会变成另一种声音。
     * 随机种子现取自 {@link Level#getRandom()}：客户端用它做音高微抖动，
     * 连续挖同一排方块时才不会变成一串完全相同的采样。
     *
     * <h2>位置为什么是 {@code mapPosition(dst → src)}</h2>
     * <p>音源在目标维度的那一格，听的人在源维度。{@link PortalTransform#mapPosition} 的参数顺序是
     * 「起点门 → 终点门」，所以这里传 {@code (dstGeometry, srcGeometry)}，得到的是源维度门洞里
     * 与那一格对应的点。玩家站在源维度门边，声音就从门里传出来，而不是在身后几十格外响。
     */
    private static void forwardBreakSound(ServerPlayer player, Resolved resolved, BlockPos pos, BlockState broken) {
        // **两种维度都要转发**，不能按 crossDimension 跳过。
        //
        // 破坏音走 {@code Block#playerWillDestroy → spawnDestroyParticles → Level#levelEvent(2001)}，
        // 而 {@code ServerLevel#levelEvent} 的 broadcast 把挖者本人当 except 排除。同维度玩家之所以
        // 本来听得到，靠的是客户端 {@code MultiPlayerGameMode#destroyBlock} 本地跑一遍
        // playerWillDestroy 由 LevelRenderer 自己播——而跨门挖掘把 startAttack/continueAttack
        // 全取消了，这条预测根本不执行。所以同维度也必须补这一发，且不会双播（原版排除了本人）。
        //
        // {@code resolved.crossDimension()} 因此降级为纯诊断字段，不再参与是否转发的判断。
        if (player == null || player.connection == null
                || !player.connection.hasChannel(com.aeroportal.net.CrossPortalSoundPayload.TYPE)) {
            // 与 CrossPortalSoundForwarder 保持一致：未协商该包的连接直接跳过。
            // 否则 {@code ServerGamePacketListenerImpl#send} 首行会抛 UnsupportedOperationException，
            // 被下面的 catch 兜住只丢音效，但会打一条误导性的 warn。
            return;
        }
        try {
            // 用带位置与实体的重载（原版 {@code LevelRenderer#levelEvent} 的 case 2001 也是这个）：
            // 无参的 {@code BlockState#getSoundType()} 在 1.21.1 已标记 {@code @Deprecated}，
            // 而且它拿不到「在哪一格、被谁挖」，某些方块/模组会按位置或状态给出不同的音效。
            SoundType st = broken.getSoundType(resolved.target(), pos, player);
            // 包里带的是 {@code Holder<SoundEvent>}（编码走 {@code SoundEvent.STREAM_CODEC}，按注册表 id 写）。
            // {@code wrapAsHolder} 对已注册的音效给出 {@code Reference}（线上只写 id，1~2 字节），
            // 对模组临时构造、未注册的 {@code SoundEvent} 自动退回 {@code Holder.direct}（内联写出）——
            // 两条路客户端都解得出来，所以这里既不必假设"一定是原版音效"，也不会因为没注册而丢音。
            Holder<SoundEvent> sound = BuiltInRegistries.SOUND_EVENT.wrapAsHolder(st.getBreakSound());
            Vector3d mapped = PortalTransform.mapPosition(resolved.dstGeometry(), resolved.srcGeometry(),
                    new Vector3d(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5));
            PacketDistributor.sendToPlayer(player, new CrossPortalSoundPayload(mapped.x, mapped.y, mapped.z,
                    sound, SoundSource.BLOCKS, (st.getVolume() + 1.0F) / 2.0F, st.getPitch() * 0.8F,
                    player.level().getRandom().nextLong()));
        } catch (RuntimeException failure) {
            // 发包失败只该丢音效：绝不能让异常冒回网络处理线程，把这次破坏的收尾一起吞掉。
            AeroPortals.LOGGER.warn("{} cross-portal break sound failed at {} in {}: {}",
                    AeroPortals.MODID, pos, resolved.target().dimension().location(), failure.toString());
        }
    }

    /**
     * 全部服务端校验，通过则返回 {@link Resolved}（目标维度 + 两侧门几何 + 是否跨维度），否则 {@code null}。
     *
     * <p>返回 {@link Resolved} 而不是 {@code boolean}：调用方几乎总要在同一个维度上
     * 立刻取方块状态或执行破坏，重复 {@code getLevel} 只会多一处可能不一致的入口；
     * 而破坏音的映射位置还要那一对几何，一次校验把它们一起交出去，
     * 就不必在 {@link #finish} 里再 resolve 一遍（理由见 {@link Resolved}）。
     *
     * <p>每个 {@code return null} 都带一个短 reason 标识，且只在 {@link #DEBUG} 打开时落 info：
     * 实机排查"隔门挖不动"时，第一件事就是分清是"会话根本没登记"还是"登记了但重校验挂了"。
     * 判定语义与 reason 无关——加日志不改任何一条分支的通过/拒绝条件。
     */
    private static Resolved validate(ServerPlayer player, CrossPortalDigPayload payload) {
        PortalLinkManager links = AeroPortals.links();
        if (links == null || payload.portalId() == null) {
            debug("{} cross-portal validate rejected: no-link-manager player={} linkId={}",
                    AeroPortals.MODID, player.getUUID(), payload.portalId());
            return null;
        }
        Optional<PortalLink> maybe = links.get(payload.portalId());
        if (maybe.isEmpty()) {
            debug("{} cross-portal validate rejected: link-not-found player={} linkId={}",
                    AeroPortals.MODID, player.getUUID(), payload.portalId());
            return null;
        }
        PortalLink link = maybe.get();
        boolean fromSideA = payload.fromSideA();
        ResourceKey<Level> srcDim = fromSideA ? link.dimA() : link.dimB();
        ResourceKey<Level> dstDim = fromSideA ? link.dimB() : link.dimA();
        if (srcDim == null || dstDim == null) {
            debug("{} cross-portal validate rejected: link-dimension-missing player={} linkId={} fromSideA={}",
                    AeroPortals.MODID, player.getUUID(), payload.portalId(), fromSideA);
            return null;
        }
        // 同一对门的两端也可能落在同一个维度里（传送门配对不强制跨维度），
        // 那时原版链路本来就能把破坏音送到玩家，转发一次会变成双重音。
        boolean crossDimension = !srcDim.equals(dstDim);
        // 玩家必须站在"上报的那一侧"：否则 A 侧的人可以声称自己在 B 侧，绕开视线与距离
        if (!player.level().dimension().equals(srcDim)) {
            debug("{} cross-portal validate rejected: wrong-side player={} here={} expected={}",
                    AeroPortals.MODID, player.getUUID(), player.level().dimension().location(),
                    srcDim.location());
            return null;
        }
        ServerLevel target = player.server.getLevel(dstDim);
        if (target == null) {
            debug("{} cross-portal validate rejected: target-dimension-unloaded player={} dim={}",
                    AeroPortals.MODID, player.getUUID(), dstDim.location());
            return null;
        }
        BlockPos pos = payload.pos();
        // **先请求加载，再判驻留。** {@code Level#isLoaded(BlockPos)} 只回答「这一格所在区块此刻
        // 是否驻留在内存里」，它**不触发加载**。跨维度时目标区块能不能驻留，全看
        // {@code PortalChunkWarmer} 的票据（激活半径 24、票据半径 2、60 tick 超时）；
        // 票据一旦空窗——玩家刚转身进门的那几 tick、刚打开的门、票据刚过期——一次完全合法的挖掘
        // 就会在这里被判成 chunk-not-loaded 而整段作废，客户端看到的是「准星有框、按下去没反应」。
        // {@code Level#getChunk(int,int)} 会走原版 FULL 状态加载/生成，让这次挖掘把区块自己要回来。
        try {
            target.getChunk(pos.getX() >> 4, pos.getZ() >> 4);
        } catch (RuntimeException failure) {
            // 加载/生成抛异常时，后面的 getBlockState 同样不可信：宁可拒绝这一次（会话保留、
            // 客户端 4 tick 后重发会再试），也不要把异常抛回网络处理线程。
            debug("{} cross-portal validate rejected: chunk-load-failed player={} pos={} dim={} error={}",
                    AeroPortals.MODID, player.getUUID(), pos, dstDim.location(), failure.toString());
            return null;
        }
        if (!target.isLoaded(pos)) {
            debug("{} cross-portal validate rejected: chunk-not-loaded player={} pos={} dim={}",
                    AeroPortals.MODID, player.getUUID(), pos, dstDim.location());
            return null;
        }
        BlockState state = target.getBlockState(pos);
        if (state.isAir()) {
            debug("{} cross-portal validate rejected: already-air player={} pos={} dim={}",
                    AeroPortals.MODID, player.getUUID(), pos, dstDim.location());
            return null;
        }
        // 硬度为负 = 原版认定不可破坏（基岩/屏障/传送门方块），连会话都不该开
        float destroySpeed = state.getDestroySpeed(target, pos);
        if (!(destroySpeed >= 0.0F)) {
            debug("{} cross-portal validate rejected: indestructible player={} pos={} dim={} speed={}",
                    AeroPortals.MODID, player.getUUID(), pos, dstDim.location(), destroySpeed);
            return null;
        }
        PortalGeometry srcGeometry;
        PortalGeometry dstGeometry;
        try {
            PortalGeometry a = link.a().resolve(links.frameProvider());
            PortalGeometry b = link.b().resolve(links.frameProvider());
            srcGeometry = fromSideA ? a : b;
            dstGeometry = fromSideA ? b : a;
        } catch (RuntimeException broken) {
            // 子层级姿态缺失/坏存档时 resolve 会抛：这时门几何是未知的，宁可什么都不做
            debug("{} cross-portal validate rejected: geometry-broken player={} linkId={} error={}",
                    AeroPortals.MODID, player.getUUID(), payload.portalId(), broken.toString());
            return null;
        }
        Vector3d eye = toVector(player.getEyePosition());
        Vector3d look = toVector(player.getLookAngle());
        // 与 CrossPortalInteractionService / 客户端 CrossPortalPick 用同一把尺子：
        // 玩家真实的方块交互距离（默认 4.5），而不是写死常量。
        double reach = CrossPortalReach.clampLimit(player.blockInteractionRange());
        Optional<CrossPortalRay.Hit> maybeHit = CrossPortalRay.find(link, fromSideA, srcGeometry, dstGeometry,
                eye, look, reach);
        if (maybeHit.isEmpty()) {
            debug("{} cross-portal validate rejected: ray-miss player={} pos={} reach={}",
                    AeroPortals.MODID, player.getUUID(), pos, reach);
            return null;
        }
        CrossPortalRay.Hit hit = maybeHit.get();
        if (hit.entryPoint() == null || hit.exitPoint() == null || hit.exitDirection() == null) {
            debug("{} cross-portal validate rejected: ray-degenerate player={} pos={}",
                    AeroPortals.MODID, player.getUUID(), pos);
            return null;
        }
        Vector3d center = new Vector3d(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
        CrossPortalReach.Budget budget = CrossPortalReach.evaluate(eye, hit.entryPoint(), hit.exitPoint(),
                center, reach);
        if (!budget.ok()) {
            debug("{} cross-portal validate rejected: reach-exceeded player={} pos={} reach={}",
                    AeroPortals.MODID, player.getUUID(), pos, reach);
            return null;
        }
        // 出口侧再用一次原版方块射线：上报的坐标必须正好是这条射线打中的那一格。
        // 少了这一步，"穿过门"就只能证明视线穿过门洞，证明不了他想挖的到底是哪一格。
        Vec3 from = toVec(hit.exitPoint());
        Vec3 to = from.add(toVec(hit.exitDirection()).scale(Math.max(0.0, hit.remainingReach())));
        BlockHitResult clip = target.clip(new ClipContext(from, to, ClipContext.Block.OUTLINE,
                ClipContext.Fluid.NONE, player));
        if (clip.getType() != HitResult.Type.BLOCK || !clip.getBlockPos().equals(pos)) {
            debug("{} cross-portal validate rejected: ray-target-mismatch player={} claimed={} hit={}",
                    AeroPortals.MODID, player.getUUID(), pos, clip.getBlockPos());
            return null;
        }
        return new Resolved(target, srcGeometry, dstGeometry, crossDimension);
    }

    /** 按经过的 tick 数换算裂纹阶段：{@code min(9, elapsed * 10 / breakTicks)}。 */
    private static int stage(long elapsedTicks, int breakTicks) {
        if (breakTicks <= 0) {
            return MAX_STAGE;
        }
        if (elapsedTicks <= 0L) {
            return 0;
        }
        long stage = (elapsedTicks * 10L) / breakTicks;
        return (int) Math.min((long) MAX_STAGE, stage);
    }

    /**
     * 用原版破坏进度估算这段挖掘要多少 tick。
     *
     * <p>{@code getDestroyProgress} 的语义是"每 tick 削掉方块多少比例"，所以倒数就是所需 tick 数；
     * 它已经把工具、效率附魔、水下/空中惩罚都算进去了，比另写一套 {@code getDestroySpeed} 公式更贴近
     * 玩家看到的实际手感。夹到 [{@code 1}, {@code 200}]：进度为 0 的方块（徒手挖不动的）也要给一个
     * 有限值，否则裂纹会立刻满段。
     *
     * <p><b>为什么这个数只能当下限参考、时间闸必须留容差</b>：这里喂给
     * {@code getDestroyProgress(player, level, pos)} 的是<b>真实的 {@link ServerLevel}</b>，而客户端算同一个
     * 进度时读的是出口侧的 {@code RemoteBlockView}（只有服务端下发的方块状态快照）。{@code Player#getDigSpeed}
     * 里那条 {@code !onGround() ? /5 : 1} 的惩罚尤其敏感——玩家站在门边挖对面，两端的 {@code onGround}
     * 判定与工具属性同步时机都可能差几 tick，于是两端对同一段挖掘算出的 tick 数天然不同。
     * 所以 {@link #finish} 的时间闸必须给 {@link #TIME_GATE_TOLERANCE_TICKS} 的容差；
     * 公式本身不改（改公式只会让两端的估算偏离得更远）。
     */
    private static int estimateBreakTicks(BlockState state, ServerPlayer player, ServerLevel level, BlockPos pos) {
        float progress = state.getDestroyProgress(player, level, pos);
        int ticks;
        if (!(progress > 0.0F)) {
            ticks = MAX_BREAK_TICKS;
        } else if (progress >= 1.0F) {
            ticks = MIN_BREAK_TICKS;
        } else {
            ticks = (int) Math.ceil(1.0 / Math.max(1e-4, progress));
        }
        return Math.min(MAX_BREAK_TICKS, Math.max(MIN_BREAK_TICKS, ticks));
    }

    /**
     * 会话是否仍然有意义：门还在存档里，且玩家站在它的一端。
     *
     * <p>只做"还在不在"的判定，不重算视线：PROGRESS 每 50ms 一次，重新跑一遍
     * {@link CrossPortalRay} + {@link CrossPortalReach} 会给主线程添不必要的开销，
     * 而这段挖掘本来就只有一次真正的破坏，留在 {@code FINISH} 前的那次完整校验里把关即可。
     */
    private static boolean stillValid(ServerPlayer player, Session session) {
        PortalLinkManager links = AeroPortals.links();
        if (links == null) {
            return false;
        }
        Optional<PortalLink> maybe = links.get(session.linkId());
        if (maybe.isEmpty()) {
            return false;
        }
        PortalLink link = maybe.get();
        ResourceKey<Level> here = player.level().dimension();
        if (!here.equals(link.dimA()) && !here.equals(link.dimB())) {
            return false;
        }
        return session.dimension().equals(link.dimA()) || session.dimension().equals(link.dimB());
    }

    /** 把某一格上的裂纹收回到无（{@code -1}），维度已卸载时什么都不做。 */
    private static void clearCracks(ServerPlayer player, Session session) {
        ServerLevel level = player.server.getLevel(session.dimension());
        if (level != null) {
            level.destroyBlockProgress(player.getId(), session.pos(), -1);
        }
    }

    private static Vector3d toVector(Vec3 vec) {
        return new Vector3d(vec.x, vec.y, vec.z);
    }

    private static Vec3 toVec(Vector3d vec) {
        return new Vec3(vec.x, vec.y, vec.z);
    }
}
