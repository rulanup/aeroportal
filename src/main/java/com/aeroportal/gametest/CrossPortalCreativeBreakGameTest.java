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
import net.minecraft.gametest.framework.GameTestAssertException;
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
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Block;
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
 * 创造模式「隔门一击即碎」：{@code CrossPortalDiggingService} 的创造模式分支与时间闸豁免。
 *
 * <h2>被修复的缺陷（本类的存在理由）</h2>
 * <p>原版创造模式的破坏语义是<b>即时</b>的：{@code MultiPlayerGameMode#startDestroyBlock} 在创造模式下
 * 直接 {@code destroyBlock}（:142-150），根本不走进度阈值；玩家点一下就松手，客户端<b>不会</b>在
 * {@code breakTicks} 之后继续待命。
 * <p>而 {@code BlockBehaviour#getDestroyProgress} / {@code Player#getDigSpeed} 里<b>没有</b>创造捷径，
 * 于是服务端照搬生存公式算出的 {@code breakTicks} 是生存值（石头空手 150 tick）。创造玩家点一下、
 * 松手、客户端不再重发 FINISH ⇒ 隔门挖创造模式的方块「永远等不到」，表现为点了没反应。
 * <p>修复分两处，且<b>只有两处一起</b>才闭环：
 * <ol>
 *   <li>{@code start()} 里 {@code breakTicks = player.isCreative() ? 1 : estimateBreakTicks(...)}；</li>
 *   <li>{@code finish()} 的时间闸前加 {@code !player.isCreative()} 短路。</li>
 * </ol>
 *
 * <h2>每个用例究竟守住了哪一半（重要：不要高估判别力）</h2>
 * <ul>
 *   <li>{@link #creativeBreaksInOneTick}、{@link #creativeIgnoresTimeGate}：断言「创造模式下一击即碎」这条
 *       <b>可观测契约</b>。需要说清楚的是：{@code breakTicks = 1} 一旦成立，时间闸对 {@code elapsed >= 0}
 *       本来就已经放行（{@code elapsed + 5 >= 1}），所以这两条<b>无法</b>单独区分「有创造豁免」与
 *       「只有 breakTicks=1」。它们守住的是 {@code breakTicks} 那一半。</li>
 *   <li>{@link #creativeBypassesGateOnSessionStartedInSurvival}：这是本类<b>唯一</b>能真正踩到
 *       {@code !player.isCreative()} 那一项的用例——会话在<b>生存</b>状态下登记（{@code breakTicks = 200}），
 *       玩家随后切成创造再 FINISH。没有豁免时 {@code elapsed + 5 < 200} 必然拒绝；有豁免则立刻结算。</li>
 *   <li>{@link #survivalStillRespectsGate}：对照组。证明这次放宽<b>只</b>对创造生效，生存的防瞬破闸
 *       一格都没松（黑曜石 + 空手，同 tick FINISH 必须被拒且<b>会话保留</b>）。</li>
 * </ul>
 *
 * <h2>夹具为什么与 {@code CrossPortalDiggingGameTest} / {@code CrossPortalDigFinishRetryGameTest} 同构</h2>
 * <p>同一套几何（同维度门对沿 +X 平移 16 格、入口 {@code u=1.5}、先定眼位再反推脚位、出口格自带区块票据 +
 * 探针方块自证）已经被现有用例证明能让 {@code validate()} 的六道闸全部通过。本类要验证的是<b>玩家模式</b>
 * 这条轴，不是几何；换一套几何只会引入新的静默丢包来源，让「方块没碎」变成无法归因的假绿。
 * <p>夹具用<b>同维度</b>门对而不是跨维度：创造分支与时间闸都与维度无关，而同维度少一次
 * {@code getLevel} / 区块加载的不确定性。落点坐标全部由 {@code helper.absolutePos} 派生，
 * 结构本身在 ±7.2M，所以这里也<b>不</b>从 {@code absolutePos} 推导任何「近原点」坐标——本类不需要
 * 跨维度落点，也就没有任何硬编码的世界坐标。
 *
 * <h2>模板与 batch</h2>
 * <p>{@code @GameTest(template = "portal_platform")} 由 NeoForge 按类名加前缀，解析成
 * {@code aeroportal:crossportalcreativebreakgametest.portal_platform}，资源目录里同名 nbt 已就绪
 * （少了它会直接 {@code IllegalStateException: Missing test structure} 让整个 GameTestServer 崩掉）。
 * <p>{@code CrossPortalDiggingService.SESSIONS} 是<b>进程级静态表</b>，同一 batch 里的 GameTest 是
 * <b>并行</b> tick 的，{@code activeSessions()} 会读到别的用例的会话、断言全部失去意义。所以四个用例
 * 各占一个 batch（{@code crb1}..{@code crb4}），串行执行、计数可复现。
 *
 * <h2>清场纪律（四件事，缺一件就污染后续用例）</h2>
 * <p>{@code CrossPortalDiggingService.reset()} + {@code CrossPortalContainerSession.reset()} +
 * {@code links.removePair(pairId)} + 方块清回空气并清掉落物。
 * <p><b>异常路径</b>：{@code helper.runAfterDelay} 走的是 {@code GameTestInfo#setRunAtTickTime}，
 * 回调在 {@code tickInternal} 的 {@code try { ... } catch (Exception) }（:132-136）里执行。断言一旦失败，
 * 该用例立刻 {@code done}，<b>后续回调不再执行</b>——所以清场必须同时挂在「最后一个回调的 finally」
 * 与「每一个中途回调的 {@link #guarded} 异常路径」上，否则失败用例会把门、假玩家、会话留给下一个用例。
 *
 * <h2>为什么这里的 {@code check} 抛 {@link GameTestAssertException} 而不是 {@code AssertionError}</h2>
 * <p>同目录其它用例的 {@code check} 抛 {@link AssertionError}。那是 {@code Error}，
 * {@code GameTestInfo#tickInternal}（:132-136）与 {@code #startTest}（:161-165）都只 {@code catch (Exception)}，
 * 于是它会穿出整个 server tick、<b>直接崩掉 GameTestServer</b>（其余用例的结果一并丢失）。
 * {@link GameTestAssertException} 是 {@link RuntimeException}，两处 {@code catch (Exception)} 都会把它
 * 记成<b>该用例失败</b>（{@code GameTestInfo#fail(Throwable)} :244-247），其余用例继续跑。
 * 断言强度没有任何放宽：条件为假照样立刻失败，只是失败被正确归因到「这一条用例」而不是「整个进程」。
 */
@GameTestHolder("aeroportal")
public class CrossPortalCreativeBreakGameTest {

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

    /** 1.5 → 出口 u'=0.5 → 目标列 = B.x，正好是方块中心线。 */
    private static final double EYE_U = 1.5;

    /** {@code Session.accepts} 是「不早于登记值」语义，所以重发时序号只增不减。 */
    private static final int CURRENT_SEQUENCE = 5;

    /**
     * 服务端时间闸容差的<b>镜像</b>（{@code CrossPortalDiggingService.TIME_GATE_TOLERANCE_TICKS}）。
     *
     * <p>它是 {@code private}，GameTest 读不到，所以这里写常量并注明来源。用途只有两个：
     * (1) 自证夹具确实能触发时间闸（{@code breakTicks > 容差}），(2) 断言创造模式不需要等这个容差。
     * 实现一旦改动容差，这里的前提自证会先变红，提示同步——而不是让断言悄悄失去判别力。
     */
    private static final int TIME_GATE_TOLERANCE_TICKS = 5;

    /** 服务端 {@code estimateBreakTicks} 的夹取区间镜像（见该类常量）。 */
    private static final int MIN_BREAK_TICKS = 1;
    private static final int MAX_BREAK_TICKS = 200;

    /** START 的延时：让夹具先过一 tick，避开原版首包的隐式位置重置（与现有挖掘用例一致）。 */
    private static final int START_DELAY = 1;

    /** 「下一 tick 发 FINISH」用例里 FINISH 的延时。 */
    private static final int NEXT_TICK_FINISH_DELAY = 2;

    /** 结算后留几 tick 再断言：破坏是同步的，这 2 tick 只是给 {@code block.destroy} 的音效/掉落路径留余地。 */
    private static final int VERIFY_DELAY = 4;

    /**
     * 测试自建的区块票据类型。
     *
     * <p>出口格可能落在结构 5x5 足迹之外：{@code validate()} 里 {@code target.isLoaded(pos)} 为假就静默丢包。
     * 两参 {@code TicketType.create(name, comparator)} 的 timeout 为 0（永不过期），比
     * {@code TicketType.PORTAL} 的 300 tick 更可控；比较器用 {@code ChunkPos::toLong}，与
     * {@code PLAYER}/{@code FORCED} 一致，否则同一 key 会被当成两个条目。
     * 名字里带类名，避免与其它用例的票据 key 撞车。
     */
    private static final TicketType<ChunkPos> CREATIVE_BREAK_TICKET =
            TicketType.create("aeroportal_gametest_creative_break",
                    Comparator.comparingLong(ChunkPos::toLong));

    // ------------------------------------------------------------------ 用例

    /**
     * 创造模式 + 石头：START 之后<b>下一 tick</b>发 FINISH，方块必须变空气。
     *
     * <p>这条对应「客户端在创造模式里点一下就松手」的真实时序：不会再有后续重发，所以第一发 FINISH
     * 就必须结算。旧实现里 {@code breakTicks} 是生存值（石头空手 150），第一发必然被时间闸拒绝，
     * 而客户端已经 clear 了本地进度、不再重发 ⇒ 方块永远不碎。
     *
     * <p>前提自证（失败时能直接区分夹具坏了与产品坏了）：
     * <ul>
     *   <li>夹具玩家 {@code isCreative()} 为真——否则测的不是创造分支；</li>
     *   <li>START 之后会话数为 1——否则 {@code validate()} 静默丢了包，「方块没碎」无法归因；</li>
     *   <li>镜像算出的 {@code breakTicks} 等于 {@link #MIN_BREAK_TICKS}——这是创造分支的直接读数；</li>
     *   <li>FINISH 确实排在 START 之后至少一 tick。</li>
     * </ul>
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "crb1")
    public static void creativeBreaksInOneTick(GameTestHelper helper) {
        Fixture f = fixture(helper, Blocks.STONE, GameType.CREATIVE);
        try {
            helper.runAfterDelay(START_DELAY, guarded(f, () -> {
                check(helper, f.player.isCreative(),
                        "前提：夹具玩家必须是创造模式，实际 gameMode="
                                + f.player.gameMode.getGameModeForPlayer() + "；" + f.diagnose());
                f.startedTick = f.player.server.getTickCount();
                f.breakTicks = f.estimatedBreakTicks();
                f.send(DigPhase.START, CURRENT_SEQUENCE);
                check(helper, CrossPortalDiggingService.activeSessions() == 1,
                        "START 之后必须有且只有一条会话，实际 "
                                + CrossPortalDiggingService.activeSessions()
                                + "（为 0 说明 validate 丢了包，夹具前提不成立）；" + f.diagnose());
                check(helper, f.breakTicks == MIN_BREAK_TICKS,
                        "前提：创造模式的 breakTicks 必须直接取 " + MIN_BREAK_TICKS
                                + "（服务端 start() 的创造分支），镜像复算得到 " + f.breakTicks
                                + "——若这里变红，说明创造分支没生效，正是本类要防的回归；" + f.diagnose());
                check(helper, f.targetState().is(Blocks.STONE),
                        "START 只登记会话，不许动方块，实际 " + f.targetState());
            }));

            helper.runAfterDelay(NEXT_TICK_FINISH_DELAY, guarded(f, () -> {
                f.finishTick = f.player.server.getTickCount();
                check(helper, f.finishTick - f.startedTick >= 1L,
                        "前提：本条用例要求 FINISH 排在 START 之后的下一 tick，实际 elapsed="
                                + (f.finishTick - f.startedTick));
                f.send(DigPhase.FINISH, CURRENT_SEQUENCE + 1);
            }));

            helper.runAfterDelay(VERIFY_DELAY, () -> {
                try {
                    check(helper, f.targetState().isAir(),
                            "创造模式隔门一击没有生效：目标格 " + f.target + " 仍是 " + f.targetState()
                                    + "（期望空气）。elapsed=" + (f.finishTick - f.startedTick)
                                    + "，breakTicks=" + f.breakTicks
                                    + "——创造模式必须一击即碎（原版 MultiPlayerGameMode#startDestroyBlock"
                                    + " 在创造分支直接 destroyBlock，客户端不会重发 FINISH）；" + f.diagnose());
                    check(helper, CrossPortalDiggingService.activeSessions() == 0,
                            "FINISH 结算之后会话必须出表（无论破坏成败），实际还剩 "
                                    + CrossPortalDiggingService.activeSessions() + "；" + f.diagnose());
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
     * 创造模式：FINISH 与 START 在<b>同一 tick</b> 发出（{@code elapsed = 0}），方块仍必须变空气。
     *
     * <p>这是「创造直通时间闸」在真实链路上最尖的一端：{@code elapsed = 0} 是任何 {@code breakTicks > 0}
     * 都无法满足的最坏值。两个包必须在同一个回调里顺序发——{@code runAtTickTime} 对同一 tick 的多个
     * 回调<b>不保证顺序</b>（内部是哈希表），分成两个回调会让 FINISH 有概率先到、测试随机假红。
     *
     * <p>前提自证：两个包之间 {@code getTickCount()} 必须没变（{@code elapsed} 逐位为 0），否则这条用例
     * 退化成上一条。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "crb2")
    public static void creativeIgnoresTimeGate(GameTestHelper helper) {
        Fixture f = fixture(helper, Blocks.STONE, GameType.CREATIVE);
        try {
            helper.runAfterDelay(START_DELAY, guarded(f, () -> {
                check(helper, f.player.isCreative(),
                        "前提：夹具玩家必须是创造模式，实际 gameMode="
                                + f.player.gameMode.getGameModeForPlayer() + "；" + f.diagnose());
                f.startedTick = f.player.server.getTickCount();
                f.breakTicks = f.estimatedBreakTicks();
                f.send(DigPhase.START, CURRENT_SEQUENCE);
                check(helper, CrossPortalDiggingService.activeSessions() == 1,
                        "START 之后必须有会话，实际 " + CrossPortalDiggingService.activeSessions()
                                + "（为 0 说明 validate 丢了包，夹具前提不成立）；" + f.diagnose());
                // 同一回调内立刻 FINISH：服务端算 elapsed 用的就是 getTickCount()，同 tick 必然为 0
                f.finishTick = f.player.server.getTickCount();
                check(helper, f.finishTick == f.startedTick,
                        "前提：本条用例要求 START 与 FINISH 在同一 tick 内（elapsed=0），实际相隔 "
                                + (f.finishTick - f.startedTick) + " tick");
                f.send(DigPhase.FINISH, CURRENT_SEQUENCE + 1);
            }));

            helper.runAfterDelay(VERIFY_DELAY, () -> {
                try {
                    check(helper, f.finishTick == f.startedTick,
                            "前提：elapsed 必须为 0，实际 " + (f.finishTick - f.startedTick));
                    check(helper, f.targetState().isAir(),
                            "elapsed=0 的 FINISH 没能破坏方块：目标格 " + f.target + " 仍是 "
                                    + f.targetState() + "。创造模式必须直通时间闸（finish() 里"
                                    + " !player.isCreative() 的短路），breakTicks=" + f.breakTicks + "；"
                                    + f.diagnose());
                    check(helper, CrossPortalDiggingService.activeSessions() == 0,
                            "结算之后会话必须出表，实际还剩 "
                                    + CrossPortalDiggingService.activeSessions() + "；" + f.diagnose());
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
     * 对照组：<b>生存</b>模式 + 黑曜石 + 空手，START 之后同一 tick 发 FINISH，必须被时间闸拒绝，
     * 且<b>会话必须保留</b>。
     *
     * <p>这条守的是「放宽只对创造生效」。{@code start()} 的创造分支若被写成
     * {@code breakTicks = 1}（漏了 {@code player.isCreative()} 判断），这里立刻变红：黑曜石的生存
     * {@code breakTicks} 是 {@link #MAX_BREAK_TICKS}（空手 {@code getDestroyProgress} ≈ 2e-4），
     * 改包瞬破黑曜石就成立了。
     *
     * <p>「会话保留」与「方块没变」<b>都要</b>断言：只断言方块没变有假绿风险（夹具不合法时
     * {@code validate()} 会让 FINISH 什么都不做）。先断言 START 确实登记成功（会话数 1），
     * 再断言 FINISH 之后<b>仍是 1</b>——这条路径上的「仍是 1」只能来自「拒绝但保留会话」，
     * 因为会话真正出表的时机只有「闸过之后」/ ABORT / 玩家下线。
     *
     * <p>再补一发 FINISH（{@code elapsed = 2}）验证闸是<b>持续</b>关着的，而不是只挡第一发。
     *
     * <p>正向对照不在本类：{@code CrossPortalDigFinishRetryGameTest#finishAfterToleranceBreaks}
     * 已经证明生存玩家等够 tick 后单发 FINISH 会成功，{@code CrossPortalDiggingGameTest#legalFinishDestroysTarget}
     * 证明完整流程能挖掉石头。所以这里「没碎」不需要再用一次长等待来反证。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "crb3")
    public static void survivalStillRespectsGate(GameTestHelper helper) {
        Fixture f = fixture(helper, Blocks.OBSIDIAN, GameType.SURVIVAL);
        try {
            helper.runAfterDelay(START_DELAY, guarded(f, () -> {
                check(helper, !f.player.isCreative(),
                        "前提：本条用例必须是生存模式（时间闸只在非创造时生效），实际 gameMode="
                                + f.player.gameMode.getGameModeForPlayer() + "；" + f.diagnose());
                check(helper, f.player.getMainHandItem().isEmpty(),
                        "前提：必须空手（拿镐会把黑曜石的 breakTicks 拉到可等待区间），实际主手 "
                                + f.player.getMainHandItem() + "；" + f.diagnose());
                check(helper, f.targetState().is(Blocks.OBSIDIAN),
                        "前提：目标格必须是黑曜石，实际 " + f.targetState());

                f.startedTick = f.player.server.getTickCount();
                f.breakTicks = f.estimatedBreakTicks();
                check(helper, f.breakTicks > TIME_GATE_TOLERANCE_TICKS,
                        "前提：生存模式空手挖黑曜石的 breakTicks 必须严格大于时间闸容差 "
                                + TIME_GATE_TOLERANCE_TICKS + "，镜像复算得到 " + f.breakTicks
                                + "——否则 elapsed=0 的 FINISH 本来就会过闸，本条用例退化成"
                                + "「验证一个不成立的场景」（假绿）；" + f.diagnose());

                f.send(DigPhase.START, CURRENT_SEQUENCE);
                check(helper, CrossPortalDiggingService.activeSessions() == 1,
                        "START 之后必须有会话，实际 " + CrossPortalDiggingService.activeSessions()
                                + "（为 0 说明 validate 丢了包，夹具前提不成立，下面「方块没变」"
                                + "就无法归因）；" + f.diagnose());

                f.finishTick = f.player.server.getTickCount();
                check(helper, f.finishTick == f.startedTick,
                        "前提：本条用例要求 START 与 FINISH 在同一 tick 内（elapsed=0），实际相隔 "
                                + (f.finishTick - f.startedTick) + " tick");
                f.send(DigPhase.FINISH, CURRENT_SEQUENCE + 1);
            }));

            helper.runAfterDelay(VERIFY_DELAY, () -> {
                try {
                    check(helper, f.targetState().is(Blocks.OBSIDIAN),
                            "elapsed=0 的 FINISH 破坏了黑曜石：目标格 " + f.target + " 变成了 "
                                    + f.targetState() + "（breakTicks=" + f.breakTicks
                                    + "）——生存模式的时间闸失效，改包可瞬破黑曜石；" + f.diagnose());
                    check(helper, CrossPortalDiggingService.activeSessions() == 1,
                            "被时间闸拒绝的 FINISH 把会话删掉了（elapsed="
                                    + (f.finishTick - f.startedTick) + "，breakTicks=" + f.breakTicks
                                    + "，方块仍是 " + f.targetState() + "）：时间闸没过时必须保留会话，"
                                    + "否则客户端在 breakTicks+40 内的所有重发都会落进 no-session，"
                                    + "方块永远不碎——这正是实机「门对面挖半天没反应」的根因；"
                                    + f.diagnose());

                    // 再补一发：闸必须持续关着，而不是只挡第一发
                    f.send(DigPhase.FINISH, CURRENT_SEQUENCE + 2);
                    check(helper, f.targetState().is(Blocks.OBSIDIAN),
                            "第二发 FINISH 破坏了黑曜石，实际 " + f.targetState()
                                    + "——时间闸只挡住了第一发；" + f.diagnose());
                    check(helper, CrossPortalDiggingService.activeSessions() == 1,
                            "第二发被拒之后会话必须仍在，实际 "
                                    + CrossPortalDiggingService.activeSessions() + "；" + f.diagnose());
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
     * 创造豁免的唯一可观测路径：会话在<b>生存</b>状态下登记（{@code breakTicks = 200}），
     * 玩家随后切成创造再同一 tick 发 FINISH，方块必须变空气。
     *
     * <p>为什么必须有这一条：{@code breakTicks = player.isCreative() ? 1 : ...} 一旦成立，
     * {@link #creativeBreaksInOneTick} 与 {@link #creativeIgnoresTimeGate} 就<b>无法</b>区分
     * 「{@code finish()} 里有 {@code !player.isCreative()} 短路」与「没有」——{@code elapsed + 5 >= 1}
     * 对 {@code elapsed >= 0} 恒成立。只有让 {@code breakTicks} 保持生存值（200）、同时把玩家切成创造，
     * 时间闸才会成为唯一的拦截者：
     * <ul>
     *   <li>没有豁免 → {@code 0 + 5 < 200} 成立 → 拒绝、会话保留、方块仍是黑曜石；</li>
     *   <li>有豁免 → 立刻结算、方块变空气。</li>
     * </ul>
     * <p>真实场景也成立：玩家在挖到一半时被 {@code /gamemode creative} 切走，创造玩家不该再等生存进度。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "crb4")
    public static void creativeBypassesGateOnSessionStartedInSurvival(GameTestHelper helper) {
        Fixture f = fixture(helper, Blocks.OBSIDIAN, GameType.SURVIVAL);
        try {
            helper.runAfterDelay(START_DELAY, guarded(f, () -> {
                check(helper, !f.player.isCreative(),
                        "前提：START 必须在生存状态下发出（这样 breakTicks 才是生存值），实际 gameMode="
                                + f.player.gameMode.getGameModeForPlayer() + "；" + f.diagnose());

                f.startedTick = f.player.server.getTickCount();
                f.breakTicks = f.estimatedBreakTicks();
                check(helper, f.breakTicks > TIME_GATE_TOLERANCE_TICKS,
                        "前提：生存状态下的 breakTicks 必须严格大于容差 " + TIME_GATE_TOLERANCE_TICKS
                                + "，镜像复算得到 " + f.breakTicks
                                + "——否则本条用例无法验证「创造直通时间闸」（假绿）；" + f.diagnose());

                f.send(DigPhase.START, CURRENT_SEQUENCE);
                check(helper, CrossPortalDiggingService.activeSessions() == 1,
                        "START 之后必须有会话，实际 " + CrossPortalDiggingService.activeSessions()
                                + "（为 0 说明 validate 丢了包，夹具前提不成立）；" + f.diagnose());

                // 会话已按生存值登记完毕，现在切创造：服务端 finish() 只读当下的 player.isCreative()
                f.player.gameMode.changeGameModeForPlayer(GameType.CREATIVE);
                check(helper, f.player.isCreative(),
                        "前提：changeGameModeForPlayer(CREATIVE) 之后 isCreative() 必须为真（它读的是"
                                + " gameModeForPlayer，不是 abilities），实际 gameMode="
                                + f.player.gameMode.getGameModeForPlayer() + "；" + f.diagnose());

                f.finishTick = f.player.server.getTickCount();
                check(helper, f.finishTick == f.startedTick,
                        "前提：本条用例要求 FINISH 与 START 在同一 tick 内（elapsed=0 是最坏值），"
                                + "实际相隔 " + (f.finishTick - f.startedTick) + " tick");
                f.send(DigPhase.FINISH, CURRENT_SEQUENCE + 1);
            }));

            helper.runAfterDelay(VERIFY_DELAY, () -> {
                try {
                    check(helper, f.targetState().isAir(),
                            "创造玩家没有直通时间闸：目标格 " + f.target + " 仍是 " + f.targetState()
                                    + "。会话按生存值登记（breakTicks=" + f.breakTicks
                                    + "），elapsed=" + (f.finishTick - f.startedTick)
                                    + " 时 finish() 的 !player.isCreative() 短路必须让创造玩家立刻结算；"
                                    + f.diagnose());
                    check(helper, CrossPortalDiggingService.activeSessions() == 0,
                            "结算之后会话必须出表，实际还剩 "
                                    + CrossPortalDiggingService.activeSessions() + "；" + f.diagnose());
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

    // ------------------------------------------------------------------ 夹具

    /**
     * 建一对同维度门 + 一个真实 {@link ServerPlayer}（指定游戏模式）+ 一个合法的挖掘目标。
     *
     * <p>构造过程中任何一步失败都会先把自己造出来的东西拆干净再抛出，否则一次失败的构造会把门记录、
     * 假玩家和残留方块留在同一个服务端里，污染后续用例。
     *
     * <p>模式切换用 {@code gameMode.changeGameModeForPlayer(...)} 而不是 {@code ServerPlayer#setGameMode}：
     * 后者额外发 {@code ClientboundGameEventPacket}、重置相机、重算效果可见性，对没有客户端的夹具全是
     * 无用副作用；而 {@code ServerPlayer#isCreative()} 读的就是 {@code gameModeForPlayer}
     * （{@code ServerPlayer:1580-1583}），所以前者已经足够，并且与 {@code /gamemode} 走的是同一个方法。
     */
    private static Fixture fixture(GameTestHelper helper, Block block, GameType gameType) {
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
            level.getChunkSource().addRegionTicket(CREATIVE_BREAK_TICKET, targetChunk, 2, targetChunk);
            // 出口点到目标方块之间的那一格必须空气：射线起点正落在它的最小边界上，
            // 若那格是实心方块，原版 clip 会以距离 0 命中它，validate 里「必须正好命中上报坐标」就过不去
            level.setBlockAndUpdate(target.offset(0, 0, -1), Blocks.AIR.defaultBlockState());
            level.setBlockAndUpdate(target, block.defaultBlockState());
            check(helper, level.isLoaded(target) && level.getBlockState(target).is(block),
                    "前提：目标方块必须落在已加载区块里，否则 validate 的 isLoaded 会静默丢包，实际 "
                            + level.getBlockState(target) + " loaded=" + level.isLoaded(target));

            GameProfile profile = new GameProfile(UUID.randomUUID(), "APCreativeBreak");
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
            // 空手：黑曜石空手的生存 breakTicks 会被夹到 200（远大于容差），
            // 而石头空手在创造模式下本来就是 1——两条路径都不需要工具
            player.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);

            if (gameType == GameType.CREATIVE) {
                player.gameMode.changeGameModeForPlayer(GameType.CREATIVE);
            }
            check(helper, player.gameMode.getGameModeForPlayer() == gameType,
                    "前提：夹具玩家的游戏模式必须是 " + gameType + "，实际 "
                            + player.gameMode.getGameModeForPlayer());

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
                        level.getChunkSource().removeRegionTicket(CREATIVE_BREAK_TICKET, targetChunk, 2, targetChunk);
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
        BlockHitResult exitHit = f.level.clip(new ClipContext(rayFrom, rayTo,
                ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, f.player));
        check(helper, exitHit.getType() == HitResult.Type.BLOCK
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

    private static Vector3d center(BlockPos pos) {
        return new Vector3d(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
    }

    /**
     * 带消息的断言。
     *
     * <p>不直接用 {@code helper.assertTrue}：它的重载在不同版本间不一致（第二个参数有时是
     * 失败前等待的 tick 数而不是消息），传字符串会编译失败。
     *
     * <p>抛 {@link GameTestAssertException}（{@link RuntimeException}）而不是 {@code AssertionError}：
     * 前者会被 {@code GameTestInfo#tickInternal} 与 {@code #startTest} 的 {@code catch (Exception)} 接住，
     * 记成「这一条用例失败」；后者是 {@code Error}，会穿出整个 server tick 崩掉 GameTestServer，
     * 把其余用例的结果一起带走。断言条件本身没有任何放宽。
     */
    private static void check(GameTestHelper helper, boolean condition, String message) {
        if (!condition) {
            throw new GameTestAssertException(message);
        }
    }

    /**
     * 延时回调的「失败也清场」包装。
     *
     * <p>GameTest 的延时回调在某一步抛异常后该用例立刻 {@code done}，后面注册的回调<b>不再执行</b>，
     * 挂在最后一个回调上的清场就永远不执行；这里把清场提前到异常路径上，保证失败用例不会把门、
     * 会话、假玩家或方块留给下一个用例。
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
     * 用例收尾的四件事，缺一件就会污染后续用例：两张按玩家存的静态表、进程内的门表、
     * 以及世界里的方块与掉落物。幂等：异常路径与最后一个回调的 finally 都会调用它。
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

        /** FINISH 那一刻服务端的 tick。 */
        private long finishTick = -1L;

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
         * 复算服务端 {@code start()} 里的 {@code breakTicks}。
         *
         * <p>公式与常量逐行镜像 {@code CrossPortalDiggingService}：创造模式直接取
         * {@link #MIN_BREAK_TICKS}（这是被验证的那条分支），否则用 {@code getDestroyProgress} 的倒数并夹到
         * [{@link #MIN_BREAK_TICKS}, {@link #MAX_BREAK_TICKS}]。服务端那个方法是 private，GameTest 读不到；
         * 镜像的用途只有两个——自证夹具能触发时间闸、以及证明创造分支确实生效。
         */
        private int estimatedBreakTicks() {
            if (this.player.isCreative()) {
                return MIN_BREAK_TICKS;
            }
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
            this.level.getChunkSource().removeRegionTicket(CREATIVE_BREAK_TICKET, this.targetChunk, 2, this.targetChunk);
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
                    + " gameMode=" + this.player.gameMode.getGameModeForPlayer()
                    + " creative=" + this.player.isCreative()
                    + " instabuild=" + this.player.getAbilities().instabuild
                    + " breakTicks=" + this.breakTicks
                    + " startedTick=" + this.startedTick + " finishTick=" + this.finishTick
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
            packets.add(packet);
        }
    }
}
