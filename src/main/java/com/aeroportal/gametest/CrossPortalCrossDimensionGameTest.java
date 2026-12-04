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
import com.aeroportal.server.CrossPortalDiggingService;
import com.aeroportal.server.CrossPortalInteractionService;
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
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.network.registration.NetworkRegistry;
import org.joml.Vector3d;

/**
 * 跨维度（主世界 ↔ 下界）的隔门放置与破坏：真正被写进去的是不是**目标维度**那一格。
 *
 * <h2>为什么这几条必须单独一个类</h2>
 * <p>{@code CrossPortalInteractionService} / {@code CrossPortalDiggingService} 的校验链里，
 * 「玩家站在哪一侧」与「目标格在哪个维度」是两个独立事实：前者由 {@code link.dimA()/dimB()} 决定，
 * 后者由 {@code server.getLevel(dstDim)} 决定。同维度用例（{@code CrossPortalDiggingGameTest}）
 * 里这两个维度永远是同一个，于是"写错维度"这类缺陷在那边**结构上不可见**——
 * 它会把方块写进玩家自己的维度，而那一格恰好也是目标格，断言照样绿。
 * 本类把门 B 放到下界近原点，让"玩家所在维度 ≠ 目标维度"成为常态，缺陷才会显形。
 *
 * <h2>几何：所有数字都是算出来的，不是猜的</h2>
 * <p>门 A 在结构内（{@code absolutePos(1,1,1)}），门 B 在下界 {@code (0,64,0)}；两扇门的基底都是
 * {@code axisW=+X, axisH=+Y}，所以门面法向 = {@code axisW × axisH} = <b>+Z</b>（指向进入侧），
 * 映射是刚体旋转 {@code (u,v,d) -> (W-u, v, -d)}。
 * <p>玩家站在门 A 正前方 {@code ENTRY_DISTANCE=2.0} 格、眼位取门矩形内 {@code (u,v)=(1.5,1.5)}，
 * 于是：入口距离 2.0；出口点 = {@code (0.5, 65.5, 0)}；出口方向 = <b>+Z</b>；
 * 剩余额度 = {@code 4.5-2.0=2.5}。出口射线沿 +Z 走的第一格就是 {@code (0,65,1)}，
 * 两段距离 {@code 2.0 + 1.5 = 3.5 < 4.5}，恰好落在 {@link CrossPortalReach} 的预算内。
 * <p>每个用例都先用 {@link #assertAimPremise} 把这条几何**自证**一遍（射线穿洞、预算成立、
 * 出口侧原版射线正好命中期望格与期望面）：少了它，一次前提回归会表现成"方块没变"，
 * 而不是一条能直接读出原因的失败。
 *
 * <h2>下界落点为什么必须用近原点坐标</h2>
 * <p>GameTest 会把结构摆到极远位置（本机实测 ~-7.2M）。一旦下界也用那组坐标，
 * {@code ServerLevel#getChunk} 就要在冷世界里同步生成一片极远的下界区块——CI 上是十几分钟，
 * Gradle 侧没有超时，只能人工掐。原点附近的区块属于下界出生点区块带，最坏也是最便宜的那一片。
 * 所以下界坐标一律是 {@code NETHER_X/Y/Z} 常量，**绝不**从 {@code helper.absolutePos(...)} 推导。
 *
 * <h2>为什么用 region ticket 而不是 {@code setChunkForced}</h2>
 * <p>{@code setChunkForced} 会把坐标写进 {@code ForcedChunksSavedData} 并落盘：下一次跑测试时
 * 那些区块在服务端启动阶段就被加载好了，测试于是"本地绿、CI 红"（热世界假绿）。
 * 这里用只在内存里生效的 {@code addRegionTicket}，再用一个**探针方块**把"区块真的加载且可写"
 * 自证出来——探针读不回来就直接失败，而不是让后面所有"方块没变"的断言退化成假绿。
 *
 * <h2>为什么每个用例一个独立 batch</h2>
 * <p>{@code CrossPortalDiggingService.SESSIONS} 是进程级静态表，{@code PortalSavedData} 里的门记录
 * 也是全局的，而下界那几格更是四个用例共用的固定坐标。同 batch 的 GameTest 是并行 tick 的，
 * 共用状态会让 {@code activeSessions()} 与方块断言互相污染。一个用例一个 batch ⇒ 串行执行 ⇒ 可复现。
 *
 * <h2>模板</h2>
 * <p>{@code @GameTest(template = "portal_platform")} 会被 NeoForge 按**类名小写**加前缀，
 * 解析成 {@code aeroportal:crossportalcrossdimensiongametest.portal_platform}，
 * 因此资源目录里必须有同名的 nbt（{@code data/aeroportal/structure/} 下已有）。
 * 少了它会直接 {@code IllegalStateException: Missing test structure} 让整个 GameTestServer 崩掉。
 */
@GameTestHolder("aeroportal")
public class CrossPortalCrossDimensionGameTest {

    private static final Vector3d AXIS_W = new Vector3d(1, 0, 0);
    private static final Vector3d AXIS_H = new Vector3d(0, 1, 0);

    /** 门矩形尺寸：局部 u∈[0,WIDTH]、v∈[0,HEIGHT]，法向 = axisW × axisH = +Z。 */
    private static final double WIDTH = 2.0;
    private static final double HEIGHT = 3.0;

    /** 下界落点：近原点（理由见类注释，绝不能从结构坐标推导）。 */
    private static final int NETHER_X = 0;
    private static final int NETHER_Y = 64;
    private static final int NETHER_Z = 0;

    /** 门 A 在结构里的原点（相对坐标）：portal_platform 是 5×5 的石头平台，y=0 一层，上面全是空气。 */
    private static final BlockPos ENTRY_RELATIVE = new BlockPos(1, 1, 1);

    /**
     * 眼位在门矩形内的局部坐标。
     *
     * <p>{@code EYE_U=1.5} 映射到出口 {@code u'=W-1.5=0.5}，正好落在下界方块列 {@code NETHER_X+0}
     * 的**中心线**上；取 1.0 会让射线贴着两格的公共面走，原版 {@code clip} 命中哪一格就不确定了。
     * {@code EYE_V=1.5} 同理落在 {@code NETHER_Y+1} 那一行的中线（65.5），既不贴边界也不压天花板。
     */
    private static final double EYE_U = 1.5;
    private static final double EYE_V = 1.5;

    /** 眼睛到入口门面的距离（格）。与出口段 1.5 相加 = 3.5，仍在 {@code MAX_BLOCK_REACH}=4.5 内。 */
    private static final double ENTRY_DISTANCE = 2.0;

    /** 下界目标格：出口点 {@code (0.5, 65.5, 0)} 沿 +Z 的第一格。 */
    private static final BlockPos NETHER_TARGET = new BlockPos(NETHER_X, NETHER_Y + 1, NETHER_Z + 1);

    /** 目标格的支撑方块：可替换植物（SHORT_GRASS）的存活前提是脚下属于 DIRT 系。 */
    private static final BlockPos NETHER_TARGET_SUPPORT = new BlockPos(NETHER_X, NETHER_Y, NETHER_Z + 1);

    /** 出口点所在的那一格（射线起点正落在它的最小 Z 边界上）：必须是空气。 */
    private static final BlockPos NETHER_CORRIDOR = new BlockPos(NETHER_X, NETHER_Y + 1, NETHER_Z);
    private static final BlockPos NETHER_CORRIDOR_2 = new BlockPos(NETHER_X, NETHER_Y + 1, NETHER_Z + 2);

    /** 30 格外的目标：出口段距离 ≈ 30.5，远超触及上限，用来验证"够不着就必须被拒"。 */
    private static final BlockPos NETHER_FAR_TARGET = new BlockPos(NETHER_X, NETHER_Y + 1, NETHER_Z + 30);

    private static final ChunkPos NETHER_CHUNK = new ChunkPos(0, 0);
    private static final ChunkPos NETHER_FAR_CHUNK = new ChunkPos(0, 1);

    /** 探针方块：只用来证明落点区块真的加载且可写，位置远在门搜索盒之外。 */
    private static final BlockPos NETHER_PROBE = new BlockPos(8, NETHER_Y, 8);

    /** 门 B 正前方的下界站位（脚位由 {@code getEyeHeight()} 反推，保证眼位逐位等于期望值）。 */
    private static final double NETHER_STAND_X = NETHER_X + 1.5;
    private static final double NETHER_STAND_Z = NETHER_Z + 2.0;

    /**
     * 主世界侧的对照目标（相对坐标）：玩家站在下界朝门 B 看时，出口点落在结构内
     * 相对 {@code (1.5, 2.5, 1)}，沿 +Z 的第一格就是它。只给"只翻转 fromSideA"的对照用。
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
            TicketType.create("aeroportal_gametest_cross_dimension", Comparator.comparingLong(ChunkPos::toLong));

    /** 清场时要还原的下界格子（用例里被改写过的那几格，外加下界站位所在的两列）。 */
    private static final BlockPos[] NETHER_TOUCHED = {
            NETHER_CORRIDOR, NETHER_TARGET, NETHER_CORRIDOR_2, NETHER_TARGET_SUPPORT,
            NETHER_FAR_TARGET, NETHER_PROBE,
            new BlockPos(1, 63, 1), new BlockPos(1, 64, 1), new BlockPos(1, 65, 1), new BlockPos(1, 66, 1),
            new BlockPos(1, 63, 2), new BlockPos(1, 64, 2), new BlockPos(1, 65, 2), new BlockPos(1, 66, 2),
    };

    // ------------------------------------------------------------------ 用例

    /**
     * 隔门放置：主世界朝门 A 发 {@code place=true}，方块必须落在**下界**目标格，主世界同坐标一动不动。
     *
     * <h2>为什么目标格放的是 SHORT_GRASS 而不是空气</h2>
     * <p>两条硬约束把目标格的形态钉死了：
     * <ol>
     *   <li>{@code CrossPortalInteractionService.resolve} 里 {@code targetsPos(...)} 要求出口侧原版射线
     *       **正好命中上报的那一格**——空气打不出命中，所以目标格必须有形状；</li>
     *   <li>放置分支走 {@code BlockItem#place(BlockPlaceContext)}，而 {@code BlockPlaceContext#getClickedPos()}
     *       是 {@code replaceClicked ? 被点格 : 被点格.relative(face)}，{@code replaceClicked} 又来自
     *       {@code BlockState#canBeReplaced}。目标是不可替换的实心方块时，方块会落到**相邻格**而不是上报格。</li>
     * </ol>
     * <p>{@code SHORT_GRASS} 同时满足两者：{@code .replaceable()}（见 {@code Blocks.SHORT_GRASS} 的注册属性）、
     * 碰撞箱 {@code box(2,0,2,14,13,14)} 能被射线打到、且是客户端 {@code isPlacement} 认可的
     * 非实心方块（客户端只在这种状态下才会发 {@code place=true}）。脚下垫泥土是它的存活前提。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 200, batch = "xdim1")
    public static void crossDimensionPlacementLandsInNether(GameTestHelper helper) {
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

            player = openPlayer(helper, rig.overworld(), "APCrossDimensionPlace",
                    rig.entryBase().getX() + EYE_U, rig.entryBase().getY() + EYE_V,
                    rig.entryBase().getZ() + ENTRY_DISTANCE);
            assertAimPremise(helper, rig, player.player(), true, nether, NETHER_TARGET, Direction.NORTH);
            player.player().setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.STONE, 8));

            CrossPortalInteractionService.handle(player.player(), new CrossPortalInteractPayload(
                    rig.pair().forward().id(), true, NETHER_TARGET, Direction.NORTH,
                    0.5F, 0.5F, 0.5F, false, true));

            check(helper, nether.getBlockState(NETHER_TARGET).is(Blocks.STONE),
                    "隔门放置没有落到下界目标格：" + describe(nether, NETHER_TARGET)
                            + "（期望 minecraft:stone；仍是 SHORT_GRASS 说明 resolve() 的射线/触及/命中格校验把它拒了）");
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
     * 隔门破坏：下界目标格放石头，START → PROGRESS → FINISH，下界必须变空气，主世界同坐标不变。
     *
     * <h2>为什么 START/PROGRESS/FINISH 三步都要发</h2>
     * <p>{@code START} 是唯一做完整校验（穿门射线 + 两段预算 + 出口侧原版射线命中格）的地方；
     * {@code PROGRESS} 只同步裂纹、{@code FINISH} 才真正落破坏。只发 FINISH 会因"没有会话"被静默丢弃，
     * 那样即使产品坏了测试也是绿的——三步齐全才证明"这条跨维度会话真的走完了"。
     *
     * <h2>这条用例是本类最可能红的一条</h2>
     * <p>破坏最终由 {@code player.gameMode.destroyBlock(pos)} 执行，而 {@code ServerPlayerGameMode.level}
     * 绑定的是**玩家自身维度**（主世界）。跨维度时它会去读/改主世界同坐标的那一格，
     * 而且对空气也返回 {@code true}，于是服务端的兜底分支（{@code target.destroyBlock}）不会触发。
     * 若这里红了，失败信息会直接指出这一点；修的是 main 侧的执行路径，不是这条断言。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 200, batch = "xdim2")
    public static void crossDimensionBreakLandsInNether(GameTestHelper helper) {
        PortalRig rig = openRig(helper);
        PlayerFixture player = null;
        boolean deferred = false;
        try {
            ServerLevel nether = rig.nether();
            nether.setBlockAndUpdate(NETHER_TARGET, Blocks.STONE.defaultBlockState());
            BlockState overworldBefore = rig.overworld().getBlockState(NETHER_TARGET);

            player = openPlayer(helper, rig.overworld(), "APCrossDimensionBreak",
                    rig.entryBase().getX() + EYE_U, rig.entryBase().getY() + EYE_V,
                    rig.entryBase().getZ() + ENTRY_DISTANCE);
            assertAimPremise(helper, rig, player.player(), true, nether, NETHER_TARGET, Direction.NORTH);
            // 钻石镐：让原版破坏路径能正常走（否则 canHarvest 分支会掩盖真实行为）。
            player.player().setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.DIAMOND_PICKAXE));
            CrossPortalDiggingService.reset();

            UUID portalId = rig.pair().forward().id();
            CrossPortalDiggingService.handle(player.player(),
                    new CrossPortalDigPayload(portalId, true, NETHER_TARGET, Direction.NORTH, DigPhase.START, 1));
            check(helper, CrossPortalDiggingService.activeSessions() == 1,
                    "START 被静默丢弃：下界目标格没有通过 validate（穿门射线 / 触及预算 / 出口侧原版射线命中格），"
                            + "activeSessions=" + CrossPortalDiggingService.activeSessions());

            CrossPortalDiggingService.handle(player.player(),
                    new CrossPortalDigPayload(portalId, true, NETHER_TARGET, Direction.NORTH, DigPhase.PROGRESS, 2));
            check(helper, nether.getBlockState(NETHER_TARGET).is(Blocks.STONE),
                    "PROGRESS 只该同步裂纹、不能动方块：" + describe(nether, NETHER_TARGET));

            // 服务端有「时间闸」：START 时按真实工具算出的 breakTicks 必须真的过完才允许结算，
            // 否则改个包就能瞬破黑曜石。所以 FINISH 不能和 START 挤在同一 tick，
            // 必须像真实客户端那样拉开若干 tick。60 是保守值（钻石镐挖石头实测 ≈26，空手 45）。
            // 一旦改成延时序列，清场就必须搬进最后一个回调：方法末尾的 finally 会在
            // 回调执行之前就跑完，把门和假玩家先拆掉，断言全部失真。
            final PlayerFixture deferredPlayer = player;
            final BlockState deferredOverworldBefore = overworldBefore;
            deferred = true;
            helper.runAfterDelay(60, () -> {
                try {
                    CrossPortalDiggingService.handle(deferredPlayer.player(),
                            new CrossPortalDigPayload(portalId, true, NETHER_TARGET, Direction.NORTH,
                                    DigPhase.FINISH, 3));
                    check(helper, nether.getBlockState(NETHER_TARGET).isAir(),
                            "FINISH 没有挖掉下界目标格：" + describe(nether, NETHER_TARGET)
                                    + "。跨维度破坏必须落在目标维度；若 main 侧用 player.gameMode.destroyBlock(pos)，"
                                    + "而 ServerPlayerGameMode.level 绑定的是玩家自身维度（主世界），破坏就会落到主世界同坐标，"
                                    + "且它对空气也返回 true，所以兜底的 target.destroyBlock 永远不会触发");
                    check(helper, rig.overworld().getBlockState(NETHER_TARGET).equals(deferredOverworldBefore),
                            "维度隔离失败：主世界同坐标被改动了 → " + describe(rig.overworld(), NETHER_TARGET)
                                    + "，本应是 " + deferredOverworldBefore);
                    helper.succeed();
                } finally {
                    CrossPortalDiggingService.reset();
                    deferredPlayer.close();
                    closeRig(helper, rig);
                }
            });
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
     * 源维度不符：玩家站在**下界**，却仍用 {@code fromSideA=true}（声称自己在主世界）发包，必须被拒。
     *
     * <h2>为什么还要一条"只翻转 fromSideA"的对照</h2>
     * <p>只有负断言时，"被拒"可能只是因为几何压根没对上（射线没穿洞、预算不成立），
     * 那样这条用例就证明不了源维度校验。所以同一玩家、同一站位、同一门对，
     * 再发一条 {@code fromSideA=false}（源维度 = 下界，目标 = 主世界对照格）：
     * 它必须被接受。两条合起来才能把"拒绝"归因到维度声明上。
     *
     * <p>注意两侧校验的**顺序**：{@code resolve()/validate()} 都在几何之前先比
     * {@code player.level().dimension()} 与 {@code fromSideA ? link.dimA() : link.dimB()}，
     * 所以这里的拒绝确实发生在维度判定处，而不是后面的射线/距离。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 200, batch = "xdim3")
    public static void crossDimensionRejectsWrongSourceDimension(GameTestHelper helper) {
        PortalRig rig = openRig(helper);
        PlayerFixture player = null;
        try {
            ServerLevel nether = rig.nether();
            nether.setBlockAndUpdate(NETHER_TARGET_SUPPORT, Blocks.DIRT.defaultBlockState());
            nether.setBlockAndUpdate(NETHER_TARGET, Blocks.SHORT_GRASS.defaultBlockState());
            BlockState netherBefore = nether.getBlockState(NETHER_TARGET);

            // 对照用的主世界目标格（只影响 fromSideA=false 那条）。
            helper.setBlock(MIRROR_RELATIVE, Blocks.STONE);

            player = openPlayer(helper, nether, "APCrossDimensionWrongSource",
                    NETHER_STAND_X, NETHER_Y + EYE_V, NETHER_STAND_Z);
            UUID portalId = rig.pair().forward().id();

            // (a) 交互：与用例 1 同一份 payload，但玩家实际站在下界。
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
            // "夹具几何不对"与"服务端把合法请求拒了"。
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

    /**
     * 出口侧够不着：目标格放在出口 30 格外，交互与挖掘都必须被拒，方块一动不动。
     *
     * <h2>拒绝理由能被单独归因</h2>
     * <p>两侧的检查顺序都是「维度 → 已加载 → 几何 → 穿门射线 → 触及预算 → 出口侧射线」，
     * 预算在出口侧射线**之前**，所以这里拒掉的确实是"够不着"（{@code exitDistance ≈ 30.5 > 4.5}），
     * 而不是"射线没打到那一格"。{@link #assertOutOfReachPremise} 把这一点先算出来自证，
     * 并且额外断言它落在**出口段**超限上（而不是两段之和）。
     *
     * <p>目标格所在的相邻区块必须显式加载：否则 {@code isLoaded(pos)} 会先一步拒掉，
     * 这条用例就退化成"测了 isLoaded"。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 200, batch = "xdim4")
    public static void crossDimensionRejectsOutOfReach(GameTestHelper helper) {
        PortalRig rig = openRig(helper);
        PlayerFixture player = null;
        try {
            ServerLevel nether = rig.nether();
            nether.setBlockAndUpdate(NETHER_FAR_TARGET, Blocks.STONE.defaultBlockState());
            check(helper, nether.isLoaded(NETHER_FAR_TARGET),
                    "前提：30 格外的目标格必须在已加载区块里，否则拒绝理由会变成 isLoaded：" + NETHER_FAR_TARGET);
            BlockState farBefore = nether.getBlockState(NETHER_FAR_TARGET);
            BlockState overworldBefore = rig.overworld().getBlockState(NETHER_TARGET);

            player = openPlayer(helper, rig.overworld(), "APCrossDimensionOutOfReach",
                    rig.entryBase().getX() + EYE_U, rig.entryBase().getY() + EYE_V,
                    rig.entryBase().getZ() + ENTRY_DISTANCE);
            assertOutOfReachPremise(helper, rig, player.player(), true, NETHER_FAR_TARGET);
            player.player().setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.STONE, 8));

            UUID portalId = rig.pair().forward().id();
            CrossPortalInteractionService.handle(player.player(), new CrossPortalInteractPayload(
                    portalId, true, NETHER_FAR_TARGET, Direction.NORTH, 0.5F, 0.5F, 0.5F, false, true));
            check(helper, nether.getBlockState(NETHER_FAR_TARGET).equals(farBefore),
                    "够不着的目标被接受了：30 格外的下界方块被改动 → " + describe(nether, NETHER_FAR_TARGET));

            CrossPortalDiggingService.reset();
            CrossPortalDiggingService.handle(player.player(), new CrossPortalDigPayload(
                    portalId, true, NETHER_FAR_TARGET, Direction.NORTH, DigPhase.START, 1));
            check(helper, CrossPortalDiggingService.activeSessions() == 0,
                    "够不着的目标被接受了：30 格外的 START 建出了会话，activeSessions="
                            + CrossPortalDiggingService.activeSessions());
            check(helper, nether.getBlockState(NETHER_FAR_TARGET).equals(farBefore),
                    "被拒的 START 不能动方块：" + describe(nether, NETHER_FAR_TARGET));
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
     * <p>任何一步失败（含前提断言）都不会留下半成品：门对在返回前已经建好，调用方负责
     * {@link #closeRig}；这里只保证"要么全成立，要么直接抛出"。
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

        // 1) 显式生成落点区块（含 30 格外目标所在的相邻区块）。
        nether.getChunk(NETHER_CHUNK.x, NETHER_CHUNK.z);
        nether.getChunk(NETHER_FAR_CHUNK.x, NETHER_FAR_CHUNK.z);
        // 2) region ticket：33 - distance = 31 → entity-ticking；不用 setChunkForced（会写盘）。
        nether.getChunkSource().addRegionTicket(CROSS_DIMENSION_TICKET, NETHER_CHUNK, 2, NETHER_CHUNK);
        // 3) 探针方块自证：区块真的加载且可写。读不回来就直接失败，
        //    否则后面所有"方块没变"的断言都会退化成"根本没写进去"。
        nether.setBlockAndUpdate(NETHER_PROBE, Blocks.STONE.defaultBlockState());
        check(helper, nether.isLoaded(NETHER_PROBE) && nether.getBlockState(NETHER_PROBE).is(Blocks.STONE),
                "下界探针方块写不进去 → 落点区块没有真正加载，跨维度用例的前提不成立："
                        + describe(nether, NETHER_PROBE));

        // 出口点到目标格之间的两格必须是空气：射线起点正落在 NETHER_CORRIDOR 的最小 Z 边界上，
        // 那格若是实心方块，原版 clip 会以距离 0 命中它，"必须正好命中上报坐标"就过不去。
        nether.setBlockAndUpdate(NETHER_CORRIDOR, Blocks.AIR.defaultBlockState());
        nether.setBlockAndUpdate(NETHER_CORRIDOR_2, Blocks.AIR.defaultBlockState());
        // 下界站位所在的两列也清空：假玩家碰撞箱跨 z=1/2 两格，卡在实心地狱岩里会被推挤。
        for (int y = 63; y <= 66; y++) {
            nether.setBlockAndUpdate(new BlockPos(1, y, 1), Blocks.AIR.defaultBlockState());
            nether.setBlockAndUpdate(new BlockPos(1, y, 2), Blocks.AIR.defaultBlockState());
        }

        // 维度隔离断言读的是"主世界绝对 (0,65,1)"这一格：它就是下界目标格的同坐标对照，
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

    /** 清场：下界格子还原成空气、撤票、解链、丢会话表。任何一步抛异常也要把门对删掉。 */
    private static void closeRig(GameTestHelper helper, PortalRig rig, BlockPos... overworldRelative) {
        try {
            ServerLevel nether = rig.nether();
            for (BlockPos pos : NETHER_TOUCHED) {
                nether.setBlockAndUpdate(pos, Blocks.AIR.defaultBlockState());
            }
            nether.getChunkSource().removeRegionTicket(CROSS_DIMENSION_TICKET, NETHER_CHUNK, 2, NETHER_CHUNK);
            for (BlockPos relative : overworldRelative) {
                helper.setBlock(relative, Blocks.AIR);
            }
        } finally {
            try {
                rig.links().removePair(rig.pair().pairId());
            } finally {
                CrossPortalDiggingService.reset();
            }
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
     * 自证"这一格确实在射程内、且正是出口射线打中的那一格那一面"。
     *
     * <p>这三条正是服务端最容易静默丢包的地方（{@code CrossPortalReach} 预算、
     * {@code targetsPos} 的坐标与朝向）。少了它，一次前提回归会表现成"方块没变"。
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

    /** 自证"这一格确实够不着"，并且超限发生在出口段（而不是两段之和）。 */
    private static void assertOutOfReachPremise(GameTestHelper helper, PortalRig rig, ServerPlayer player,
                                                boolean fromSideA, BlockPos target) {
        CrossPortalRay.Hit hit = rayThroughDoor(helper, rig, player, fromSideA);
        double reach = CrossPortalReach.clampLimit(player.blockInteractionRange());
        CrossPortalReach.Budget budget = CrossPortalReach.evaluate(eyeOf(player), hit.entryPoint(),
                hit.exitPoint(), centerOf(target), reach);
        check(helper, !budget.ok(),
                "前提：这个目标必须在触及预算之外（entry=" + budget.entryDistance()
                        + " exit=" + budget.exitDistance() + " limit=" + budget.limit() + "）");
        check(helper, budget.exitDistance() > reach,
                "前提：拒绝理由必须是出口段够不着，而不是两段之和超限（exit=" + budget.exitDistance()
                        + " limit=" + reach + "）");
    }

    // ------------------------------------------------------------------ 真实 ServerPlayer 夹具

    /**
     * 一个"够用"的真实 {@link ServerPlayer}：GameTest 里拿不到客户端连接，只能自建。
     *
     * <p>逐行照抄 {@code PortalTeleportGameTest#predictionFixture}：{@code ServerPlayer} + {@code EmbeddedChannel}
     * + {@code NetworkRegistry.configureMockConnection}（模拟完成协商的 modded 客户端，
     * 否则真实追踪包会在 {@code checkPacket} 处失败）+ {@code ServerGamePacketListenerImpl}
     * + {@code addNewPlayer}，然后 {@code listener.tick()} 并清包（丢掉原版那一次隐式位置重置）。
     *
     * <p>站位在**建好玩家之后**才设：先定眼位、再用 {@code getEyeHeight()} 反推脚位，
     * 这样 {@code getEyePosition()} 逐位等于期望值，而不是依赖"1.62 恰好没变"。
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

    // ------------------------------------------------------------------ 小工具

    /**
     * 带消息的断言。
     *
     * <p>不直接用 {@code helper.assertTrue}：它的重载在不同版本间不一致
     * （第二个参数有时是"失败前等待的 tick 数"而不是消息），传字符串会编译失败。
     * 自己抛异常既能带消息，又不依赖具体重载。
     */
    private static void check(GameTestHelper helper, boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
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
