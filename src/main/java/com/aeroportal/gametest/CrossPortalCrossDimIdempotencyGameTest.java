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
import com.mojang.authlib.GameProfile;
import io.netty.channel.embedded.EmbeddedChannel;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
 * 跨维度（主世界 ↔ 下界）的<b>放置幂等</b>、<b>破坏落点</b>与<b>源维度隔离</b>。
 *
 * <h2>这一类和 {@code CrossPortalCrossDimensionGameTest} 的分工</h2>
 * <p>那一类证明「跨维度的一条链路能通」；本类专门盯跨维度下的两件事：
 * <ol>
 *   <li><b>幂等</b>：同一次点击被客户端连发两次时，目标维度只能多出<b>一块</b>，且必须落在上报格
 *       而不是顺延到 {@code pos.relative(face)}。同维度用例（{@code CrossPortalPlaceIdempotency} 那条路）
 *       里目标格与玩家同维度，{@code BlockItem#place} 的「顺延」会撞在同一片已加载区块上；
 *       跨维度时顺延发生在<b>另一个 {@link ServerLevel}</b> 上，是另一条代码路径；</li>
 *   <li><b>落点与隔离</b>：破坏必须落在<b>目标维度</b>那一格，源维度同坐标一格不动。
 *       {@code ServerPlayerGameMode#level} 绑定的是玩家自身维度，跨维度时这条缺陷只在
 *       「玩家所在维度 ≠ 目标维度」时显形。</li>
 * </ol>
 *
 * <h2>几何（全部由代码自证，不硬编码结论）</h2>
 * <p>门 A 在结构内（{@code absolutePos(1,1,1)}），门 B 在下界 {@code (0,64,0)}；两扇门基底都是
 * {@code axisW=+X, axisH=+Y}，法向 {@code axisW × axisH = +Z}（指向进入侧），
 * 映射是刚体旋转 {@code (u,v,d) -> (W-u, v, -d)}。
 * <p>玩家站在门 A 正前方 {@code ENTRY_DISTANCE=2.0} 格、眼位取门矩形内 {@code (u,v)=(1.5,1.5)}：
 * 入口距离 2.0；出口点 {@code (0.5, 65.5, 0)}；出口方向 <b>+Z</b>；剩余额度 {@code 4.5-2.0=2.5}；
 * 出口射线沿 +Z 的第一格就是 {@code (0,65,1)}，两段 {@code 2.0 + 1.5 = 3.5 < 4.5}。
 * <p>每个用例都先用 {@link #assertAimPremise} 把这条几何自证一遍（射线穿洞、预算成立、
 * 出口侧原版射线正好命中期望格与期望面）。少了它，一次前提回归会表现成「方块没变」而不是一条
 * 能直接读出原因的失败。
 *
 * <h2>下界落点为什么必须是近原点常量</h2>
 * <p>GameTest 把结构摆在 {@code ±7.2M} 量级。下界若沿用那组坐标，{@code getChunk} 就要在冷世界里
 * 同步生成一片极远的下界区块（CI 上十几分钟且 Gradle 侧没有超时）。原点附近的区块属于下界
 * 出生点区块带，最便宜。所以下界坐标一律是 {@code NETHER_*} 常量，<b>绝不</b>从
 * {@code helper.absolutePos(...)} 推导。
 *
 * <h2>为什么用 region ticket 而不是 {@code setChunkForced}</h2>
 * <p>{@code setChunkForced} 会把坐标写进 {@code ForcedChunksSavedData} 并落盘，下一次跑测试时
 * 那些区块在启动阶段就加载好了 —— 本地绿、CI 红（热世界假绿）。这里用只在内存里生效的
 * {@code addRegionTicket}，再用一个<b>探针方块</b>把「区块真的加载且可写」自证出来。
 *
 * <h2>为什么一个用例一个 batch</h2>
 * <p>{@code CrossPortalDiggingService.SESSIONS} 是进程级静态表，门表也是全局的，而下界那几格
 * 更是所有跨维度用例共用的固定坐标。同 batch 的 GameTest 并行 tick，共用状态会互相污染；
 * 一个用例一个 batch ⇒ 串行 ⇒ 可复现。{@code CrossPortalInteractionService.RECENT}
 * （放置去重表）同样是静态的，且按玩家 UUID 索引 —— 每例新建玩家、每例独立 batch 才不会串味。
 *
 * <h2>清场纪律</h2>
 * <p>每个用例都要收干净五样东西：{@link CrossPortalDiggingService#reset()}、
 * {@link CrossPortalContainerSession#reset()}、{@code links.removePair(pairId)}、
 * 改过的方块还原成空气、以及破坏产生的 {@link ItemEntity}。
 * <p>用延时序列的用例（本类第 2 条）把清场放进<b>最后一个回调</b>的 {@code finally}：
 * 断言失败会从 {@code runAfterDelay} 回调冒到 server tick，挂在方法末尾的 {@code finally}
 * 在回调执行之前就跑完了，门和假玩家会被先拆掉。中间回调一旦抛异常也会就地清场再抛出，
 * 且清场是<b>一次性</b>的（{@link Once}），后续回调看到已清场就直接返回，不会对着已关闭的玩家操作。
 *
 * <h2>模板</h2>
 * <p>{@code @GameTest(template = "portal_platform")} 由 NeoForge 按类名小写加前缀，解析成
 * {@code aeroportal:crossportalcrossdimidempotencygametest.portal_platform}，资源目录里必须有同名 nbt
 * （{@code data/aeroportal/structure/} 下已就绪）。少了它会直接
 * {@code IllegalStateException: Missing test structure} 让整个 GameTestServer 崩掉。
 */
@GameTestHolder("aeroportal")
public class CrossPortalCrossDimIdempotencyGameTest {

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
     * 的中心线上；取 1.0 会让射线贴着两格的公共面走，原版 {@code clip} 命中哪一格就不确定了。
     * {@code EYE_V=1.5} 同理落在 {@code NETHER_Y+1} 那一行的中线（65.5）。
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

    /** 出口点之外的第二格：同样必须是空气，否则「顺延放置」的断言读不出干净基线。 */
    private static final BlockPos NETHER_CORRIDOR_2 = new BlockPos(NETHER_X, NETHER_Y + 1, NETHER_Z + 2);

    private static final ChunkPos NETHER_CHUNK = new ChunkPos(0, 0);

    /** 探针方块：只用来证明落点区块真的加载且可写，位置远在门搜索盒之外。 */
    private static final BlockPos NETHER_PROBE = new BlockPos(8, NETHER_Y, 8);

    /** 门 B 正前方的下界站位（脚位由 {@code getEyeHeight()} 反推，保证眼位逐位等于期望值）。 */
    private static final double NETHER_STAND_X = NETHER_X + 1.5;
    private static final double NETHER_STAND_Z = NETHER_Z + 2.0;

    /**
     * 主世界侧的对照目标（相对坐标）：玩家站在下界朝门 B 看时，出口点落在结构内
     * 相对 {@code base+(0,1,1)}，沿 +Z 的第一格就是它。只给「只翻转 fromSideA」的对照用。
     */
    private static final BlockPos MIRROR_RELATIVE = new BlockPos(1, 2, 2);

    /**
     * 测试自建的区块票据类型。
     *
     * <p>两参 {@code TicketType.create(name, comparator)} 的 timeout 是 0（永不过期），
     * 比 {@code TicketType.PORTAL} 的 300 tick 超时更可控；比较器必须与 {@code PLAYER}/{@code FORCED}
     * 一致用 {@code ChunkPos::toLong}，否则同一个 key 会被当成两个条目。
     */
    private static final TicketType<ChunkPos> CROSS_DIMENSION_TICKET =
            TicketType.create("aeroportal_gametest_cross_dim_idempotency", Comparator.comparingLong(ChunkPos::toLong));

    /**
     * 「放置只多出一块」的观察盒半径（格）。
     *
     * <p>取 1 而不是更大：盒子必须恰好覆盖 {@code pos.relative(face)} 与其余五个邻居，
     * 因为被顺延的那一块只会落在其中一格；再大就会把下界地形（地狱岩等）也卷进来。
     */
    private static final int PLACE_WATCH_RADIUS = 1;

    /** 客户端在 {@code breakTicks + 40} 窗口内每 4 tick 重发一次 FINISH：这里照抄这个节奏。 */
    private static final int FINISH_RESEND_INTERVAL = 4;

    /** 第一次重发 FINISH 的延时（tick）：给 START 留出「已经登记会话」的观察点。 */
    private static final int FINISH_FIRST_DELAY = 8;

    /** 最多重发次数（12 次 ⇒ 覆盖到第 52 tick）。服务端时间闸按真实工具算出的 breakTicks ≈ 26~29。 */
    private static final int FINISH_RESENDS = 12;

    /** 最终断言所在的 tick：一定晚于 {@code breakTicks + 5}，也一定晚于最后一次重发。 */
    private static final int FINAL_CHECK_DELAY = 60;

    /** 清场时要还原的下界格子（用例里被改写过的那几格，外加下界站位所在的两列）。 */
    private static final BlockPos[] NETHER_TOUCHED = {
            NETHER_CORRIDOR, NETHER_TARGET, NETHER_CORRIDOR_2, NETHER_TARGET_SUPPORT, NETHER_PROBE,
            new BlockPos(1, 63, 1), new BlockPos(1, 64, 1), new BlockPos(1, 65, 1), new BlockPos(1, 66, 1),
            new BlockPos(1, 63, 2), new BlockPos(1, 64, 2), new BlockPos(1, 65, 2), new BlockPos(1, 66, 2),
    };

    // ------------------------------------------------------------------ 用例

    /**
     * 放置幂等：下界目标格放 {@code SHORT_GRASS}，同一份放置 payload 在<b>同一 tick</b>连发两次，
     * 下界只能多出<b>一块</b>（就是玩家手里那块），相邻格仍是空气，主世界同坐标一格不动。
     *
     * <h2>为什么目标格是 SHORT_GRASS</h2>
     * <p>两条硬约束把它钉死了：<ol>
     *   <li>{@code CrossPortalInteractionService.targetsPos} 要求出口侧原版射线<b>正好命中上报格</b>
     *       —— 空气打不出命中；</li>
     *   <li>放置走 {@code BlockItem#place(BlockPlaceContext)}，落点是
     *       {@code replaceClicked ? 被点格 : 被点格.relative(face)}。目标是不可替换的实心方块时，
     *       方块会落到<b>相邻格</b>，断言就不再是「目标格变成了手里的方块」。</li>
     * </ol>
     * <p>{@code SHORT_GRASS} 同时满足两者：{@code .replaceable()}、碰撞箱能被射线打到。
     * 脚下垫泥土是它的存活前提（否则 {@code updateShape} 会把它抹成空气，夹具先自证这一点）。
     *
     * <h2>为什么用「快照差分」而不是数方块</h2>
     * <p>「只多出一块」的正确判据是<b>这个盒子里有几个格子从空气变成了手里的方块</b>，
     * 而不是「盒子里有几个 STONE」——后者会把下界地形也数进去，一旦地形里有同类方块就假红。
     * 差分同时覆盖三件事：落在上报格、没有顺延到 {@code pos.relative(face)}、没有第二块。
     * 另外再单独断言手里堆叠数只减 1（第二次放置若真的发生，会再消耗一个）。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 200, batch = "xidem1")
    public static void crossDimSinglePlacement(GameTestHelper helper) {
        PortalRig rig = openRig(helper);
        PlayerFixture player = null;
        try {
            ServerLevel nether = rig.nether();
            nether.setBlockAndUpdate(NETHER_TARGET_SUPPORT, Blocks.DIRT.defaultBlockState());
            nether.setBlockAndUpdate(NETHER_TARGET, Blocks.SHORT_GRASS.defaultBlockState());
            check(helper, nether.getBlockState(NETHER_TARGET).is(Blocks.SHORT_GRASS),
                    "前提：下界目标格没保持 SHORT_GRASS（" + describe(nether, NETHER_TARGET)
                            + "）——可替换植物的存活前提被破坏，后面的断言会变成假红");

            // 维度隔离的对照读数：主世界绝对 (0,65,1) 与下界目标格同坐标。
            BlockState overworldBefore = rig.overworld().getBlockState(NETHER_TARGET);
            // 放置观察盒的基线：放完之后只有一格允许从空气变成方块。
            Map<BlockPos, BlockState> before = snapshot(nether, NETHER_TARGET, PLACE_WATCH_RADIUS);
            check(helper, before.get(NETHER_TARGET).is(Blocks.SHORT_GRASS),
                    "前提：观察盒里没有目标格（" + NETHER_TARGET + "）");

            player = openPlayer(helper, rig.overworld(), "APCrossDimSinglePlace",
                    rig.entryBase().getX() + EYE_U, rig.entryBase().getY() + EYE_V,
                    rig.entryBase().getZ() + ENTRY_DISTANCE);
            assertAimPremise(helper, rig, player.player(), true, nether, NETHER_TARGET, Direction.NORTH);

            ItemStack held = new ItemStack(Items.STONE, 8);
            player.player().setItemInHand(InteractionHand.MAIN_HAND, held);

            CrossPortalInteractPayload payload = new CrossPortalInteractPayload(
                    rig.pair().forward().id(), true, NETHER_TARGET, Direction.NORTH,
                    0.5F, 0.5F, 0.5F, false, true);
            // 同一份 payload 连发两次、同一个 tick：这正是原版 Minecraft#handleKeybinds 在按下那一 tick
            // 从两条路径各调一次 startUseItem 的形状（原版靠 rightClickDelay=4 挡住第二条，
            // 而跨门链路走的是自己的包，没有那道延迟）。
            CrossPortalInteractionService.handle(player.player(), payload);
            CrossPortalInteractionService.handle(player.player(), payload);

            BlockState after = nether.getBlockState(NETHER_TARGET);
            check(helper, after.is(Blocks.STONE),
                    "隔门放置没有落到下界目标格：" + describe(nether, NETHER_TARGET)
                            + "（期望 minecraft:stone；仍是 SHORT_GRASS 说明 resolve() 的射线/触及/命中格校验把它拒了）");

            // 「只多出一块」：观察盒里从「非该方块」变成 STONE 的格子必须恰好一个。
            List<BlockPos> grew = new ArrayList<>();
            for (Map.Entry<BlockPos, BlockState> entry : before.entrySet()) {
                BlockState now = nether.getBlockState(entry.getKey());
                if (!now.equals(entry.getValue()) && now.is(Blocks.STONE)) {
                    grew.add(entry.getKey());
                }
            }
            check(helper, grew.size() == 1 && grew.get(0).equals(NETHER_TARGET),
                    "幂等失效：同一份放置 payload 连发两次后，观察盒里变成 minecraft:stone 的格子是 "
                            + grew + "（期望恰好 [" + NETHER_TARGET + "]）。"
                            + "出现相邻格说明重复包被放行、BlockItem#place 顺着 pos.relative(face) 又放了一块；"
                            + "盒子状态 " + describeBox(nether, before));

            // 任务书要求的显式形态：pos.relative(face) 必须仍是空气。
            BlockPos forwarded = NETHER_TARGET.relative(Direction.NORTH);
            check(helper, nether.getBlockState(forwarded).isAir(),
                    "重复放置顺延到了 pos.relative(face)：" + describe(nether, forwarded)
                            + "（期望空气）——放置幂等闸没拦住第二个包");

            // 第二次放置若真的发生，会再消耗一个堆叠。生存模式下 BlockItem#place 只 consume 1。
            check(helper, held.getCount() == 7,
                    "幂等失效：连发两次只该消耗 1 个方块，手里应剩 7 个，实际 " + held.getCount()
                            + "（数量更少说明第二次放置也执行了）");

            check(helper, rig.overworld().getBlockState(NETHER_TARGET).equals(overworldBefore),
                    "维度隔离失败：主世界同坐标被改动了 → " + describe(rig.overworld(), NETHER_TARGET)
                            + "，本应是 " + overworldBefore);
        } finally {
            if (player != null) {
                player.close();
            }
            closeRig(helper, rig);
        }
        helper.succeed();
    }

    /**
     * 跨维度破坏：下界目标格放石头，生存玩家持钻石镐，START → 足量 tick → 每 4 tick 重发 FINISH
     * （最多 12 次）→ 下界必须变空气，主世界同坐标一格不动。
     *
     * <h2>为什么必须真的「重发」FINISH</h2>
     * <p>服务端有<b>时间闸</b>（{@code TIME_GATE_TOLERANCE_TICKS=5}）：{@code elapsed + 5 < breakTicks}
     * 时 {@code FINISH} 被拒，<b>但会话保留</b>。这条设计只有配合客户端的重发序列才收敛——
     * 真实客户端在 {@code breakTicks} 之后每 4 tick 重发一次 FINISH，直到目标变空或超过
     * {@code breakTicks + 40}。GameTest 驱动服务端时若只发一次，一次「差 1 tick」就会永远不碎；
     * 而若在时间闸那一支把会话删掉，所有重发都会落进 no-session 分支——这正是
     * 「门对面挖了半天没反应」的根因。所以这里照抄真实客户端的重发节奏。
     *
     * <p>夹具里的 breakTicks 实测在 26~29 量级（钻石镐 + 假玩家 {@code onGround=false} 带来
     * {@code /5} 惩罚），12 次重发覆盖到第 52 tick，最终断言排在第 60 tick。
     *
     * <h2>这条用例是本类最可能红的一条</h2>
     * <p>破坏最终由 {@code player.gameMode.destroyBlock(pos)} 执行，而 {@code ServerPlayerGameMode.level}
     * 绑定的是<b>玩家自身维度</b>（主世界）。跨维度时若不临时切 level，它会去改主世界同坐标那一格，
     * 而且对空气也返回 {@code true}。若这里红了，修的是 main 侧的执行路径，不是这条断言。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 200, batch = "xidem2")
    public static void crossDimBreakLandsInNether(GameTestHelper helper) {
        PortalRig rig = openRig(helper);
        PlayerFixture player = null;
        boolean deferred = false;
        try {
            ServerLevel nether = rig.nether();
            nether.setBlockAndUpdate(NETHER_TARGET, Blocks.STONE.defaultBlockState());
            BlockState overworldBefore = rig.overworld().getBlockState(NETHER_TARGET);

            player = openPlayer(helper, rig.overworld(), "APCrossDimBreak",
                    rig.entryBase().getX() + EYE_U, rig.entryBase().getY() + EYE_V,
                    rig.entryBase().getZ() + ENTRY_DISTANCE);
            assertAimPremise(helper, rig, player.player(), true, nether, NETHER_TARGET, Direction.NORTH);
            // 钻石镐：让原版破坏路径能正常走（否则 canDestroyBlock 分支会掩盖真实行为）。
            player.player().setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.DIAMOND_PICKAXE));
            CrossPortalDiggingService.reset();

            final PlayerFixture deferredPlayer = player;
            final BlockState deferredOverworldBefore = overworldBefore;
            final UUID portalId = rig.pair().forward().id();
            final Once once = new Once();
            final Runnable cleanup = () -> {
                if (once.mark()) {
                    try {
                        deferredPlayer.close();
                    } finally {
                        closeRig(helper, rig);
                    }
                }
            };
            deferred = true;

            helper.runAfterDelay(1, guarded(once, cleanup, () -> CrossPortalDiggingService.handle(
                    deferredPlayer.player(), new CrossPortalDigPayload(
                            portalId, true, NETHER_TARGET, Direction.NORTH, DigPhase.START, 1))));
            // START 必须真的登记了会话：被静默丢弃时后面所有「方块没变/变了」都无归因。
            helper.runAfterDelay(2, guarded(once, cleanup, () -> {
                check(helper, CrossPortalDiggingService.activeSessions() == 1,
                        "START 被静默丢弃：下界目标格没有通过 validate（穿门射线 / 触及预算 / 出口侧原版射线命中格），"
                                + "activeSessions=" + CrossPortalDiggingService.activeSessions());
                check(helper, nether.getBlockState(NETHER_TARGET).is(Blocks.STONE),
                        "START 不能动方块：" + describe(nether, NETHER_TARGET));
            }));
            // 重发序列：第一次在 breakTicks 之前必然被时间闸拒（会话保留），之后每 4 tick 一次，
            // 直到过闸那一发把方块挖掉；再往后的重发落进 no-session 分支，静默忽略。
            for (int i = 0; i < FINISH_RESENDS; i++) {
                final int delay = FINISH_FIRST_DELAY + FINISH_RESEND_INTERVAL * i;
                final int sequence = 2 + i;
                helper.runAfterDelay(delay, guarded(once, cleanup, () -> CrossPortalDiggingService.handle(
                        deferredPlayer.player(), new CrossPortalDigPayload(
                                portalId, true, NETHER_TARGET, Direction.NORTH, DigPhase.FINISH, sequence))));
            }
            helper.runAfterDelay(FINAL_CHECK_DELAY, guarded(once, cleanup, () -> {
                try {
                    check(helper, nether.getBlockState(NETHER_TARGET).isAir(),
                            "重发 FINISH 之后下界目标格仍未挖掉：" + describe(nether, NETHER_TARGET)
                                    + "。跨维度破坏必须落在目标维度；若 main 侧用 player.gameMode.destroyBlock(pos)，"
                                    + "而 ServerPlayerGameMode.level 绑定的是玩家自身维度（主世界），破坏就会落到主世界同坐标，"
                                    + "且它对空气也返回 true，所以兜底的 target.destroyBlock 永远不会触发。"
                                    + "另一种可能是时间闸没被重发序列满足（会话是否还在：activeSessions="
                                    + CrossPortalDiggingService.activeSessions() + "）");
                    check(helper, CrossPortalDiggingService.activeSessions() == 0,
                            "FINISH 过闸之后会话必须出表，实际还剩 "
                                    + CrossPortalDiggingService.activeSessions());
                    check(helper, rig.overworld().getBlockState(NETHER_TARGET).equals(deferredOverworldBefore),
                            "维度隔离失败：主世界同坐标被改动了 → " + describe(rig.overworld(), NETHER_TARGET)
                                    + "，本应是 " + deferredOverworldBefore);
                    helper.succeed();
                } finally {
                    cleanup.run();
                }
            }));
        } finally {
            if (!deferred) {
                if (player != null) {
                    player.close();
                }
                closeRig(helper, rig);
            }
        }
    }

    /**
     * 源维度隔离：玩家站在<b>下界</b>，却用 {@code fromSideA=true}（声称自己在主世界）发包，
     * 放置与 START 都必须被拒，下界目标格一动不动。
     *
     * <h2>为什么这条不会变成空断言</h2>
     * <p>三条证据合起来才能把「被拒」归因到维度声明上：
     * <ol>
     *   <li>本类第 1 条用例是 (a) 的<b>正向对照</b>：同一份 payload 形状、同一对门，唯一差别是玩家
     *       站在主世界 —— 那边必须成功。两条合起来说明拒绝只来自「玩家所在维度」；</li>
     *   <li>(c) 是对挖掘路径的正向对照：同一玩家、同一直视，只把 {@code fromSideA} 翻转成
     *       {@code false}（源 = 下界，目标 = 主世界对照格），START 必须被接受。少了它，
     *       「START 被拒」也可能只是射线/预算压根不成立；</li>
     *   <li>两侧校验的<b>顺序</b>是「维度 → 已加载 → 几何 → 穿门射线 → 触及预算 → 出口侧射线」，
     *       维度在最前面，所以这里的拒绝确实发生在维度判定处。</li>
     * </ol>
     */
    @GameTest(template = "portal_platform", timeoutTicks = 200, batch = "xidem3")
    public static void crossDimSourceDimensionStillEnforced(GameTestHelper helper) {
        PortalRig rig = openRig(helper);
        PlayerFixture player = null;
        try {
            ServerLevel nether = rig.nether();
            nether.setBlockAndUpdate(NETHER_TARGET_SUPPORT, Blocks.DIRT.defaultBlockState());
            nether.setBlockAndUpdate(NETHER_TARGET, Blocks.SHORT_GRASS.defaultBlockState());
            BlockState netherBefore = nether.getBlockState(NETHER_TARGET);

            // 对照用的主世界目标格（只影响 fromSideA=false 那条）。
            helper.setBlock(MIRROR_RELATIVE, Blocks.STONE);

            player = openPlayer(helper, nether, "APCrossDimWrongSource",
                    NETHER_STAND_X, NETHER_Y + EYE_V, NETHER_STAND_Z);
            UUID portalId = rig.pair().forward().id();

            // (a) 交互：与第 1 条用例同一份 payload，但玩家实际站在下界。
            player.player().setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.STONE, 8));
            CrossPortalInteractionService.handle(player.player(), new CrossPortalInteractPayload(
                    portalId, true, NETHER_TARGET, Direction.NORTH, 0.5F, 0.5F, 0.5F, false, true));
            check(helper, nether.getBlockState(NETHER_TARGET).equals(netherBefore),
                    "源维度校验失效：玩家在下界却用 fromSideA=true 发包，下界目标格被改动了 → "
                            + describe(nether, NETHER_TARGET));

            // (b) 挖掘：同一侧的 START 也必须被拒，且不能在建会话这一步留痕。
            nether.setBlockAndUpdate(NETHER_TARGET, Blocks.STONE.defaultBlockState());
            CrossPortalDiggingService.reset();
            CrossPortalDiggingService.handle(player.player(), new CrossPortalDigPayload(
                    portalId, true, NETHER_TARGET, Direction.NORTH, DigPhase.START, 1));
            check(helper, CrossPortalDiggingService.activeSessions() == 0,
                    "源维度校验失效：下界玩家用 fromSideA=true 的 START 被接受了，activeSessions="
                            + CrossPortalDiggingService.activeSessions());
            check(helper, nether.getBlockState(NETHER_TARGET).is(Blocks.STONE),
                    "被拒的 START 不能动方块：" + describe(nether, NETHER_TARGET));

            // (c) 对照：同一玩家、同一直视，只把 fromSideA 翻转成 false（源 = 下界，目标 = 主世界）。
            // 先自证几何（射线穿洞 + 预算 + 出口侧命中格/命中面），这样对照失败时能区分
            // 「夹具几何不对」与「服务端把合法请求拒了」。
            BlockPos mirror = helper.absolutePos(MIRROR_RELATIVE);
            assertAimPremise(helper, rig, player.player(), false, rig.overworld(), mirror, Direction.NORTH);
            CrossPortalDiggingService.reset();
            CrossPortalDiggingService.handle(player.player(), new CrossPortalDigPayload(
                    portalId, false, mirror, Direction.NORTH, DigPhase.START, 1));
            check(helper, CrossPortalDiggingService.activeSessions() == 1,
                    "对照失败（夹具/前提问题，不是维度隔离判定）：同一站位、同一门对，fromSideA=false 的 START "
                            + "也没被接受，说明射线或触及预算本身不成立，上面那条被拒证明不了源维度校验，"
                            + "activeSessions=" + CrossPortalDiggingService.activeSessions());
        } finally {
            if (player != null) {
                player.close();
            }
            closeRig(helper, rig, MIRROR_RELATIVE);
        }
        helper.succeed();
    }

    // ------------------------------------------------------------------ 门对与下界前提

    /**
     * 一对跨维度门：A 在主世界结构内（{@code entryBase} 是它的绝对原点，玩家站位与几何都从它推导），
     * B 在下界近原点。
     */
    private record PortalRig(ServerLevel overworld, ServerLevel nether, PortalLinkManager links,
                             PortalLinkManager.PortalPair pair, BlockPos entryBase) {
    }

    /**
     * 建门对 + 把下界落点区块抬到可用状态 + 用探针方块自证。
     *
     * <p>任何一步失败（含前提断言）都不会留下半成品：门对是最后一步，建好即返回，调用方负责
     * {@link #closeRig}；这里保证「要么全成立，要么直接抛出」。
     */
    private static PortalRig openRig(GameTestHelper helper) {
        ServerLevel overworld = helper.getLevel();
        MinecraftServer server = overworld.getServer();
        ServerLevel nether = server.getLevel(Level.NETHER);
        // 这是前提，不是放宽断言：GameTestServer 的世界维度取自 WorldPresets.FLAT，
        // 该预设与普通世界一样声明了 overworld/nether/end 三个 LevelStem，所以下界一定存在。
        check(helper, nether != null,
                "下界 ServerLevel 不存在，跨维度用例的前提不成立（WorldPresets.FLAT 应声明三个 LevelStem）");
        PortalLinkManager links = AeroPortals.links();
        check(helper, links != null, "portal link manager not initialised");

        // 1) 显式生成落点区块。
        nether.getChunk(NETHER_CHUNK.x, NETHER_CHUNK.z);
        // 2) region ticket：33 - distance = 31 → entity-ticking；不用 setChunkForced（会写盘）。
        nether.getChunkSource().addRegionTicket(CROSS_DIMENSION_TICKET, NETHER_CHUNK, 2, NETHER_CHUNK);
        // 3) 探针方块自证：区块真的加载且可写。读不回来就直接失败，
        //    否则后面所有「方块没变」的断言都会退化成「根本没写进去」。
        nether.setBlockAndUpdate(NETHER_PROBE, Blocks.STONE.defaultBlockState());
        check(helper, nether.isLoaded(NETHER_PROBE) && nether.getBlockState(NETHER_PROBE).is(Blocks.STONE),
                "下界探针方块写不进去 → 落点区块没有真正加载，跨维度用例的前提不成立："
                        + describe(nether, NETHER_PROBE));

        // 出口点到目标格之间的两格必须是空气：射线起点正落在 NETHER_CORRIDOR 的最小 Z 边界上，
        // 那格若是实心方块，原版 clip 会以距离 0 命中它，「必须正好命中上报坐标」就过不去。
        nether.setBlockAndUpdate(NETHER_CORRIDOR, Blocks.AIR.defaultBlockState());
        nether.setBlockAndUpdate(NETHER_CORRIDOR_2, Blocks.AIR.defaultBlockState());
        // 下界站位所在的两列也清空：假玩家碰撞箱跨 z=1/2 两格，卡在实心地狱岩里会被推挤。
        for (int y = 63; y <= 66; y++) {
            nether.setBlockAndUpdate(new BlockPos(1, y, 1), Blocks.AIR.defaultBlockState());
            nether.setBlockAndUpdate(new BlockPos(1, y, 2), Blocks.AIR.defaultBlockState());
        }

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

        return new PortalRig(overworld, nether, links, pair, base);
    }

    /**
     * 清场：下界格子还原成空气、清掉落物、撤票、解链、丢会话表（挖掘 + 容器）。
     *
     * <p>顺序刻意是「先世界、后表」：会话表里记着坐标，先清表再清方块也能跑，但先清方块能让
     * 任何意外的后续 tick 看到一个干净世界。门对删除放在 {@code finally} 最外层——即使前面抛异常，
     * 全局门表也不会留下半条记录。
     */
    private static void closeRig(GameTestHelper helper, PortalRig rig, BlockPos... overworldRelative) {
        try {
            ServerLevel nether = rig.nether();
            for (BlockPos pos : NETHER_TOUCHED) {
                nether.setBlockAndUpdate(pos, Blocks.AIR.defaultBlockState());
            }
            // 破坏会 spawn ItemEntity（原版 destroyBlock 的掉落），必须一起清掉：
            // 一颗掉在 ~原点 的下界石头会活到 5 分钟后，跨用例读方块状态不受影响，
            // 但它会 tick、会合并、会出现在后续用例的实体查询里。
            clearDrops(nether, NETHER_TARGET);
            nether.getChunkSource().removeRegionTicket(CROSS_DIMENSION_TICKET, NETHER_CHUNK, 2, NETHER_CHUNK);
            for (BlockPos relative : overworldRelative) {
                helper.setBlock(relative, Blocks.AIR);
            }
        } finally {
            try {
                rig.links().removePair(rig.pair().pairId());
            } finally {
                try {
                    CrossPortalDiggingService.reset();
                } finally {
                    CrossPortalContainerSession.reset();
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
    private static CrossPortalRay.Hit rayThroughDoor(GameTestHelper helper, PortalRig rig, ServerPlayer player,
                                                     boolean fromSideA) {
        PortalLink link = rig.pair().forward();
        PortalGeometry a = link.a().resolve(rig.links().frameProvider());
        PortalGeometry b = link.b().resolve(rig.links().frameProvider());
        PortalGeometry src = fromSideA ? a : b;
        PortalGeometry dst = fromSideA ? b : a;
        double reach = CrossPortalReach.clampLimit(player.blockInteractionRange());
        Optional<CrossPortalRay.Hit> found = CrossPortalRay.find(link, fromSideA, src, dst,
                eyeOf(player), lookOf(player), reach);
        check(helper, found.isPresent(),
                "前提：视线没有穿过门洞（eye=" + player.getEyePosition() + " look=" + player.getLookAngle()
                        + " src.origin=" + src.origin() + " dst.origin=" + dst.origin()
                        + " fromSideA=" + fromSideA + " reach=" + reach + "）");
        return found.get();
    }

    /**
     * 自证「这一格确实在射程内、且正是出口射线打中的那一格那一面」。
     *
     * <p>这三条正是服务端最容易静默丢包的地方（{@code CrossPortalReach} 预算、
     * {@code targetsPos} 的坐标与朝向）。少了它，一次前提回归会表现成「方块没变」。
     */
    private static void assertAimPremise(GameTestHelper helper, PortalRig rig, ServerPlayer player, boolean fromSideA,
                                         ServerLevel targetLevel, BlockPos expectedPos, Direction expectedFace) {
        CrossPortalRay.Hit hit = rayThroughDoor(helper, rig, player, fromSideA);
        double reach = CrossPortalReach.clampLimit(player.blockInteractionRange());
        CrossPortalReach.Budget budget = CrossPortalReach.evaluate(eyeOf(player), hit.entryPoint(),
                hit.exitPoint(), centerOf(expectedPos), reach);
        check(helper, budget.ok(),
                "前提：触及预算不成立（entry=" + budget.entryDistance() + " exit=" + budget.exitDistance()
                        + " limit=" + budget.limit() + "）→ 服务端会在这一步静默丢弃");
        Vec3 from = vec(hit.exitPoint());
        Vec3 to = from.add(vec(hit.exitDirection()).scale(Math.max(0.0, hit.remainingReach())));
        BlockHitResult real = targetLevel.clip(new ClipContext(from, to, ClipContext.Block.OUTLINE,
                ClipContext.Fluid.NONE, player));
        check(helper, real.getType() == HitResult.Type.BLOCK && real.getBlockPos().equals(expectedPos),
                "前提：出口侧原版射线没有命中期望格 " + expectedPos + "，实际 "
                        + (real.getType() == HitResult.Type.BLOCK ? real.getBlockPos().toShortString()
                        : real.getType().name())
                        + "（射线 " + from + " → " + to + "）");
        check(helper, real.getDirection() == expectedFace,
                "前提：命中面是 " + real.getDirection() + "，payload 上报的是 " + expectedFace
                        + "——targetsPos() 会因朝向不符而拒绝");
    }

    // ------------------------------------------------------------------ 真实 ServerPlayer 夹具

    /**
     * 一个「够用」的真实 {@link ServerPlayer}：GameTest 里拿不到客户端连接，只能自建。
     *
     * <p>逐行照抄 {@code PortalTeleportGameTest#predictionFixture}：{@code ServerPlayer} + {@code EmbeddedChannel}
     * + {@code NetworkRegistry.configureMockConnection}（模拟完成协商的 modded 客户端，
     * 否则真实追踪包会在 {@code checkPacket} 处失败）+ {@code ServerGamePacketListenerImpl}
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
            check(helper, !player.gameMode.isCreative() && !player.isSpectator(),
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

    private record PlayerFixture(ServerPlayer player, RecordingConnection connection,
                                 ServerGamePacketListenerImpl listener, EmbeddedChannel channel) {

        private void close() {
            try {
                player.discard();
                player.getTextFilter().leave();
            } finally {
                channel.finishAndReleaseAll();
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

    // ------------------------------------------------------------------ 延时序列与幂等清场

    /**
     * 一次性标记：延时序列里「清场」可能被多处以不同顺序触发（中间回调抛异常、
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
     * 自己抛异常既能带消息，又不依赖具体重载。
     */
    private static void check(GameTestHelper helper, boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    /** 以 {@code center} 为心、{@code radius} 为半边的立方体快照（键是不可变的方块坐标）。 */
    private static Map<BlockPos, BlockState> snapshot(ServerLevel level, BlockPos center, int radius) {
        Map<BlockPos, BlockState> states = new LinkedHashMap<>();
        BlockPos from = center.offset(-radius, -radius, -radius);
        BlockPos to = center.offset(radius, radius, radius);
        for (BlockPos pos : BlockPos.betweenClosed(from, to)) {
            BlockPos immutable = pos.immutable();
            states.put(immutable, level.getBlockState(immutable));
        }
        return states;
    }

    /** 快照盒的当前读数：失败信息里要能直接看出是哪一格被动了。 */
    private static String describeBox(ServerLevel level, Map<BlockPos, BlockState> before) {
        StringBuilder builder = new StringBuilder();
        for (Map.Entry<BlockPos, BlockState> entry : before.entrySet()) {
            BlockState now = level.getBlockState(entry.getKey());
            if (!now.equals(entry.getValue())) {
                builder.append(entry.getKey().toShortString()).append(": ")
                        .append(entry.getValue()).append(" -> ").append(now).append("; ");
            }
        }
        return builder.length() == 0 ? "（盒子内没有任何变化）" : builder.toString();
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
