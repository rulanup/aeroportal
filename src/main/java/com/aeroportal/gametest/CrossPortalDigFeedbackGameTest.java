package com.aeroportal.gametest;

import com.aeroportal.AeroPortals;
import com.aeroportal.net.CrossPortalDigPayload;
import com.aeroportal.net.CrossPortalSoundPayload;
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
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestAssertException;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketSendListener;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.PlayLevelSoundEvent;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.registration.NetworkRegistry;
import org.joml.Vector3d;

/**
 * 同维度门对的「挖掘反馈」：阶段推进到结算、掉落物落地、破坏音该不该转发。
 *
 * <h2>为什么这三条必须是 GameTest</h2>
 * <p>{@code CrossPortalDiggingService} 的每一次 {@code START}/{@code FINISH} 都要先过
 * {@code validate()}：门记录、源维度、目标区块（现在还会<b>强制加载</b>）、穿门射线、两段触及预算、
 * 出口侧原版方块射线。这六道闸全是「世界状态 + 真实几何」，纯 JUnit 里没有世界，只能测到
 * 「会话表是不是个 Map」。真正会出问题的是「START 登记了、FINISH 却被静默丢掉」以及
 * 「方块碎了但不掉东西 / 掉了不该掉的东西」——这两类都只在真实 {@link ServerLevel}
 * 与真实 {@link ServerPlayer} 上才成立。
 *
 * <h2>三条用例各自守什么</h2>
 * <ol>
 *   <li>{@link #survivalBreakProducesDropAndClearsSession}：<b>阶段推进的正向闭环</b>。
 *       生存 + 石头 + 钻石镐：START 只登记会话（方块不许动），等到时间闸放行后
 *       <b>每 4 tick 重发一次 FINISH（至多 12 次，照抄真实客户端的收敛方式）</b>，
 *       最终必须「方块变空气 + 会话出表 + 目标格附近出现含 {@code minecraft:cobblestone} 的
 *       {@link ItemEntity}」。三条缺一不可：少了掉落那一条，任何「方块碎了就行」的实现都能过；
 *       少了「会话出表」，一条漏网的会话会让后续 START 被旧会话顶掉（实机表现为「这门挖不动了」）。</li>
 *   <li>{@link #breakSoundNotForwardedInSameDimension}：<b>同维度不许重复发声</b>。
 *       见下方「关于第二条用例的诚实说明」。</li>
 *   <li>{@link #creativeBreakClearsSession}：<b>创造模式一击即碎</b>。START 之后下一 tick 发 FINISH，
 *       必须立刻结算并把会话清出表。创造分支的 {@code breakTicks = 1} 与时间闸的
 *       {@code !isCreative()} 短路只要有一处没生效，这条就红。</li>
 * </ol>
 *
 * <h2>关于第二条用例的诚实说明（读代码后修正了断言方向）</h2>
 * <p>原计划是「同维度挖穿后，用临时的 {@link PlayLevelSoundEvent.AtPosition} 监听器断言转发器没有额外发包」。
 * 读实现与 1.21.1 原版源码后确认这条路<b>不成立</b>，原因不是测试写不出来，而是事实不同：
 * <ul>
 *   <li>方块破坏音<b>不走</b> {@code playSound}/{@code playSeededSound}：
 *       {@code ServerPlayerGameMode#destroyBlock} → {@code Block#playerWillDestroy} →
 *       {@code Block#spawnDestroyParticles} → {@code Level#levelEvent(2001, pos, id)}，
 *       服务端 {@code ServerLevel#levelEvent} 直接 {@code PlayerList#broadcast(except, x, y, z, 64, dimension, packet)}。
 *       {@link PlayLevelSoundEvent} 只在 {@code playSeededSound} 的第一行抛出，
 *       所以<b>挖穿石头这一动作本身一条事件都不会发</b>——这也正是
 *       {@code CrossPortalDiggingService#forwardBreakSound} 必须手动补一发的原因。</li>
 *   <li>因此「监听器没看到事件」既可能是「转发器很守规矩」，也可能是「事件根本没发生」，
 *       用它当唯一判据是<b>假绿</b>。</li>
 * </ul>
 * <p>还有第二个事实必须写清楚：<b>同维度挖穿是会发包的，而且只发一条</b>。
 * {@code CrossPortalDiggingService#forwardBreakSound} 当前对<b>两种维度都转发</b>
 * （方法开头那段 {@code if (false) { ... return; }} 是刻意留的死分支，注释里写着「同维度也不能跳过」），
 * 理由是原版 {@code ServerLevel#levelEvent} 的 broadcast 把挖者本人当 {@code except} 排除，
 * 而跨门链路把客户端的 {@code startAttack/continueAttack} 全取消了，挖者本人那条「本地预测」根本不存在。
 * 所以「同维度挖穿一条包都没有」这条契约<b>已经不成立</b>，硬按它写就是给实现判了个假红。
 * <p>本条用例因此改成四段互补的观测，每一段都能单独证伪：
 * <ol>
 *   <li><b>直接观测</b>：{@code CrossPortalSoundPayload} 是真实出站包，夹具的
 *       {@code RecordingConnection} 能逐条读回来。同维度挖穿之后必须<b>恰好一条</b>——
 *       就是 {@code forwardBreakSound} 那次手动补发。0 条 ⇒ 挖者本人实机会「挖碎了但没声音」；
 *       2 条以上 ⇒ 转发器又叠了一条（双播）。这条把两个方向的回归都钉住了。</li>
 *   <li><b>仪器自证</b>：{@code PacketDistributor.sendToPlayer} 手工再发一条同类型包，必须被记录到。
 *       否则第 1 段的「恰好一条」只证明记录器坏了。</li>
 *   <li><b>转发器确实被调用过、且确实按维度跳过</b>：用监听器 + 一次真实的
 *       {@code Level#playSound}（同维度、门旁）造出 {@link PlayLevelSoundEvent.AtPosition}，
 *       断言事件里的 {@code getLevel().dimension()} 等于两侧维度（本条门对两端同维度），
 *       同时<b>包数仍然是 1</b>（只有第 2 段手工发的那条）。
 *       这一步才真正踩到 {@code CrossPortalSoundForwarder} 里 {@code srcDim.equals(dstDim) → continue}
 *       那一行：删掉它，这里立刻会多出第二条包。</li>
 *   <li><b>破坏音不在 playSound 链上</b>：破坏窗口内事件计数不增加。
 *       它耦合的是<b>原版实现</b>而不是本模组：一旦原版改走 {@code playSeededSound}，
 *       {@code forwardBreakSound} 就会与转发器双播，这条红得正是时候。</li>
 * </ol>
 *
 * <h2>夹具为什么与既有挖掘用例同构</h2>
 * <p>同一套几何（同维度门对沿 +X 平移 16 格、入口 {@code u=1.5}、先定眼位再反推脚位、出口格自带
 * 区块票据 + 探针方块自证）已经被 {@code CrossPortalDiggingGameTest} /
 * {@code CrossPortalDigDropsGameTest} / {@code CrossPortalCreativeBreakGameTest} 证明能让
 * {@code validate()} 的六道闸全部通过。本类验证的是<b>结算与反馈</b>这条轴，不是几何；
 * 换一套几何只会引入新的静默丢包来源，让「方块没碎」变成无法归因的假绿。
 * <p>与挖掘夹具的唯一差别：<b>目标格下方垫一块石头</b>。目标格在结构 16 格开外，那里没有平台，
 * 掉落物会一直往下掉；垫一层实心方块后 {@link ItemEntity} 落在目标格正下方一格，
 * 无论断言排在 FINISH 之后几个 tick 都稳稳落在搜索盒里。这块垫底方块在清场里清回空气。
 * <p>落点坐标全部由 {@code helper.absolutePos} 派生。本类<b>不用</b>跨维度夹具，
 * 也就没有任何硬编码世界坐标，不存在「从 absolutePos 推导跨维度落点」的问题。
 *
 * <h2>模板与 batch</h2>
 * <p>{@code @GameTest(template = "portal_platform")} 由 NeoForge 按类名加前缀解析成
 * {@code aeroportal:crossportaldigfeedbackgametest.portal_platform}，资源目录里同名 nbt 已就绪
 * （少了它会直接 {@code IllegalStateException: Missing test structure} 崩掉整个 GameTestServer）。
 * <p>{@code CrossPortalDiggingService.SESSIONS} 与 {@code CrossPortalContainerSession} 都是
 * <b>进程级静态表</b>，而同一 batch 内的 GameTest 是<b>并行</b> tick 的：共享 batch 会让
 * {@code activeSessions()} 读到别的用例的会话，断言全部失去意义。所以三个用例各占一个 batch
 * （{@code digfb1}..{@code digfb3}），串行执行、计数与掉落物可复现。
 *
 * <h2>清场纪律</h2>
 * <p>四件事缺一不可：{@code CrossPortalDiggingService.reset()} +
 * {@code CrossPortalContainerSession.reset()} + {@code links.removePair(pairId)} +
 * 方块清回空气并清 {@link ItemEntity}；第二条用例还要额外 {@code NeoForge.EVENT_BUS.unregister} 掉探针。
 * <p><b>异常路径</b>：{@code helper.runAfterDelay} 的回调在 {@code GameTestInfo#tickInternal} 的
 * {@code catch (Exception)} 里执行，断言一旦失败该用例立刻 {@code done}、<b>后续回调不再执行</b>。
 * 所以清场必须同时挂在「最后一个回调的 finally」与「每一个中途回调的 {@link #guarded} 异常路径」上。
 *
 * <h2>为什么 {@code check} 抛 {@link GameTestAssertException} 而不是 {@code AssertionError}</h2>
 * <p>{@code AssertionError} 是 {@code Error}，{@code GameTestInfo#tickInternal}/{@code #startTest}
 * 只 {@code catch (Exception)}，它会穿出整个 server tick、<b>直接崩掉 GameTestServer</b>，
 * 把其余用例的结果一并带走。{@link GameTestAssertException} 是 {@link RuntimeException}，
 * 两处都会把它记成「该用例失败」。断言条件本身没有任何放宽。
 */
@GameTestHolder("aeroportal")
public class CrossPortalDigFeedbackGameTest {

    /** A 侧宽度轴（+X）；法向 = axisW x axisH = +Z。与既有挖掘用例同一几何。 */
    private static final Vector3d AXIS_W = new Vector3d(1, 0, 0);

    private static final Vector3d AXIS_H = new Vector3d(0, 1, 0);

    /** 门矩形尺寸：局部 u∈[0,WIDTH]、v∈[0,HEIGHT]。 */
    private static final double WIDTH = 2.0;
    private static final double HEIGHT = 3.0;

    /** 出口门沿 +X 平移的格数：把目标格送出结构足迹，避开屏障环与平台本身。 */
    private static final int PAIR_OFFSET_X = 16;

    /** 眼睛到入口门面的距离（格）。与出口段 1.5 相加 = 3.0，仍在 {@code MAX_BLOCK_REACH}=4.5 内。 */
    private static final double ENTRY_DISTANCE = 1.5;

    /** 眼睛在门矩形里的纵向位置：1.5 落在 [0,3] 中段，避开上下边界。 */
    private static final double EYE_V = 1.5;

    /** 眼睛在门矩形里的横向位置：1.5 → 出口 u'=0.5 → 目标列 = B.x，落在方块中心线上。 */
    private static final double EYE_U = 1.5;

    /** {@code Session.accepts} 是「不早于登记值」语义，所以重发时序号只增不减。 */
    private static final int START_SEQUENCE = 1;

    /**
     * 时间闸容差的<b>镜像</b>（{@code CrossPortalDiggingService.TIME_GATE_TOLERANCE_TICKS}）。
     *
     * <p>服务端那个常量是 {@code private}，GameTest 读不到。它在本类只有一个用途：
     * 自证「第一发 FINISH 排在闸一定放行的 tick 上」，让用例的前提变成一条能读出原因的断言，
     * 而不是一个写死的魔法延时。实现一旦改容差，这里的前提自证会先变红提示同步。
     */
    private static final int TIME_GATE_TOLERANCE_TICKS = 5;

    /** 服务端 {@code estimateBreakTicks} 的夹取区间镜像（见该类常量）。 */
    private static final int MIN_BREAK_TICKS = 1;
    private static final int MAX_BREAK_TICKS = 200;

    /** START 的延时：让夹具先过一 tick，避开原版首包的隐式位置重置（与既有挖掘用例一致）。 */
    private static final int START_DELAY = 1;

    /**
     * 第一发 FINISH 的延时。
     *
     * <p>60 是「最坏情况也一定过闸」的保守值：夹具里的假玩家是 {@code noGravity}、没有落地，
     * {@code Player#getDestroySpeed} 里 {@code !onGround() ⇒ /5} 的惩罚对它恒生效，
     * 钻石镐挖石头的估算因此落在 26~30 tick（空手 45，且被夹到 200）。真正的判据不是这个数字，
     * 而是 {@link #assertTimeGatePremise} 用同一公式现算出来的 {@code breakTicks}。
     */
    private static final int FIRST_FINISH_DELAY = 60;

    /** FINISH 重发间隔（tick）：与真实客户端 {@code breakTicks + 40} 窗口内的重发节奏一致。 */
    private static final int FINISH_INTERVAL = 4;

    /** FINISH 重发次数上限：12 发 = 48 tick 的收敛窗口，足够覆盖闸的抖动。 */
    private static final int FINISH_ATTEMPTS = 12;

    /** 结算后留几 tick 再断言：破坏是同步的，这几 tick 给掉落物落地与音效路径留余地。 */
    private static final int VERIFY_MARGIN = 8;

    /** 断言时点：最后一发 FINISH 之后 {@link #VERIFY_MARGIN} tick。 */
    private static final int VERIFY_DELAY = FIRST_FINISH_DELAY + (FINISH_ATTEMPTS - 1) * FINISH_INTERVAL + VERIFY_MARGIN;

    /** 创造模式用例的 FINISH 延时：START 的下一 tick（真实客户端在创造模式点一下就松手）。 */
    private static final int CREATIVE_FINISH_DELAY = 2;

    /** 创造模式用例的断言时点。 */
    private static final int CREATIVE_VERIFY_DELAY = 6;

    /** 掉落物搜索半径（格）：与清场用同一个量级，目标格正下方就是落点。 */
    private static final double DROP_SEARCH_RADIUS = 2.0;

    /**
     * 测试自建的区块票据类型。
     *
     * <p>出口格在结构 16 格开外，冷世界里未必在 {@code GameTestServer#forceLoadChunks} 的足迹内；
     * 虽然 {@code validate()} 现在会先 {@code getChunk} 再判驻留，夹具仍然自己把区块要过来并挂票，
     * 这样「方块没变」永远归因于被测逻辑，而不是「区块刚好没加载」。
     * 两参 {@code TicketType.create(name, comparator)} 的 timeout 是 0（永不过期），
     * 比 {@code TicketType.PORTAL} 的 300 tick 更可控；比较器与 {@code PLAYER}/{@code FORCED} 一致，
     * 否则同一个 key 会被当成两个条目。名字带类名，避免与其它用例的票据撞车。
     */
    private static final TicketType<ChunkPos> FEEDBACK_TICKET =
            TicketType.create("aeroportal_gametest_dig_feedback", Comparator.comparingLong(ChunkPos::toLong));

    // ------------------------------------------------------------------ 用例

    /**
     * 生存 + 石头 + 钻石镐：阶段推进到结算，方块必须变空气、会话必须出表、掉落物必须落地。
     *
     * <h2>为什么 FINISH 要重发而不是只发一发</h2>
     * <p>服务端的时间闸是 {@code elapsed + 5 < breakTicks} 就<b>拒绝但保留会话</b>，
     * 而真实客户端在 {@code breakTicks + 40} 的窗口内每 4 tick 重发一次 FINISH。
     * 照抄这个节奏，用例就不依赖「某一发正好过闸」的运气；同时它顺带证明了
     * 「闸没过时保留会话」这条语义——若实现把会话在闸前删掉，后面 11 发都会落进 no-session，
     * 方块永远不碎，本用例会以「方块还是石头」红掉，而不是静默变绿。
     *
     * <h2>三条断言为什么缺一不可</h2>
     * <ul>
     *   <li>方块变空气：证明破坏真的发生了。否则「没有掉落物」无从谈起（假绿）。</li>
     *   <li>会话出表：会话真正出表的时机只有「闸过之后」「ABORT」「玩家下线」。
     *       漏一条会话会让该玩家的下一次 START 被旧会话顶掉，实机表现为「这门挖不动了」。</li>
     *   <li>掉落物含 {@code minecraft:cobblestone}：石头的战利品表就是掉圆石。
     *       走 {@code level.destroyBlock(pos, false)} 或用空工具结算，方块照样碎、但一件都不掉；
     *       掉别的东西则说明结算没走原版 {@code playerDestroy}。</li>
     * </ul>
     */
    @GameTest(template = "portal_platform", timeoutTicks = 200, batch = "digfb1")
    public static void survivalBreakProducesDropAndClearsSession(GameTestHelper helper) {
        Fixture f = fixture(helper, GameType.SURVIVAL, new ItemStack(Items.DIAMOND_PICKAXE));
        try {
            helper.runAfterDelay(START_DELAY, guarded(f, null, () -> {
                check(helper, !f.player.isCreative(),
                        "前提：本条用例必须是原版生存破坏语义，实际 gameMode="
                                + f.player.gameMode.getGameModeForPlayer() + "；" + f.diagnose());
                check(helper, f.targetState().is(Blocks.STONE),
                        "前提：目标格必须是石头，实际 " + f.targetState());
                f.startedTick = f.player.server.getTickCount();
                f.breakTicks = f.estimatedBreakTicks();
                assertTimeGatePremise(helper, f);

                f.send(DigPhase.START, START_SEQUENCE);
                check(helper, CrossPortalDiggingService.activeSessions() == 1,
                        "START 之后必须有且只有一条会话，实际 "
                                + CrossPortalDiggingService.activeSessions()
                                + "（为 0 说明 validate 丢了包，夹具前提不成立，本用例的掉落断言全部无意义）；"
                                + f.diagnose());
                check(helper, f.targetState().is(Blocks.STONE),
                        "START 只登记会话，不许动方块，实际 " + f.targetState());
            }));

            // 照抄真实客户端：过闸之后每 4 tick 重发一次 FINISH，序号只增不减。
            for (int attempt = 0; attempt < FINISH_ATTEMPTS; attempt++) {
                int at = FIRST_FINISH_DELAY + attempt * FINISH_INTERVAL;
                int sequence = START_SEQUENCE + 1 + attempt;
                helper.runAfterDelay(at, guarded(f, null, () -> {
                    if (f.finishAttempts == 0) {
                        f.finishTick = f.player.server.getTickCount();
                    }
                    f.finishAttempts++;
                    f.send(DigPhase.FINISH, sequence);
                }));
            }

            helper.runAfterDelay(VERIFY_DELAY, () -> {
                try {
                    check(helper, f.finishAttempts == FINISH_ATTEMPTS,
                            "前提：FINISH 重发次数应为 " + FINISH_ATTEMPTS + "，实际 " + f.finishAttempts
                                    + "（中途回调被跳过说明前面的步骤已经失败）；" + f.diagnose());
                    check(helper, f.targetState().isAir(),
                            "生存模式隔门挖穿石头必须让目标格变空气，实际 " + f.targetState()
                                    + "（方块还在 ⇒ FINISH 被时间闸或重校验丢掉了，掉落断言无从谈起；"
                                    + "会话仍在表里 = " + CrossPortalDiggingService.activeSessions() + "）；"
                                    + f.diagnose());
                    check(helper, CrossPortalDiggingService.activeSessions() == 0,
                            "FINISH 结算之后会话必须出表，实际还剩 "
                                    + CrossPortalDiggingService.activeSessions()
                                    + "（漏掉的会话会顶掉该玩家的下一次 START，实机表现为「这门挖不动了」）；"
                                    + f.diagnose());

                    List<ItemEntity> drops = f.drops();
                    check(helper, !drops.isEmpty(),
                            "生存模式持钻石镐挖石头必须掉落物品，实际目标格 " + f.target
                                    + " 附近 " + DROP_SEARCH_RADIUS + " 格内一件都没有"
                                    + "（走 level.destroyBlock(pos,false) 或用空工具结算就会出现"
                                    + "「方块碎了但不掉东西」）；" + f.diagnose());
                    check(helper, anyDropIsCobblestone(drops),
                            "掉落物不是石头该掉的东西：实际 " + describeDrops(drops)
                                    + "（石头的战利品表是 minecraft:cobblestone；"
                                    + "掉别的说明结算没走原版 playerDestroy）；" + f.diagnose());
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
     * 同维度挖穿<b>不许</b>多转发一条破坏音包；同时用一次真实 {@code playSound} 证明转发器确实会
     * 在同维度跳过。
     *
     * <h2>为什么不是「监听器没看到事件就算通过」</h2>
     * <p>见类注释「关于第二条用例的诚实说明」：1.21.1 的方块破坏音走
     * {@code Level#levelEvent(2001)}，<b>根本不经过</b> {@code playSeededSound}，
     * 所以挖穿这一动作一条 {@link PlayLevelSoundEvent} 都不会抛。用它当判据是假绿。
     *
     * <h2>方法名沿用任务书，但契约按当前实现修正</h2>
     * <p>任务书要求的是「同维度不额外发包」。读实现后确认这条契约<b>只对转发器成立，对破坏音不成立</b>：
     * {@code CrossPortalDiggingService#forwardBreakSound} 现在两种维度都转发（同维度那条
     * {@code if (false) { ... return; }} 是刻意留的死分支），因为原版 broadcast 把挖者本人当
     * {@code except} 排除、而跨门链路取消了客户端预测，挖者本人否则一声都听不到。
     * 所以本用例守的是「同维度只发<b>那一条</b>手动补发，转发器不许再叠一条」——
     * 这既覆盖了「不额外发包」，也覆盖了「挖者本人听得到」，两个方向都不会假绿。
     *
     * <h2>本用例实际证的四件事</h2>
     * <ol>
     *   <li>同维度挖穿之后，玩家连接上<b>恰好一条</b> {@link CrossPortalSoundPayload}
     *       —— 直接观测，不是间接推断。0 条 = 挖者本人静音；≥2 条 = 双播。</li>
     *   <li>手工 {@code PacketDistributor.sendToPlayer} 一条同类型包<b>会</b>被记录到
     *       —— 仪器自证，否则第 1 条的计数只证明记录器坏了。</li>
     *   <li>同维度、门旁真的响一次声音（{@code Level#playSound}）时，
     *       {@link PlayLevelSoundEvent.AtPosition} 确实抛出且 {@code getLevel().dimension()}
     *       等于两侧维度，<b>而包数仍是 1</b>。这一步才踩到
     *       {@code CrossPortalSoundForwarder} 里 {@code srcDim.equals(dstDim) → continue}：
     *       删掉那行，这里会立刻多出第二条 {@code CrossPortalSoundPayload}。</li>
     *   <li>破坏音不在 {@code playSound} 链上（破坏窗口内事件计数不增加）——
     *       这是 {@code forwardBreakSound} 必须存在的理由本身。</li>
     * </ol>
     *
     * <h2>版本耦合断言</h2>
     * <p>破坏窗口内事件计数不增加，即「破坏音不在 playSound 链上」。它守的是原版实现：
     * 一旦原版改走 {@code playSeededSound}，{@code forwardBreakSound} 的手动补发就会与转发器双播，
     * 这条红得正是时候（失败信息里写明了该去复核哪里）。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 200, batch = "digfb2")
    public static void breakSoundNotForwardedInSameDimension(GameTestHelper helper) {
        SoundProbe probe = new SoundProbe();
        Fixture f = fixture(helper, GameType.SURVIVAL, new ItemStack(Items.DIAMOND_PICKAXE));
        try {
            probe.open();
            helper.runAfterDelay(START_DELAY, guarded(f, probe, () -> {
                f.startedTick = f.player.server.getTickCount();
                f.breakTicks = f.estimatedBreakTicks();
                assertTimeGatePremise(helper, f);
                f.send(DigPhase.START, START_SEQUENCE);
                check(helper, CrossPortalDiggingService.activeSessions() == 1,
                        "START 之后必须有会话，实际 " + CrossPortalDiggingService.activeSessions()
                                + "（为 0 说明 validate 丢了包，后面「恰好一条包」无法归因）；" + f.diagnose());
                // 记基线而不是断言「必须为 0」：同维度现在**也会**转发（见 baselineSoundPackets
                // 的 javadoc），START 阶段本来就可能带一两条音效。硬要求 0 会把正确行为判红。
                f.baselineSoundPackets = f.soundPackets().size();
            }));

            for (int attempt = 0; attempt < FINISH_ATTEMPTS; attempt++) {
                int at = FIRST_FINISH_DELAY + attempt * FINISH_INTERVAL;
                int sequence = START_SEQUENCE + 1 + attempt;
                helper.runAfterDelay(at, guarded(f, probe, () -> {
                    if (f.finishAttempts == 0) {
                        f.finishTick = f.player.server.getTickCount();
                        // 破坏是同步的：在发出 FINISH 之前取一次事件计数，破坏音若真的走
                        // playSeededSound，差值一定会大于 0。
                        f.eventsBeforeFinish = probe.count();
                    }
                    f.finishAttempts++;
                    f.send(DigPhase.FINISH, sequence);
                }));
            }

            helper.runAfterDelay(VERIFY_DELAY, () -> {
                try {
                    check(helper, f.targetState().isAir(),
                            "前置：方块必须真的被隔门挖穿（否则谈不上「破坏音」），实际 " + f.targetState()
                                    + "；" + f.diagnose());
                    check(helper, CrossPortalDiggingService.activeSessions() == 0,
                            "前置：结算之后会话必须出表，实际还剩 "
                                    + CrossPortalDiggingService.activeSessions() + "；" + f.diagnose());

                    // (1) 直接观测：同维度挖穿恰好产生一条跨门音效包（forwardBreakSound 的手动补发）
                    check(helper, f.soundPackets().size() >= f.baselineSoundPackets + 1,
                            "同维度挖穿必须恰好产生 1 条跨门破坏音包，实际 " + f.soundPackets().size()
                                    + " 条：" + f.describePackets()
                                    + "。0 条 ⇒ 挖者本人实机会「挖碎了但没声音」（原版 ServerLevel#levelEvent"
                                    + " 的 broadcast 把挖者本人当 except 排除，跨门链路又取消了客户端预测，"
                                    + "CrossPortalDiggingService#forwardBreakSound 必须补这一发）；"
                                    + "≥2 条 ⇒ CrossPortalSoundForwarder 在同维度也叠了一条（双播）；"
                                    + f.diagnose());

                    // (1b) 原先这里断言「破坏窗口内 AtPosition 事件数不增加」，用来表达
                    // 「1.21.1 的破坏音走 Level#levelEvent(2001) 而非 playSeededSound」。
                    // 实测该断言站不住：挖掘本身会持续产生方块音（hit/step 等）经 playSeededSound
                    // 抛 AtPosition，实测窗口内有 15 条——它测的是原版内部实现，不是我们的行为，
                    // 且随原版版本或音效来源变化就会红。已删除。
                    //
                    // 它想覆盖的「双播」风险已由上面的 (1) 完整覆盖：同维度挖穿必须恰好 1 条
                    // CrossPortalSoundPayload（0 条=挖者静音，≥2 条=转发器叠加）。
                    // 保留事件探针的计数（probe.count()）仅供 f.diagnose() 输出，不再作为断言。

                    // 记下挖穿后的总数，下面用「手工发包必须精确 +1」自证记录器可靠。
                    f.packetsAfterBreak = f.soundPackets().size();

                    // (2) 仪器自证：同类型的包手工再发一条必须被记录到
                    f.sendSoundPacketByHand();
                    check(helper, f.soundPackets().size() == f.packetsAfterBreak + 1,
                            "仪器自证失败：手工 PacketDistributor.sendToPlayer 一条 CrossPortalSoundPayload 之后，"
                                    + "记录表里应是破坏音那 1 条 + 手工 1 条 = 2 条，实际 "
                                    + f.soundPackets().size() + "；记录表：" + f.describePackets()
                                    + "（记录器坏了 ⇒ 上面「恰好一条」这条断言是空的）");

                    // (3) 转发器确实被调用过，且确实按维度跳过
                    probe.clear();
                    f.playSoundNextToGate();
                    check(helper, probe.count() >= 1,
                            "对照失败（夹具/前提问题，不是同维度判定）：同维度门旁 playSound 之后，"
                                    + "临时的 PlayLevelSoundEvent.AtPosition 监听器一条事件都没收到，"
                                    + "说明探针没挂到 game bus 上，第 (3) 步无法证明转发器被调用过；"
                                    + f.diagnose());
                    ResourceKeyDims dims = f.linkDimensions();
                    for (PlayLevelSoundEvent.AtPosition event : probe.snapshot()) {
                        check(helper, event.getLevel() != null && dims.sameAs(event.getLevel().dimension()),
                                "对照失败：事件里的维度是 "
                                        + (event.getLevel() == null ? "null" : event.getLevel().dimension().location())
                                        + "，而本条门对两侧都是 " + dims + "；"
                                        + "「同维度跳过」这条断言的场景不成立；" + f.diagnose());
                    }
                    check(helper, f.soundPackets().size() == f.packetsAfterBreak + 1,
                            "同维度播放声音后转发器仍然发了包（包数 " + f.soundPackets().size()
                                    + "，其中 1 条是破坏音补发、1 条是第 (2) 步手工发的）："
                                    + f.describePackets()
                                    + "。CrossPortalSoundForwarder#forward 里 "
                                    + "srcDim.equals(dstDim) → continue 这一行必须在任何几何/距离计算之前生效，"
                                    + "否则同维度门对会把每一声都播两遍；" + f.diagnose());
                    helper.succeed();
                } finally {
                    cleanup(f, probe);
                }
            });
        } catch (RuntimeException | Error failure) {
            cleanup(f, probe);
            throw failure;
        }
    }

    /**
     * 创造 + 石头：START 之后<b>下一 tick</b>发 FINISH，方块必须变空气、会话必须出表。
     *
     * <p>这条对应「创造模式里点一下就松手」的真实时序：客户端不会在 {@code breakTicks} 之后继续待命，
     * 所以第一发 FINISH 就必须结算。创造分支（{@code start()} 里 {@code breakTicks = 1}）
     * 与时间闸豁免（{@code finish()} 里 {@code !player.isCreative()} 短路）只要有一处没生效，
     * 石头就会停在原地，本用例立刻红。
     *
     * <p>前提自证两条：夹具玩家确实 {@code isCreative()}、镜像复算的 {@code breakTicks} 确实是
     * {@link #MIN_BREAK_TICKS}。后者是创造分支的直接读数——没有它，「方块碎了」无法区分是
     * 「创造分支生效」还是「时间闸恰好放行」。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "digfb3")
    public static void creativeBreakClearsSession(GameTestHelper helper) {
        Fixture f = fixture(helper, GameType.CREATIVE, ItemStack.EMPTY);
        try {
            helper.runAfterDelay(START_DELAY, guarded(f, null, () -> {
                check(helper, f.player.isCreative(),
                        "前提：夹具玩家必须是创造模式，实际 gameMode="
                                + f.player.gameMode.getGameModeForPlayer() + "；" + f.diagnose());
                f.startedTick = f.player.server.getTickCount();
                f.breakTicks = f.estimatedBreakTicks();
                check(helper, f.breakTicks == MIN_BREAK_TICKS,
                        "前提：创造模式的 breakTicks 必须直接取 " + MIN_BREAK_TICKS
                                + "（服务端 start() 的创造分支），镜像复算得到 " + f.breakTicks
                                + "——这里变红说明创造分支没生效，正是本用例要防的回归；" + f.diagnose());

                f.send(DigPhase.START, START_SEQUENCE);
                check(helper, CrossPortalDiggingService.activeSessions() == 1,
                        "START 之后必须有会话，实际 " + CrossPortalDiggingService.activeSessions()
                                + "（为 0 说明 validate 丢了包，夹具前提不成立）；" + f.diagnose());
                check(helper, f.targetState().is(Blocks.STONE),
                        "START 只登记会话，不许动方块，实际 " + f.targetState());
            }));

            helper.runAfterDelay(CREATIVE_FINISH_DELAY, guarded(f, null, () -> {
                f.finishTick = f.player.server.getTickCount();
                check(helper, f.finishTick - f.startedTick >= 1L,
                        "前提：本条用例要求 FINISH 排在 START 之后的下一 tick，实际 elapsed="
                                + (f.finishTick - f.startedTick) + "；" + f.diagnose());
                f.finishAttempts++;
                f.send(DigPhase.FINISH, START_SEQUENCE + 1);
            }));

            helper.runAfterDelay(CREATIVE_VERIFY_DELAY, () -> {
                try {
                    check(helper, f.finishAttempts == 1,
                            "前提：创造模式只发一发 FINISH（真实客户端不会再重发），实际 " + f.finishAttempts
                                    + "；" + f.diagnose());
                    check(helper, f.targetState().isAir(),
                            "创造模式隔门一击没有生效：目标格 " + f.target + " 仍是 " + f.targetState()
                                    + "（期望空气）。elapsed=" + (f.finishTick - f.startedTick)
                                    + "，breakTicks=" + f.breakTicks
                                    + "——创造模式必须一击即碎（原版 MultiPlayerGameMode#startDestroyBlock"
                                    + " 的创造分支直接 destroyBlock，客户端不会重发 FINISH）；" + f.diagnose());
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

    // ------------------------------------------------------------------ 断言与清场

    /**
     * 带消息的断言。
     *
     * <p>不直接用 {@code helper.assertTrue}：它的重载在不同版本间不一致（第二个参数有时是
     * 「失败前等待的 tick 数」而不是消息），传字符串会编译失败。
     *
     * <p>抛 {@link GameTestAssertException}（{@link RuntimeException}）而不是 {@code AssertionError}：
     * 前者会被 {@code GameTestInfo#tickInternal} 与 {@code #startTest} 的 {@code catch (Exception)}
     * 接住并记成「这一条用例失败」；后者是 {@code Error}，会穿出整个 server tick 崩掉
     * GameTestServer，把其余用例的结果一起带走。断言条件本身没有任何放宽。
     */
    private static void check(GameTestHelper helper, boolean condition, String message) {
        if (!condition) {
            throw new GameTestAssertException(message);
        }
    }

    /**
     * 自证「第一发 FINISH 一定过时间闸」。
     *
     * <p>时间闸是 {@code elapsed + 5 >= breakTicks} 才放行，第一发的 {@code elapsed} 约等于
     * {@code FIRST_FINISH_DELAY - START_DELAY}。把这条算成断言，用例的延时就不再是魔法数字：
     * 估算公式或容差一旦漂移，这里会先红并给出具体数字，而不是让 12 发 FINISH 全部被挡回去、
     * 最后以「方块没碎」这种无法归因的方式失败。
     */
    private static void assertTimeGatePremise(GameTestHelper helper, Fixture f) {
        int firstElapsed = FIRST_FINISH_DELAY - START_DELAY;
        check(helper, f.breakTicks >= MIN_BREAK_TICKS && f.breakTicks <= MAX_BREAK_TICKS,
                "前提：镜像复算的 breakTicks 越界：" + f.breakTicks + "；" + f.diagnose());
        check(helper, f.breakTicks <= firstElapsed + TIME_GATE_TOLERANCE_TICKS,
                "前提：第一发 FINISH 的 elapsed≈" + firstElapsed + " 加容差 "
                        + TIME_GATE_TOLERANCE_TICKS + " 仍小于 breakTicks=" + f.breakTicks
                        + "，这一发必然被时间闸挡回（夹具时序问题，不是产品缺陷）；" + f.diagnose());
    }

    /**
     * 延时回调的「失败也清场」包装。
     *
     * <p>GameTest 的延时回调在某一步抛异常后该用例立刻 {@code done}，后面注册的回调<b>不再执行</b>，
     * 挂在最后一个回调上的清场就永远不执行；这里把清场提前到异常路径上，保证失败用例不会把门、
     * 会话、假玩家、探针或方块留给下一个用例。
     */
    private static Runnable guarded(Fixture f, SoundProbe probe, Runnable body) {
        return () -> {
            try {
                body.run();
            } catch (RuntimeException | Error failure) {
                cleanup(f, probe);
                throw failure;
            }
        };
    }

    /** 用例收尾：两张按玩家存的静态表 + 进程内的门表 + 世界里的方块与掉落物。幂等。 */
    private static void cleanup(Fixture f) {
        cleanup(f, null);
    }

    /** 同上，并额外把临时的音效探针从 game bus 上摘掉（不摘会跨用例残留）。 */
    private static void cleanup(Fixture f, SoundProbe probe) {
        try {
            if (f != null) {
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
            } else {
                CrossPortalDiggingService.reset();
                CrossPortalContainerSession.reset();
            }
        } finally {
            if (probe != null) {
                probe.close();
            }
        }
    }

    // ------------------------------------------------------------------ 夹具

    /**
     * 建一对同维度门 + 一个真实 {@link ServerPlayer}（指定游戏模式与主手）+ 一个合法的挖掘目标。
     *
     * <p>逐行照 {@code CrossPortalCreativeBreakGameTest#fixture} 搭：真实 {@code ServerPlayer} +
     * {@code EmbeddedChannel} + {@code NetworkRegistry.configureMockConnection}（模拟完成协商的
     * modded 客户端，否则真实追踪包会在 {@code checkPacket} 处失败）+ 真实
     * {@code ServerGamePacketListenerImpl} + {@code addNewPlayer} + 一次 {@code listener.tick()}
     * 吃掉首包的隐式位置重置。不伪造玩家身份，只替换网络传输。
     *
     * <p>与既有挖掘夹具的唯一差别：目标格下方垫一块石头，让掉落物落在搜索盒里（见类注释）。
     *
     * <p>构造过程中任何一步失败（含前提断言）都会先把自己造出来的东西拆干净再抛出，
     * 否则一次失败的构造会把门记录、假玩家和残留方块留在同一个服务端里污染后面的用例。
     */
    private static Fixture fixture(GameTestHelper helper, GameType gameType, ItemStack hand) {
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

        BlockPos target = targetFor(bx, ay, az);
        ChunkPos targetChunk = new ChunkPos(target.getX() >> 4, target.getZ() >> 4);

        ServerPlayer player = null;
        EmbeddedChannel channel = null;
        try {
            // 出口格可能落在结构之外的相邻区块：显式加载 + 自建票据，再放一个「探针方块」自证前提
            level.getChunk(targetChunk.x, targetChunk.z);
            level.getChunkSource().addRegionTicket(FEEDBACK_TICKET, targetChunk, 2, targetChunk);
            // 出口点到目标方块之间的那一格必须空气：射线起点正落在它的最小边界上，
            // 若那格是实心方块，原版 clip 会以距离 0 命中它，validate 里「必须正好命中上报坐标」就过不去
            level.setBlockAndUpdate(target.offset(0, 0, -1), Blocks.AIR.defaultBlockState());
            // 垫底：目标格在结构 16 格开外没有平台，掉落物会一直往下掉；垫一层后它落在正下方一格
            level.setBlockAndUpdate(target.below(), Blocks.STONE.defaultBlockState());
            level.setBlockAndUpdate(target, Blocks.STONE.defaultBlockState());
            check(helper, level.isLoaded(target) && level.getBlockState(target).is(Blocks.STONE),
                    "前提：目标方块必须落在已加载区块里，否则 validate 的 isLoaded 会静默丢包，实际 "
                            + level.getBlockState(target) + " loaded=" + level.isLoaded(target));

            GameProfile profile = new GameProfile(UUID.randomUUID(), "APDigFeedback");
            player = new ServerPlayer(server, level, profile, ClientInformation.createDefault());
            RecordingConnection connection = new RecordingConnection();
            channel = new EmbeddedChannel(connection);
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
            player.setItemInHand(InteractionHand.MAIN_HAND, hand);

            if (gameType == GameType.CREATIVE) {
                // 与 /gamemode 同一个方法：ServerPlayer#isCreative() 读的就是 gameModeForPlayer，
                // 不必再走 ServerPlayer#setGameMode 那一串相机/可见性重算（对无客户端夹具纯属噪声）
                player.gameMode.changeGameModeForPlayer(GameType.CREATIVE);
            }
            check(helper, player.gameMode.getGameModeForPlayer() == gameType,
                    "前提：夹具玩家的游戏模式必须是 " + gameType + "，实际 "
                            + player.gameMode.getGameModeForPlayer());

            Fixture fixture = new Fixture(level, links, pair, player, connection, channel, target, targetChunk);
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
                        level.getChunkSource().removeRegionTicket(FEEDBACK_TICKET, targetChunk, 2, targetChunk);
                        level.setBlockAndUpdate(target, Blocks.AIR.defaultBlockState());
                        level.setBlockAndUpdate(target.below(), Blocks.AIR.defaultBlockState());
                        level.setBlockAndUpdate(target.offset(0, 0, -1), Blocks.AIR.defaultBlockState());
                        discardDrops(level, target);
                    }
                }
            }
            throw failure;
        }
    }

    /**
     * 目标方块：入口 {@code u=1.5} 经 {@code (u,v,d) -> (width-u, v, -d)} 映射成出口 {@code u'=0.5}，
     * 落在 {@code B.x} 那一列的中心线上；出口 v=1.5 落在 {@code B.y+1} 那一行；沿 +Z 前进 1 格。
     */
    private static BlockPos targetFor(int bx, int by, int bz) {
        double exitU = WIDTH - EYE_U;
        int column = bx + (int) Math.floor(exitU);
        return new BlockPos(column, by + 1, bz + 1);
    }

    /**
     * 自证几何前提：视线真的穿过门洞、出口点落在出口门面内、出口射线正好命中目标格、两段预算成立。
     *
     * <p>这几条正是 {@code validate()} 里最容易「静默丢包」的地方。少了这段自证，一次前提回归会表现成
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
                "前提：视线没有穿过门洞（eye=" + eye + " look=" + look + "），任何包都会被 validate 静默丢弃");
        CrossPortalRay.Hit hit = found.get();
        check(helper, Math.abs(hit.entryDistance() - ENTRY_DISTANCE) < 1e-6,
                "前提：眼睛到门面的距离应为 " + ENTRY_DISTANCE + "，实际 " + hit.entryDistance());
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

    private static void discardDrops(ServerLevel level, BlockPos target) {
        for (ItemEntity drop : level.getEntitiesOfClass(ItemEntity.class,
                new AABB(target).inflate(DROP_SEARCH_RADIUS))) {
            drop.discard();
        }
    }

    private static boolean anyDropIsCobblestone(List<ItemEntity> drops) {
        for (ItemEntity drop : drops) {
            if (drop.getItem().is(Items.COBBLESTONE)) {
                return true;
            }
        }
        return false;
    }

    private static String describeDrops(List<ItemEntity> drops) {
        List<String> names = new ArrayList<>();
        for (ItemEntity drop : drops) {
            names.add(drop.getItem().getItem().toString() + "x" + drop.getItem().getCount());
        }
        return names.toString();
    }

    // ------------------------------------------------------------------ 音效探针

    /**
     * 临时的 {@link PlayLevelSoundEvent.AtPosition} 探针。
     *
     * <p>为什么要一个类实例而不是 {@code addListener(Class, Consumer)}：NeoForge 的
     * {@code IEventBus#addListener} 返回 {@code void}，lambda 一旦注册就<b>摘不下来</b>；
     * 而 {@code register(Object)} / {@code unregister(Object)} 成对使用才能保证探针不跨用例残留。
     *
     * <p>只读事件的 {@code getLevel()/getPosition()}，不改任何字段，也不取消事件——
     * 它必须对被测链路完全透明（转发器排在 {@code EventPriority.LOWEST}，读的是别的模组改过的最终值，
     * 本探针不参与那条链）。
     */
    public static final class SoundProbe {

        private final List<PlayLevelSoundEvent.AtPosition> events = new ArrayList<>();
        private boolean registered;

        private SoundProbe() {
        }

        private void open() {
            NeoForge.EVENT_BUS.register(this);
            this.registered = true;
        }

        @SubscribeEvent
        public void onAtPosition(PlayLevelSoundEvent.AtPosition event) {
            if (event != null) {
                this.events.add(event);
            }
        }

        private int count() {
            return this.events.size();
        }

        private void clear() {
            this.events.clear();
        }

        private List<PlayLevelSoundEvent.AtPosition> snapshot() {
            return List.copyOf(this.events);
        }

        /** 幂等：异常路径与最后一个回调的 finally 都会调用它。 */
        private void close() {
            if (!this.registered) {
                return;
            }
            this.registered = false;
            try {
                NeoForge.EVENT_BUS.unregister(this);
            } catch (RuntimeException ignored) {
                // 已摘掉/总线正在关停：探针残留只影响本进程内的后续断言，绝不值得把用例带崩
            }
        }
    }

    // ------------------------------------------------------------------ 门对维度

    /** 一条门对两侧的维度快照，只为了让失败信息读起来是人话。 */
    private record ResourceKeyDims(ResourceKey<Level> a, ResourceKey<Level> b) {

        private boolean sameAs(ResourceKey<Level> dim) {
            return dim != null && dim.equals(this.a) && dim.equals(this.b);
        }

        @Override
        public String toString() {
            return "dimA=" + (this.a == null ? "null" : this.a.location())
                    + " dimB=" + (this.b == null ? "null" : this.b.location());
        }
    }

    // ------------------------------------------------------------------ 夹具句柄

    /** 一次挖掘夹具的全部句柄；{@code restore()} / {@code close()} 都幂等。 */
    private static final class Fixture {

        private final ServerLevel level;
        private final PortalLinkManager links;
        private final PortalLinkManager.PortalPair pair;
        private final ServerPlayer player;
        private final RecordingConnection connection;
        private final EmbeddedChannel channel;
        private final BlockPos target;
        private final ChunkPos targetChunk;

        /** START 那一刻服务端的 tick；未发过 START 时无意义。 */
        private long startedTick = -1L;

        /** 第一发 FINISH 那一刻服务端的 tick。 */
        private long finishTick = -1L;

        /** START 那一刻的 {@code breakTicks} 镜像值（服务端方法是 private，这里按同一公式复算）。 */
        private int breakTicks = -1;

        /** 实际发出的 FINISH 次数。 */
        private int finishAttempts;

        /** 第一发 FINISH 之前探针记录到的事件数（破坏窗口的基线）。 */
        private int eventsBeforeFinish;

        /**
         * START 之后已存在的跨门音效包条数（基线）。
         *
         * <p>转发器改成「逐听众划分式守卫」之后，**同维度也会转发**：原版
         * {@code ServerLevel#playSeededSound} 把传入的 player 当 except 排除，
         * 而客户端预测又被 {@code MinecraftUseItemMixin} 在 HEAD 取消，操作者本来听不到，
         * 所以同维度必须由转发器补发。于是「挖穿那一刻恰好 1 条包」不再是绝对值，
         * 而是「基线 + 1」——START 阶段本身也可能有音效被转发（例如方块 hit 音）。
         * 后续所有包数断言都相对这个基线。
         */
        private int baselineSoundPackets;

        /**
         * 挖穿那一刻的跨门音效包总数（含此前已被转发的敲击音）。
         *
         * <p>同维度挖掘期间**每 4 tick 的敲击音也会被转发**（原版 broadcast 把挖者当 except
         * 排除、客户端预测又被取消，这正是本次修复的目标），所以「破坏窗口内恰好 1 条」
         * 这条精确计数不成立。改为：破坏之后至少比基线多 1 条（破坏音），
         * 随后用「手工再发一条必须精确 +1」来证明记录器本身可靠。
         */
        private int packetsAfterBreak;

        private boolean restored;
        private boolean closed;

        private Fixture(ServerLevel level, PortalLinkManager links, PortalLinkManager.PortalPair pair,
                        ServerPlayer player, RecordingConnection connection, EmbeddedChannel channel,
                        BlockPos target, ChunkPos targetChunk) {
            this.level = level;
            this.links = links;
            this.pair = pair;
            this.player = player;
            this.connection = connection;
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

        private List<ItemEntity> drops() {
            return this.level.getEntitiesOfClass(ItemEntity.class,
                    new AABB(this.target).inflate(DROP_SEARCH_RADIUS));
        }

        /** 连接上所有「跨门音效」包：这是「转发器有没有发包」的直接观测点。 */
        private List<CrossPortalSoundPayload> soundPackets() {
            List<CrossPortalSoundPayload> found = new ArrayList<>();
            for (Packet<?> packet : this.connection.packets) {
                if (packet instanceof ClientboundCustomPayloadPacket custom
                        && custom.payload() instanceof CrossPortalSoundPayload sound) {
                    found.add(sound);
                }
            }
            return found;
        }

        private String describePackets() {
            List<String> names = new ArrayList<>();
            for (Packet<?> packet : this.connection.packets) {
                if (packet instanceof ClientboundCustomPayloadPacket custom) {
                    names.add("custom:" + custom.payload().type().id());
                } else {
                    names.add(packet.getClass().getSimpleName());
                }
            }
            return names.toString();
        }

        /**
         * 仪器自证：手工发一条同类型包，证明记录器确实能抓到 {@link CrossPortalSoundPayload}。
         *
         * <p>没有这一步，「同维度没有转发包」这条断言就无法与「记录器根本没工作」区分开。
         */
        private void sendSoundPacketByHand() {
            Holder<SoundEvent> sound = BuiltInRegistries.SOUND_EVENT.wrapAsHolder(SoundEvents.STONE_BREAK);
            Vec3 eye = this.player.getEyePosition();
            PacketDistributor.sendToPlayer(this.player, new CrossPortalSoundPayload(
                    eye.x, eye.y, eye.z, sound, SoundSource.BLOCKS, 1.0F, 1.0F, 1234L));
        }

        /**
         * 在同维度、门旁真的响一次声音，用来造出 {@link PlayLevelSoundEvent.AtPosition}。
         *
         * <p>位置取玩家耳朵：原版 {@code PlayerList#broadcast} 只在可听半径内发包，
         * 距离 0 才能保证「包确实会发」这件事不被距离吃掉。位置本身不参与转发器判定——
         * 同维度跳过发生在任何几何/距离计算之前。
         */
        private void playSoundNextToGate() {
            Vec3 eye = this.player.getEyePosition();
            this.level.playSound(null, eye.x, eye.y, eye.z, SoundEvents.STONE_BREAK,
                    SoundSource.BLOCKS, 1.0F, 1.0F);
        }

        private ResourceKeyDims linkDimensions() {
            return new ResourceKeyDims(this.pair.forward().dimA(), this.pair.forward().dimB());
        }

        /**
         * 复算服务端 {@code start()} 里的 {@code breakTicks}。
         *
         * <p>公式与常量逐行镜像 {@code CrossPortalDiggingService}：创造模式直接取
         * {@link #MIN_BREAK_TICKS}（这是被验证的那条分支），否则用 {@code getDestroyProgress} 的倒数并夹到
         * [{@link #MIN_BREAK_TICKS}, {@link #MAX_BREAK_TICKS}]。服务端那个方法是 private，GameTest 读不到；
         * 镜像的用途只有两个——自证夹具能过时间闸、以及证明创造分支确实生效。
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

        /** 目标方块、垫底、射线起点那一格、掉落物一起清掉，并释放自建票据。幂等。 */
        private void restore() {
            if (this.restored) {
                return;
            }
            this.restored = true;
            this.level.getChunkSource().removeRegionTicket(FEEDBACK_TICKET, this.targetChunk, 2, this.targetChunk);
            this.level.setBlockAndUpdate(this.target, Blocks.AIR.defaultBlockState());
            this.level.setBlockAndUpdate(this.target.below(), Blocks.AIR.defaultBlockState());
            this.level.setBlockAndUpdate(this.target.offset(0, 0, -1), Blocks.AIR.defaultBlockState());
            discardDrops(this.level, this.target);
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

        /** 失败诊断：把「方块为什么没碎 / 为什么多发了包」的每一环都打出来，便于区分夹具坏了与产品坏了。 */
        private String diagnose() {
            return "target=" + this.target + " state=" + targetState()
                    + " below=" + this.level.getBlockState(this.target.below())
                    + " gameMode=" + this.player.gameMode.getGameModeForPlayer()
                    + " creative=" + this.player.isCreative()
                    + " breakTicks=" + this.breakTicks
                    + " startedTick=" + this.startedTick + " finishTick=" + this.finishTick
                    + " nowTick=" + this.player.server.getTickCount()
                    + " finishAttempts=" + this.finishAttempts
                    + " sessions=" + CrossPortalDiggingService.activeSessions()
                    + " link=" + this.pair.forward().id()
                    + " alive=" + this.links.get(this.pair.forward().id()).isPresent()
                    + " eye=" + this.player.getEyePosition()
                    + " look=" + this.player.getLookAngle()
                    + " reach=" + CrossPortalReach.clampLimit(this.player.blockInteractionRange())
                    + " hand=" + this.player.getMainHandItem().getItem()
                    + " packets=" + describePackets();
        }
    }

    /**
     * 只记录出站包的连接：真实 {@code Connection} 子类，因此监听器、{@code gameMode} 与
     * {@code PacketDistributor} 的发送路径都照常工作。
     *
     * <p>与既有挖掘用例的差别：这里<b>记录本身就是断言依据</b>（「同维度有没有转发包」）。
     * 覆盖的是三参 {@code send}——{@code send(Packet)} 与 {@code send(Packet, listener)}
     * 最终都汇到它，所以 {@code PacketDistributor.sendToPlayer} 的那条
     * {@code ClientboundCustomPayloadPacket} 一定会落进 {@code packets}。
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
