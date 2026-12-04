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
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.network.registration.NetworkRegistry;
import org.joml.Vector3d;

/**
 * 同维度「隔门交互」的服务端全链路：隔门放置、超距拒绝、隔门挖掘、远端容器会话、已拆门拒绝。
 *
 * <p><b>为什么必须是 GameTest：</b>被测的三条链路全部依赖真实服务端状态——{@code PortalSavedData}
 * 里的门记录、真实 {@code ServerLevel} 的方块读写、{@code ServerPlayerGameMode} 的破坏/放置语义，
 * 以及按玩家存的会话表（{@code CrossPortalDiggingService} / {@code CrossPortalContainerSession}）。
 * 纯 JUnit 只能覆盖到几何与预算这类纯函数（那部分已有单测），覆盖不到"服务端到底改了哪一格"。
 *
 * <p><b>为什么不用假客户端：</b>服务端校验读的是 {@code player.getEyePosition()}、
 * {@code getLookAngle()}、{@code blockInteractionRange()} 与 {@code gameMode}，
 * 这些只有真实 {@link ServerPlayer} 才有。夹具照 {@code PortalTeleportGameTest#predictionFixture}
 * 逐行搭建：真实 {@code ServerPlayer} + {@code EmbeddedChannel} + {@code NetworkRegistry.configureMockConnection}
 * + 真实 {@code ServerGamePacketListenerImpl}，并且<b>不</b>伪造玩家身份，只替换网络传输。
 *
 * <h2>夹具几何：一对 180° 相对、间距 10 格的门，为什么沿 Y 拉开</h2>
 *
 * <p>门对沿 <b>Y</b> 拉开 10 格，而不是横向拉开：{@code GameTestServer} 把结构网格摆在
 * {@code random.nextIntBetweenInclusive(-14999992, 14999992)} 这种随机坐标上（见
 * {@code GameTestServer#startTests}），只有结构包围盒相交的区块会被 {@code forceLoadChunks}
 * 强制加载。横向拉 10 格必然把门面和目标格送出这 5x5 足迹：
 * <ul>
 *   <li>同一行相邻结构只隔 5 格，其屏障环（{@code StructureUtils#encaseStructure}）正好落在
 *       x+9 / z+10 上，出口射线会先撞上屏障；</li>
 *   <li>足迹外的区块不在强制加载集合里，冷世界下 {@code setBlockAndUpdate} 会触发随机远坐标的
 *       同步区块生成——那正是"本机绿、CI 卡十几分钟"的经典死法。</li>
 * </ul>
 * <p>而 Y 不参与区块键：沿 Y 拉开 10 格，两扇门与目标格仍全部落在结构自己那一列区块里，
 * 且 {@code clearSpaceForStructure} 本来就为每个结构预留了 maxY+20 的空中空间（屏障环只到 maxY+1），
 * 所以这条竖直通道既已加载、又无遮挡。间距仍是 10 格，两扇门仍是绕 Y 旋转 180° 的正面相对。
 *
 * <h2>映射算术（本测试所有断言都基于它，全部由代码自证而不是硬编码）</h2>
 * <pre>
 *   A: origin=(bx+1, by+1, bz+1)  axisW=+X axisH=+Y  W=2 H=3  normal=+Z   (bz = base.z)
 *   B: origin=(bx+3, by+11, bz+3) axisW=-X axisH=+Y  W=2 H=3  normal=-Z
 *   玩家: 脚 (bx+2.5, by+1, bz+3)，yaw=180（视线 -Z），眼 (bx+2.5, by+2.62, bz+3)
 *   进入点 = (bx+2.5, by+2.62, bz+1)  → 局部 (u=1.5, v=1.62, d=0)，进入距离 2.0 格
 *   映射 (u,v,d) -> (W-u, v, -d) ⇒ 出口点 = (bx+2.5, by+12.62, bz+3)，出口方向仍为 -Z
 *   目标格 = (bx+2, by+12, bz+1)，出口段距离 ≈ 1.505 格，两段合计 ≈ 3.505 ≤ 4.5（原版交互距离）
 * </pre>
 *
 * <p><b>模板：</b>{@code @GameTest(template = "portal_platform")} 由 NeoForge 按类名加前缀，
 * 解析成 {@code aeroportal:crossportalinteractiongametest.portal_platform}，资源目录里必须有同名 nbt
 * （已就绪）。少了它会直接 {@code IllegalStateException: Missing test structure} 让整个 GameTestServer 崩掉。
 *
 * <p><b>清场纪律：</b>每个用例的 {@code finally} 都做三件事——{@code CrossPortalDiggingService.reset()}、
 * {@code CrossPortalContainerSession.reset()}、{@code links().removePair(pairId)}。
 * 三者都是进程内静态状态/全局门表，漏一个就会污染同一 batch 的后续用例。
 */
@GameTestHolder("aeroportal")
public class CrossPortalInteractionGameTest {

    /** A 侧宽度轴（+X）。 */
    private static final Vector3d AXIS_W = new Vector3d(1, 0, 0);

    /** 两侧共用的高度轴（+Y）。 */
    private static final Vector3d AXIS_H = new Vector3d(0, 1, 0);

    /**
     * B 侧宽度轴（-X）。
     *
     * <p>取 -X 才让 B 的法向成为 {@code axisW x axisH = -Z}：A 的进入侧朝 +Z、B 的进入侧朝 -Z，
     * 两扇门正面相对、绕 Y 相对旋转 180°。宽度轴同时决定了映射后的横向位置：
     * B 的原点取 {@code base.x + 2} 之后，{@code (u,v,d) -> (W-u,v,-d)} 恰好是"沿 +Z 平移 10 格"，
     * 进入点与出口点同 x 同 y，只有 z 变了——这样每一条位置断言都只有唯一解。
     */
    private static final Vector3d AXIS_W_FLIPPED = new Vector3d(-1, 0, 0);

    private static final double WIDTH = 2.0;
    private static final double HEIGHT = 3.0;

    /** 门对间距（格），沿 Y。理由见类注释。 */
    private static final int PAIR_GAP = 10;

    /**
     * 玩家脚位到 A 门面的水平距离（格）。
     *
     * <p>取 2.0 而不是贴着门：进入距离必须给出口段留下预算（{@code entry + exit <= 4.5}），
     * 同时又要让"玩家确实站在门前"这件事看起来正常。
     */
    private static final double PLAYER_STANDOFF = 2.0;

    /**
     * 「超距」用例里玩家被抬高的格数。
     *
     * <p>抬到门上方 20 格后，进入距离变成 {@code sqrt(20^2 + 2^2) ≈ 20.1}，远超原版交互距离 4.5。
     * 之所以用"抬高玩家"而不是"把目标方块挪远"：出口段的长度由门面到目标的距离决定，
     * 而目标格必须留在结构的 5x5 足迹里（否则就是类注释里那条冷世界区块生成的死法），
     * 于是唯一能安全拉长一段距离的方向就是竖直方向。
     */
    private static final int BEYOND_REACH_LIFT = 20;

    /**
     * 出口侧目标格相对锚点的偏移。
     *
     * <p>锚点 {@link #layout} 是平台上表面上方一格（结构 NBT 的 (1,0,1) 之上）。目标格在
     * 门对另一端的门面后 2 格、沿射线方向偏移 2 格，正好让"射线从出口点出发走 1.0 格就命中"。
     */
    private static final int TARGET_DX = 1;
    private static final int TARGET_DY = PAIR_GAP + 1;
    private static final int TARGET_DZ = 0;

    /** 落点与目标格中心距离的比较容差（格）。 */
    private static final double EPS = 1.0e-6;

    // ------------------------------------------------------------------
    // 用例
    // ------------------------------------------------------------------

    /**
     * 隔门放置：玩家在 A 前方 2 格、视线穿过 A 门洞，把手里方块放到 B 侧的目标格上。
     *
     * <p>目标格故意放<b>可替换</b>的矮草（{@code minecraft:short_grass}，带 {@code replaceable()}），
     * 于是"放置"这条路径的两种实现——直接改目标格、或交给原版 {@code BlockItem#place} 按
     * {@code replaceClicked} 判定——都收敛到同一格；换成实心方块则两者会分叉到相邻格，
     * 断言就不再是"目标位置变成了手里的方块"。
     *
     * <p>断言顺序刻意是"先自证前提、再断言结果"：前提自证用的是与服务端完全相同的
     * {@link CrossPortalRay} / {@link CrossPortalReach} 与同一条 {@code level.clip}，
     * 所以一旦失败，日志能区分"夹具坏了"与"产品坏了"。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "int1")
    public static void placesBlockThroughPortal(GameTestHelper helper) {
        Fixture fixture = null;
        try {
            Layout layout = layout(helper);
            fixture = fixture(helper, layout, Blocks.SHORT_GRASS);
            ServerLevel level = helper.getLevel();

            CrossPortalRay.Hit hit = premise(helper, fixture, layout, Blocks.SHORT_GRASS);
            check(helper, near(hit.entryDistance(), PLAYER_STANDOFF),
                    "前提：眼睛到 A 门面应为 " + PLAYER_STANDOFF + " 格，实际 " + hit.entryDistance());

            CrossPortalInteractPayload payload = interact(fixture, layout, Direction.SOUTH, true);
            CrossPortalInteractionService.handle(fixture.player(), payload);

            BlockState after = level.getBlockState(layout.target());
            if (!after.is(Blocks.STONE)) {
                // 失败信息必须能定位到"哪一环没通"：门还在不在、视线/预算/出口射线各是什么值
                helper.fail("隔门放置没有生效：目标格 " + layout.target() + " 仍是 " + after
                        + "（期望 minecraft:stone）；" + diagnose(helper, fixture, layout));
            }
            helper.succeed();
        } finally {
            resetServices();
            if (fixture != null) {
                fixture.close();
            }
        }
    }

    /**
     * 超距拒绝：同一份 payload、同一个目标格，只把玩家抬到门上方 20 格。
     *
     * <p>这条用例的难点是"别把它测成空断言"：只断言"没放上"是无法与"夹具压根没瞄准门"
     * 区分的。所以先自证两件事——(1) 视线确实穿过门洞（用足够大的 reach 求交能命中），
     * (2) 同一份预算在服务端实际使用的 reach 下必须判否；最后再加一组<b>对照</b>：
     * 把玩家放回合法距离，同一份 payload 必须放置成功。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "int2")
    public static void rejectsPlacementBeyondReach(GameTestHelper helper) {
        Fixture fixture = null;
        try {
            Layout layout = layout(helper);
            fixture = fixture(helper, layout, Blocks.SHORT_GRASS);
            ServerLevel level = helper.getLevel();
            double reach = reach(fixture);

            // 抬高 20 格，并把 pitch 精确解成"仍然对准门洞里的同一个进入点"：
            // 视线方向 = (0, -20, -2) 归一化 ⇒ pitch = atan2(20, 2)，yaw 保持 180。
            fixture.player().setPos(layout.base().getX() + 1.5,
                    layout.base().getY() + BEYOND_REACH_LIFT,
                    layout.base().getZ() + PLAYER_STANDOFF);
            fixture.player().setXRot((float) Math.toDegrees(
                    Math.atan2(BEYOND_REACH_LIFT, PLAYER_STANDOFF)));

            // 前提 1：瞄准是合法的（reach 放宽到 64 时必须命中门洞）
            CrossPortalRay.Hit far = premiseAim(helper, fixture, 64.0);
            double expectedEntry = Math.hypot(BEYOND_REACH_LIFT, PLAYER_STANDOFF);
            // 容差 0.01 格：pitch 是 float（setXRot），反解出来的方向与理想值差 ~1e-7，
            // 乘以 20 格的射线长度后落在 1e-5 量级，用 EPS 会误判成夹具坏了。
            check(helper, near(far.entryDistance(), expectedEntry, 0.01),
                    "前提：抬高后进入距离应为 " + expectedEntry + " 格，实际 " + far.entryDistance()
                            + "（pitch=" + fixture.player().getXRot() + "）");

            // 前提 2：服务端实际使用的那把尺子下必须判否（这才是被验证的防作弊闸）
            CrossPortalReach.Budget budget = CrossPortalReach.evaluate(
                    toVector(fixture.player().getEyePosition()), far.entryPoint(), far.exitPoint(),
                    toVector(Vec3.atCenterOf(layout.target())), reach);
            check(helper, !budget.ok(),
                    "前提：进入距离 " + budget.entryDistance() + " 仍在预算 " + budget.limit()
                            + " 内，本条用例无法验证超距拒绝");
            // 前提 3：服务端用的那份求交在 reach 内拿不到命中（find 会先按 maxReach 截断）
            check(helper, CrossPortalRay.find(fixture.link(), true, fixture.source(), fixture.destination(),
                            toVector(fixture.player().getEyePosition()),
                            toVector(fixture.player().getLookAngle()), reach).isEmpty(),
                    "前提：超距状态下仍能拿到门面命中，求交与预算不一致");

            CrossPortalInteractPayload payload = interact(fixture, layout, Direction.SOUTH, true);
            CrossPortalInteractionService.handle(fixture.player(), payload);
            check(helper, level.getBlockState(layout.target()).is(Blocks.SHORT_GRASS),
                    "超距放置没有被拒：目标格 " + layout.target() + " 变成了 "
                            + level.getBlockState(layout.target()) + "；" + diagnose(helper, fixture, layout));

            // 对照：同一份 payload、同一个目标，把玩家放回合法距离后必须放置成功。
            // 没有这一步，"没放上"可能只是 payload 或目标格本身有问题。
            fixture.player().setPos(layout.base().getX() + 1.5, layout.base().getY(),
                    layout.base().getZ() + PLAYER_STANDOFF);
            fixture.player().setXRot(0.0F);
            CrossPortalInteractionService.handle(fixture.player(), payload);
            check(helper, level.getBlockState(layout.target()).is(Blocks.STONE),
                    "对照失败：合法距离下同一份 payload 也没放上，目标格 "
                            + level.getBlockState(layout.target()) + "；" + diagnose(helper, fixture, layout));
            helper.succeed();
        } finally {
            resetServices();
            if (fixture != null) {
                fixture.close();
            }
        }
    }

    /**
     * 隔门挖掘：目标格放石头，按 START → PROGRESS x2 → FINISH 的顺序发四个包（用
     * {@code runAfterDelay} 拉开 tick，模拟真实客户端每 tick 一次的心跳），断言方块变成空气。
     *
     * <p><b>为什么四个包要分 tick 发：</b>服务端把"这条会话从哪个 tick 开始"记在
     * {@code CrossPortalDiggingService.Session} 里，PROGRESS 只按经过的 tick 数推裂纹阶段，
     * 同一 tick 连发会让"进度"这条路径退化成没跑过。真正的破坏只发生在 FINISH。
     *
     * <p><b>为什么清场写在延时回调里：</b>GameTest 的延时序列一旦某一步抛异常就不再继续，
     * 挂在最后一步的"清场"回调也就永远不会执行。所以每个回调都用 {@link #guarded} 包一层：
     * 失败时先清场再把异常抛出去。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "int3")
    public static void destroysBlockThroughPortal(GameTestHelper helper) {
        Layout layout = layout(helper);
        // 目标格放石头：不可替换、可破坏，正好走"挖掘"而不是"放置"。
        Fixture fixture = fixture(helper, layout, Blocks.STONE);
        ServerLevel level = helper.getLevel();

        // 前提自证与回调注册都在 try 里：这里一旦抛异常，延时序列根本不会启动，
        // 挂在最后一步的清场回调也就不会执行，必须就地收干净。
        try {
            // 前提自证：这条射线确实命中目标格，且两段距离在预算内（与服务用的是同一份数学）。
            premise(helper, fixture, layout, Blocks.STONE);

            // 服务端有「时间闸」：START 时算出的 breakTicks 必须真的过完才允许结算，
            // 否则改包就能瞬破黑曜石。所以 FINISH 必须排在 START 之后足够多 tick。
            // 手上换成下界合金镐：石头 breakTicks ≈ 6；空手是 45，延时序列会拖到超时。
            fixture.player().setItemInHand(net.minecraft.world.InteractionHand.MAIN_HAND,
                    new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.NETHERITE_PICKAXE));
            helper.runAfterDelay(1, guarded(fixture, () -> CrossPortalDiggingService.handle(
                    fixture.player(), dig(fixture, layout, DigPhase.START, 1))));
            helper.runAfterDelay(3, guarded(fixture, () -> CrossPortalDiggingService.handle(
                    fixture.player(), dig(fixture, layout, DigPhase.PROGRESS, 2))));
            helper.runAfterDelay(5, guarded(fixture, () -> CrossPortalDiggingService.handle(
                    fixture.player(), dig(fixture, layout, DigPhase.PROGRESS, 3))));
            // 60 tick 是「最坏情况也要过闸」的保守值：服务端按真实工具算出的 breakTicks
            // 在夹具里实测约 26（空手石头是 45），排在 60 之后一定满足 elapsed + 1 >= breakTicks。
            helper.runAfterDelay(60, guarded(fixture, () -> CrossPortalDiggingService.handle(
                    fixture.player(), dig(fixture, layout, DigPhase.FINISH, 4))));
            helper.runAfterDelay(70, guarded(fixture, () -> {
                try {
                    check(helper, level.getBlockState(layout.target()).isAir(),
                            "隔门挖掘没有落地：目标格 " + layout.target() + " 仍是 "
                                    + level.getBlockState(layout.target()) + "（期望空气）；"
                                    + diagnose(helper, fixture, layout));
                    helper.succeed();
                } finally {
                    resetServices();
                    fixture.close();
                }
            }));
        } catch (RuntimeException | Error failure) {
            try {
                resetServices();
            } finally {
                fixture.close();
            }
            throw failure;
        }
    }

    /**
     * 远端容器会话：登记后 {@code matches} 必须放行，{@code forget} 之后必须判否。
     *
     * <p>这条直接覆盖"隔门打开的箱子不会在下一 tick 被原版关掉"的服务端判据：
     * {@code ServerPlayer#tick} 里的 {@code containerMenu.stillValid(this)} 最终落到
     * "玩家离方块不超过 4 格"，而跨门时玩家在另一侧——真正决定菜单生死的不是能不能开箱子 UI，
     * 而是这张表对 (玩家, 维度, 坐标) 三元组的判定。所以这里断言
     * {@link CrossPortalContainerSession#matches} 本身，而不是真的去开一个箱子：
     * GameTest 里没有客户端，{@code openMenu} 只会得到"菜单对象建好了但玩家看不到"的假证据。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "int4")
    public static void containerSessionAllowsRemoteStillValid(GameTestHelper helper) {
        Fixture fixture = null;
        try {
            Layout layout = layout(helper);
            // 这条只需要一个真实 ServerPlayer 夹具，不需要门；但仍然复用同一套几何，避免另一份夹具。
            fixture = fixture(helper, layout, Blocks.STONE);
            ServerLevel level = helper.getLevel();
            ResourceKey<Level> dimension = level.dimension();
            ServerPlayer player = fixture.player();
            BlockPos remote = layout.target();

            CrossPortalContainerSession.reset();
            check(helper, !CrossPortalContainerSession.matches(player, level, remote),
                    "前提：会话表清空后必须判否");

            CrossPortalContainerSession.remember(player, dimension, remote,
                    CrossPortalContainerSession.DEFAULT_TICKS);
            check(helper, CrossPortalContainerSession.matches(player, level, remote),
                    "登记后必须放行：否则跨门打开的容器会在下一 tick 被原版 stillValid 关掉");
            // 精确性：只放行"这一格、这一维度"，不能顺带把别处也放行
            check(helper, !CrossPortalContainerSession.matches(player, level, remote.offset(1, 0, 0)),
                    "不同坐标不能放行（放行范围必须精确到方块）");
            ServerLevel nether = level.getServer().getLevel(Level.NETHER);
            if (nether != null) {
                check(helper, !CrossPortalContainerSession.matches(player, nether, remote),
                        "不同维度不能放行（维度参与判据）");
            }

            CrossPortalContainerSession.forget(player);
            check(helper, !CrossPortalContainerSession.matches(player, level, remote),
                    "forget 之后必须判否：玩家登出/换维度后旧会话不能继续放行");
            helper.succeed();
        } finally {
            resetServices();
            if (fixture != null) {
                fixture.close();
            }
        }
    }

    /**
     * 已拆除的门必须被拒：{@code removePair} 之后再发同一个包，目标格不能有任何变化。
     *
     * <p>同样带对照：拆掉之后用<b>同一几何</b>重新挂一对门（新的 id），同一份 payload 改指新 id
     * 必须放置成功。没有这组对照，"没变化"也可能是因为 payload 本身就不合法（例如自证前提失效），
     * 那样这条用例在任何实现下都会绿。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "int5")
    public static void rejectsRemovedPortal(GameTestHelper helper) {
        Fixture fixture = null;
        PortalLinkManager.PortalPair revived = null;
        try {
            Layout layout = layout(helper);
            fixture = fixture(helper, layout, Blocks.SHORT_GRASS);
            ServerLevel level = helper.getLevel();

            // 前提：门还在的时候这份 payload 是合法的（否则下面"被拒"没有归因）
            premise(helper, fixture, layout, Blocks.SHORT_GRASS);
            CrossPortalInteractPayload stale = interact(fixture, layout, Direction.SOUTH, true);

            PortalLinkManager links = AeroPortals.links();
            int removed = links.removePair(fixture.pair().pairId());
            check(helper, removed == 2, "前提：拆一对双向门应删掉 2 条记录，实际 " + removed);
            check(helper, links.get(stale.portalId()).isEmpty(),
                    "前提：门记录必须已经从管理器里消失（否则下面测的不是拆除路径）");

            CrossPortalInteractionService.handle(fixture.player(), stale);
            check(helper, level.getBlockState(layout.target()).is(Blocks.SHORT_GRASS),
                    "已拆除的门仍被放行：目标格 " + layout.target() + " 变成了 "
                            + level.getBlockState(layout.target()) + "；" + diagnose(helper, fixture, layout));

            // 对照：同一几何、新 id 的门，同一份 payload 必须成功
            revived = links.createPair(
                    PortalEndpoint.world(layout.aOrigin(), AXIS_W, AXIS_H, WIDTH, HEIGHT),
                    PortalEndpoint.world(layout.bOrigin(), AXIS_W_FLIPPED, AXIS_H, WIDTH, HEIGHT),
                    level.dimension(), level.dimension());
            CrossPortalInteractionService.handle(fixture.player(),
                    interact(fixture, revived.forward().id(), layout, Direction.SOUTH, true));
            check(helper, level.getBlockState(layout.target()).is(Blocks.STONE),
                    "对照失败：重新挂门后同一份 payload 也没放上，目标格 "
                            + level.getBlockState(layout.target()) + "；" + diagnose(helper, fixture, layout));
            helper.succeed();
        } finally {
            resetServices();
            if (revived != null) {
                AeroPortals.links().removePair(revived.pairId());
            }
            if (fixture != null) {
                fixture.close();
            }
        }
    }

    // ------------------------------------------------------------------
    // 夹具
    // ------------------------------------------------------------------

    /**
     * 结构内的固定几何。
     *
     * <p>{@code base} 是"平台上表面上方一格"：{@link GameTestHelper#absolutePos} 的 y 比结构 NBT 的 y 大 1
     * （结构方块摆在西北角下方一格），所以 NBT 里 {@code (1,0,1)} 的平台方块对应 {@code absolutePos(1,1,1)}，
     * 其上方一格就是 {@code absolutePos(1,2,1)}——门就立在这里，底面与平台表面齐平。
     */
    private record Layout(BlockPos base, Vector3d aOrigin, Vector3d bOrigin, BlockPos target, BlockPos support) {
    }

    private static Layout layout(GameTestHelper helper) {
        BlockPos base = helper.absolutePos(new BlockPos(1, 2, 1));
        Vector3d aOrigin = new Vector3d(base.getX(), base.getY(), base.getZ());
        // B 的原点 = A 的原点 + (2, 10, 2)：x 加 2 让 B 的矩形与 A 的矩形横向重合
        // （B 的宽度轴是 -X），z 加 2 把门面挪到结构内的另一侧，y 加 10 是间距。
        Vector3d bOrigin = new Vector3d(base.getX() + 2.0, base.getY() + PAIR_GAP, base.getZ() + 2.0);
        BlockPos target = base.offset(TARGET_DX, TARGET_DY, TARGET_DZ);
        return new Layout(base, aOrigin, bOrigin, target, target.below());
    }

    /** 一套真实玩家 + 一对同维度门。{@link #close()} 幂等：延时回调与 finally 都可能调用它。 */
    private static final class Fixture {

        private final PortalLinkManager links;
        private final PortalLinkManager.PortalPair pair;
        private final PortalLink link;
        private final ServerPlayer player;
        private final EmbeddedChannel channel;
        private final PortalGeometry source;
        private final PortalGeometry destination;
        private boolean closed;

        private Fixture(PortalLinkManager links, PortalLinkManager.PortalPair pair, ServerPlayer player,
                        EmbeddedChannel channel, PortalGeometry source, PortalGeometry destination) {
            this.links = links;
            this.pair = pair;
            this.link = pair.forward();
            this.player = player;
            this.channel = channel;
            this.source = source;
            this.destination = destination;
        }

        /** 门对的 id 载体（用于 finally 里的 removePair）。 */
        private PortalLinkManager.PortalPair pair() {
            return this.pair;
        }

        /** 正向记录（A 侧进、B 侧出）：payload 里的 portalId 就是它。 */
        private PortalLink link() {
            return this.link;
        }

        private ServerPlayer player() {
            return this.player;
        }

        private PortalGeometry source() {
            return this.source;
        }

        private PortalGeometry destination() {
            return this.destination;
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
                try {
                    this.channel.finishAndReleaseAll();
                } finally {
                    this.links.removePair(this.pair.pairId());
                }
            }
        }
    }

    /**
     * 搭夹具：布置目标格、挂一对门、造一个真实 {@code ServerPlayer} 并把手里的方块设成石头。
     *
     * <p>失败时自己先把已经建好的东西收干净再抛：这个工厂在用例的 try 之外被调用，
     * 调用方拿不到半成品夹具。
     */
    private static Fixture fixture(GameTestHelper helper, Layout layout, Block target) {
        ServerLevel level = helper.getLevel();
        MinecraftServer server = level.getServer();
        PortalLinkManager links = AeroPortals.links();
        check(helper, links != null, "portal link manager not initialised");

        // 前提：目标格必须落在已加载区块里。门对沿 Y 拉开、目标格留在结构 5x5 足迹内，
        // 就是为了让这句话恒成立（Y 不参与区块键，结构所在区块由 GameTest 强制加载）。
        check(helper, level.isLoaded(layout.target()),
                "前提：目标格所在区块未加载 " + layout.target() + "（夹具几何跑出结构足迹了）");

        // 清出出口射线经过的两格（x 不变、y 为目标行、z 由出口点向目标方向），
        // 再布置目标格与支撑格：矮草这类植物必须站在泥土上，否则 updateShape 会把它抹成空气。
        level.setBlockAndUpdate(layout.base().offset(TARGET_DX, TARGET_DY, 2), Blocks.AIR.defaultBlockState());
        level.setBlockAndUpdate(layout.base().offset(TARGET_DX, TARGET_DY, 1), Blocks.AIR.defaultBlockState());
        level.setBlockAndUpdate(layout.support(), Blocks.DIRT.defaultBlockState());
        level.setBlockAndUpdate(layout.target(), target.defaultBlockState());

        PortalLinkManager.PortalPair pair = links.createPair(
                PortalEndpoint.world(layout.aOrigin(), AXIS_W, AXIS_H, WIDTH, HEIGHT),
                PortalEndpoint.world(layout.bOrigin(), AXIS_W_FLIPPED, AXIS_H, WIDTH, HEIGHT),
                level.dimension(), level.dimension());

        GameProfile profile = new GameProfile(UUID.randomUUID(), "APCrossPortal");
        ServerPlayer player = null;
        EmbeddedChannel channel = null;
        try {
            player = new ServerPlayer(server, level, profile, ClientInformation.createDefault());
            RecordingConnection connection = new RecordingConnection();
            channel = new EmbeddedChannel(connection);
            // 模拟一个已完成模组协商的客户端：只配 prediction-only 会让 Sable/Veil 的真实追踪包
            // 在 checkPacket() 处失败（与 PortalTeleportGameTest#predictionFixture 同一处理）。
            NetworkRegistry.configureMockConnection(connection);
            ServerGamePacketListenerImpl listener = new ServerGamePacketListenerImpl(
                    server, connection, player, CommonListenerCookie.createInitial(profile, false));
            player.setPos(layout.base().getX() + 1.5, layout.base().getY(),
                    layout.base().getZ() + PLAYER_STANDOFF);
            // yaw=180 ⇒ 视线 (0,0,-1)；pitch=0 ⇒ 水平。这正是"站在门前正对着门洞"。
            player.setYRot(180.0F);
            player.setXRot(0.0F);
            player.setNoGravity(true);
            player.setDeltaMovement(Vec3.ZERO);
            level.addNewPlayer(player);
            // 原版第一包会带一次隐式位置重置，先跑一次 tick 把这类无关流量吃掉。
            listener.tick();
            check(helper, !player.gameMode.isCreative() && !player.isSpectator() && !player.noPhysics,
                    "前提：本测试要求原版生存交互/破坏语义，实际 gameMode="
                            + player.gameMode.getGameModeForPlayer() + " spectator=" + player.isSpectator()
                            + " noPhysics=" + player.noPhysics);
            connection.packets.clear();
            // 手里必须有方块物品：放置分支读的就是这一格。
            player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Blocks.STONE));

            PortalGeometry source = pair.forward().a().resolve(links.frameProvider());
            PortalGeometry destination = pair.forward().b().resolve(links.frameProvider());
            return new Fixture(links, pair, player, channel, source, destination);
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
                    links.removePair(pair.pairId());
                }
            }
            throw failure;
        }
    }

    // ------------------------------------------------------------------
    // 断言 / 自证 / 诊断
    // ------------------------------------------------------------------

    /**
     * 带消息的断言。
     *
     * <p>不直接用 {@code helper.assertTrue}：它的重载在不同版本间不一致（有的是
     * {@code assertTrue(boolean, int)}，第二个参数是失败前等待的 tick 数，不是消息）。
     * 自己抛异常既能带消息，又不依赖具体重载。
     */
    private static void check(GameTestHelper helper, boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    /**
     * 前提自证：视线穿过 A 门洞、出口点与目标格符合夹具算术、两段距离在预算内、
     * 出口射线正好命中目标格且命中面是 +Z。
     *
     * <p>这四件事全部用与服务端同一份数学算出来，所以它证明的是"夹具让服务端可能接受"，
     * 而不是"服务端接受了"——后者由各用例自己的方块断言负责。
     */
    private static CrossPortalRay.Hit premise(GameTestHelper helper, Fixture fixture, Layout layout,
                                              Block expectedTarget) {
        ServerLevel level = helper.getLevel();
        check(helper, level.getBlockState(layout.target()).is(expectedTarget),
                "前提：目标格 " + layout.target() + " 应为 " + expectedTarget
                        + "，实际 " + level.getBlockState(layout.target()));

        double reach = reach(fixture);
        Vector3d eye = toVector(fixture.player().getEyePosition());
        CrossPortalRay.Hit hit = premiseAim(helper, fixture, reach);
        // 出口点必须满足刚体映射的三个不变式（这里用"眼睛坐标"表述，不写死任何格数）：
        //   x 不变 —— A 与 B 的矩形横向重合，且 (W-u) 与 -X 轴恰好抵消；
        //   y 抬 PAIR_GAP —— v 不变，B 的原点只比 A 高一个间距；
        //   z 落在 B 门面上 —— 出口点必须在门面上，否则后面的出口射线整段就偏了。
        check(helper, near(hit.exitPoint().x, eye.x)
                        && near(hit.exitPoint().y, eye.y + PAIR_GAP)
                        && near(hit.exitPoint().z, layout.bOrigin().z),
                "前提：出口点应为 (" + eye.x + ", " + (eye.y + PAIR_GAP) + ", " + layout.bOrigin().z
                        + ")，实际 " + hit.exitPoint() + "（映射或门对朝向变了？）");

        CrossPortalReach.Budget budget = CrossPortalReach.evaluate(
                toVector(fixture.player().getEyePosition()), hit.entryPoint(), hit.exitPoint(),
                toVector(Vec3.atCenterOf(layout.target())), reach);
        check(helper, budget.ok(), "前提：触及预算不成立 " + describe(budget)
                + "（两段都必须 <= 上限，且两段之和 <= 上限）");

        BlockHitResult clip = clipExit(level, fixture.player(), hit);
        check(helper, clip.getType() == HitResult.Type.BLOCK && clip.getBlockPos().equals(layout.target()),
                "前提：出口射线没有命中目标格 " + layout.target() + "，实际 " + clip.getType()
                        + " @ " + clip.getBlockPos());
        check(helper, clip.getDirection() == Direction.SOUTH,
                "前提：出口射线的命中面应为 SOUTH(+Z)，实际 " + clip.getDirection());
        return hit;
    }

    /** 用与服务端相同的 maxReach 求一次穿门命中，拿不到就直接失败（说明夹具的瞄准不成立）。 */
    private static CrossPortalRay.Hit premiseAim(GameTestHelper helper, Fixture fixture, double maxReach) {
        Vector3d eye = toVector(fixture.player().getEyePosition());
        Vector3d look = toVector(fixture.player().getLookAngle());
        Optional<CrossPortalRay.Hit> maybe = CrossPortalRay.find(fixture.link(), true,
                fixture.source(), fixture.destination(), eye, look, maxReach);
        check(helper, maybe.isPresent(),
                "前提：视线没有穿过 A 门洞（eye=" + describe(eye) + " look=" + describe(look)
                        + " maxReach=" + maxReach + "）");
        return maybe.get();
    }

    /** 出口侧的原版方块射线：与服务端 {@code targetsPos} 完全同一段代码。 */
    private static BlockHitResult clipExit(ServerLevel level, ServerPlayer player, CrossPortalRay.Hit hit) {
        Vec3 from = toVec(hit.exitPoint());
        Vec3 to = from.add(toVec(hit.exitDirection()).scale(Math.max(0.0, hit.remainingReach())));
        return level.clip(new ClipContext(from, to, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
    }

    /** 服务端实际使用的触及上限（同一把尺子：玩家属性经 {@link CrossPortalReach#clampLimit} 夹取）。 */
    private static double reach(Fixture fixture) {
        return CrossPortalReach.clampLimit(fixture.player().blockInteractionRange());
    }

    private static CrossPortalInteractPayload interact(Fixture fixture, Layout layout, Direction face,
                                                       boolean place) {
        return interact(fixture, fixture.link().id(), layout, face, place);
    }

    /**
     * 构造一次隔门右键 payload。
     *
     * <p>{@code pos} 取"射线命中的那一格"（= 目标格），{@code face} 取命中面；
     * {@code hitX/Y/Z} 是命中点在方块内的相对坐标（矮草的外形盒在 z 方向止于 14/16，
     * y 由出口点高度 12.62 得 0.62）。服务端只用命中点决定朝向，坐标与面才是判据。
     */
    private static CrossPortalInteractPayload interact(Fixture fixture, UUID portalId, Layout layout,
                                                       Direction face, boolean place) {
        return new CrossPortalInteractPayload(portalId, true, layout.target(), face,
                0.5F, 0.62F, 0.875F, false, place);
    }

    private static CrossPortalDigPayload dig(Fixture fixture, Layout layout, DigPhase phase, int sequence) {
        return new CrossPortalDigPayload(fixture.link().id(), true, layout.target(), Direction.SOUTH,
                phase, sequence);
    }

    /** 清掉两张按玩家存的静态表：任何一张留着都会污染同一 batch 的后续用例（门表由 close 负责）。 */
    private static void resetServices() {
        CrossPortalDiggingService.reset();
        CrossPortalContainerSession.reset();
    }

    /**
     * 延时回调的"失败也清场"包装。
     *
     * <p>GameTest 的延时序列在某一步抛异常后不会继续，挂在最后一步的清场回调就永远不执行；
     * 这里把清场提前到异常路径上，保证失败用例不会把门或会话留给下一个用例。
     */
    private static Runnable guarded(Fixture fixture, Runnable body) {
        return () -> {
            try {
                body.run();
            } catch (RuntimeException | Error failure) {
                try {
                    resetServices();
                } finally {
                    fixture.close();
                }
                throw failure;
            }
        };
    }

    /**
     * 失败诊断串。
     *
     * <p>没有它时"没放上/没挖掉"与"压根没进到服务端校验"在日志里长得一样。这里把服务端校验的
     * 每一环都打出来：门还在不在、视线有没有穿过门洞、两段距离与预算、出口射线的命中格与命中面、
     * 玩家姿态与交互距离。
     *
     * <p>{@code CrossPortalPick.lastReason()} 也一并带上，但要注意它是<b>客户端</b>准星拾取的诊断：
     * GameTest 跑在专用服务端上，客户端 tick 从不发生，所以它恒为 {@code not-ticked}。
     * 写在这里是为了让这一点在失败日志里一眼可见（用反射读，避免主源集里的 GameTest
     * 直接链接客户端类）。
     */
    private static String diagnose(GameTestHelper helper, Fixture fixture, Layout layout) {
        StringBuilder message = new StringBuilder();
        ServerLevel level = helper.getLevel();
        message.append("link=").append(fixture.link().id())
                .append(" alive=").append(AeroPortals.links().get(fixture.link().id()).isPresent())
                .append("；target=").append(layout.target())
                .append(" state=").append(level.getBlockState(layout.target()))
                .append("；support=").append(level.getBlockState(layout.support()))
                .append("；eye=").append(describe(toVector(fixture.player().getEyePosition())))
                .append(" look=").append(describe(toVector(fixture.player().getLookAngle())))
                .append(" reach=").append(reach(fixture))
                .append(" gameMode=").append(fixture.player().gameMode.getGameModeForPlayer());

        Vector3d eye = toVector(fixture.player().getEyePosition());
        Vector3d look = toVector(fixture.player().getLookAngle());
        Optional<CrossPortalRay.Hit> maybe = CrossPortalRay.find(fixture.link(), true,
                fixture.source(), fixture.destination(), eye, look, Math.max(64.0, reach(fixture)));
        if (maybe.isEmpty()) {
            message.append("；穿门求交=未命中门洞");
        } else {
            CrossPortalRay.Hit hit = maybe.get();
            message.append("；entry=").append(describe(hit.entryPoint()))
                    .append(" exit=").append(describe(hit.exitPoint()))
                    .append(" dir=").append(describe(hit.exitDirection()))
                    .append(" entryDistance=").append(hit.entryDistance())
                    .append(" budget=").append(describe(CrossPortalReach.evaluate(eye, hit.entryPoint(),
                            hit.exitPoint(), toVector(Vec3.atCenterOf(layout.target())), reach(fixture))));
            BlockHitResult clip = clipExit(level, fixture.player(), hit);
            message.append("；出口射线=").append(clip.getType()).append(" @ ").append(clip.getBlockPos())
                    .append(" face=").append(clip.getDirection());
        }
        message.append("；clientPick=").append(clientPickReason());
        return message.toString();
    }

    /**
     * 反射读客户端准星拾取的诊断原因。
     *
     * <p>用反射而不是直接 import：GameTest 在专用服务端上跑，链接一个只在客户端才有意义的类
     * 会让"服务端测试"依赖客户端类加载。读不到就返回 unavailable，绝不因为诊断而失败。
     */
    private static String clientPickReason() {
        try {
            Class<?> type = Class.forName("com.aeroportal.client.CrossPortalPick");
            return String.valueOf(type.getMethod("lastReason").invoke(null));
        } catch (Throwable unavailable) {
            return "unavailable(" + unavailable.getClass().getSimpleName() + ")";
        }
    }

    private static String describe(CrossPortalReach.Budget budget) {
        return "(entry=" + budget.entryDistance() + ", exit=" + budget.exitDistance()
                + ", limit=" + budget.limit() + ", ok=" + budget.ok() + ")";
    }

    private static String describe(Vector3d vector) {
        return String.format("(%.3f,%.3f,%.3f)", vector.x, vector.y, vector.z);
    }

    private static boolean near(double actual, double expected) {
        return near(actual, expected, EPS);
    }

    /** 带容差的近似比较：几何量按 EPS，涉及 float 姿态（pitch/yaw 是 float）的量放宽到 0.01。 */
    private static boolean near(double actual, double expected, double tolerance) {
        return Math.abs(actual - expected) <= tolerance;
    }

    private static Vector3d toVector(Vec3 vec) {
        return new Vector3d(vec.x, vec.y, vec.z);
    }

    private static Vec3 toVec(Vector3d vec) {
        return new Vec3(vec.x, vec.y, vec.z);
    }

    /**
     * 只记录出站包的连接：服务端会往这个"客户端"发位置包/方块更新包，
     * 全部吞掉即可（本测试不校验下行流量，只要求发送路径不抛异常）。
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
