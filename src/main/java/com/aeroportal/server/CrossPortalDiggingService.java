package com.aeroportal.server;

import com.aeroportal.AeroPortals;
import com.aeroportal.net.CrossPortalDigPayload;
import com.aeroportal.portal.CrossPortalRay;
import com.aeroportal.portal.CrossPortalReach;
import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.portal.PortalLinkManager;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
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

    /** 每个玩家最多一条未完成会话（按 UUID 索引：跨维度后实体 id 会变，UUID 不会）。 */
    private static final Map<UUID, Session> SESSIONS = new HashMap<>();

    private CrossPortalDiggingService() {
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
        ServerLevel target = validate(player, payload);
        if (target == null) {
            return;
        }
        Session previous = SESSIONS.remove(player.getUUID());
        if (previous != null) {
            clearCracks(player, previous);
        }
        BlockPos pos = payload.pos().immutable();
        int breakTicks = estimateBreakTicks(target.getBlockState(pos), player, target, pos);
        SESSIONS.put(player.getUUID(), new Session(pos, target.dimension(), payload.portalId(),
                payload.sequence(), player.server.getTickCount(), breakTicks));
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
            return;
        }
        ServerLevel level = player.server.getLevel(session.dimension());
        if (level == null) {
            // 维度卸载（存档被换掉/维度消失）时静默收摊，否则每次 PROGRESS 都白跑一趟
            SESSIONS.remove(player.getUUID());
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
     * FINISH：会话匹配 → 收回裂纹 → <b>重新完整校验</b> → 交给原版破坏逻辑。
     *
     * <p>会话先出表、裂纹先收回：即使后面的校验失败或破坏抛异常，玩家也不会被卡在
     * "有一条永远结束不了的会话"的状态里（那种状态下新的 START 会被旧会话顶掉，表现为挖不动）。
     */
    private static void finish(ServerPlayer player, CrossPortalDigPayload payload) {
        Session session = SESSIONS.get(player.getUUID());
        if (session == null || !session.accepts(payload.pos(), payload.sequence())) {
            return;
        }
        // 时间闸：START 时算好的 breakTicks 必须真的过完才能结算。
        // 少了它，客户端估算错误（例如用本地维度取方块状态，对侧是空气 ⇒ 1 tick）
        // 或直接改包都能把黑曜石瞬破——距离校验管不到「挖了多久」。
        // 留 1 tick 容差：客户端是在 `elapsed >= breakTicks` 的那一刻发包的，
        // 网络与 tick 对齐差一拍不该让合法挖掘失败；而 breakTicks=1（创造模式）时
        // elapsed=0 仍然通过，不会把瞬破的创造模式误杀。
        long elapsed = player.server.getTickCount() - session.startedTick();
        if (elapsed + 1 < session.breakTicks()) {
            // 会话**不**清掉：客户端下一 tick 还会发 FINISH，让它自然过闸。
            return;
        }
        SESSIONS.remove(player.getUUID());
        clearCracks(player, session);
        // START 之后玩家可能已经转身、走远、切维度，或者门被拆掉/重新配对：
        // 只有在这里再验一遍，才能保证"真正挖穿的那一刻"仍然满足穿门视线与距离预算。
        ServerLevel target = validate(player, payload);
        if (target == null) {
            return;
        }
        BlockPos pos = session.pos();
        if (target.getBlockState(pos).isAir()) {
            return;
        }
        boolean destroyed = false;
        try {
            if (player.gameMode != null) {
                // **必须临时把 gameMode 的 level 切到目标维度**：
                // ServerPlayerGameMode#destroyBlock 作用在它自己持有的 `level` 上，而那个字段
                // 始终等于玩家所在维度。跨维度挖掘时若直接调用，挖掉的是**源维度同一坐标**的方块
                // （撞上主世界门框还会级联删门），目标维度的方块反而不碎——而且该方法照样返回 true，
                // 连下面的兜底都不会触发。表现为「门对面的石头没动，自己脚下的地板没了」。
                // 换 level 而不是改用 Level#destroyBlock：后者用空工具结算掉落，
                // 隔着门挖石头会一块都不掉，且拿不到工具耐久与统计。
                ServerLevel previous = player.serverLevel();
                player.gameMode.setLevel(target);
                try {
                    destroyed = player.gameMode.destroyBlock(pos);
                } finally {
                    player.gameMode.setLevel(previous);
                }
            }
        } catch (RuntimeException failure) {
            AeroPortals.LOGGER.warn("{} cross-portal destroy threw at {} in {}: {}",
                    AeroPortals.MODID, pos, target.dimension().location(), failure.toString());
        }
        if (!destroyed) {
            // **不做强制兜底**。`destroyBlock` 返回 false 的真实来源几乎只有
            // `CommonHooks.fireBlockBreak` 被取消（领地/保护模组明确拒绝），
            // 或方块本身不可破坏（基岩、GameMasterBlock、blockActionRestricted）。
            // 这些情况下再用 `target.destroyBlock(pos, false)` 强拆，等于把保护静默绕过，
            // 而且没有掉落、没有日志——比「什么都没发生」危险得多。
            AeroPortals.LOGGER.debug("{} cross-portal destroy refused at {} in {}",
                    AeroPortals.MODID, pos, target.dimension().location());
        }
    }

    /**
     * 全部服务端校验，通过则返回目标维度，否则 {@code null}。
     *
     * <p>返回 {@link ServerLevel} 而不是 {@code boolean}：调用方几乎总要在同一个维度上
     * 立刻取方块状态或执行破坏，重复 {@code getLevel} 只会多一处可能不一致的入口。
     */
    private static ServerLevel validate(ServerPlayer player, CrossPortalDigPayload payload) {
        PortalLinkManager links = AeroPortals.links();
        if (links == null || payload.portalId() == null) {
            return null;
        }
        Optional<PortalLink> maybe = links.get(payload.portalId());
        if (maybe.isEmpty()) {
            return null;
        }
        PortalLink link = maybe.get();
        boolean fromSideA = payload.fromSideA();
        ResourceKey<Level> srcDim = fromSideA ? link.dimA() : link.dimB();
        ResourceKey<Level> dstDim = fromSideA ? link.dimB() : link.dimA();
        if (srcDim == null || dstDim == null) {
            return null;
        }
        // 玩家必须站在"上报的那一侧"：否则 A 侧的人可以声称自己在 B 侧，绕开视线与距离
        if (!player.level().dimension().equals(srcDim)) {
            return null;
        }
        ServerLevel target = player.server.getLevel(dstDim);
        if (target == null) {
            return null;
        }
        BlockPos pos = payload.pos();
        if (!target.isLoaded(pos)) {
            return null;
        }
        BlockState state = target.getBlockState(pos);
        if (state.isAir()) {
            return null;
        }
        // 硬度为负 = 原版认定不可破坏（基岩/屏障/传送门方块），连会话都不该开
        if (!(state.getDestroySpeed(target, pos) >= 0.0F)) {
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
            return null;
        }
        CrossPortalRay.Hit hit = maybeHit.get();
        if (hit.entryPoint() == null || hit.exitPoint() == null || hit.exitDirection() == null) {
            return null;
        }
        Vector3d center = new Vector3d(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
        CrossPortalReach.Budget budget = CrossPortalReach.evaluate(eye, hit.entryPoint(), hit.exitPoint(),
                center, reach);
        if (!budget.ok()) {
            return null;
        }
        // 出口侧再用一次原版方块射线：上报的坐标必须正好是这条射线打中的那一格。
        // 少了这一步，"穿过门"就只能证明视线穿过门洞，证明不了他想挖的到底是哪一格。
        Vec3 from = toVec(hit.exitPoint());
        Vec3 to = from.add(toVec(hit.exitDirection()).scale(Math.max(0.0, hit.remainingReach())));
        BlockHitResult clip = target.clip(new ClipContext(from, to, ClipContext.Block.OUTLINE,
                ClipContext.Fluid.NONE, player));
        if (clip.getType() != HitResult.Type.BLOCK || !clip.getBlockPos().equals(pos)) {
            return null;
        }
        return target;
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
