package com.aeroportal.gametest;

import com.aeroportal.AeroPortals;
import com.aeroportal.net.CrossPortalDigPayload;
import com.aeroportal.net.CrossPortalInteractPayload;
import com.aeroportal.net.DigPhase;
import com.aeroportal.portal.CrossPortalRay;
import com.aeroportal.portal.CrossPortalReach;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.portal.PortalLinkManager;
import com.aeroportal.server.CrossPortalContainerSession;
import com.aeroportal.server.CrossPortalDiggingService;
import com.aeroportal.server.CrossPortalInteractionService;
import com.aeroportal.teleport.PortalChunkWarmer;
import com.mojang.authlib.GameProfile;
import io.netty.channel.embedded.EmbeddedChannel;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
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
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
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
 * 跨维度（主世界 ↔ 下界）的<b>隔门放置</b>、<b>生存挖碎</b>与「目标区块未驻留时不再被拒」。
 *
 * <h2>本类守的是哪三条契约</h2>
 * <ol>
 *   <li>隔门放置必须落在<b>目标维度</b>那一格，主世界同坐标一动不动，手持堆叠只减 1（8 → 7）；</li>
 *   <li>生存挖掘必须等够 {@code breakTicks} 之后才结算（靠重发 FINISH 收敛），结算同样落在下界；</li>
 *   <li>本轮修复的那道闸：{@code CrossPortalDiggingService#validate} 里「先 {@code getChunk} 强制加载、
 *       再判 {@code isLoaded}」——目标区块<b>不在内存里</b>时，一次完全合法的 START 也必须被接受。</li>
 * </ol>
 *
 * <h2>为什么这些必须在跨维度夹具上做</h2>
 * <p>同维度用例里「玩家所在维度」与「目标维度」是同一个 {@link ServerLevel}，
 * 于是「写错维度」这类缺陷<b>结构上不可见</b>——写错也写在同一格里，断言照样绿。
 * 本类把门 B 放到下界近原点，让两个维度成为常态上的不同对象，缺陷才会显形。
 *
 * <h2>几何（全部由代码自证，不硬编码结论）</h2>
 * <p>门 A 在结构内（{@code absolutePos(1,1,1)}），门 B 在下界 {@code (0,64,0)}；两扇门基底都是
 * {@code axisW=+X, axisH=+Y}，所以门面法向 = {@code axisW × axisH} = <b>+Z</b>（指向进入侧），
 * 映射是刚体旋转 {@code (u,v,d) -> (W-u, v, -d)}。
 * <p>玩家站在门 A 正前方 {@code ENTRY_DISTANCE=2.0} 格、眼位取门矩形内 {@code (u,v)=(1.5,1.5)}：
 * 入口距离 2.0；出口点 {@code (0.5, 65.5, 0)}；出口方向 <b>+Z</b>；剩余额度 {@code 4.5-2.0=2.5}；
 * 出口射线沿 +Z 的第一格就是 {@code (0,65,1)}，两段 {@code 2.0 + 1.5 = 3.5 < 4.5}。
 * <p>每个用例都先把这条几何自证一遍（射线穿洞、触及预算、出口侧原版射线命中格与命中面）。
 * 少了它，一次前提回归会表现成「方块没变」，而不是一条能直接读出原因的失败。
 *
 * <h2>下界落点为什么必须是近原点常量</h2>
 * <p>GameTest 把结构摆在 {@code ±7.2M} 量级。下界若沿用那组坐标，{@code getChunk} 就要在冷世界里
 * 同步生成一片极远的下界区块（CI 上十几分钟，而 Gradle 侧没有超时）。原点附近的区块属于
 * 下界出生点区块带，最便宜。所以下界坐标一律是 {@code NETHER_*} 常量，<b>绝不</b>从
 * {@code helper.absolutePos(...)} 推导。
 *
 * <h2>为什么用 region ticket 而不是 {@code setChunkForced}</h2>
 * <p>{@code setChunkForced} 会把坐标写进 {@code ForcedChunksSavedData} 并落盘：下一次跑测试时
 * 那些区块在启动阶段就被加载好了，测试于是「本地绿、CI 红」（热世界假绿）。这里用只在内存里生效的
 * {@code addRegionTicket}，再用一个<b>探针方块</b>把「区块真的加载且可写」自证出来。
 *
 * <h2>为什么一个用例一个 batch</h2>
 * <p>{@code CrossPortalDiggingService.SESSIONS} 与 {@code CrossPortalInteractionService.RECENT}
 * 都是进程级静态表，门表也是全局的，而下界那几格更是所有跨维度用例共用的固定坐标。
 * 同 batch 的 GameTest 是并行 tick 的，共用状态会让 {@code activeSessions()} 与方块断言互相污染。
 * 一个用例一个 batch ⇒ 串行 ⇒ 可复现。
 *
 * <h2>「目标区块未驻留」这个前提是怎么造出来的（第 2、3 条用例）</h2>
 * <p>{@code Level#isLoaded} <b>不会触发加载</b>，它只回答「这一刻在不在内存里」；所以「未驻留」
 * 这个状态只能等出来，不能直接摆出来。可用的手段只有撤掉所有驻留来源，然后等区块自己掉出内存：
 * <ol>
 *   <li>撤掉本夹具自建的 {@link #CROSS_DIMENSION_TICKET}；</li>
 *   <li>撤掉 {@code PortalChunkWarmer} 的预热票据（{@link PortalChunkWarmer#releaseAll}）——
 *       它是「玩家站在门口就给对侧挂票据」的进程级静态表，上一用例的残票同样会钉住这一格；</li>
 *   <li>{@code getChunk} 会顺手挂一个 {@code TicketType.UNKNOWN}（等级 33 = border，timeout 1 tick），
 *       它在 {@code DistanceManager#purgeStaleTickets} 里过期；随后
 *       {@code ChunkMap#updateChunkScheduling} 把这一格放进 {@code toDrop}，
 *       {@code ChunkMap#tick} → {@code processUnloads} 把它挪进 {@code pendingUnloads}，
 *       下一次 {@code promoteChunkMap} 刷新 {@code visibleChunkMap} 之后 {@code isLoaded} 就为 false。</li>
 * </ol>
 * <p>所以第 2、3 条用例不是「一撤票就断言」，而是<b>每 tick 轮询一次 {@code isLoaded}</b>，
 * 谁先看到「未驻留」谁就在<b>同一 tick</b>里发 START。轮询窗口用尽仍驻留 ⇒ 用例<b>直接失败</b>
 * 并说明「夹具没能构造出前提」，而不是把断言放宽成「区块还驻留也算过」——
 * 那样这条用例就退化成「重复测一遍正常路径」，什么也没证明。
 *
 * <h2>玩家为什么必须在「区块已撤离」的那一 tick 才建</h2>
 * <p>{@link PortalChunkWarmer#ACTIVATION_RANGE} 是 24 格：只要有一名玩家站在门口，
 * 它每 tick（{@code ServerTickEvent.Post}）都会给<b>对侧</b>门所在区块挂票据。提前建玩家就等于
 * 自己把目标区块重新钉住，撤离永远等不到。而 {@code ServerTickEvent.Post} 排在
 * {@code tickChildren}（GameTest 回调就在其中）之后，所以在同一个回调里「建玩家 + 发 START」时，
 * 预热票据这一 tick 还没挂上——这恰好是实机里「玩家刚走到门口、预热还没落地就开挖」的窗口，
 * 也正是本轮修复要覆盖的那条路径。
 *
 * <h2>为什么失败信息里的方块读数必须惰性求值</h2>
 * <p>{@code Level#getBlockState} <b>会</b>触发同步加载。若把它写在断言消息里（Java 会先算实参），
 * 一次「通过」的断言也会顺手把目标区块加载起来——「发 START 时区块未驻留」这个前提就被自己毁掉了，
 * 用例会变成假绿。所以凡是消息里带 {@link #describe} 的断言一律走 {@link #checkLazy}：
 * 消息只在<b>失败时</b>才求值，成功路径上一个方块都不读。
 *
 * <h2>清场纪律</h2>
 * <p>每个用例都要收干净：{@link CrossPortalDiggingService#reset()}、
 * {@link CrossPortalContainerSession#reset()}、{@code links.removePair(pairId)}、
 * 改过的方块还原成空气、以及破坏产生的 {@link ItemEntity}。
 * <p>延时序列里断言失败会从 {@code runAfterDelay} 回调冒到 server tick，挂在方法末尾的
 * {@code finally} 在回调执行之前就跑完了（门与假玩家会被先拆掉），所以清场必须同时挂在
 * 「最后一个回调的 {@code finally}」与「每一个中途回调的 {@link #guarded} 异常路径」上，
 * 并用 {@link Once} 保证只收一次。
 *
 * <h2>为什么 {@code check} 抛 {@link GameTestAssertException} 而不是 {@code AssertionError}</h2>
 * <p>{@code GameTestInfo#tickInternal} 与 {@code #startTest} 都只 {@code catch (Exception)}；
 * {@code AssertionError} 是 {@code Error}，会穿出整个 server tick、<b>直接崩掉 GameTestServer</b>，
 * 把其余用例的结果一起带走。{@link GameTestAssertException} 是 {@link RuntimeException}，
 * 两处都会被记成「这一条用例失败」。断言强度没有任何放宽。
 *
 * <h2>模板</h2>
 * <p>{@code @GameTest(template = "portal_platform")} 由 NeoForge 按<b>类名小写</b>加前缀，
 * 解析成 {@code aeroportal:crossportalcrossdimoperationgametest.portal_platform}；
 * 资源目录里同名 nbt 已就绪。少了它会直接 {@code IllegalStateException: Missing test structure}
 * 让整个 GameTestServer 崩掉。
 */
@GameTestHolder("aeroportal")
public class CrossPortalCrossDimOperationGameTest {

    private static final Vector3d AXIS_W = new Vector3d(1, 0, 0);
    private static final Vector3d AXIS_H = new Vector3d(0, 1, 0);

    /** 门矩形尺寸：局部 u∈[0,WIDTH]、v∈[0,HEIGHT]，法向 = axisW × axisH = +Z。 */
    private static final double WIDTH = 2.0;
    private static final double HEIGHT = 3.0;

    /** 下界落点：近原点常量（理由见类注释，绝不能从结构坐标推导）。 */
    private static final int NETHER_X = 0;
    private static final int NETHER_Y = 64;
    private static final int NETHER_Z = 0;

    /** 门 A 在结构里的原点（相对坐标）：portal_platform 是 5×5 的石头平台，y=0 一层，上面全是空气。 */
    private static final BlockPos ENTRY_RELATIVE = new BlockPos(1, 1, 1);

    /**
     * 眼位在门矩形内的局部坐标。
     *
     * <p>{@code EYE_U=1.5} 映射到出口 {@code u'=W-1.5=0.5}，正好落在下界方块列 {@code NETHER_X+0}
     * 的<b>中心线</b>上；取 1.0 会让射线贴着两格的公共面走，原版 {@code clip} 命中哪一格就不确定了。
     * {@code EYE_V=1.5} 同理落在 {@code NETHER_Y+1} 那一行的中线（65.5），既不贴边界也不压天花板。
     */
    private static final double EYE_U = 1.5;
    private static final double EYE_V = 1.5;

    /** 眼睛到入口门面的距离（格）。与出口段 1.5 相加 = 3.5，仍在原版方块交互距离 4.5 内。 */
    private static final double ENTRY_DISTANCE = 2.0;

    /** 下界目标格：出口点 {@code (0.5, 65.5, 0)} 沿 +Z 的第一格。 */
    private static final BlockPos NETHER_TARGET = new BlockPos(NETHER_X, NETHER_Y + 1, NETHER_Z + 1);

    /** 目标格的支撑方块：可替换植物（SHORT_GRASS）的存活前提是脚下属于 DIRT 系。 */
    private static final BlockPos NETHER_TARGET_SUPPORT = new BlockPos(NETHER_X, NETHER_Y, NETHER_Z + 1);

    /** 出口点所在的那一格（射线起点正落在它的最小 Z 边界上）：必须是空气。 */
    private static final BlockPos NETHER_CORRIDOR = new BlockPos(NETHER_X, NETHER_Y + 1, NETHER_Z);

    /** 出口点之外的第二格：同样必须是空气，否则对照读数不干净。 */
    private static final BlockPos NETHER_CORRIDOR_2 = new BlockPos(NETHER_X, NETHER_Y + 1, NETHER_Z + 2);

    private static final ChunkPos NETHER_CHUNK = new ChunkPos(0, 0);

    /** 探针方块：只用来证明落点区块真的加载且可写，位置远在门搜索盒之外。 */
    private static final BlockPos NETHER_PROBE = new BlockPos(8, NETHER_Y, 8);

    /** 清场时要还原的下界格子（用例里被改写过的那几格，外加门 B 附近的空气带）。 */
    private static final BlockPos[] NETHER_TOUCHED = {
            NETHER_CORRIDOR, NETHER_TARGET, NETHER_CORRIDOR_2, NETHER_TARGET_SUPPORT, NETHER_PROBE,
            new BlockPos(1, 63, 1), new BlockPos(1, 64, 1), new BlockPos(1, 65, 1), new BlockPos(1, 66, 1),
            new BlockPos(1, 63, 2), new BlockPos(1, 64, 2), new BlockPos(1, 65, 2), new BlockPos(1, 66, 2),
    };

    /**
     * 测试自建的区块票据类型。
     *
     * <p>两参 {@code TicketType.create(name, comparator)} 的 timeout 是 0（永不过期），
     * 比 {@code TicketType.PORTAL} 的 300 tick 更可控；比较器必须与 {@code PLAYER}/{@code FORCED}
     * 一致用 {@code ChunkPos::toLong}，否则同一个 key 会被当成两个条目。
     * 名字里带类名，避免与其它用例的票据 key 撞车。
     */
    private static final TicketType<ChunkPos> CROSS_DIMENSION_TICKET =
            TicketType.create("aeroportal_gametest_cross_dim_operation", Comparator.comparingLong(ChunkPos::toLong));

    /** 撤票动作排在第一个 tick：让「撤票 → UNKNOWN 票过期 → 掉出内存」有足够 tick 数走完。 */
    private static final int EVICT_SETUP_DELAY = 1;

    /** 轮询起点：撤票之后至少给一个 tick 让 {@code purgeStaleTickets} 先过期 UNKNOWN 票。 */
    private static final int EVICT_FIRST_ATTEMPT_DELAY = 3;

    /** 轮询次数（每 tick 一次）：20 次覆盖到第 22 tick，远大于实测的 1~3 tick 卸载延迟。 */
    private static final int EVICT_ATTEMPTS = 20;

    /** 第一次重发 FINISH 的延时：必须晚于最后一次轮询，保证 START 一定已经发过。 */
    private static final int FINISH_FIRST_DELAY = 26;

    /** 客户端在 {@code breakTicks + 40} 窗口内每 4 tick 重发一次 FINISH：这里照抄这个节奏。 */
    private static final int FINISH_RESEND_INTERVAL = 4;

    /** 最多重发次数（12 次 ⇒ 覆盖到第 70 tick）。钻石镐挖石头的 breakTicks 实测 ≈26~29。 */
    private static final int FINISH_RESENDS = 12;

    /** 最终断言所在的 tick：一定晚于最后一次重发，也一定晚于 {@code breakTicks + 5}。 */
    private static final int FINAL_CHECK_DELAY = 78;

    // ------------------------------------------------------------------ 用例

    /**
     * 隔门放置：主世界玩家手持 8 个 STONE，朝门 A 发 {@code place=true}，
     * 方块必须落在<b>下界</b> {@code (0,65,1)}，主世界同坐标一动不动，手持堆叠只减 1（8 → 7）。
     *
     * <h2>为什么目标格放的是 SHORT_GRASS 而不是空气</h2>
     * <p>两条硬约束把目标格的形态钉死了：
     * <ol>
     *   <li>{@code CrossPortalInteractionService.resolve} 里 {@code targetsPos(...)} 要求出口侧原版射线
     *       <b>正好命中上报的那一格</b>——空气打不出命中，所以目标格必须有形状；</li>
     *   <li>放置分支走 {@code BlockItem#place(BlockPlaceContext)}，而 {@code BlockPlaceContext#getClickedPos()}
     *       是 {@code replaceClicked ? 被点格 : 被点格.relative(face)}，{@code replaceClicked} 又来自
     *       {@code BlockState#canBeReplaced}。目标是不可替换的实心方块时，方块会落到<b>相邻格</b>
     *       而不是上报格，断言就不再是「目标格变成了手里的方块」。</li>
     * </ol>
     * <p>{@code SHORT_GRASS} 同时满足两者：{@code .replaceable()}、碰撞箱能被射线打到、
     * 且是客户端 {@code isPlacement} 认可的非实心方块。脚下垫泥土是它的存活前提。
     *
     * <h2>为什么还要断言堆叠 8 → 7</h2>
     * <p>{@code BlockItem#place} 末尾是 {@code itemstack.consume(1, player)}，
     * 生存玩家（{@code hasInfiniteMaterials()} 为 false）必须真的少一个。这一条把两类缺陷分开：
     * 「方块放上去了但物品没扣」（服务端另造了一条不扣物品的放置路径）与「一次点击放了两块」
     * （堆叠会掉到 6，或相邻格多出一块）。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 200, batch = "xop1")
    public static void crossDimPlaceLandsInNether(GameTestHelper helper) {
        Rig rig = openRig(helper);
        try {
            ServerLevel nether = rig.nether();
            nether.setBlockAndUpdate(NETHER_TARGET_SUPPORT, Blocks.DIRT.defaultBlockState());
            nether.setBlockAndUpdate(NETHER_TARGET, Blocks.SHORT_GRASS.defaultBlockState());
            checkLazy(nether.isLoaded(NETHER_TARGET) && nether.getBlockState(NETHER_TARGET).is(Blocks.SHORT_GRASS),
                    () -> "前提：下界目标格没保持 SHORT_GRASS（" + describe(nether, NETHER_TARGET)
                            + "）——可替换植物的存活前提被破坏，后面的断言会变成假红");

            // 维度隔离的对照读数：主世界绝对 (0,65,1) 与下界目标格同坐标。
            BlockState overworldBefore = rig.overworld().getBlockState(NETHER_TARGET);

            rig.player = openPlayer(helper, rig.overworld(), "APCrossDimOperationPlace",
                    rig.aimX(), rig.aimEyeY(), rig.aimZ());
            assertAimPremise(helper, rig);

            rig.player.player().setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.STONE, 8));
            CrossPortalInteractionService.handle(rig.player.player(), new CrossPortalInteractPayload(
                    rig.portalId(), true, NETHER_TARGET, Direction.NORTH, 0.5F, 0.5F, 0.5F, false, true));

            checkLazy(nether.getBlockState(NETHER_TARGET).is(Blocks.STONE),
                    () -> "隔门放置没有落到下界目标格：" + describe(nether, NETHER_TARGET)
                            + "（期望 minecraft:stone；仍是 SHORT_GRASS 说明 resolve() 的射线/触及/命中格校验把它拒了）");
            checkLazy(rig.overworld().getBlockState(NETHER_TARGET).equals(overworldBefore),
                    () -> "维度隔离失败：主世界同坐标被改动了 → " + describe(rig.overworld(), NETHER_TARGET)
                            + "，本应是 " + overworldBefore);
            checkLazy(rig.player.player().getMainHandItem().getCount() == 7,
                    () -> "手持堆叠必须从 8 减到 7，实际 "
                            + rig.player.player().getMainHandItem().getCount()
                            + "——BlockItem#place 末尾的 consume(1, player) 必须真的作用在这名生存玩家身上；"
                            + "数量更少说明这次点击放了两块以上，数量仍为 8 说明放置走了另一条不扣物品的路径");
        } finally {
            rig.cleanup();
        }
        helper.succeed();
    }

    /**
     * 生存挖碎（同时覆盖「validate 之前强制加载目标区块」）：下界目标格放 STONE，
     * 生存玩家持 DIAMOND_PICKAXE；<b>先把目标区块撤离驻留</b>，在它脱离内存的那一 tick 发 START
     * （必须被接受），再每 4 tick 重发 FINISH 共 12 次 → 下界必须变空气、会话出表、主世界同坐标不动。
     *
     * <h2>为什么 START 必须发生在「区块未驻留」的那一刻</h2>
     * <p>这正是本轮修复的闸：{@code validate} 里 {@code Level#isLoaded} <b>不触发加载</b>，
     * 旧实现直接判它，于是「票据空窗期」（玩家刚走到门口、{@code PortalChunkWarmer} 还没挂上票据）
     * 里一次完全合法的挖掘会被静默丢成 chunk-not-loaded，客户端看到的是「准星有框、按下去没反应」。
     * 新实现在 {@code isLoaded} 之前先 {@code getChunk}，把区块自己要回来。
     * <p>所以这条用例的前提是<b>可观测的</b>：{@code !nether.isLoaded(NETHER_TARGET)} 成立时才发 START，
     * 发完再断言 {@code isLoaded} 变 true——一进一出两个读数一起，才证明「强制加载」真的发生了。
     *
     * <h2>为什么必须真的重发 FINISH</h2>
     * <p>服务端有<b>时间闸</b>（{@code TIME_GATE_TOLERANCE_TICKS=5}）：{@code elapsed + 5 < breakTicks}
     * 时 FINISH 被拒但<b>会话保留</b>。这条设计只有配合客户端重发才收敛——真实客户端在
     * {@code breakTicks} 之后每 4 tick 重发一次，直到目标变空或超过 {@code breakTicks + 40}。
     * GameTest 只发一次时，一次「差 1 tick」就会永远不碎；而若时间闸那一支把会话删掉，
     * 所有重发都会落进 no-session——这正是「门对面挖了半天没反应」的根因。
     *
     * <h2>为什么这是本类最可能红的一条</h2>
     * <p>破坏最终由 {@code player.gameMode.destroyBlock(pos)} 执行，而 {@code ServerPlayerGameMode.level}
     * 绑定的是<b>玩家自身维度</b>（主世界）。跨维度时若不临时切 level，它会去改主世界同坐标那一格，
     * 而且对空气也返回 {@code true}，兜底分支永远不会触发。若这里红了，修的是 main 侧的执行路径。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 200, batch = "xop2")
    public static void crossDimSurvivalBreakThroughPortal(GameTestHelper helper) {
        Rig rig = openRig(helper);
        final Once once = new Once();
        final Runnable cleanup = () -> {
            if (once.mark()) {
                rig.cleanup();
            }
        };
        boolean deferred = false;
        try {
            ServerLevel nether = rig.nether();
            nether.setBlockAndUpdate(NETHER_TARGET, Blocks.STONE.defaultBlockState());
            checkLazy(nether.isLoaded(NETHER_TARGET) && nether.getBlockState(NETHER_TARGET).is(Blocks.STONE),
                    () -> "前提：下界目标格必须是 STONE 且已驻留，实际 " + describe(nether, NETHER_TARGET));
            final BlockState overworldBefore = rig.overworld().getBlockState(NETHER_TARGET);
            deferred = true;

            // 1) 撤掉所有驻留来源（自建票据 + 预热票据）。
            helper.runAfterDelay(EVICT_SETUP_DELAY, guarded(once, cleanup, () -> {
                rig.releaseChunkRetainers();
                // 撤票不会立刻卸载：卸载发生在关卡 tick 的 processUnloads 里，而本回调跑在它之后。
                // 这条读数同时也证明「轮询」是必要的，而不是撤票当拍就该看到 false。
                checkLazy(nether.isLoaded(NETHER_TARGET),
                        () -> "前提：撤票当拍区块应当仍在内存里（卸载发生在下一次关卡 tick），实际 "
                                + describe(nether, NETHER_TARGET));
            }));

            // 2) 每 tick 轮询：谁先看到「未驻留」，谁就在同一 tick 里建玩家 + 发 START。
            for (int i = 0; i < EVICT_ATTEMPTS; i++) {
                helper.runAfterDelay(EVICT_FIRST_ATTEMPT_DELAY + i, guarded(once, cleanup, () -> {
                    if (rig.started) {
                        return;
                    }
                    if (nether.isLoaded(NETHER_TARGET)) {
                        return;
                    }
                    startOnEvictedChunk(helper, rig);
                }));
            }

            // 3) 重发 FINISH（真实客户端的节奏：每 4 tick 一次）。
            for (int i = 0; i < FINISH_RESENDS; i++) {
                final int sequence = 2 + i;
                helper.runAfterDelay(FINISH_FIRST_DELAY + FINISH_RESEND_INTERVAL * i,
                        guarded(once, cleanup, () -> {
                            if (!rig.started) {
                                return;
                            }
                            CrossPortalDiggingService.handle(rig.player.player(), new CrossPortalDigPayload(
                                    rig.portalId(), true, NETHER_TARGET, Direction.NORTH, DigPhase.FINISH, sequence));
                        }));
            }

            // 4) 终局断言。
            helper.runAfterDelay(FINAL_CHECK_DELAY, guarded(once, cleanup, () -> {
                try {
                    checkLazy(rig.started, () -> "夹具没能构造出「目标区块未驻留」这个前提：撤票之后 "
                            + EVICT_ATTEMPTS + " tick 内 nether.isLoaded(" + NETHER_TARGET.toShortString()
                            + ") 一直为 true（" + describe(nether, NETHER_TARGET) + "），"
                            + "所以 START 从未发出。这条用例的全部判别力都建立在"
                            + "「validate 在区块未驻留时仍接受」上，不能在没有前提的情况下放行；"
                            + "请先查是谁还在驻留这个区块（自建票据 / PortalChunkWarmer 残票 / 其它票据）");
                    checkLazy(nether.getBlockState(NETHER_TARGET).isAir(),
                            () -> "重发 FINISH 之后下界目标格仍未挖掉：" + describe(nether, NETHER_TARGET)
                                    + "。跨维度破坏必须落在目标维度；若 main 侧用 player.gameMode.destroyBlock(pos)，"
                                    + "而 ServerPlayerGameMode.level 绑定的是玩家自身维度（主世界），"
                                    + "破坏就会落到主世界同坐标，且它对空气也返回 true，"
                                    + "所以兜底的 target.destroyBlock 永远不会触发。"
                                    + "另一种可能是时间闸没被重发序列满足（会话是否还在：activeSessions="
                                    + CrossPortalDiggingService.activeSessions() + "）");
                    check(CrossPortalDiggingService.activeSessions() == 0,
                            "FINISH 过闸之后会话必须出表，实际还剩 "
                                    + CrossPortalDiggingService.activeSessions());
                    checkLazy(rig.overworld().getBlockState(NETHER_TARGET).equals(overworldBefore),
                            () -> "维度隔离失败：主世界同坐标被改动了 → " + describe(rig.overworld(), NETHER_TARGET)
                                    + "，本应是 " + overworldBefore);
                    helper.succeed();
                } finally {
                    cleanup.run();
                }
            }));
        } finally {
            if (!deferred) {
                cleanup.run();
            }
        }
    }

    /**
     * 目标区块未驻留时不再被拒：与上一条同样的撤离步骤，但只发 START，不发 FINISH。
     *
     * <p>断言三件事，缺一条都会退化成假绿：
     * <ol>
     *   <li>START 之前 {@code isLoaded} 为 false（否则「未驻留」这个前提根本没成立，
     *       用例只是在重复测正常路径）；</li>
     *   <li>{@code activeSessions() == 1}——旧实现会在这里静默丢成 chunk-not-loaded；</li>
     *   <li>START 之后 {@code isLoaded} 变 true 且目标格仍是 STONE——这是「强制加载真的发生了」
     *       的直接读数，也顺带证明撤离期间方块状态没有被写坏。</li>
     * </ol>
     * <p>之所以单独留一条只测 START 的用例：上一条把「START 被接受」与「重发序列挖穿」绑在一起，
     * 一旦它红了，无法一眼分清是 validate 的强制加载坏了、还是时间闸/结算路径坏了。这条把
     * 前半段单独钉住，失败信息就能直接归因。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 200, batch = "xop3")
    public static void crossDimChunkNotLoadedNoLongerRejects(GameTestHelper helper) {
        Rig rig = openRig(helper);
        final Once once = new Once();
        final Runnable cleanup = () -> {
            if (once.mark()) {
                rig.cleanup();
            }
        };
        boolean deferred = false;
        try {
            ServerLevel nether = rig.nether();
            nether.setBlockAndUpdate(NETHER_TARGET, Blocks.STONE.defaultBlockState());
            checkLazy(nether.isLoaded(NETHER_TARGET) && nether.getBlockState(NETHER_TARGET).is(Blocks.STONE),
                    () -> "前提：下界目标格必须是 STONE 且已驻留，实际 " + describe(nether, NETHER_TARGET));
            deferred = true;

            helper.runAfterDelay(EVICT_SETUP_DELAY, guarded(once, cleanup, rig::releaseChunkRetainers));

            for (int i = 0; i < EVICT_ATTEMPTS; i++) {
                helper.runAfterDelay(EVICT_FIRST_ATTEMPT_DELAY + i, guarded(once, cleanup, () -> {
                    if (rig.started) {
                        return;
                    }
                    if (nether.isLoaded(NETHER_TARGET)) {
                        return;
                    }
                    try {
                        startOnEvictedChunk(helper, rig);
                        helper.succeed();
                    } finally {
                        cleanup.run();
                    }
                }));
            }

            // 轮询窗口用尽仍未撤离：直接失败，不许把断言放宽成「驻留着也算过」。
            helper.runAfterDelay(EVICT_FIRST_ATTEMPT_DELAY + EVICT_ATTEMPTS, guarded(once, cleanup, () -> {
                try {
                    checkLazy(rig.started, () -> "夹具没能构造出「目标区块未驻留」这个前提：撤票之后 "
                            + EVICT_ATTEMPTS + " tick 内 nether.isLoaded(" + NETHER_TARGET.toShortString()
                            + ") 一直为 true（" + describe(nether, NETHER_TARGET) + "）。"
                            + "没有这个前提，本条用例就无法区分「validate 会强制加载」与"
                            + "「区块本来就在内存里」，因此判失败而不是放行");
                } finally {
                    cleanup.run();
                }
            }));
        } finally {
            if (!deferred) {
                cleanup.run();
            }
        }
    }

    // ------------------------------------------------------------------ 撤离 + START

    /**
     * 在「目标区块已经脱离驻留」的这一 tick 里建玩家、发 START，并断言它被接受。
     *
     * <p>调用方负责保证 {@code !nether.isLoaded(NETHER_TARGET)}；这里再自证一次（{@code isLoaded}
     * 不触发加载，多读一次不会破坏前提）。
     *
     * <p>顺序是「纯几何前提 → START → 出口侧 clip 自证」：
     * {@code assertExitClip} 要读目标维度的方块，一读就会把区块加载起来，所以它必须排在 START 之后。
     * 放在 START 之前的只有 {@link CrossPortalRay} + {@link CrossPortalReach}（纯数学，不碰世界）。
     */
    private static void startOnEvictedChunk(GameTestHelper helper, Rig rig) {
        ServerLevel nether = rig.nether();
        checkLazy(!nether.isLoaded(NETHER_TARGET),
                () -> "前提：发 START 这一刻目标区块必须未驻留，实际 " + describe(nether, NETHER_TARGET));

        // 玩家只能在「已撤离」的这一 tick 才建：PortalChunkWarmer 每 tick 按「玩家是否站在门口」
        // 给对侧挂票据，提前建玩家会把区块重新钉住（理由见类注释）。
        rig.player = openPlayer(helper, rig.overworld(), "APCrossDimOperationBreak",
                rig.aimX(), rig.aimEyeY(), rig.aimZ());
        // 钻石镐：让原版破坏路径能正常走（否则 canHarvest 分支会掩盖真实行为）。
        rig.player.player().setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.DIAMOND_PICKAXE));
        CrossPortalDiggingService.reset();

        // 纯几何自证：射线真的穿过门洞、两段预算成立。这一步不读目标维度的方块。
        assertRayAndBudgetPremise(helper, rig);

        CrossPortalDiggingService.handle(rig.player.player(), new CrossPortalDigPayload(
                rig.portalId(), true, NETHER_TARGET, Direction.NORTH, DigPhase.START, 1));
        rig.started = true;

        checkLazy(CrossPortalDiggingService.activeSessions() == 1,
                () -> "START 被静默丢弃：目标区块当时不在内存里（isLoaded 撤票后为 false），"
                        + "旧实现会在这里判 chunk-not-loaded；本轮修复要求 validate 先 getChunk 强制加载再判驻留。"
                        + "activeSessions=" + CrossPortalDiggingService.activeSessions()
                        + "，目标格 " + describe(nether, NETHER_TARGET));
        checkLazy(nether.isLoaded(NETHER_TARGET),
                () -> "强制加载没有留下可观测效果：START 被接受之后目标区块必须已经驻留，实际 "
                        + describe(nether, NETHER_TARGET)
                        + "——validate 里的 target.getChunk(...) 必须真的把区块要回来");
        checkLazy(nether.getBlockState(NETHER_TARGET).is(Blocks.STONE),
                () -> "START 只登记会话，不能动方块，实际 " + describe(nether, NETHER_TARGET)
                        + "（撤离期间被写成空气说明区块卸载/重载丢了方块状态）");

        // 区块已驻留，现在才能做出口侧原版射线的自证。
        assertExitClip(helper, rig);
    }

    // ------------------------------------------------------------------ 门对与下界前提

    /**
     * 建门对 + 把下界落点区块抬到可用状态 + 用探针方块自证。
     *
     * <p>任何一步失败（含前提断言）都不会留下半成品：门对是最后一步，建好即返回，调用方负责
     * {@link Rig#cleanup()}；这里保证「要么全成立，要么直接抛出」。
     */
    private static Rig openRig(GameTestHelper helper) {
        ServerLevel overworld = helper.getLevel();
        MinecraftServer server = overworld.getServer();
        ServerLevel nether = server.getLevel(Level.NETHER);
        // 这是前提，不是放宽断言：GameTestServer 的世界维度取自 WorldPresets.FLAT，
        // 该预设与普通世界一样声明了 overworld/nether/end 三个 LevelStem，所以下界一定存在。
        check(nether != null,
                "下界 ServerLevel 不存在，跨维度用例的前提不成立（WorldPresets.FLAT 应声明三个 LevelStem）");
        PortalLinkManager links = AeroPortals.links();
        check(links != null, "portal link manager not initialised");

        // 1) 显式生成落点区块。
        nether.getChunk(NETHER_CHUNK.x, NETHER_CHUNK.z);
        // 2) region ticket：33 - distance = 31 → entity-ticking；不用 setChunkForced（会写盘）。
        nether.getChunkSource().addRegionTicket(CROSS_DIMENSION_TICKET, NETHER_CHUNK, 2, NETHER_CHUNK);
        // 3) 探针方块自证：区块真的加载且可写。读不回来就直接失败，
        //    否则后面所有「方块没变」的断言都会退化成「根本没写进去」。
        nether.setBlockAndUpdate(NETHER_PROBE, Blocks.STONE.defaultBlockState());
        checkLazy(nether.isLoaded(NETHER_PROBE) && nether.getBlockState(NETHER_PROBE).is(Blocks.STONE),
                () -> "下界探针方块写不进去 → 落点区块没有真正加载，跨维度用例的前提不成立："
                        + describe(nether, NETHER_PROBE));

        // 出口点到目标格之间的两格必须是空气：射线起点正落在 NETHER_CORRIDOR 的最小 Z 边界上，
        // 那格若是实心方块，原版 clip 会以距离 0 命中它，「必须正好命中上报坐标」就过不去。
        nether.setBlockAndUpdate(NETHER_CORRIDOR, Blocks.AIR.defaultBlockState());
        nether.setBlockAndUpdate(NETHER_CORRIDOR_2, Blocks.AIR.defaultBlockState());

        // 维度隔离断言读的是「主世界绝对 (0,65,1)」这一格：它就是下界目标格的同坐标对照，
        // 必须可读（否则隔离断言读到的是未加载区块的默认值）。原点区块属于出生点区块带，最便宜。
        // 放在建门对之前：建门对之后不再做任何可能抛异常的事，失败就不会留下半条门记录。
        overworld.getChunk(0, 0);

        BlockPos base = helper.absolutePos(ENTRY_RELATIVE);
        Vector3d entryOrigin = new Vector3d(base.getX(), base.getY(), base.getZ());
        Vector3d exitOrigin = new Vector3d(NETHER_X, NETHER_Y, NETHER_Z);
        PortalLinkManager.PortalPair pair = links.createPair(
                PortalEndpoint.world(entryOrigin, AXIS_W, AXIS_H, WIDTH, HEIGHT),
                PortalEndpoint.world(exitOrigin, AXIS_W, AXIS_H, WIDTH, HEIGHT),
                overworld.dimension(), nether.dimension());

        return new Rig(overworld, nether, links, pair, base);
    }

    /** 一对跨维度门 + 一个可能迟到创建的假玩家的全部句柄；{@link #cleanup()} 幂等。 */
    private static final class Rig {

        private final ServerLevel overworld;
        private final ServerLevel nether;
        private final PortalLinkManager links;
        private final PortalLinkManager.PortalPair pair;
        private final BlockPos entryBase;

        /** 假玩家：第 1 条用例在建门后立刻创建，第 2、3 条用例要等区块撤离之后才创建。 */
        private PlayerFixture player;

        /** START 是否已经发出（第 2、3 条用例的轮询与重发都靠它做闸）。 */
        private boolean started;

        private boolean closed;

        private Rig(ServerLevel overworld, ServerLevel nether, PortalLinkManager links,
                    PortalLinkManager.PortalPair pair, BlockPos entryBase) {
            this.overworld = overworld;
            this.nether = nether;
            this.links = links;
            this.pair = pair;
            this.entryBase = entryBase;
        }

        private ServerLevel overworld() {
            return this.overworld;
        }

        private ServerLevel nether() {
            return this.nether;
        }

        private PortalLinkManager links() {
            return this.links;
        }

        private PortalLinkManager.PortalPair pair() {
            return this.pair;
        }

        private UUID portalId() {
            return this.pair.forward().id();
        }

        /** 眼位 X：门 A 原点 + EYE_U，映射到出口 u'=0.5，正对下界目标列的中心线。 */
        private double aimX() {
            return this.entryBase.getX() + EYE_U;
        }

        /** 眼位 Y：门 A 原点 + EYE_V（1.5），落在下界 {@code NETHER_Y+1} 那一行的中线。 */
        private double aimEyeY() {
            return this.entryBase.getY() + EYE_V;
        }

        /** 眼位 Z：门 A 面 + ENTRY_DISTANCE，入口段 2.0。 */
        private double aimZ() {
            return this.entryBase.getZ() + ENTRY_DISTANCE;
        }

        /**
         * 撤掉所有会让目标区块留在内存里的票据，让它在随后几 tick 里自己掉出去。
         *
         * <p>两件事缺一不可：本夹具自建的 region ticket，以及 {@code PortalChunkWarmer} 的预热票据。
         * 后者是进程级静态表（{@code HELD}），上一个用例的残票同样会钉住这一格；本用例此刻还没有玩家，
         * 所以 {@code releaseAll} 只是把残票一并归还，下一 tick 预热器也不会重新挂上。
         */
        private void releaseChunkRetainers() {
            PortalChunkWarmer.releaseAll(this.nether.getServer());
            this.nether.getChunkSource()
                    .removeRegionTicket(CROSS_DIMENSION_TICKET, NETHER_CHUNK, 2, NETHER_CHUNK);
        }

        /**
         * 用例收尾：方块还原成空气、清掉落物、撤票、解链、丢两张静态会话表、关假玩家。
         *
         * <p>顺序是「先世界、后表」：会话表里记着坐标，先清方块能让任何意外的后续 tick 看到干净世界；
         * 门对删除放在 {@code finally} 最外层，即使前面抛异常也不会在全局门表里留半条记录。
         * 幂等：异常路径与最后一个回调的 {@code finally} 都会调它。
         */
        private void cleanup() {
            if (this.closed) {
                return;
            }
            this.closed = true;
            try {
                for (BlockPos pos : NETHER_TOUCHED) {
                    this.nether.setBlockAndUpdate(pos, Blocks.AIR.defaultBlockState());
                }
                // 破坏会 spawn ItemEntity（原版 destroyBlock 的掉落）：一颗掉在 ~原点 的下界石头会活到
                // 5 分钟后，跨用例读方块状态不受影响，但它会 tick、会合并、会出现在后续用例的实体查询里。
                clearDrops(this.nether, NETHER_TARGET);
                this.nether.getChunkSource()
                        .removeRegionTicket(CROSS_DIMENSION_TICKET, NETHER_CHUNK, 2, NETHER_CHUNK);
            } finally {
                try {
                    this.links.removePair(this.pair.pairId());
                } finally {
                    try {
                        CrossPortalDiggingService.reset();
                    } finally {
                        try {
                            CrossPortalContainerSession.reset();
                        } finally {
                            if (this.player != null) {
                                this.player.close();
                            }
                        }
                    }
                }
            }
        }
    }

    /** 清掉某一格附近的掉落物（破坏用例产生的 {@link ItemEntity}）。 */
    private static void clearDrops(ServerLevel level, BlockPos center) {
        AABB box = new AABB(center).inflate(8.0);
        for (ItemEntity item : level.getEntitiesOfClass(ItemEntity.class, box)) {
            item.discard();
        }
    }

    // ------------------------------------------------------------------ 几何前提自证

    /** 穿门命中：视线必须真的穿过门洞，否则后面所有断言都无意义。 */
    private static CrossPortalRay.Hit rayThroughDoor(GameTestHelper helper, Rig rig) {
        PortalLink link = rig.pair().forward();
        PortalGeometry a = link.a().resolve(rig.links().frameProvider());
        PortalGeometry b = link.b().resolve(rig.links().frameProvider());
        ServerPlayer player = rig.player.player();
        double reach = CrossPortalReach.clampLimit(player.blockInteractionRange());
        Optional<CrossPortalRay.Hit> found = CrossPortalRay.find(link, true, a, b,
                eyeOf(player), lookOf(player), reach);
        checkLazy(found.isPresent(),
                () -> "前提：视线没有穿过门洞（eye=" + player.getEyePosition()
                        + " look=" + player.getLookAngle() + " a.origin=" + a.origin()
                        + " b.origin=" + b.origin() + " reach=" + reach + "）");
        return found.get();
    }

    /** 纯几何前提：射线穿洞 + 两段触及预算成立。不读任何方块，所以可以在区块未驻留时调用。 */
    private static void assertRayAndBudgetPremise(GameTestHelper helper, Rig rig) {
        CrossPortalRay.Hit hit = rayThroughDoor(helper, rig);
        ServerPlayer player = rig.player.player();
        double reach = CrossPortalReach.clampLimit(player.blockInteractionRange());
        CrossPortalReach.Budget budget = CrossPortalReach.evaluate(eyeOf(player), hit.entryPoint(),
                hit.exitPoint(), centerOf(NETHER_TARGET), reach);
        checkLazy(budget.ok(),
                () -> "前提：触及预算不成立（entry=" + budget.entryDistance()
                        + " exit=" + budget.exitDistance() + " limit=" + budget.limit()
                        + "）→ 服务端会在这一步静默丢弃");
    }

    /**
     * 出口侧原版射线自证：上报坐标必须正好是这条射线打中的那一格、那一面。
     *
     * <p>这会读目标维度的方块（{@code clip} 会 {@code getBlockState}），因此只能在目标区块已驻留时调用。
     */
    private static void assertExitClip(GameTestHelper helper, Rig rig) {
        CrossPortalRay.Hit hit = rayThroughDoor(helper, rig);
        ServerPlayer player = rig.player.player();
        Vec3 from = vec(hit.exitPoint());
        Vec3 to = from.add(vec(hit.exitDirection()).scale(Math.max(0.0, hit.remainingReach())));
        BlockHitResult real = rig.nether().clip(new ClipContext(from, to, ClipContext.Block.OUTLINE,
                ClipContext.Fluid.NONE, player));
        checkLazy(real.getType() == HitResult.Type.BLOCK && real.getBlockPos().equals(NETHER_TARGET),
                () -> "前提：出口侧原版射线没有命中期望格 " + NETHER_TARGET + "，实际 "
                        + (real.getType() == HitResult.Type.BLOCK ? real.getBlockPos().toShortString()
                        : real.getType().name())
                        + "（射线 " + from + " → " + to + "）");
        checkLazy(real.getDirection() == Direction.NORTH,
                () -> "前提：命中面是 " + real.getDirection() + "，payload 上报的是 " + Direction.NORTH
                        + "——targetsPos() 会因朝向不符而拒绝");
    }

    /** 完整前提：射线穿洞 + 触及预算 + 出口侧命中格与命中面（要求目标区块已驻留）。 */
    private static void assertAimPremise(GameTestHelper helper, Rig rig) {
        assertRayAndBudgetPremise(helper, rig);
        assertExitClip(helper, rig);
    }

    // ------------------------------------------------------------------ 真实 ServerPlayer 夹具

    /**
     * 一个「够用」的真实 {@link ServerPlayer}：GameTest 里拿不到客户端连接，只能自建。
     *
     * <p>逐行照抄 {@code CrossPortalCrossDimensionGameTest#openPlayer}：{@code ServerPlayer}
     * + {@code EmbeddedChannel} + {@code NetworkRegistry.configureMockConnection}（模拟完成协商的
     * modded 客户端，否则真实追踪包会在 {@code checkPacket} 处失败）+ {@code ServerGamePacketListenerImpl}
     * + {@code addNewPlayer}，然后 {@code listener.tick()} 并清包（丢掉原版那一次隐式位置重置）。
     *
     * <p>站位在<b>建好玩家之后</b>才设：先定眼位、再用 {@code getEyeHeight()} 反推脚位，
     * 这样 {@code getEyePosition()} 逐位等于期望值，而不是依赖「1.62 恰好没变」。
     */
    private static PlayerFixture openPlayer(GameTestHelper helper, ServerLevel level, String name,
                                            double x, double eyeY, double z) {
        MinecraftServer server = level.getServer();
        GameProfile profile = new GameProfile(UUID.randomUUID(), name);
        ServerPlayer player = null;
        EmbeddedChannel channel = null;
        try {
            player = new ServerPlayer(server, level, profile, ClientInformation.createDefault());
            RecordingConnection connection = new RecordingConnection();
            channel = new EmbeddedChannel(connection);
            NetworkRegistry.configureMockConnection(connection);
            ServerGamePacketListenerImpl listener = new ServerGamePacketListenerImpl(server, connection, player,
                    CommonListenerCookie.createInitial(profile, false));
            level.addNewPlayer(player);
            listener.tick();
            connection.packets.clear();

            player.setPos(x, eyeY - player.getEyeHeight(), z);
            player.setYRot(180.0F);   // yaw 180 = 朝 -Z，正对法向 +Z 的门面（进入侧）
            player.setXRot(0.0F);     // 水平视线，v 才等于 eyeY 与门原点的高度差
            player.setNoGravity(true);
            player.setDeltaMovement(0.0, 0.0, 0.0);
            check(!player.gameMode.isCreative() && !player.isSpectator(),
                    "夹具前提：这条链路必须在原版生存移动/破坏校验下成立，实际 gameMode="
                            + player.gameMode.getGameModeForPlayer());
            return new PlayerFixture(player, connection, listener, channel);
        } catch (RuntimeException | Error failure) {
            try {
                if (player != null) {
                    player.discard();
                    player.getTextFilter().leave();
                }
            } finally {
                if (channel != null) {
                    channel.finishAndReleaseAll();
                }
            }
            throw failure;
        }
    }

    /** 假玩家句柄；{@link #close()} 幂等（清场可能被异常路径与最后一个回调各调一次）。 */
    private static final class PlayerFixture {

        private final ServerPlayer player;
        private final RecordingConnection connection;
        private final ServerGamePacketListenerImpl listener;
        private final EmbeddedChannel channel;
        private boolean closed;

        private PlayerFixture(ServerPlayer player, RecordingConnection connection,
                              ServerGamePacketListenerImpl listener, EmbeddedChannel channel) {
            this.player = player;
            this.connection = connection;
            this.listener = listener;
            this.channel = channel;
        }

        private ServerPlayer player() {
            return this.player;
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
    }

    /** 只记录、不真的写网络的连接：服务端的发包在这条路径上全是噪声。 */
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

    // ------------------------------------------------------------------ 延时序列与一次性清场

    /**
     * 一次性标记：延时序列里「清场」可能被多处以不同顺序触发（中途回调抛异常、
     * 最后一个回调的 {@code finally}），这里保证世界与玩家只被收一次。
     */
    private static final class Once {

        private boolean done;

        private synchronized boolean mark() {
            if (this.done) {
                return false;
            }
            this.done = true;
            return true;
        }

        private synchronized boolean isDone() {
            return this.done;
        }
    }

    /**
     * 把一个延时回调包成「失败先清场、再抛出」。
     *
     * <p>断言失败会从 {@code runAfterDelay} 回调冒到 server tick：不先清场的话，门记录、
     * 假玩家、会话表全会留在这个 GameTestServer 里污染后续用例。清场用 {@link Once} 兜住重复调用；
     * 已清场之后到达的回调直接返回，不会对着已关闭的玩家发包。
     */
    private static Runnable guarded(Once once, Runnable cleanup, Runnable body) {
        return () -> {
            if (once.isDone()) {
                return;
            }
            try {
                body.run();
            } catch (RuntimeException | Error failure) {
                cleanup.run();
                throw failure;
            }
        };
    }

    // ------------------------------------------------------------------ 小工具

    /**
     * 带消息的断言。
     *
     * <p>不直接用 {@code helper.assertTrue}：它的重载在不同版本间不一致
     * （第二个参数有时是「失败前等待的 tick 数」而不是消息），传字符串会编译失败。
     *
     * <p>抛 {@link GameTestAssertException}（{@link RuntimeException}）而不是 {@code AssertionError}：
     * 前者会被 {@code GameTestInfo#tickInternal} 与 {@code #startTest} 的 {@code catch (Exception)} 接住，
     * 记成「这一条用例失败」；后者是 {@code Error}，会穿出整个 server tick 崩掉 GameTestServer，
     * 把其余用例的结果一起带走。断言条件本身没有任何放宽。
     */
    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new GameTestAssertException(message);
        }
    }

    /**
     * 消息惰性求值的断言。
     *
     * <p>凡是消息里带 {@link #describe}（它会 {@code getBlockState}，因而<b>触发区块加载</b>）
     * 的断言都必须走这里：{@link #check} 的字符串实参在调用前就被拼好了，
     * 一次「通过」的断言也会顺手把目标区块加载起来，把「发 START 时区块未驻留」这个前提毁掉。
     * 这里只在条件为假时才求值消息，成功路径上一个方块都不读。
     */
    private static void checkLazy(boolean condition, Supplier<String> message) {
        if (!condition) {
            throw new GameTestAssertException(message.get());
        }
    }

    private static Vector3d eyeOf(ServerPlayer player) {
        Vec3 eye = player.getEyePosition();
        return new Vector3d(eye.x, eye.y, eye.z);
    }

    private static Vector3d lookOf(ServerPlayer player) {
        Vec3 look = player.getLookAngle();
        return new Vector3d(look.x, look.y, look.z);
    }

    private static Vector3d centerOf(BlockPos pos) {
        return new Vector3d(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
    }

    private static Vec3 vec(Vector3d value) {
        return new Vec3(value.x, value.y, value.z);
    }

    /** 失败信息用的方块读数：维度 + 坐标 + 状态 + 是否已加载。 */
    private static String describe(ServerLevel level, BlockPos pos) {
        return level.dimension().location() + " " + pos.toShortString() + " -> "
                + level.getBlockState(pos) + "（loaded=" + level.isLoaded(pos) + "）";
    }
}
