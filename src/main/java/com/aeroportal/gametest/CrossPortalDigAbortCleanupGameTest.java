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
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.network.registration.NetworkRegistry;
import org.joml.Vector3d;

/**
 * 隔门挖掘的 <b>中断与清理</b>：会话表在 ABORT / 门被拆 / 玩家下线 / PROGRESS 自愈 / reset 五条路径上
 * 是否真的收干净，以及收干净的过程中<b>绝不</b>误伤方块。
 *
 * <h2>本类与 {@code CrossPortalDiggingGameTest} 的分工</h2>
 * <p>那个类覆盖「会话生命周期」的全景（含 FINISH 的时间闸与真实破坏）；本类只盯一件事：
 * <b>中断路径的清理</b>。两条收益：
 * <ul>
 *   <li>这五条路径都是「什么都没发生」型的断言，是最容易变成假绿的形态。每条都自带前提自证
 *       （先证明 START 真的登记了会话、门记录真的被删掉了），失败时能直接区分「夹具坏了」与「产品坏了」。</li>
 *   <li>它们全部<b>同步</b>执行，不需要 {@code runAfterDelay}——不碰时间闸、不发 FINISH，
 *       于是也没有「延时回调抛异常直接崩服」的那条风险路径（见下）。</li>
 * </ul>
 *
 * <h2>为什么断言是 {@code activeSessions()} + 方块状态</h2>
 * <p>裂纹阶段（{@code level.destroyBlockProgress} 的 {@code 0..9}）只存在于 {@code ChunkMap} 的
 * 广播路径上，发给的是「追踪该区块的玩家」。GameTest 夹具里没有任何真实追踪连接，所以裂纹
 * <b>读不回来</b>。这里断言的是它的<b>前置条件</b>：会话已出表。在实现里
 * {@code SESSIONS.remove(...)} 与 {@code clearCracks(...)} 在 {@code abort} / {@code onPlayerRemoved} /
 * {@code progress} 的自愈分支里都是同一个原子步骤，因此「出表」等价于「裂纹已发 {@code -1}」。
 * 这是降级断言，每个用例的注释里都会再说明一次。
 *
 * <h2>夹具几何（照抄 {@code CrossPortalDiggingGameTest}，不另造一套）</h2>
 * <pre>
 *   门 A: origin=(ax, ay, az)  axisW=+X axisH=+Y  W=2 H=3  normal=+Z
 *   门 B: origin=(ax+16, ay, az) 同轴同尺寸（不需要真的盖门框，只需几何）
 *   玩家: 眼 (ax+u, ay+1.5, az+1.5)，脚 = 眼 - getEyeHeight()，yaw=180（朝 -Z），pitch=0
 *   映射 (u,v,d) -> (W-u, v, -d)：入口 u=1.5 -> 出口 u'=0.5 -> 目标列 ax+16
 *                              入口 u=0.5 -> 出口 u'=1.5 -> 目标列 ax+17
 *   目标格 = (ax+16+floor(W-u), ay+1, az+1)，出口段距离 1.5，入口段 1.5，合计 3.0 <= 4.5
 * </pre>
 * <p>两条 {@code u} 都落在方块中心线上（0.5 / 1.5），既避开两格的公共面，又互为不同方块——
 * {@code resetClearsEverything} 需要「两个玩家挖两格不同的方块」，否则表长恒为 1。
 *
 * <h2>三条硬约束</h2>
 * <ol>
 *   <li><b>落点由眼位反推</b>：{@code getEyeHeight()} 是运行时字段，硬编码 1.62 会让整条几何前提
 *       随版本漂移。</li>
 *   <li><b>目标区块必须显式加载并自证</b>：GameTest 结构摆在 ±7.2M 的随机坐标上，
 *       {@code validate()} 里 {@code target.isLoaded(pos)} 为假就静默丢包。这里先 {@code getChunk}
 *       再挂一张自建票据，最后把目标格本身当「探针方块」读回来证明前提成立。</li>
 *   <li><b>禁止 {@code setChunkForced}</b>：强制加载会跨用例残留，用 {@code addRegionTicket} +
 *       {@code removeRegionTicket} 成对出现才可逆。</li>
 * </ol>
 *
 * <h2>模板</h2>
 * <p>{@code @GameTest(template = "portal_platform")} 由 NeoForge 按「类名小写 + '.' + 模板名」拼成
 * {@code aeroportal:crossportaldigabortcleanupgametest.portal_platform}，资源目录里必须有同名 nbt
 * （已就绪）。少了它会直接 {@code IllegalStateException: Missing test structure} 崩掉整个 GameTestServer。
 *
 * <h2>为什么每个用例一个独立 {@code batch}</h2>
 * <p>{@code CrossPortalDiggingService.SESSIONS} 是<b>进程级静态表</b>，而同一 batch 内的 GameTest
 * 是并行 tick 的。同 batch 会让 {@code activeSessions()} 读到别人的会话，所有计数断言当场失去意义。
 * 一个用例一个 batch ⇒ 串行 ⇒ 计数可复现。前缀 {@code digabort} 在本仓库内唯一，避免与
 * {@code CrossPortalDiggingGameTest} 的 {@code dig1..dig7} 撞车。
 *
 * <h2>清场纪律</h2>
 * <p>每个用例的 {@code finally} 都走 {@link #cleanup}：{@code CrossPortalDiggingService.reset()} +
 * {@code CrossPortalContainerSession.reset()} + {@code links.removePair(pairId)} + 目标格与射线起点格
 * 清回空气 + 清掉落物 + 释放自建票据 + 丢弃假玩家与网络通道。漏一样就会污染后续用例
 * （尤其是静态会话表和全局门表）。
 */
@GameTestHolder("aeroportal")
public class CrossPortalDigAbortCleanupGameTest {

    /** 两侧共用的宽度轴（+X），法向 = axisW x axisH = +Z。 */
    private static final Vector3d AXIS_W = new Vector3d(1, 0, 0);

    /** 高度轴（+Y）。 */
    private static final Vector3d AXIS_H = new Vector3d(0, 1, 0);

    /** 门矩形尺寸：局部 u∈[0,WIDTH]、v∈[0,HEIGHT]。 */
    private static final double WIDTH = 2.0;
    private static final double HEIGHT = 3.0;

    /**
     * 出口门沿 +X 平移的格数。
     *
     * <p>只影响几何，不需要真的在那里盖一扇门——{@code validate()} 读的是 {@code PortalLink}
     * 里登记的 {@link PortalGeometry}，与那个位置有没有门框方块无关。取 16 是为了让目标列
     * 离入口门足够远，同时仍落在结构 5x5 足迹内（足迹外的区块不在强制加载集合里，
     * 冷世界下 {@code setBlockAndUpdate} 会触发随机远坐标的同步区块生成）。
     */
    private static final int PAIR_OFFSET_X = 16;

    /** 眼睛到入口门面的距离（格）。与出口段 1.5 相加 = 3.0，仍在 {@code MAX_BLOCK_REACH}=4.5 内。 */
    private static final double ENTRY_DISTANCE = 1.5;

    /** 眼睛在门矩形里的纵向位置：1.5 落在 [0,3] 中段，避开上下边界。 */
    private static final double EYE_V = 1.5;

    /**
     * 眼睛在门矩形里的横向位置（入口 {@code u}）。
     *
     * <p>1.5 → 出口 {@code u'=0.5} → 目标列 = B.x；0.5 → 出口 {@code u'=1.5} → 目标列 = B.x+1。
     * 两者都是方块中心线，且互为不同方块，正好给 {@code resetClearsEverything} 造两个不同目标。
     */
    private static final double EYE_U_PRIMARY = 1.5;
    private static final double EYE_U_SECONDARY = 0.5;

    /**
     * 登记的序号。
     *
     * <p>{@code Session.accepts(pos, candidateSequence)} 的语义是
     * {@code pos.equals(candidate) && candidateSequence >= sequence}，即「<b>不早于</b>登记值」而不是
     * 「严格递增」。所以合法包既可以是同一个序号（客户端整段复用），也可以是更大的序号。
     * 本类统一用 {@link #CURRENT_SEQUENCE} 发合法包，用 {@link #STALE_SEQUENCE} 造旧包。
     */
    private static final int CURRENT_SEQUENCE = 5;

    /** 小于 {@link #CURRENT_SEQUENCE} 的序号：会被 {@code accepts} 拒掉。 */
    private static final int STALE_SEQUENCE = 1;

    /**
     * 测试自建的区块票据类型。
     *
     * <p>两参 {@code TicketType.create(name, comparator)} 的 timeout 是 0（永不过期），比
     * {@code TicketType.PORTAL} 的 300 tick 超时更可控；比较器用 {@code ChunkPos::toLong}，
     * 与 {@code PLAYER}/{@code FORCED} 一致，否则同一 key 会被当成两个条目。
     * 名字特意与 {@code CrossPortalDiggingGameTest} 的不同：票据按 (类型, 区块) 记，
     * 两个类各自成对增删，互不干扰。
     */
    private static final TicketType<ChunkPos> DIG_TICKET =
            TicketType.create("aeroportal_gametest_digabort", Comparator.comparingLong(ChunkPos::toLong));

    /**
     * 带消息的断言。
     *
     * <p>不直接用 {@code helper.assertTrue}：它的重载在不同版本间不一致（第二个参数有时是
     * 「失败前等待的 tick 数」而不是消息），传字符串会编译失败。自己抛 {@link AssertionError}
     * 既能带消息，又不依赖具体重载。与 {@code PortalTeleportGameTest#check} 同一范式。
     *
     * <p><b>注意：</b>断言失败会从 tick 回调一路冒到 {@code GameTestServer} 的主循环。
     * 本类所有用例都是同步的（无 {@code runAfterDelay}），失败点就在方法体内，
     * {@code finally} 一定能跑到，所以不会留下脏状态。
     */
    private static void check(GameTestHelper helper, boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static Vector3d center(BlockPos pos) {
        return new Vector3d(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
    }

    // ------------------------------------------------------------------ 用例

    /**
     * ABORT 必须让会话出表，且<b>绝不</b>动方块——「松手 / 移开准星」不能变成一次挖掘。
     *
     * <p>前提自证：START 之后 {@code activeSessions()} 必须是 1。若 START 被 {@code validate()}
     * 静默丢弃，后面的「ABORT 之后还是 0」在任何实现下都成立，这条用例就退化成空断言。
     *
     * <p>降级断言：裂纹收回读不回来（见类注释），这里断言 {@code abort} 里与 {@code clearCracks}
     * 同一步的「会话出表」。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 60, batch = "digabort1")
    public static void abortClearsSession(GameTestHelper helper) {
        Fixture f = fixture(helper, EYE_U_PRIMARY);
        try {
            check(helper, CrossPortalDiggingService.activeSessions() == 0,
                    "用例起点必须没有残留会话，实际 " + CrossPortalDiggingService.activeSessions()
                            + "（前一条用例没清干净）");

            f.send(DigPhase.START, CURRENT_SEQUENCE);
            check(helper, CrossPortalDiggingService.activeSessions() == 1,
                    "START 之后必须有且只有一条会话，实际 " + CrossPortalDiggingService.activeSessions()
                            + "（为 0 说明 validate 丢了包，夹具前提不成立）");
            check(helper, f.targetState().is(Blocks.STONE),
                    "START 只登记会话，不许动方块，实际 " + f.targetState());

            f.send(DigPhase.ABORT, CURRENT_SEQUENCE);
            check(helper, CrossPortalDiggingService.activeSessions() == 0,
                    "ABORT 之后会话必须清空，实际还剩 " + CrossPortalDiggingService.activeSessions());
            check(helper, f.targetState().is(Blocks.STONE),
                    "ABORT 不许破坏目标方块，实际 " + f.targetState());
            helper.succeed();
        } finally {
            cleanup(f);
        }
    }

    /**
     * 门在挖掘途中被移除后，ABORT 仍然必须能收尾：会话出表、方块不动。
     *
     * <p>这条覆盖「玩家先松手、服务端那边门已经没了」的真实时序。若 {@code abort} 依赖门记录
     * 才能找到会话（例如按 {@code linkId} 反查 {@code PortalLinkManager}），门被删后就会留下一条
     * 永远结束不了的会话；后续 {@code START} 被它顶掉（{@code start()} 会先按 ABORT 收尾旧会话，
     * 所以表现为「偶尔丢一次进度」而不是硬失败——更难查）。
     *
     * <p>门记录真的消失这一步单独断言：只写 {@code removePair(...)} 而不检查返回值，
     * 万一 id 传错，这条用例测的就变成「门还在时 ABORT 能不能用」，与标题无关。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 60, batch = "digabort2")
    public static void abortAfterPortalRemoval(GameTestHelper helper) {
        Fixture f = fixture(helper, EYE_U_PRIMARY);
        try {
            f.send(DigPhase.START, CURRENT_SEQUENCE);
            check(helper, CrossPortalDiggingService.activeSessions() == 1,
                    "START 之后必须有会话，实际 " + CrossPortalDiggingService.activeSessions());

            check(helper, f.links.removePair(f.pair.pairId()) == 2,
                    "前提：拆一对双向门应删掉 2 条记录");
            check(helper, f.links.get(f.pair.forward().id()).isEmpty(),
                    "前提：门记录必须真的从管理器里消失，否则下面测的不是「门已移除」路径");

            f.send(DigPhase.ABORT, CURRENT_SEQUENCE);
            check(helper, CrossPortalDiggingService.activeSessions() == 0,
                    "门已移除时 ABORT 仍必须清空会话，实际还剩 "
                            + CrossPortalDiggingService.activeSessions());
            check(helper, f.targetState().is(Blocks.STONE),
                    "门已移除时 ABORT 不许破坏方块，实际 " + f.targetState());
            helper.succeed();
        } finally {
            cleanup(f);
        }
    }

    /**
     * 玩家下线（实体被移除）时必须丢会话，否则那张表会按 UUID 一直涨到停服。
     *
     * <p>{@code SESSIONS} 的键是 {@code UUID}，所以条目数被玩家数封顶——「泄漏」在内存上是有界的。
     * 真正的问题是<b>行为</b>：留着旧会话会让该玩家下一次 {@code START} 先走一遍 ABORT 收尾，
     * 并且裂纹可能停在别人屏幕上（{@code destroyBlockProgress} 的 {@code -1} 只有显式发才会消失）。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 60, batch = "digabort3")
    public static void playerRemovalDropsSession(GameTestHelper helper) {
        Fixture f = fixture(helper, EYE_U_PRIMARY);
        try {
            f.send(DigPhase.START, CURRENT_SEQUENCE);
            check(helper, CrossPortalDiggingService.activeSessions() == 1,
                    "START 之后必须有会话，实际 " + CrossPortalDiggingService.activeSessions());

            CrossPortalDiggingService.onPlayerRemoved(f.player);
            check(helper, CrossPortalDiggingService.activeSessions() == 0,
                    "onPlayerRemoved 之后会话必须清空，实际还剩 "
                            + CrossPortalDiggingService.activeSessions());
            check(helper, f.targetState().is(Blocks.STONE),
                    "下线清理不许破坏方块，实际 " + f.targetState());
            helper.succeed();
        } finally {
            cleanup(f);
        }
    }

    /**
     * 门没了之后 <b>PROGRESS 必须自愈</b>：{@code progress()} 里的 {@code stillValid()} 一旦为假，
     * 会话要立刻出表，否则会对着不存在的门继续裂方块。
     *
     * <h2>为什么这条能区分「自愈」与「任何 PROGRESS 都清表」</h2>
     * <p>光断言「发完 PROGRESS 之后是 0」有一个致命歧义：一个「PROGRESS 无条件删会话」的错误实现
     * 也会得到 0。所以这里先用<b>旧序号</b>发一次 PROGRESS 作为对照：
     * <ul>
     *   <li>{@code seq=1 < 登记值 5} → 被 {@code accepts} 拒 → 会话原地保留（必须还是 1）；</li>
     *   <li>{@code seq=5 >= 登记值 5} → 被接受 → {@code stillValid} 为假 → 会话被丢弃（必须是 0）。</li>
     * </ul>
     * 同一个包在两个序号下产生<b>可观测的相反结果</b>，这就把「自愈」从「乱删」里摘出来了。
     *
     * <p>顺带覆盖 {@code Session.accepts} 的「不早于」语义：登记 5 时 {@code seq=5} 合法，
     * 不是「必须严格递增」。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 60, batch = "digabort4")
    public static void progressAfterLinkGoneSelfHeals(GameTestHelper helper) {
        Fixture f = fixture(helper, EYE_U_PRIMARY);
        try {
            f.send(DigPhase.START, CURRENT_SEQUENCE);
            check(helper, CrossPortalDiggingService.activeSessions() == 1,
                    "START 之后必须有会话，实际 " + CrossPortalDiggingService.activeSessions());

            check(helper, f.links.removePair(f.pair.pairId()) == 2,
                    "前提：拆一对双向门应删掉 2 条记录");
            check(helper, f.links.get(f.pair.forward().id()).isEmpty(),
                    "前提：门记录必须真的被删掉，否则 stillValid 仍为真，本用例测不到自愈路径");

            // 对照 1：旧序号必须被 accepts 拒，会话原地保留
            f.send(DigPhase.PROGRESS, STALE_SEQUENCE);
            check(helper, CrossPortalDiggingService.activeSessions() == 1,
                    "旧序号(" + STALE_SEQUENCE + " < 登记值 " + CURRENT_SEQUENCE + ")的 PROGRESS 被当成有效包了："
                            + "会话已被丢弃。Session.accepts 的语义应为 candidateSequence >= 登记值");
            check(helper, f.targetState().is(Blocks.STONE),
                    "PROGRESS 无论接受与否都不许动方块，实际 " + f.targetState());

            // 对照 2：合法序号的 PROGRESS 必须被处理 → stillValid 假 → 自愈收摊
            f.send(DigPhase.PROGRESS, CURRENT_SEQUENCE);
            check(helper, CrossPortalDiggingService.activeSessions() == 0,
                    "门已移除时合法序号(" + CURRENT_SEQUENCE + ")的 PROGRESS 没有触发自愈：会话还剩 "
                            + CrossPortalDiggingService.activeSessions()
                            + "（progress() 里 stillValid 为假时应 SESSIONS.remove + clearCracks）");
            check(helper, f.targetState().is(Blocks.STONE),
                    "PROGRESS 的自愈分支不许破坏方块，实际 " + f.targetState());
            helper.succeed();
        } finally {
            cleanup(f);
        }
    }

    /**
     * {@code reset()} 必须一次清空<b>多玩家</b>的会话表（停服路径），且不碰方块。
     *
     * <p>两个玩家瞄准<b>不同</b>方块：{@code SESSIONS} 按玩家 UUID 索引，同一玩家再 START 只会覆盖
     * 旧条目（{@code start()} 先 remove 再 put），所以「两个不同目标」必须由两个玩家造，
     * 否则表长恒为 1，{@code reset()} 测不出任何东西。这条断言本身就是防退化闸：
     * 一旦有人把 {@code targetFor} 的列算法改错，两个夹具会撞到同一格，用例立刻红。
     *
     * <p>第二个夹具的构造晚于第一个，但两者几何互不相交（目标列差 1、射线起点格也不同），
     * 所以后者的「清空射线起点格 + 放石头」不会破坏前者的 {@code validate()} 前提。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 60, batch = "digabort5")
    public static void resetClearsEverything(GameTestHelper helper) {
        Fixture first = fixture(helper, EYE_U_PRIMARY);
        Fixture second = null;
        try {
            second = fixture(helper, EYE_U_SECONDARY);
            check(helper, !first.target.equals(second.target),
                    "两个夹具必须瞄准不同方块（" + first.target + " vs " + second.target
                            + "），否则用例退化成「覆盖写同一格」");

            first.send(DigPhase.START, CURRENT_SEQUENCE);
            second.send(DigPhase.START, CURRENT_SEQUENCE);
            check(helper, CrossPortalDiggingService.activeSessions() == 2,
                    "两个玩家的 START 应登记两条会话，实际 " + CrossPortalDiggingService.activeSessions()
                            + "（为 1 说明第二条 START 被 validate 丢了，或两次 START 撞了同一个 UUID）");

            CrossPortalDiggingService.reset();
            check(helper, CrossPortalDiggingService.activeSessions() == 0,
                    "reset() 之后会话表必须清空，实际还剩 " + CrossPortalDiggingService.activeSessions());
            check(helper, first.targetState().is(Blocks.STONE) && second.targetState().is(Blocks.STONE),
                    "reset() 只丢会话，不许碰方块：first=" + first.targetState()
                            + " second=" + second.targetState());
            helper.succeed();
        } finally {
            // 先清 second 再清 first：cleanup 内部把 reset() 与 removePair 都做成幂等，
            // 两次调用等价于一次完整清场，但顺序保证「第一个抛异常时第二个仍会被清」。
            cleanup(second);
            cleanup(first);
        }
    }

    // ------------------------------------------------------------------ 清场

    /**
     * 一条用例的全部清场动作，幂等、且<b>不吞异常</b>（用 finally 串起来而不是 try/catch）。
     *
     * <p>顺序有讲究：先清进程级静态表（它们最脏、且不依赖世界），再拆门，再还原方块，
     * 最后丢玩家与网络通道。{@code null} 允许传入——{@code resetClearsEverything} 的第二个夹具
     * 可能在构造时就失败。
     */
    private static void cleanup(Fixture fixture) {
        try {
            CrossPortalDiggingService.reset();
            CrossPortalContainerSession.reset();
        } finally {
            if (fixture != null) {
                try {
                    fixture.links.removePair(fixture.pair.pairId());
                } finally {
                    try {
                        fixture.restoreTarget();
                    } finally {
                        fixture.close();
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ 夹具

    /**
     * 建一对同维度门 + 一个真实 {@link ServerPlayer} + 一个合法的挖掘目标。
     *
     * <p>构造过程中任何一步失败（含前提断言）都会先把自己造出来的东西拆干净再抛出，
     * 否则一次失败的构造会把门记录、自建票据和假玩家留在同一个服务端里，污染后面的用例。
     *
     * <p>玩家给一把下界合金镐：本类不发 FINISH，理论上 {@code breakTicks} 不参与任何断言，
     * 但保留它有两个理由——(1) 与 {@code CrossPortalDiggingGameTest} 的夹具逐字段一致，
     * 出问题时不至于「换个类就复现不了」；(2) {@code start()} 里 {@code estimateBreakTicks}
     * 会读主手工具，空手时算出的 45 tick 让日志里的会话看起来像另一条路径。
     */
    private static Fixture fixture(GameTestHelper helper, double eyeU) {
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

        BlockPos target = targetFor(bx, ay, az, eyeU);
        ChunkPos targetChunk = new ChunkPos(target.getX() >> 4, target.getZ() >> 4);

        ServerPlayer player = null;
        EmbeddedChannel channel = null;
        try {
            // 出口格可能落在结构之外的相邻区块：显式加载 + 自建票据（不用 setChunkForced：
            // 强制加载会跨用例残留），再放一个「探针方块」自证前提。
            level.getChunk(targetChunk.x, targetChunk.z);
            level.getChunkSource().addRegionTicket(DIG_TICKET, targetChunk, 2, targetChunk);
            // 出口点到目标方块之间的那一格必须空气：射线起点正落在它的最小边界上，
            // 若那格是实心方块，原版 clip 会以距离 0 命中它，validate 里「必须正好命中上报坐标」就过不去。
            level.setBlockAndUpdate(target.offset(0, 0, -1), Blocks.AIR.defaultBlockState());
            level.setBlockAndUpdate(target, Blocks.STONE.defaultBlockState());
            check(helper, level.isLoaded(target) && level.getBlockState(target).is(Blocks.STONE),
                    "前提：目标方块必须落在已加载区块里，否则 validate 的 isLoaded 会静默丢包，实际 "
                            + level.getBlockState(target) + " loaded=" + level.isLoaded(target));

            GameProfile profile = new GameProfile(UUID.randomUUID(), "APDigAbort");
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
            player.setPos(ax + eyeU, eyeY - player.getEyeHeight(), az + ENTRY_DISTANCE);
            player.setYRot(180.0F);   // yaw 180 = 朝 -Z，正对门面法向 +Z 的背面
            player.setXRot(0.0F);     // 水平视线，v 才等于 EYE_V
            player.setNoGravity(true);
            player.setDeltaMovement(0.0, 0.0, 0.0);
            player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.NETHERITE_PICKAXE));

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
     * <p>出口点 z = B.z、沿 +Z 前进，所以目标格在 {@code B.z + 1}；出口 v = 1.5 落在
     * {@code B.y + 1} 那一行。横向由 {@code width - eyeU} 决定，{@code eyeU} 只取 0.5/1.5，
     * 保证出口点落在方块中心线上而不是公共面上。
     */
    private static BlockPos targetFor(int bx, int by, int bz, double eyeU) {
        double exitU = WIDTH - eyeU;
        int column = bx + (int) Math.floor(exitU);
        return new BlockPos(column, by + 1, bz + 1);
    }

    /**
     * 自证几何前提：视线真的穿过门洞、出口点正对目标方块中心、两段预算都成立。
     *
     * <p>这三条正是 {@code validate()} 里最容易「静默丢包」的地方。少了这段自证，一次前提回归
     * 会表现成「所有用例都说方块没变」，而不是一条能直接读出原因的失败。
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
        // exitPoint 按定义落在**出口门平面**上（d' = -d，d=0 进则 d'=0 出），
        // 而目标方块在门平面外 1.5 格。拿它和方块中心比距离永远不可能相等——
        // 真正要自证的是「出口点仍在出口门面内」且「从出口点沿出口方向的射线正好打到目标格」。
        check(helper, Math.abs(dst.signedDistance(hit.exitPoint())) < 1e-6,
                "前提：出口点必须落在出口门平面上，实际有符号距离 " + dst.signedDistance(hit.exitPoint()));
        Vector3d exitLocal = dst.toLocal(hit.exitPoint());
        check(helper, dst.containsLocal(exitLocal.x, exitLocal.y),
                "前提：出口点必须落在出口门矩形内，实际局部坐标 " + exitLocal);
        Vec3 rayFrom = new Vec3(hit.exitPoint().x, hit.exitPoint().y, hit.exitPoint().z);
        Vec3 rayTo = rayFrom.add(hit.exitDirection().x * hit.remainingReach(),
                hit.exitDirection().y * hit.remainingReach(), hit.exitDirection().z * hit.remainingReach());
        BlockHitResult exitHit = f.level.clip(new ClipContext(
                rayFrom, rayTo, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, f.player));
        check(helper, exitHit.getType() == HitResult.Type.BLOCK && exitHit.getBlockPos().equals(f.target),
                "前提：出口侧射线必须正好命中目标格 " + f.target + "，实际 " + exitHit.getBlockPos()
                        + " type=" + exitHit.getType() + "；出口点 " + hit.exitPoint()
                        + " 方向 " + hit.exitDirection() + " 剩余 " + hit.remainingReach());
        CrossPortalReach.Budget budget = CrossPortalReach.evaluate(
                new Vector3d(eye.x, eye.y, eye.z), hit.entryPoint(), hit.exitPoint(), center(f.target),
                CrossPortalReach.MAX_BLOCK_REACH);
        check(helper, budget.ok(), "前提：触及预算不成立 entry=" + budget.entryDistance()
                + " exit=" + budget.exitDistance() + " limit=" + budget.limit());
    }

    /** 一次挖掘夹具的全部句柄；{@code close()} 只负责玩家与网络通道，门与方块由 {@link #cleanup} 收。 */
    private static final class Fixture {

        private final ServerLevel level;
        private final PortalLinkManager links;
        private final PortalLinkManager.PortalPair pair;
        private final ServerPlayer player;
        private final EmbeddedChannel channel;
        private final BlockPos target;
        private final ChunkPos targetChunk;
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
            CrossPortalDiggingService.handle(player, new CrossPortalDigPayload(pair.forward().id(), true,
                    target, Direction.NORTH, phase, sequence));
        }

        private BlockState targetState() {
            return level.getBlockState(target);
        }

        /** 目标方块、射线起点那一格、掉落物一起清掉，并释放自建票据。 */
        private void restoreTarget() {
            level.getChunkSource().removeRegionTicket(DIG_TICKET, targetChunk, 2, targetChunk);
            level.setBlockAndUpdate(target, Blocks.AIR.defaultBlockState());
            level.setBlockAndUpdate(target.offset(0, 0, -1), Blocks.AIR.defaultBlockState());
            for (ItemEntity drop : level.getEntitiesOfClass(ItemEntity.class, new AABB(target).inflate(2.0))) {
                drop.discard();
            }
        }

        private void close() {
            if (closed) {
                return;
            }
            closed = true;
            try {
                player.discard();
                player.getTextFilter().leave();
            } finally {
                channel.finishAndReleaseAll();
            }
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
            packets.add(packet);
        }
    }
}
