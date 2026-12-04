package com.aeroportal.gametest;

import com.aeroportal.AeroPortals;
import com.aeroportal.net.CrossPortalDigPayload;
import com.aeroportal.net.DigPhase;
import com.aeroportal.portal.CrossPortalRay;
import com.aeroportal.portal.CrossPortalReach;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalLinkManager;
import com.aeroportal.server.CrossPortalContainerSession;
import com.aeroportal.server.CrossPortalDiggingService;
import com.mojang.authlib.GameProfile;
import io.netty.channel.embedded.EmbeddedChannel;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketSendListener;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.network.registration.NetworkRegistry;
import org.joml.Vector3d;

/**
 * FINISH 重发收敛：{@code CrossPortalDiggingService} 的「时间闸拒绝但保留会话」这条防线。
 *
 * <h2>为什么这条链路必须单独测</h2>
 * <p>服务端在 {@code finish()} 里有一道时间闸：{@code elapsed + TIME_GATE_TOLERANCE_TICKS < breakTicks}
 * 时<b>拒绝结算但不删会话</b>。这条设计只有在「客户端会重发 FINISH」的前提下才能收敛——真实客户端
 * 在本地 {@code breakTicks} 之后每 4 tick 重发一次，直到目标变空或超过 {@code breakTicks + 40}。
 * 于是本类要证明的不是「单发 FINISH 被拒」，而是：
 * <ul>
 *   <li>单发被拒时<b>会话还在</b>（{@link #earlyFinishIsRejectedButSessionKept}）——会话一删，
 *       所有重发都落进 {@code no-session} 分支，方块永远不碎，这正是实机「门对面挖半天没反应」的根因；</li>
 *   <li>按客户端节奏重发时<b>一定会收敛</b>（{@link #retriedFinishEventuallyBreaks}）——本类唯一的
 *       「组合正确性」证据；</li>
 *   <li>等够时间后单发就能过闸（{@link #finishAfterToleranceBreaks}）——证明上一条的收敛来自时间推进，
 *       而不是某次侥幸；</li>
 *   <li>没有 START 的 FINISH 必须无效（{@link #staleFinishWithoutSessionIsIgnored}）——防伪造完成。</li>
 * </ul>
 *
 * <h2>夹具为什么与 {@code CrossPortalDiggingGameTest} 完全同构</h2>
 * <p>同一套几何（同维度门对沿 +X 平移 16 格、入口 {@code u=1.5}、眼高反推脚位、出口格自带区块票据）
 * 已被现有用例证明能让 {@code validate()} 的六道闸全部通过；换一套几何只会引入新的静默丢包来源，
 * 而本类要验证的是<b>时间</b>这条轴，不是几何。因此目标格仍是 {@code STONE}、玩家仍是生存模式、
 * 主手仍是下界合金镐（石头 {@code breakTicks} 在夹具里落在 5..30 之间，远大于 5 tick 的容差，
 * 既能触发时间闸，又不至于把延时序列拖到超时）。
 *
 * <h2>为什么每个用例一个 batch</h2>
 * <p>{@code CrossPortalDiggingService.SESSIONS} 是<b>进程级静态表</b>，同 batch 的 GameTest 并行 tick，
 * {@code activeSessions()} 会读到别的用例的会话。四个用例分别是 {@code dfr1}..{@code dfr4}，串行执行。
 *
 * <h2>清场纪律</h2>
 * <p>断言失败会从 {@code runAfterDelay} 回调冒到 server tick 直接崩服，所以延时用例的清场必须放进
 * <b>最后一个回调的 finally</b>，且每个中途回调都用 {@link #guarded} 包一层（失败时先清场再抛）。
 * 清场四件事：{@code CrossPortalDiggingService.reset()} + {@code CrossPortalContainerSession.reset()}
 * + {@code links.removePair(pairId)} + 方块清回空气并清掉落物。
 */
@GameTestHolder("aeroportal")
public class CrossPortalDigFinishRetryGameTest {

    /** A 侧宽度轴（+X），法向 = axisW x axisH = +Z。与 {@code CrossPortalDiggingGameTest} 同一几何。 */
    private static final Vector3d AXIS_W = new Vector3d(1, 0, 0);

    private static final Vector3d AXIS_H = new Vector3d(0, 1, 0);

    /** 门矩形尺寸：局部 u∈[0,WIDTH]、v∈[0,HEIGHT]。 */
    private static final double WIDTH = 2.0;
    private static final double HEIGHT = 3.0;

    /** 出口门沿 +X 平移的格数。只影响几何，不需要真的在那里盖一扇门。 */
    private static final int PAIR_OFFSET_X = 16;

    /** 眼睛到入口门面的距离（格）。与出口段相加仍在 {@code MAX_BLOCK_REACH}=4.5 内。 */
    private static final double ENTRY_DISTANCE = 1.5;

    /** 眼睛在门矩形里的纵向位置：1.5 落在 [0,3] 中段，避开上下边界。 */
    private static final double EYE_V = 1.5;

    /** 1.5 → 出口 u'=0.5 → 目标列 = B.x，正好是方块中心线（与挖矿夹具同一个 u）。 */
    private static final double EYE_U = 1.5;

    /** {@code Session.accepts} 是「不早于登记值」语义，所以重发时序号只增不减。 */
    private static final int CURRENT_SEQUENCE = 5;

    /**
     * 服务端时间闸容差的<b>镜像</b>。
     *
     * <p>必须与 {@code CrossPortalDiggingService.TIME_GATE_TOLERANCE_TICKS} 同值：本类用它
     * (1) 自证夹具确实能触发时间闸（{@code breakTicks > 容差}），(2) 断言收敛时刻不早于闸允许的时刻。
     * 它是 {@code private}，GameTest 无法读取，所以这里写常量并在此注明来源；实现一旦改动容差，
     * 这里的前提自证会先变红，提示同步（而不是让断言悄悄失去判别力）。
     */
    private static final int TIME_GATE_TOLERANCE_TICKS = 5;

    /** 服务端 {@code estimateBreakTicks} 的夹取区间镜像（见该类常量）。 */
    private static final int MIN_BREAK_TICKS = 1;
    private static final int MAX_BREAK_TICKS = 200;

    /** 真实客户端在本地 {@code breakTicks} 之后的重发周期（tick）。 */
    private static final int RETRY_PERIOD_TICKS = 4;

    /** 客户端重发窗口内的重发次数上限（{@code breakTicks + 40} 里按 4 tick 一次 ≈ 10 次，这里给 12）。 */
    private static final int MAX_RETRIES = 12;

    /** 延时序列的第一个回调：让夹具先过一 tick，避开原版首包的隐式位置重置。 */
    private static final int START_DELAY = 1;

    /**
     * 「等够时间再发一次」用例里 FINISH 的延时（tick）。
     *
     * <p>60 与现有 {@code destroysBlockThroughPortal} / {@code legalFinishDestroysTarget} 同一个保守值：
     * 夹具实测 {@code breakTicks} 约 25，排在 60 之后必然满足 {@code elapsed + 容差 >= breakTicks}。
     */
    private static final int FINISH_DELAY = 60;

    /**
     * 测试自建的区块票据类型。
     *
     * <p>出口格可能落在结构 5x5 足迹之外：{@code validate()} 里 {@code target.isLoaded(pos)} 为假就静默丢包。
     * 两参 {@code TicketType.create(name, comparator)} 的 timeout 为 0（永不过期），比 {@code TicketType.PORTAL}
     * 的 300 tick 更可控；比较器用 {@code ChunkPos::toLong}，与 {@code PLAYER}/{@code FORCED} 一致，
     * 否则同一 key 会被当成两个条目。
     */
    private static final TicketType<ChunkPos> DIG_TICKET =
            TicketType.create("aeroportal_gametest_dig_finish_retry",
                    Comparator.comparingLong(ChunkPos::toLong));

    // ------------------------------------------------------------------ 用例

    /**
     * START 之后<b>同一 tick</b>立刻发 FINISH（{@code elapsed = 0}）：
     * 必须被时间闸拒绝，但<b>会话必须保留</b>，方块必须仍是石头。
     *
     * <p>「保留会话」才是这条用例的判别力所在：把 {@code finish()} 里那句
     * {@code return}（不过闸就返回）改成先 {@code SESSIONS.remove(...)} 再返回，方块和会话计数
     * 在这一刻都看不出差别——但真实链路里客户端之后每 4 tick 的重发就全部落进 {@code no-session}，
     * 方块永远不碎。所以这里断言的是 {@code activeSessions() == 1}，而不仅是「方块没变」。
     *
     * <p>前提自证：夹具算出的 {@code breakTicks} 必须严格大于容差，否则 {@code elapsed = 0} 的 FINISH
     * 本来就会过闸，用例退化成「验证一个不成立的场景」（假绿）。这条前提失败时说明夹具的
     * {@code getDestroyProgress} 输入变了（工具/模式/方块），必须先修夹具。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "dfr1")
    public static void earlyFinishIsRejectedButSessionKept(GameTestHelper helper) {
        Fixture f = fixture(helper);
        try {
            f.send(DigPhase.START, CURRENT_SEQUENCE);
            f.startedTick = f.player.server.getTickCount();
            f.breakTicks = f.estimatedBreakTicks();
            check(helper, CrossPortalDiggingService.activeSessions() == 1,
                    "START 之后必须有且只有一条会话，实际 " + CrossPortalDiggingService.activeSessions()
                            + "（为 0 说明 validate 丢了包，夹具前提不成立）；" + f.diagnose());

            check(helper, f.breakTicks > TIME_GATE_TOLERANCE_TICKS,
                    "前提：夹具算出的 breakTicks=" + f.breakTicks + " 不大于时间闸容差 "
                            + TIME_GATE_TOLERANCE_TICKS + "，elapsed=0 的 FINISH 会直接过闸，"
                            + "本条用例无法验证「拒绝但保留」（夹具：生存 + 下界合金镐 + STONE）；"
                            + f.diagnose());

            // 同一 tick 立刻 FINISH：elapsed = 0，远小于 breakTicks
            f.send(DigPhase.FINISH, CURRENT_SEQUENCE + 1);
            long elapsed = f.player.server.getTickCount() - f.startedTick;
            check(helper, elapsed == 0L,
                    "前提：本条用例要求 START 与 FINISH 在同一 tick 内，实际相隔 " + elapsed + " tick");

            check(helper, CrossPortalDiggingService.activeSessions() == 1,
                    "被时间闸拒绝的 FINISH 把会话删掉了（elapsed=" + elapsed + ", breakTicks="
                            + f.breakTicks + "）：客户端在 breakTicks+40 内每 4 tick 重发 FINISH，"
                            + "会话一删这些重发全部落进 no-session 分支，方块永远不碎——"
                            + "这正是实机「门对面挖半天没反应」的根因；" + f.diagnose());
            check(helper, f.targetState().is(Blocks.STONE),
                    "elapsed=0 的 FINISH 直接挖掉了目标方块（时间闸失效，改包可瞬破）：实际 "
                            + f.targetState() + "；" + f.diagnose());
            helper.succeed();
        } finally {
            cleanup(f);
        }
    }

    /**
     * 按真实客户端的节奏重发 FINISH（每 4 tick 一次，最多 12 次）：最终方块必须变空气、会话必须出表。
     *
     * <p>这条是「客户端重发 + 服务端保留会话」这个组合能收敛的<b>唯一直接证据</b>。它同时守住两条不变式：
     * <ol>
     *   <li><b>每一次没碎的 FINISH 之后会话都还在</b>——服务端实现若在拒绝时删会话，第一次重发后就会红；</li>
     *   <li><b>真正结算的时刻不早于闸允许的时刻</b>（{@code elapsed + 容差 >= breakTicks - 1}）——
     *       否则说明时间闸被绕过了。允许 1 tick 偏差：{@code breakTicks} 是镜像计算的
     *       （服务端私有方法），同 tick 同输入下应逐位相等，留 1 tick 只是不让浮点末位差异变成假红。</li>
     * </ol>
     *
     * <p>收敛后就不再重发：真实客户端的目标变空后也会停止。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 160, batch = "dfr2")
    public static void retriedFinishEventuallyBreaks(GameTestHelper helper) {
        Fixture f = fixture(helper);
        Convergence convergence = new Convergence();
        try {
            helper.runAfterDelay(START_DELAY, guarded(f, () -> {
                f.send(DigPhase.START, CURRENT_SEQUENCE);
                f.startedTick = f.player.server.getTickCount();
                f.breakTicks = f.estimatedBreakTicks();
                check(helper, CrossPortalDiggingService.activeSessions() == 1,
                        "START 之后必须有会话，实际 " + CrossPortalDiggingService.activeSessions()
                                + "（为 0 说明 validate 丢了包，夹具前提不成立）；" + f.diagnose());
                check(helper, f.targetState().is(Blocks.STONE),
                        "START 不许动方块，实际 " + f.targetState());
            }));

            for (int i = 1; i <= MAX_RETRIES; i++) {
                final int attempt = i;
                helper.runAfterDelay(START_DELAY + RETRY_PERIOD_TICKS * i,
                        guarded(f, () -> retryFinish(helper, f, convergence, attempt)));
            }

            helper.runAfterDelay(START_DELAY + RETRY_PERIOD_TICKS * MAX_RETRIES + 10, () -> {
                try {
                    check(helper, convergence.attempt >= 1,
                            "按客户端节奏重发 " + MAX_RETRIES + " 次 FINISH（每 " + RETRY_PERIOD_TICKS
                                    + " tick）后方块仍未碎：breakTicks=" + f.breakTicks
                                    + "，最后一次重发时 elapsed=" + convergence.lastElapsed
                                    + "，会话数=" + CrossPortalDiggingService.activeSessions()
                                    + "——「重发 + 保留会话」这条组合没有收敛；" + f.diagnose());
                    check(helper, f.targetState().isAir(),
                            "方块必须变空气，实际 " + f.targetState() + "；" + f.diagnose());
                    check(helper, CrossPortalDiggingService.activeSessions() == 0,
                            "结算成功后会话必须出表，实际还剩 "
                                    + CrossPortalDiggingService.activeSessions());
                    helper.succeed();
                } finally {
                    cleanup(f);
                }
            });
        } catch (RuntimeException | Error failure) {
            cleanup(f);
            throw failure;
        }
    }

    /**
     * START 之后等够 tick（{@code FINISH_DELAY = 60}）再发<b>一次</b> FINISH：必须成功。
     *
     * <p>与上一条互补：上一条证明「重发能收敛」，这条证明「时间推进本身就能让单发过闸」——
     * 两者一起排除了「收敛只是因为某次重发恰好落在闸后」的解释。
     *
     * <p>前提自证：{@code breakTicks - 容差 <= 实际等待的 tick 数}，否则这条用例会因为「等得还不够久」
     * 而假红，失败信息里直接给出实际 {@code breakTicks}，便于把夹具问题和产品问题分开。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 160, batch = "dfr3")
    public static void finishAfterToleranceBreaks(GameTestHelper helper) {
        Fixture f = fixture(helper);
        try {
            helper.runAfterDelay(START_DELAY, guarded(f, () -> {
                f.send(DigPhase.START, CURRENT_SEQUENCE);
                f.startedTick = f.player.server.getTickCount();
                f.breakTicks = f.estimatedBreakTicks();
                check(helper, CrossPortalDiggingService.activeSessions() == 1,
                        "START 之后必须有会话，实际 " + CrossPortalDiggingService.activeSessions()
                                + "（为 0 说明 validate 丢了包，夹具前提不成立）；" + f.diagnose());
                int budget = FINISH_DELAY - START_DELAY;
                check(helper, f.breakTicks - TIME_GATE_TOLERANCE_TICKS <= budget,
                        "前提：breakTicks=" + f.breakTicks + " 减去容差 " + TIME_GATE_TOLERANCE_TICKS
                                + " 仍大于本条用例的等待预算 " + budget + " tick，FINISH 会被时间闸拒绝，"
                                + "用例会假红；" + f.diagnose());
            }));

            helper.runAfterDelay(FINISH_DELAY, guarded(f, () -> {
                long elapsed = f.player.server.getTickCount() - f.startedTick;
                check(helper, elapsed + TIME_GATE_TOLERANCE_TICKS >= f.breakTicks,
                        "前提：FINISH 时刻 elapsed=" + elapsed + " 仍未过闸（breakTicks=" + f.breakTicks
                                + "），延时给少了；" + f.diagnose());
                f.send(DigPhase.FINISH, CURRENT_SEQUENCE + 1);
            }));

            helper.runAfterDelay(FINISH_DELAY + 10, () -> {
                try {
                    check(helper, f.targetState().isAir(),
                            "等够 " + FINISH_DELAY + " tick 后单发 FINISH 仍未挖掉目标方块，实际 "
                                    + f.targetState() + "（breakTicks=" + f.breakTicks
                                    + "）——时间闸过了却没结算，说明被拒绝的是重校验而不是闸；"
                                    + f.diagnose());
                    check(helper, CrossPortalDiggingService.activeSessions() == 0,
                            "结算成功后会话必须出表，实际还剩 "
                                    + CrossPortalDiggingService.activeSessions());
                    helper.succeed();
                } finally {
                    cleanup(f);
                }
            });
        } catch (RuntimeException | Error failure) {
            cleanup(f);
            throw failure;
        }
    }

    /**
     * 没有 START 直接发 FINISH：必须被忽略——方块不变、会话表不增。
     *
     * <p>光断言「方块没变」有假绿风险：夹具不合法时 {@code validate()} 会让任何 FINISH 都什么都不做。
     * 所以补一步正向对照——同一份 payload 先 START 必须登记成功（会话数 1），再 ABORT 收尾，
     * 于是「没变」只能归因于「没有会话」这条判定。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "dfr4")
    public static void staleFinishWithoutSessionIsIgnored(GameTestHelper helper) {
        Fixture f = fixture(helper);
        try {
            check(helper, CrossPortalDiggingService.activeSessions() == 0, "用例起点必须没有残留会话");

            f.send(DigPhase.FINISH, CURRENT_SEQUENCE);
            check(helper, CrossPortalDiggingService.activeSessions() == 0,
                    "无会话的 FINISH 不能凭空建表，实际 " + CrossPortalDiggingService.activeSessions());
            check(helper, f.targetState().is(Blocks.STONE),
                    "无会话的 FINISH 破坏了方块（伪造完成得逞），实际 " + f.targetState() + "；"
                            + f.diagnose());

            // 正向对照：同一份 payload、同一个玩家，补一次 START 就能登记 → 上面的「没变」不是因为夹具不合法
            f.send(DigPhase.START, CURRENT_SEQUENCE);
            check(helper, CrossPortalDiggingService.activeSessions() == 1,
                    "对照失败：同一 payload 的 START 也登记不上，夹具前提不成立；" + f.diagnose());
            check(helper, f.targetState().is(Blocks.STONE),
                    "START 不许动方块，实际 " + f.targetState());
            f.send(DigPhase.ABORT, CURRENT_SEQUENCE);
            check(helper, CrossPortalDiggingService.activeSessions() == 0,
                    "ABORT 之后会话必须清空，实际还剩 " + CrossPortalDiggingService.activeSessions());
            helper.succeed();
        } finally {
            cleanup(f);
        }
    }

    // ------------------------------------------------------------------ 夹具

    /**
     * 建一对同维度门 + 一个真实 {@link ServerPlayer} + 一个合法的挖掘目标（生存 + 下界合金镐）。
     *
     * <p>构造过程中任何一步失败都会先把自己造出来的东西拆干净再抛出，否则一次失败的构造会把门记录、
     * 假玩家和残留方块留在同一个服务端里，污染后续用例。
     */
    private static Fixture fixture(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        MinecraftServer server = level.getServer();
        PortalLinkManager links = AeroPortals.links();
        check(helper, links != null, "portal link manager not initialised");

        BlockPos base = helper.absolutePos(new BlockPos(1, 1, 1));
        int ax = base.getX();
        int ay = base.getY();
        int az = base.getZ();
        int bx = ax + PAIR_OFFSET_X;

        PortalLinkManager.PortalPair pair = links.createPair(
                PortalEndpoint.world(new Vector3d(ax, ay, az), AXIS_W, AXIS_H, WIDTH, HEIGHT),
                PortalEndpoint.world(new Vector3d(bx, ay, az), AXIS_W, AXIS_H, WIDTH, HEIGHT),
                level.dimension(), level.dimension());

        BlockPos target = targetFor(bx, ay, az, EYE_U);
        ChunkPos targetChunk = new ChunkPos(target.getX() >> 4, target.getZ() >> 4);

        ServerPlayer player = null;
        EmbeddedChannel channel = null;
        try {
            // 出口格可能落在结构之外的相邻区块：显式加载 + 自建票据，再放一个「探针方块」自证前提
            level.getChunk(targetChunk.x, targetChunk.z);
            level.getChunkSource().addRegionTicket(DIG_TICKET, targetChunk, 2, targetChunk);
            // 出口点到目标方块之间的那一格必须空气：射线起点正落在它的最小边界上，
            // 若那格是实心方块，原版 clip 会以距离 0 命中它，validate 里「必须正好命中上报坐标」就过不去
            level.setBlockAndUpdate(target.offset(0, 0, -1), Blocks.AIR.defaultBlockState());
            level.setBlockAndUpdate(target, Blocks.STONE.defaultBlockState());
            check(helper, level.isLoaded(target) && level.getBlockState(target).is(Blocks.STONE),
                    "前提：目标方块必须落在已加载区块里，否则 validate 的 isLoaded 会静默丢包，实际 "
                            + level.getBlockState(target) + " loaded=" + level.isLoaded(target));

            GameProfile profile = new GameProfile(UUID.randomUUID(), "APDigRetry");
            player = new ServerPlayer(server, level, profile, ClientInformation.createDefault());
            RecordingConnection connection = new RecordingConnection();
            channel = new EmbeddedChannel(connection);
            // 与 PortalTeleportGameTest 一致：模拟一个完成协商的 modded 客户端，
            // 避免真实追踪包在 checkPacket 处失败
            NetworkRegistry.configureMockConnection(connection);
            ServerGamePacketListenerImpl listener = new ServerGamePacketListenerImpl(server, connection, player,
                    CommonListenerCookie.createInitial(profile, false));
            level.addNewPlayer(player);
            listener.tick();
            connection.packets.clear();

            // 先定眼位、再反推脚位：getEyeHeight() 是运行时字段，硬编码 1.62 会让前提随版本漂移
            double eyeY = ay + EYE_V;
            player.setPos(ax + EYE_U, eyeY - player.getEyeHeight(), az + ENTRY_DISTANCE);
            player.setYRot(180.0F);   // yaw 180 = 朝 -Z，正对法向 +Z 的背面
            player.setXRot(0.0F);     // 水平视线，v 才等于 EYE_V
            player.setNoGravity(true);
            player.setDeltaMovement(0.0, 0.0, 0.0);
            // 下界合金镐：石头 breakTicks 落在 5..30（远大于 5 tick 容差），既能触发时间闸，
            // 又不会把延时序列拖到超时；空手是数十到上百 tick，60 tick 的等待就不够了。
            player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.NETHERITE_PICKAXE));
            // 时间闸只对非创造生效：夹具必须是生存模式，否则本条类测的闸根本不会被调用
            check(helper, !player.gameMode.isCreative() && !player.isSpectator() && !player.noPhysics,
                    "前提：本测试要求原版生存破坏语义，实际 gameMode="
                            + player.gameMode.getGameModeForPlayer() + " spectator=" + player.isSpectator()
                            + " noPhysics=" + player.noPhysics);

            Fixture fixture = new Fixture(level, links, pair, player, channel, target, targetChunk);
            assertAimPremise(helper, fixture);
            return fixture;
        } catch (RuntimeException | Error failure) {
            try {
                if (player != null) {
                    player.discard();
                    player.getTextFilter().leave();
                }
            } finally {
                try {
                    if (channel != null) {
                        channel.finishAndReleaseAll();
                    }
                } finally {
                    try {
                        links.removePair(pair.pairId());
                    } finally {
                        level.getChunkSource().removeRegionTicket(DIG_TICKET, targetChunk, 2, targetChunk);
                        level.setBlockAndUpdate(target, Blocks.AIR.defaultBlockState());
                        level.setBlockAndUpdate(target.offset(0, 0, -1), Blocks.AIR.defaultBlockState());
                    }
                }
            }
            throw failure;
        }
    }

    /**
     * 目标方块：入口 {@code u} 经 {@code (u,v,d) -> (width-u, v, -d)} 映射后那一列。
     *
     * <p>出口点 z = B.z + 0、沿 +Z 前进，所以目标格在 {@code B.z + 1}；出口 v = 1.5 落在
     * {@code B.y + 1} 那一行；横向由 {@code width - eyeU = 0.5} 决定，落在 {@code B.x} 的中心线上。
     */
    private static BlockPos targetFor(int bx, int by, int bz, double eyeU) {
        double exitU = WIDTH - eyeU;
        int column = bx + (int) Math.floor(exitU);
        return new BlockPos(column, by + 1, bz + 1);
    }

    /**
     * 自证几何前提：视线真的穿过门洞、出口点落在出口门面内、出口射线正好命中目标格、两段预算成立。
     *
     * <p>这四条正是 {@code validate()} 里最容易「静默丢包」的地方。少了这段自证，一次前提回归会表现成
     * 「所有用例都说方块没变」，而不是一条能直接读出原因的失败。
     */
    private static void assertAimPremise(GameTestHelper helper, Fixture f) {
        Vec3 eye = f.player.getEyePosition();
        Vec3 look = f.player.getLookAngle();
        PortalGeometry src = f.pair.forward().a().resolve(f.links.frameProvider());
        PortalGeometry dst = f.pair.forward().b().resolve(f.links.frameProvider());
        Optional<CrossPortalRay.Hit> found = CrossPortalRay.find(f.pair.forward(), true, src, dst,
                new Vector3d(eye.x, eye.y, eye.z), new Vector3d(look.x, look.y, look.z),
                CrossPortalReach.MAX_BLOCK_REACH);
        check(helper, found.isPresent(),
                "前提：视线没有穿过门洞（eye=" + eye + " look=" + look + "），START 会被 validate 静默丢弃");
        CrossPortalRay.Hit hit = found.get();
        check(helper, Math.abs(hit.entryDistance() - ENTRY_DISTANCE) < 1e-6,
                "前提：眼睛到门面的距离应为 " + ENTRY_DISTANCE + "，实际 " + hit.entryDistance());
        // exitPoint 按定义落在出口门平面上，而目标方块在门平面外 1 格：
        // 真正要自证的是「出口点仍在出口门矩形内」且「从出口点沿出口方向的射线正好打到目标格」
        check(helper, Math.abs(dst.signedDistance(hit.exitPoint())) < 1e-6,
                "前提：出口点必须落在出口门平面上，实际有符号距离 " + dst.signedDistance(hit.exitPoint()));
        Vector3d exitLocal = dst.toLocal(hit.exitPoint());
        check(helper, dst.containsLocal(exitLocal.x, exitLocal.y),
                "前提：出口点必须落在出口门矩形内，实际局部坐标 " + exitLocal);
        Vec3 rayFrom = new Vec3(hit.exitPoint().x, hit.exitPoint().y, hit.exitPoint().z);
        Vec3 rayTo = rayFrom.add(hit.exitDirection().x * hit.remainingReach(),
                hit.exitDirection().y * hit.remainingReach(), hit.exitDirection().z * hit.remainingReach());
        net.minecraft.world.phys.BlockHitResult exitHit = f.level.clip(
                new net.minecraft.world.level.ClipContext(rayFrom, rayTo,
                        net.minecraft.world.level.ClipContext.Block.OUTLINE,
                        net.minecraft.world.level.ClipContext.Fluid.NONE, f.player));
        check(helper, exitHit.getType() == net.minecraft.world.phys.HitResult.Type.BLOCK
                        && exitHit.getBlockPos().equals(f.target),
                "前提：出口侧射线必须正好命中目标格 " + f.target + "，实际 " + exitHit.getBlockPos()
                        + " type=" + exitHit.getType() + "；出口点 " + hit.exitPoint()
                        + " 方向 " + hit.exitDirection() + " 剩余 " + hit.remainingReach());
        CrossPortalReach.Budget budget = CrossPortalReach.evaluate(
                new Vector3d(eye.x, eye.y, eye.z), hit.entryPoint(), hit.exitPoint(), center(f.target),
                CrossPortalReach.MAX_BLOCK_REACH);
        check(helper, budget.ok(), "前提：触及预算不成立 entry=" + budget.entryDistance()
                + " exit=" + budget.exitDistance() + " limit=" + budget.limit());
    }

    /**
     * 一次「重发 FINISH」：发出去，然后按「碎没碎」分别断言。
     *
     * <p>两条分支各守一条不变式：
     * <ul>
     *   <li><b>碎了</b> → 结算时刻不得早于时间闸允许的时刻（否则闸被绕过），且会话必须出表；</li>
     *   <li><b>没碎</b> → 会话必须还在。这是「拒绝但保留」的直接断言：若实现把会话删了，
     *       这一发之后客户端的所有重发都会落进 no-session，方块永远不碎。</li>
     * </ul>
     */
    private static void retryFinish(GameTestHelper helper, Fixture f, Convergence convergence, int attempt) {
        if (convergence.attempt >= 0) {
            // 已收敛：真实客户端在目标变空后也不再重发
            return;
        }
        long elapsed = f.player.server.getTickCount() - f.startedTick;
        convergence.lastElapsed = elapsed;
        f.send(DigPhase.FINISH, CURRENT_SEQUENCE + attempt);
        BlockState after = f.targetState();
        if (after.isAir()) {
            convergence.attempt = attempt;
            // 允许 1 tick 偏差：breakTicks 是镜像计算的（服务端方法是 private），同 tick 同输入下
            // 应逐位相等，留 1 tick 只是不让浮点末位差异变成假红
            check(helper, elapsed + TIME_GATE_TOLERANCE_TICKS + 1 >= f.breakTicks,
                    "第 " + attempt + " 次重发（elapsed=" + elapsed + ", breakTicks=" + f.breakTicks
                            + "）就把方块挖掉了：结算时刻早于时间闸允许的时刻（elapsed+容差 >= breakTicks），"
                            + "改包可瞬破；" + f.diagnose());
            check(helper, CrossPortalDiggingService.activeSessions() == 0,
                    "第 " + attempt + " 次重发结算成功后会话必须出表，实际还剩 "
                            + CrossPortalDiggingService.activeSessions());
            return;
        }
        check(helper, CrossPortalDiggingService.activeSessions() == 1,
                "第 " + attempt + " 次重发后会话被删了（elapsed=" + elapsed + ", breakTicks="
                        + f.breakTicks + "，方块仍是 " + after + "）：时间闸没过时必须保留会话，"
                        + "否则客户端后续重发全部落进 no-session，方块永远不碎；" + f.diagnose());
    }

    private static Vector3d center(BlockPos pos) {
        return new Vector3d(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
    }

    /**
     * 带消息的断言。
     *
     * <p>不直接用 {@code helper.assertTrue}：它的重载在不同版本间不一致（第二个参数有时是
     * 失败前等待的 tick 数而不是消息），传字符串会编译失败。自己抛 {@link AssertionError}
     * 既能带消息，又不依赖具体重载。与 {@code CrossPortalDiggingGameTest#check} 同一范式。
     */
    private static void check(GameTestHelper helper, boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    /**
     * 延时回调的「失败也清场」包装。
     *
     * <p>GameTest 的延时序列在某一步抛异常后不会继续，挂在最后一步的清场回调就永远不执行；
     * 这里把清场提前到异常路径上，保证失败用例不会把门、会话或方块留给下一个用例。
     */
    private static Runnable guarded(Fixture f, Runnable body) {
        return () -> {
            try {
                body.run();
            } catch (RuntimeException | Error failure) {
                cleanup(f);
                throw failure;
            }
        };
    }

    /**
     * 用例收尾的四件事，缺一件就会污染后续用例：
     * 两张按玩家存的静态表、进程内的门表、以及世界里的方块与掉落物。
     *
     * <p>幂等：延时回调的异常路径与最后的 finally 都会调用它。
     */
    private static void cleanup(Fixture f) {
        try {
            CrossPortalDiggingService.reset();
            CrossPortalContainerSession.reset();
        } finally {
            try {
                f.links.removePair(f.pair.pairId());
            } finally {
                try {
                    f.restore();
                } finally {
                    f.close();
                }
            }
        }
    }

    /** 一次重发序列的收敛证据：第几次重发把方块挖掉了、那一发的 elapsed。 */
    private static final class Convergence {

        /** 收敛时的重发序号（1 起），-1 表示整段序列都没收敛。 */
        private int attempt = -1;

        /** 最后一次重发时的 elapsed，只用于失败诊断。 */
        private long lastElapsed = -1L;
    }

    /** 一次挖掘夹具的全部句柄；{@code restore()} / {@code close()} 都幂等。 */
    private static final class Fixture {

        private final ServerLevel level;
        private final PortalLinkManager links;
        private final PortalLinkManager.PortalPair pair;
        private final ServerPlayer player;
        private final EmbeddedChannel channel;
        private final BlockPos target;
        private final ChunkPos targetChunk;

        /** START 那一刻服务端的 tick（用于算 elapsed）；未发过 START 时无意义。 */
        private long startedTick = -1L;

        /** START 那一刻的 {@code breakTicks} 镜像值（服务端方法是 private，这里按同一公式复算）。 */
        private int breakTicks = -1;

        private boolean restored;
        private boolean closed;

        private Fixture(ServerLevel level, PortalLinkManager links, PortalLinkManager.PortalPair pair,
                        ServerPlayer player, EmbeddedChannel channel, BlockPos target, ChunkPos targetChunk) {
            this.level = level;
            this.links = links;
            this.pair = pair;
            this.player = player;
            this.channel = channel;
            this.target = target;
            this.targetChunk = targetChunk;
        }

        /** 走网络层最终调用的那个方法，而不是另造一条客户端路径。 */
        private void send(DigPhase phase, int sequence) {
            CrossPortalDiggingService.handle(this.player,
                    new CrossPortalDigPayload(this.pair.forward().id(), true, this.target,
                            Direction.NORTH, phase, sequence));
        }

        private BlockState targetState() {
            return this.level.getBlockState(this.target);
        }

        /**
         * 复算服务端 {@code estimateBreakTicks} 的结果。
         *
         * <p>公式与常量逐行镜像 {@code CrossPortalDiggingService#estimateBreakTicks}：{@code getDestroyProgress}
         * 的倒数即所需 tick 数，夹到 [{@link #MIN_BREAK_TICKS}, {@link #MAX_BREAK_TICKS}]。
         * 服务端那个方法是 private，GameTest 读不到；镜像的用途只有两个——自证夹具能触发时间闸、
         * 以及断言收敛时刻不早于闸允许的时刻。
         */
        private int estimatedBreakTicks() {
            BlockState state = targetState();
            float progress = state.getDestroyProgress(this.player, this.level, this.target);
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

        /** 目标方块、射线起点那一格、掉落物一起清掉，并释放自建票据。幂等。 */
        private void restore() {
            if (this.restored) {
                return;
            }
            this.restored = true;
            this.level.getChunkSource().removeRegionTicket(DIG_TICKET, this.targetChunk, 2, this.targetChunk);
            this.level.setBlockAndUpdate(this.target, Blocks.AIR.defaultBlockState());
            this.level.setBlockAndUpdate(this.target.offset(0, 0, -1), Blocks.AIR.defaultBlockState());
            for (ItemEntity drop : this.level.getEntitiesOfClass(ItemEntity.class,
                    new AABB(this.target).inflate(2.0))) {
                drop.discard();
            }
        }

        private void close() {
            if (this.closed) {
                return;
            }
            this.closed = true;
            try {
                this.player.discard();
                this.player.getTextFilter().leave();
            } finally {
                this.channel.finishAndReleaseAll();
            }
        }

        /** 失败诊断：把「方块为什么没碎」的每一环都打出来，便于区分夹具坏了与产品坏了。 */
        private String diagnose() {
            return "target=" + this.target + " state=" + targetState()
                    + " breakTicks=" + this.breakTicks + " startedTick=" + this.startedTick
                    + " nowTick=" + this.player.server.getTickCount()
                    + " sessions=" + CrossPortalDiggingService.activeSessions()
                    + " link=" + this.pair.forward().id()
                    + " alive=" + this.links.get(this.pair.forward().id()).isPresent()
                    + " eye=" + this.player.getEyePosition()
                    + " look=" + this.player.getLookAngle()
                    + " reach=" + CrossPortalReach.clampLimit(this.player.blockInteractionRange())
                    + " hand=" + this.player.getMainHandItem().getItem();
        }
    }

    /**
     * 只记录出站包的连接：真实 {@link Connection} 子类，因此监听器与 {@code gameMode} 的发送路径都照常工作。
     *
     * <p>记录本身不参与断言（裂纹包发给的是追踪该区块的玩家，夹具里没有追踪关系），
     * 留着是为了排障时能看到「服务端到底发了什么」。
     */
    private static final class RecordingConnection extends Connection {

        private final List<Packet<?>> packets = new ArrayList<>();

        private RecordingConnection() {
            super(PacketFlow.SERVERBOUND);
        }

        @Override
        public void send(Packet<?> packet, PacketSendListener listener, boolean flush) {
            this.packets.add(packet);
        }
    }
}
