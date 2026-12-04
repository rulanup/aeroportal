package com.aeroportal.gametest;

import com.aeroportal.AeroPortals;
import com.aeroportal.net.CrossPortalDigPayload;
import com.aeroportal.net.DigPhase;
import com.aeroportal.portal.CrossPortalRay;
import com.aeroportal.portal.CrossPortalReach;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalLinkManager;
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
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.network.registration.NetworkRegistry;
import org.joml.Vector3d;

/**
 * 隔门挖掘的<b>会话生命周期与中断清理</b>：{@code CrossPortalDiggingService} 的登记、丢弃与自愈。
 *
 * <h2>为什么这些必须是 GameTest 而不是纯 JUnit</h2>
 * <p>{@code CrossPortalDiggingService} 的每一条路径都要先过 {@code validate()}：门记录、玩家所在维度、
 * 目标方块是否已加载、穿门射线是否真的穿过门洞、两段触及预算、以及出口侧再打一次原版方块射线。
 * 这六道闸全是"世界状态 + 真实几何"，纯 JUnit 里没有世界，只能测到"会话表是不是个 Map"。
 * 真正会出问题的是"START 被静默丢弃"与"ABORT 之后裂纹还留在别人屏幕上"。
 *
 * <h2>为什么所有断言都围绕 {@code activeSessions()} 与方块状态</h2>
 * <p>本类<b>不</b>试图复刻"客户端松手/移开准星"的那次网络往返：{@code handle(ServerPlayer, payload)}
 * 就是网络层最终调用的那个方法，直接喂它比造一个假客户端更贴近被测契约。裂纹阶段
 * （{@code level.destroyBlockProgress} 的 0..9）只存在于 {@code ChunkMap} 的广播路径上，
 * 没有真实追踪连接就<b>读不回来</b>——所以"裂纹已收回"这条只能通过"会话已出表"间接证明，
 * 见每个用例里关于降级断言的说明。
 *
 * <h2>夹具为什么长这样（三条硬约束）</h2>
 * <ol>
 *   <li><b>落点必须由"眼位"反推</b>：{@code player.getEyeHeight()} 是运行时字段，直接假设 1.62
 *       会让整条几何前提在版本间漂移。这里先定眼位、再用 {@code getEyeHeight()} 反算脚位，
 *       于是 {@code getEyePosition()} 逐位等于期望值。</li>
 *   <li><b>出口点必须落在方块中心线上</b>：{@code PortalTransform} 的映射是
 *       {@code (u,v,d) -> (width-u, v, -d)}，入口 {@code u=1.5} 映射到出口 {@code u'=0.5}，
 *       正好是目标方块列的中心；取 {@code u=1.0} 会让射线贴着两个方块的公共面走，
 *       原版 {@code clip} 命中哪一格就不确定了。</li>
 *   <li><b>目标区块必须显式加载并自证</b>：GameTest 结构摆在 ~-7.2M，出口那一格可能落在相邻区块，
 *       {@code validate()} 里 {@code target.isLoaded(pos)} 为假就静默丢包。这里先 {@code getChunk}
 *       再挂一张自建票据，最后用一个"探针方块"（就是目标方块本身）读回来证明前提成立。</li>
 * </ol>
 *
 * <h2>模板</h2>
 * <p>{@code @GameTest(template = "portal_platform")} 由 NeoForge 按类名小写加前缀，解析成
 * {@code aeroportal:crossportaldigginggametest.portal_platform}，资源目录里必须有同名 nbt，
 * 少了它会直接 {@code IllegalStateException: Missing test structure} 崩掉整个 GameTestServer。
 *
 * <h2>为什么每个用例都带独立的 {@code batch}</h2>
 * <p>{@code CrossPortalDiggingService.SESSIONS} 是<b>进程级静态表</b>，而同一 batch 里的 GameTest
 * 是并行 tick 的。同 batch 跑会让 {@code activeSessions()} 读到别的用例的会话，断言全部失去意义。
 * 每个用例一个 batch ⇒ 串行执行 ⇒ 计数可复现。
 */
@GameTestHolder("aeroportal")
public class CrossPortalDiggingGameTest {

    private static final Vector3d AXIS_W = new Vector3d(1, 0, 0);
    private static final Vector3d AXIS_H = new Vector3d(0, 1, 0);

    /** 门矩形尺寸：局部 u∈[0,WIDTH]、v∈[0,HEIGHT]，法向 = axisW × axisH = +Z。 */
    private static final double WIDTH = 2.0;
    private static final double HEIGHT = 3.0;

    /** 出口门沿 +X 平移的格数。只影响几何，不需要真的在那里盖一扇门。 */
    private static final int PAIR_OFFSET_X = 16;

    /** 眼睛到入口门面的距离（格）。与出口段 1.5 相加 = 3.0，仍在 {@code MAX_BLOCK_REACH}=4.5 内。 */
    private static final double ENTRY_DISTANCE = 1.5;

    /** 眼睛在门矩形里的纵向位置：1.5 落在 [0,3] 中段，避开上下边界。 */
    private static final double EYE_V = 1.5;

    /**
     * 眼睛在门矩形里的横向位置（入口 {@code u}）。
     *
     * <p>1.5 → 出口 {@code u'=0.5} → 目标方块列 = B.x；0.5 → 出口 {@code u'=1.5} → 目标列 = B.x+1。
     * 两者都是方块中心线，且互为不同方块，正好给 {@code resetClearsEverything} 造两个不同目标。
     */
    private static final double EYE_U_PRIMARY = 1.5;
    private static final double EYE_U_SECONDARY = 0.5;

    /** {@code Session.accepts} 用 ">= 登记值" 语义，所以这组序号要能区分"旧包"与"当前包"。 */
    private static final int CURRENT_SEQUENCE = 5;
    private static final int STALE_SEQUENCE = 1;

    /**
     * 测试自建的区块票据类型。
     *
     * <p>与 {@code PortalTeleportGameTest#GAMETEST_ENTITY_TICKING} 同一个理由：两参
     * {@code TicketType.create(name, comparator)} 的 timeout 是 0（永不过期），比
     * {@code TicketType.PORTAL} 的 300 tick 超时更可控；比较器用 {@code ChunkPos::toLong}，
     * 与 {@code PLAYER}/{@code FORCED} 一致，否则同一 key 会被当成两个条目。
     */
    private static final TicketType<ChunkPos> DIG_TICKET =
            TicketType.create("aeroportal_gametest_dig", Comparator.comparingLong(ChunkPos::toLong));

    /**
     * 带消息的断言。
     *
     * <p>不直接用 {@code helper.assertTrue}：它的重载在不同版本间不一致（第二个参数有时是
     * 失败前等待的 tick 数而不是消息），传字符串会编译失败。自己抛 {@link AssertionError}
     * 既能带消息，又不依赖具体重载。与 {@code PortalTeleportGameTest#check} 同一范式。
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

    /** ABORT 必须让会话出表，且<b>绝不</b>动方块——"松手/移开准星"不能变成一次挖掘。 */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "dig1")
    public static void abortClearsSession(GameTestHelper helper) {
        DigFixture f = fixture(helper, EYE_U_PRIMARY);
        try {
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
            CrossPortalDiggingService.reset();
            f.links.removePair(f.pair.pairId());
            f.restoreTarget();
            f.close();
        }
    }

    /**
     * 没有 START 的 FINISH 必须被忽略（防伪造完成：客户端直接报"挖穿了"不能真的落方块）。
     *
     * <p>光断言"方块没变"是<b>假绿风险</b>：如果夹具本身不合法，{@code validate()} 也会让任何
     * FINISH 什么都不做，测试就变成了"验证一个永远不成立的场景"。所以这里补一步正向对照：
     * 同一个 payload 先 START 一次，{@code activeSessions()} 必须变成 1——证明夹具的射线/预算/
     * 目标格前提是成立的，于是"没变"只能归因于"没有会话"这条判定。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "dig2")
    public static void finishWithoutSessionIsIgnored(GameTestHelper helper) {
        DigFixture f = fixture(helper, EYE_U_PRIMARY);
        try {
            check(helper, CrossPortalDiggingService.activeSessions() == 0, "用例起点必须没有残留会话");

            f.send(DigPhase.FINISH, CURRENT_SEQUENCE);
            check(helper, CrossPortalDiggingService.activeSessions() == 0,
                    "无会话的 FINISH 不能凭空建表，实际 " + CrossPortalDiggingService.activeSessions());
            check(helper, f.targetState().is(Blocks.STONE),
                    "无会话的 FINISH 破坏了方块（伪造完成得逞），实际 " + f.targetState());

            // 正向对照：同一个 payload、同一个玩家，补一次 START 就能登记 → 说明上面"没变"不是因为夹具不合法
            f.send(DigPhase.START, CURRENT_SEQUENCE);
            check(helper, CrossPortalDiggingService.activeSessions() == 1,
                    "对照失败：同一 payload 的 START 也登记不上，夹具前提不成立");
            f.send(DigPhase.ABORT, CURRENT_SEQUENCE);
            helper.succeed();
        } finally {
            CrossPortalDiggingService.reset();
            f.links.removePair(f.pair.pairId());
            f.restoreTarget();
            f.close();
        }
    }

    /**
     * 门在挖掘途中被移除后，ABORT 仍然必须能收尾：会话出表、方块不动。
     *
     * <p>这条覆盖的是"玩家先松手、服务端那边门已经没了"的真实时序。若 {@code abort} 依赖门记录
     * 才能找到会话（例如按 linkId 反查），门被删后就会留下一条永远结束不了的会话，
     * 后续 START 会被它顶掉，表现为"这门挖不动了"。
     *
     * <p><b>降级说明：</b>裂纹收回（{@code destroyBlockProgress(id, pos, -1)}）只在
     * {@code ChunkMap} 的广播路径上，夹具没有真实追踪连接，读不回来。这里断言的是它的<b>前置条件</b>
     * ——会话已出表（{@code clearCracks} 与 {@code SESSIONS.remove} 在 {@code abort} 里是同一个原子步骤），
     * 以及方块确实没被破坏。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "dig3")
    public static void abortAfterPortalRemovalClearsCracks(GameTestHelper helper) {
        DigFixture f = fixture(helper, EYE_U_PRIMARY);
        try {
            f.send(DigPhase.START, CURRENT_SEQUENCE);
            check(helper, CrossPortalDiggingService.activeSessions() == 1,
                    "START 之后必须有会话，实际 " + CrossPortalDiggingService.activeSessions());

            f.links.removePair(f.pair.pairId());
            check(helper, f.links.get(f.pair.forward().id()).isEmpty(), "前提：门记录必须真的被删掉");

            f.send(DigPhase.ABORT, CURRENT_SEQUENCE);
            check(helper, CrossPortalDiggingService.activeSessions() == 0,
                    "门已移除时 ABORT 仍必须清空会话，实际还剩 " + CrossPortalDiggingService.activeSessions());
            check(helper, f.targetState().is(Blocks.STONE),
                    "门已移除时 ABORT 不许破坏方块，实际 " + f.targetState());
            helper.succeed();
        } finally {
            CrossPortalDiggingService.reset();
            f.links.removePair(f.pair.pairId());
            f.restoreTarget();
            f.close();
        }
    }

    /** 玩家下线（实体被移除）时必须丢会话，否则那张表会按 UUID 一直涨到停服。 */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "dig4")
    public static void playerRemovalDropsSession(GameTestHelper helper) {
        DigFixture f = fixture(helper, EYE_U_PRIMARY);
        try {
            f.send(DigPhase.START, CURRENT_SEQUENCE);
            check(helper, CrossPortalDiggingService.activeSessions() == 1,
                    "START 之后必须有会话，实际 " + CrossPortalDiggingService.activeSessions());

            CrossPortalDiggingService.onPlayerRemoved(f.player);
            check(helper, CrossPortalDiggingService.activeSessions() == 0,
                    "onPlayerRemoved 之后会话必须清空，实际还剩 " + CrossPortalDiggingService.activeSessions());
            check(helper, f.targetState().is(Blocks.STONE),
                    "下线清理不许破坏方块，实际 " + f.targetState());
            helper.succeed();
        } finally {
            CrossPortalDiggingService.reset();
            f.links.removePair(f.pair.pairId());
            f.restoreTarget();
            f.close();
        }
    }

    /**
     * 旧序号的 PROGRESS 必须被丢弃。
     *
     * <h2>按实现的哪种语义断言（已读 {@code Session#accepts}）</h2>
     * <p>{@code accepts(pos, seq)} 是 {@code pos.equals(candidate) && candidateSequence >= sequence}，
     * 即<b>"不早于登记值"</b>而不是"严格递增"：登记 5 时，{@code seq=1} 被拒、{@code seq=5} 被接受。
     * 所以这里断言的是"旧包被拒"，不是"任何重复序号都被拒"。
     *
     * <h2>为什么用"门被移除"来做可观测的判据</h2>
     * <p>被接受的 PROGRESS 只做一件事——把裂纹阶段广播出去，而裂纹阶段在没有真实追踪连接的夹具里
     * <b>读不回来</b>。但被接受的 PROGRESS 还会走 {@code stillValid()}：门记录一旦消失，会话会被自愈丢掉。
     * 于是同一个包在两个序号下产生<b>可观测的相反结果</b>：
     * <ul>
     *   <li>{@code seq=1}（旧包）→ 被 {@code accepts} 拒 → 会话原地保留（1）；</li>
     *   <li>{@code seq=5}（当前包）→ 被接受 → {@code stillValid} 为假 → 会话被丢弃（0）。</li>
     * </ul>
     * 若把 {@code accepts} 改成"任何序号都放行"，第一步就会掉到 0，断言立刻红——这就是这条用例的判别力。
     * 另外顺带覆盖了"门没了之后 PROGRESS 会自己收摊"这条自愈路径。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "dig5")
    public static void staleSequenceRejected(GameTestHelper helper) {
        DigFixture f = fixture(helper, EYE_U_PRIMARY);
        try {
            f.send(DigPhase.START, CURRENT_SEQUENCE);
            check(helper, CrossPortalDiggingService.activeSessions() == 1,
                    "START 之后必须有会话，实际 " + CrossPortalDiggingService.activeSessions());

            // 先撤掉门：这样"包有没有被接受"才会体现在会话表上（被接受 → stillValid 假 → 会话消失）
            f.links.removePair(f.pair.pairId());

            f.send(DigPhase.PROGRESS, STALE_SEQUENCE);
            check(helper, CrossPortalDiggingService.activeSessions() == 1,
                    "旧序号(" + STALE_SEQUENCE + " < 登记值 " + CURRENT_SEQUENCE + ")的 PROGRESS 被当成有效包了："
                            + "会话已被丢弃。Session.accepts 的语义应为 candidateSequence >= 登记值");
            check(helper, f.targetState().is(Blocks.STONE),
                    "PROGRESS 无论接受与否都不许动方块，实际 " + f.targetState());

            // 对照：序号不早于登记值时，同一个包必须被处理（门已移除 ⇒ stillValid 假 ⇒ 会话自愈丢弃）
            f.send(DigPhase.PROGRESS, CURRENT_SEQUENCE);
            check(helper, CrossPortalDiggingService.activeSessions() == 0,
                    "对照失败：序号等于登记值的 PROGRESS 没被处理（门已移除时会话应自愈丢弃），实际还剩 "
                            + CrossPortalDiggingService.activeSessions());
            helper.succeed();
        } finally {
            CrossPortalDiggingService.reset();
            f.links.removePair(f.pair.pairId());
            f.restoreTarget();
            f.close();
        }
    }

    /**
     * {@code reset()} 必须一次清空<b>多玩家</b>的会话表（停服路径），且不碰方块。
     *
     * <p>两个玩家瞄准不同方块：{@code SESSIONS} 按玩家 UUID 索引，同一玩家再 START 只会覆盖旧条目，
     * 所以"两个不同目标"必须由两个玩家造，否则表长恒为 1，{@code reset()} 测不出任何东西。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "dig6")
    public static void resetClearsEverything(GameTestHelper helper) {
        DigFixture first = fixture(helper, EYE_U_PRIMARY);
        DigFixture second = null;
        try {
            second = fixture(helper, EYE_U_SECONDARY);
            check(helper, !first.target.equals(second.target),
                    "两个夹具必须瞄准不同方块，否则用例退化成「覆盖写同一格」");

            first.send(DigPhase.START, CURRENT_SEQUENCE);
            second.send(DigPhase.START, CURRENT_SEQUENCE);
            check(helper, CrossPortalDiggingService.activeSessions() == 2,
                    "两个玩家的 START 应登记两条会话，实际 " + CrossPortalDiggingService.activeSessions());

            CrossPortalDiggingService.reset();
            check(helper, CrossPortalDiggingService.activeSessions() == 0,
                    "reset() 之后会话表必须清空，实际还剩 " + CrossPortalDiggingService.activeSessions());
            check(helper, first.targetState().is(Blocks.STONE) && second.targetState().is(Blocks.STONE),
                    "reset() 只丢会话，不许碰方块：first=" + first.targetState()
                            + " second=" + second.targetState());
            helper.succeed();
        } finally {
            CrossPortalDiggingService.reset();
            if (second != null) {
                second.links.removePair(second.pair.pairId());
                second.restoreTarget();
                second.close();
            }
            first.links.removePair(first.pair.pairId());
            first.restoreTarget();
            first.close();
        }
    }

    /**
     * 正向对照：完整走一遍 START → FINISH，方块必须真的消失。
     *
     * <p>上面六条用例里"方块没变"占了大多数。若夹具本身不合法（射线没穿过门洞、预算超了、
     * 出口格没加载），{@code validate()} 会让每个包都静默丢弃，于是"方块没变"全部变成<b>假绿</b>。
     * 这条用例是唯一的正面证据：同一套夹具、同一个 payload，走完合法流程必须真的落方块。
     *
     * <p>掉落物（{@code gameMode.destroyBlock} 会生成）在 finally 里一并清掉，避免一个 ItemEntity
     * 留在 ~-7.2M 的世界里影响后续用例。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 160, batch = "dig7")
    public static void legalFinishDestroysTarget(GameTestHelper helper) {
        DigFixture f = fixture(helper, EYE_U_PRIMARY);
        // 服务端有「时间闸」：START 时算出的 breakTicks 必须真的过完才允许结算，
        // 否则改包就能瞬破黑曜石。所以这条用例不能在同一 tick 里 START + FINISH，
        // 必须像真实客户端那样拉开若干 tick；夹具已给玩家一把下界合金镐，breakTicks 约 6。
        helper.runAfterDelay(1, () -> f.send(DigPhase.START, CURRENT_SEQUENCE));
        helper.runAfterDelay(2, () -> check(helper, CrossPortalDiggingService.activeSessions() == 1,
                "START 之后必须有会话，实际 " + CrossPortalDiggingService.activeSessions()));
        // 60 tick 是「最坏情况也一定过闸」的保守值：服务端按真实工具算出的 breakTicks
        // 在夹具里实测约 26（空手石头是 45），排在 60 之后必然满足 elapsed + 1 >= breakTicks。
        helper.runAfterDelay(60, () -> f.send(DigPhase.FINISH, CURRENT_SEQUENCE));
        // 清场必须挂在**最后一个**回调里：延时序列中途抛异常后，后面的回调不会再执行，
        // 挂在方法末尾 finally 上的清场会整个跳过，把门和假玩家留给后续用例。
        helper.runAfterDelay(70, () -> {
            try {
                check(helper, CrossPortalDiggingService.activeSessions() == 0,
                        "FINISH 之后会话必须出表（无论破坏成败），实际还剩 "
                                + CrossPortalDiggingService.activeSessions());
                check(helper, f.targetState().isAir(),
                        "合法 FINISH 必须真的挖掉目标方块，实际 " + f.targetState()
                                + "（方块还在 ⇒ 夹具的 validate 前提不成立，其余用例的「方块没变」全是假绿）");
                helper.succeed();
            } finally {
                CrossPortalDiggingService.reset();
                f.links.removePair(f.pair.pairId());
                f.restoreTarget();
                f.close();
            }
        });
    }

    // ------------------------------------------------------------------ 夹具

    /**
     * 建一对同维度门 + 一个真实 {@link ServerPlayer} + 一个合法的挖掘目标。
     *
     * <p>构造过程中任何一步失败（含前提断言）都会先把自己造出来的东西拆干净再抛出，
     * 否则一次失败的构造会把门记录和假玩家留在同一个服务端里，污染后面的用例。
     */
    private static DigFixture fixture(GameTestHelper helper, double eyeU) {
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
            // 出口格可能落在结构之外的相邻区块：显式加载 + 自建票据，再放一个"探针方块"自证前提
            level.getChunk(targetChunk.x, targetChunk.z);
            level.getChunkSource().addRegionTicket(DIG_TICKET, targetChunk, 2, targetChunk);
            // 出口点到目标方块之间的那一格必须空气：射线起点正落在它的最小边界上，
            // 若那格是实心方块，原版 clip 会以距离 0 命中它，validate 里"必须正好命中上报坐标"就过不去
            level.setBlockAndUpdate(target.offset(0, 0, -1), Blocks.AIR.defaultBlockState());
            level.setBlockAndUpdate(target, Blocks.STONE.defaultBlockState());
            check(helper, level.isLoaded(target) && level.getBlockState(target).is(Blocks.STONE),
                    "前提：目标方块必须落在已加载区块里，否则 validate 的 isLoaded 会静默丢包，实际 "
                            + level.getBlockState(target) + " loaded=" + level.isLoaded(target));

            GameProfile profile = new GameProfile(UUID.randomUUID(), "APDigging");
            player = new ServerPlayer(server, level, profile, ClientInformation.createDefault());
            RecordingConnection connection = new RecordingConnection();
            channel = new EmbeddedChannel(connection);
            // 与 PortalTeleportGameTest 一致：模拟一个完成协商的 modded 客户端，避免真实追踪包在 checkPacket 处失败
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
            // 给一把下界合金镐：石头（硬度 1.5）用它挖的 breakTicks ≈ 6，
            // 空手则是 45——服务端的时间闸要求 START 与 FINISH 之间真的过完这么多 tick，
            // 空手会让每条用例都要等近 3 秒，GameTest 的 timeout 很难留得下。
            player.setItemInHand(net.minecraft.world.InteractionHand.MAIN_HAND,
                    new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.NETHERITE_PICKAXE));

            DigFixture fixture = new DigFixture(level, links, pair, player, channel, target, targetChunk);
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
     * <p>这三条正是 {@code validate()} 里最容易"静默丢包"的地方。少了这段自证，一次前提回归
     * 会表现成"所有用例都说方块没变"，而不是一条能直接读出原因的失败。
     */
    private static void assertAimPremise(GameTestHelper helper, DigFixture f) {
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
        net.minecraft.world.phys.BlockHitResult exitHit = f.level.clip(new net.minecraft.world.level.ClipContext(
                rayFrom, rayTo, net.minecraft.world.level.ClipContext.Block.OUTLINE,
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

    /** 一次挖掘夹具的全部句柄；{@code close()} 只负责玩家与网络通道，门与方块由用例的 finally 显式收。 */
    private static final class DigFixture {

        private final ServerLevel level;
        private final PortalLinkManager links;
        private final PortalLinkManager.PortalPair pair;
        private final ServerPlayer player;
        private final EmbeddedChannel channel;
        private final BlockPos target;
        private final ChunkPos targetChunk;
        private boolean closed;

        private DigFixture(ServerLevel level, PortalLinkManager links, PortalLinkManager.PortalPair pair,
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
     * 只记录出站包的连接：真实 {@code Connection} 子类，因此监听器与 {@code gameMode} 的发送路径都照常工作。
     *
     * <p>记录本身不参与断言（裂纹包发给的是追踪该区块的玩家，夹具里没有追踪关系），
     * 留着是为了排障时能看到"服务端到底发了什么"。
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
