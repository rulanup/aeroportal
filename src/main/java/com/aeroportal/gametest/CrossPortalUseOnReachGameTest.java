package com.aeroportal.gametest;

import com.aeroportal.AeroPortals;
import com.aeroportal.net.CrossPortalInteractPayload;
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
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BaseFireBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.network.registration.NetworkRegistry;
import org.joml.Vector3d;

/**
 * 隔门交互的<b>防作弊闸</b>：超距、错面、错维度这三类伪造包必须一律被服务端拒绝，且一格世界都不能变。
 *
 * <h2>被验证的拒绝点</h2>
 * <p>{@code CrossPortalInteractionService#resolve} 是一条按顺序短路的校验链，本类四条用例分别钉住其中三条
 * （「已拆门」那一档由 {@code CrossPortalInteractionGameTest#rejectsRemovedPortal} 覆盖）：
 * <ol>
 *   <li>{@code CrossPortalRay.find} 的 {@code maxReach} 截断 —— 眼睛够不着门面时连命中都拿不到
 *       （{@link #flintBeyondReachRejected}、{@link #bucketBeyondReachRejected}）；</li>
 *   <li>{@code CrossPortalReach.evaluate} 的双段预算 —— 与上一条同一把尺子，本类在前提里把两者一起自证；</li>
 *   <li>{@code targetsPos} 的<b>命中面</b>校验 —— 坐标对了但面不对时，只有「{@code useWithoutItem}
 *       完全不读命中面」的门/活板门/栅栏门才享受宽容（{@link #flintWrongFaceRejected} 刻意用下界岩，
 *       钉住本轮<b>不</b>放宽的那一档）；</li>
 *   <li>{@code wrong-side}（玩家所在维度 ≠ {@code fromSideA} 声明的那一侧）—— 这条闸排在几何之前，
 *       所以拒绝不依赖任何射线数学（{@link #wrongSourceDimensionRejected}）。</li>
 * </ol>
 *
 * <h2>为什么必须是 GameTest</h2>
 * <p>四条闸的判据全部落在真实服务端状态上：{@code player.getEyePosition()} / {@code getLookAngle()} /
 * {@code blockInteractionRange()} 决定 reach，{@code ServerLevel#clip} 决定出口侧命中格与命中面，
 * 而「有没有火 / 水有没有被舀走 / 耐久掉没掉」只能读真实世界与真实物品栈。
 * 纯 JUnit 只能测几何纯函数（那部分已有单测），测不出「这一次右键到底改了哪一格」。
 * 夹具因此照 {@code CrossPortalInteractionGameTest} 逐行搭：真实 {@code ServerPlayer} +
 * {@code EmbeddedChannel} + {@code NetworkRegistry.configureMockConnection} + 真实
 * {@code ServerGamePacketListenerImpl}，只替换网络传输，不伪造玩家身份。
 *
 * <h2>几何：一对 180° 正面相对、沿 Y 拉开 10 格的门（与交互/幂等类完全同构）</h2>
 * <p>沿 <b>Y</b> 拉开而不是横向：{@code GameTestServer} 把结构摆在 {@code ±14999992} 量级的随机坐标上，
 * 只有结构包围盒相交的区块被强制加载；横向拉 10 格会把门面与目标格送出 5x5 足迹
 * （相邻结构的屏障环正好落在 x+9 / z+10，且足迹外区块未加载 ⇒ 冷世界里同步生成极远区块）。
 * Y 不参与区块键，所以竖直通道既已加载又无遮挡。
 * <pre>
 *   A: origin=base=(bx,by,bz)  axisW=+X axisH=+Y  W=2 H=3  normal=+Z
 *   玩家: 脚 (bx+1.5, by, bz+2)，yaw=180（视线 -Z），眼 (bx+1.5, by+1.62, bz+2)
 *   进入点 = (bx+1.5, by+1.62, bz)，进入距离 2.0 格
 *   B: origin=(bx+2, by+10, bz+2)  axisW=-X  normal=-Z
 *   出口点 = (bx+1.5, by+11.62, bz+2)，出口方向仍为 -Z
 *   目标格 = base+(1,11,0)，出口段距离 ≈ 1.505，两段合计 ≈ 3.505 ≤ 4.5
 *   落火格 = 目标格.relative(SOUTH) = base+(1,11,1)（打火石把火放到被点格的命中面外侧）
 * </pre>
 *
 * <h2>「被 reach 拒」与「被 targetsPos 拒」怎么分离</h2>
 * <p>两条闸在 {@code resolve} 里的<b>先后顺序</b>是预算在前、{@code targetsPos} 在后，所以归因靠两件事：
 * <ul>
 *   <li>超距两条用例把玩家抬高 {@link #BEYOND_REACH_LIFT} 格：前提里自证
 *       「reach 放宽到 64 时瞄准合法」+「服务端那把尺子下 {@code find} 直接空」+「预算判否且进入段超限」，
 *       于是被拒时 {@code targetsPos} <b>根本没被求值</b>（射线都拿不到，谈不上命中面）；</li>
 *   <li>错面那条用例<b>保持几何合法</b>：前提里自证 {@code find} 有命中、预算 ok、出口侧原版射线正好命中
 *       上报格且命中面是 SOUTH —— 唯一不成立的就是 payload 上报的面，所以拒绝只可能来自 {@code targetsPos}。</li>
 * </ul>
 *
 * <h2>{@code handle} 返回 {@code void}，那「acted=false」怎么断言</h2>
 * <p>{@code CrossPortalInteractionService#handle} 是 {@code void}，{@code execute} 里的 {@code acted}
 * 是局部变量、没有对外出口。所以这里断言的是它的<b>可观测后果</b>：
 * <ol>
 *   <li>世界没变（没有火 / 水源还在）；</li>
 *   <li>物品栈没变（打火石耐久不掉、手里的桶没变成水桶）—— 这两件都只会在<b>真的执行成功</b>时才发生
 *       （{@code FlintAndSteelItem#useOn} 的 {@code hurtAndBreak} 在放置成功的分支里；
 *       {@code CrossPortalBucketSupport#scoop} 的 {@code setItemInHand} 在 {@code pickupBlock}
 *       返回非空之后）。</li>
 * </ol>
 * <p>刻意<b>不</b>用「挥手包（{@code ClientboundAnimatePacket}）有没有发」当判据：{@code swing(hand, true)}
 * 走的是 {@code ChunkMap#broadcastAndSend}，它依赖假玩家在 chunk map 里的追踪关系，在 GameTest 里
 * 是否可达没有保证 —— 拿它做断言会变成一条永远绿的假断言。
 *
 * <h2>为什么每条用例一个 batch</h2>
 * <p>全局门表、{@code CrossPortalDiggingService.SESSIONS}、{@code CrossPortalContainerSession} 都是
 * 进程级静态状态，而同一 batch 的 GameTest 是并行 tick 的。四条用例分别是 {@code reach1}..{@code reach4}，
 * 串行执行，断言可复现。
 *
 * <h2>清场纪律</h2>
 * <p>每个用例的 {@code finally} 都做全套：改过的四格清回空气（目标格、落火格、落火格下方的支撑格、
 * 目标格背后那格）+ {@code CrossPortalDiggingService.reset()} +
 * {@code CrossPortalContainerSession.reset()} + {@code links.removePair(pairId)}。
 * {@link #wrongSourceDimensionRejected} 额外建的那对跨维度门也由自己的 {@code finally} 拆掉。
 *
 * <h2>模板</h2>
 * <p>{@code @GameTest(template = "portal_platform")} 由 NeoForge 按<b>类名小写</b>加前缀，解析成
 * {@code aeroportal:crossportaluseonreachgametest.portal_platform}，因此资源目录里必须有同名 nbt
 * （{@code data/aeroportal/structure/crossportaluseonreachgametest.portal_platform.nbt}）。
 * 少了它会直接 {@code IllegalStateException: Missing test structure} 让整个 GameTestServer 崩掉。
 */
@GameTestHolder("aeroportal")
public class CrossPortalUseOnReachGameTest {

    /** A 侧宽度轴（+X）。 */
    private static final Vector3d AXIS_W = new Vector3d(1, 0, 0);

    /**
     * B 侧宽度轴（-X）。
     *
     * <p>取 -X 才让 B 的法向成为 {@code axisW x axisH = -Z}：A 的进入侧朝 +Z、B 的进入侧朝 -Z，
     * 两扇门正面相对。宽度轴同时决定映射后的横向位置：{@code (u,v,d) -> (W-u,v,-d)} 在这里
     * 恰好是「沿 +Z 平移 10 格」，进入点与出口点同 x 同 y，只有 z 变了 —— 于是每条位置断言都只有唯一解。
     */
    private static final Vector3d AXIS_W_FLIPPED = new Vector3d(-1, 0, 0);

    /** 两侧共用的高度轴（+Y）。 */
    private static final Vector3d AXIS_H = new Vector3d(0, 1, 0);

    private static final double WIDTH = 2.0;
    private static final double HEIGHT = 3.0;

    /** 门对间距（格），沿 Y。理由见类注释：横向拉开会把门面送出已加载的结构足迹。 */
    private static final int PAIR_GAP = 10;

    /** 玩家脚位到 A 门面的水平距离（格）：进入 2.0 + 出口 ≈ 1.5 = 3.5，留在 4.5 的交互距离预算内。 */
    private static final double PLAYER_STANDOFF = 2.0;

    /** 目标格相对锚点 {@code base}（平台上表面上方一格）的偏移：门对另一端的门面后 2 格、沿射线 1 格。 */
    private static final int TARGET_DX = 1;
    private static final int TARGET_DY = PAIR_GAP + 1;
    private static final int TARGET_DZ = 0;

    /** 出口射线的命中面：恒为 SOUTH(+Z)。{@code targetsPos} 会连同朝向一起校验。 */
    private static final Direction HIT_FACE = Direction.SOUTH;

    /**
     * 错面用例里 payload 故意上报的面。
     *
     * <p>取 UP 而不是 NORTH：UP 与真实命中面垂直，若面校验被绕过，打火石会把火放到
     * {@code 目标格.above()}（下界岩是坚实面，火在那一格照样能存活），于是负断言有唯一解；
     * 而 NORTH 的落点在目标格背后，那里的空气没有支撑、火会被判掉，负断言就失去判别力。
     */
    private static final Direction WRONG_FACE = Direction.UP;

    /**
     * payload 里的命中点（方块内部相对坐标）。
     *
     * <p>出口点高度恒为 {@code target.y + 0.62}，命中面是 +Z 那一面，所以 z 取 1.0（真正的命中位置）。
     * 服务端只用命中点决定朝向与放置细节，坐标与面才是判据，但取值必须落在方块内部/表面上。
     */
    private static final float HIT_X = 0.5F;
    private static final float HIT_Y = 0.62F;
    private static final float HIT_Z = 1.0F;

    /**
     * 「超距」用例里玩家被抬高的格数。
     *
     * <p>抬到门上方 20 格后进入距离变成 {@code sqrt(20^2 + 2^2) ≈ 20.1}，远超原版交互距离 4.5。
     * 用「抬高玩家」而不是「把目标挪远」：出口段的长度由门面到目标的距离决定，而目标格必须留在结构
     * 5x5 足迹里（否则就是类注释里那条冷世界区块生成的死法），于是唯一能安全拉长一段距离的方向
     * 就是竖直方向。
     */
    private static final int BEYOND_REACH_LIFT = 20;

    /**
     * 下界侧门 B 的坐标（{@link #wrongSourceDimensionRejected} 专用）。
     *
     * <p>这组数字<b>只作为维度声明的载体</b>，永远不被解析成几何、也不触碰区块：用例被拒在
     * {@code wrong-side} 那道闸上，而它排在「目标维度解析 → 区块加载 → 门几何解析」之前。
     * 因此这里可以放心写远原点坐标，不会触发任何区块生成。
     */
    private static final int NETHER_X = 0;
    private static final int NETHER_Y = 64;
    private static final int NETHER_Z = 0;

    /** 几何量的比较容差（格）。 */
    private static final double EPS = 1.0e-6;

    // ------------------------------------------------------------------
    // 用例
    // ------------------------------------------------------------------

    /**
     * 超距打火石必须被拒：把玩家抬到门上方 {@link #BEYOND_REACH_LIFT} 格，持打火石对出口侧的下界岩
     * 发 {@code place=false}，落火格不许出现火。
     *
     * <h2>为什么这条不会被测成空断言</h2>
     * <p>四步证据链，缺一条就会留下假绿的口子：
     * <ol>
     *   <li>先在<b>合法站位</b>自证整条几何成立（射线穿洞、预算 ok、出口侧原版射线正好命中下界岩的 +Z 面）；</li>
     *   <li>抬高后仍自证「瞄准是合法的」（reach 放宽到 64 时必须命中门洞）—— 否则「没点着」可能只是
     *       夹具压根没对准门；</li>
     *   <li>自证服务端那把尺子下 {@code find} 直接拿不到命中、预算判否且超限发生在<b>进入段</b>，
     *       于是这次拒绝确实由 reach 造成，{@code targetsPos} 根本没被求值；</li>
     *   <li>最后加一组<b>对照</b>：同一份 payload、同一目标，把玩家放回合法距离必须点着
     *       （且打火石掉 1 点耐久）。没有这一步，「没火」可能只是因为 payload 或落火格本身不成立。</li>
     * </ol>
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "reach1")
    public static void flintBeyondReachRejected(GameTestHelper helper) {
        Layout layout = layout(helper);
        Fixture fixture = null;
        try {
            fixture = fixture(helper, layout, Blocks.NETHERRACK, new ItemStack(Items.FLINT_AND_STEEL));
            ServerLevel level = helper.getLevel();
            ServerPlayer player = fixture.player();
            int damageBefore = player.getMainHandItem().getDamageValue();

            // (1) 合法站位下的几何自证。
            assertAimPremise(helper, fixture, layout, HIT_FACE, Blocks.NETHERRACK);
            check(helper, level.getBlockState(layout.fireCell()).isAir(),
                    "前提：落火格 " + layout.fireCell() + " 必须是空气，实际 "
                            + level.getBlockState(layout.fireCell()));

            // (2) 抬高玩家，并把 pitch 精确解成「仍然对准门洞里的同一个进入点」：
            //     视线方向 = (0, -20, -2) 归一化 ⇒ pitch = atan2(20, 2)，yaw 保持 180。
            liftBeyondReach(fixture, layout);
            CrossPortalRay.Hit far = premiseAim(helper, fixture, 64.0);
            double expectedEntry = Math.hypot(BEYOND_REACH_LIFT, PLAYER_STANDOFF);
            // 容差 0.01 格：pitch 是 float（setXRot），反解出来的方向与理想值差 ~1e-7，
            // 乘以 20 格的射线长度后落在 1e-5 量级，用 EPS 会误判成夹具坏了。
            check(helper, near(far.entryDistance(), expectedEntry, 0.01),
                    "前提：抬高后进入距离应为 " + expectedEntry + " 格，实际 " + far.entryDistance()
                            + "（pitch=" + player.getXRot() + "）");

            // (3) 服务端那把尺子下必须判否，且超限发生在进入段。
            double limit = reach(fixture);
            check(helper, findHit(fixture, limit).isEmpty(),
                    "前提：超距状态下仍能拿到门面命中，求交与预算不一致（reach=" + limit + "）");
            CrossPortalReach.Budget budget = reachBudget(fixture, far, layout);
            check(helper, !budget.ok(),
                    "前提：进入距离 " + budget.entryDistance() + " 仍在预算 " + budget.limit()
                            + " 内，本条用例无法验证超距拒绝");
            check(helper, budget.entryDistance() > budget.limit(),
                    "前提：拒绝理由必须是进入段够不着（entry=" + budget.entryDistance()
                            + " limit=" + budget.limit() + "），否则归因不到 reach");

            // 被验证的一步：超距发 place=false。
            CrossPortalInteractionService.handle(player, interact(fixture, layout, HIT_FACE));

            check(helper, level.getBlockState(layout.fireCell()).isAir(),
                    "超距点火被放行了：落火格 " + layout.fireCell() + " 出现了 "
                            + level.getBlockState(layout.fireCell()) + "；" + diagnose(helper, fixture, layout));
            check(helper, level.getBlockState(layout.target()).is(Blocks.NETHERRACK),
                    "超距交互改动了被点的方块：" + describe(level, layout.target()) + "；"
                            + diagnose(helper, fixture, layout));
            String fire = fireInBox(level, layout.target());
            check(helper, fire == null,
                    "超距交互在目标区留下了火：" + fire + "；" + diagnose(helper, fixture, layout));
            // acted=false 的可观测等价物：成功路径上的 hurtAndBreak 没有发生。
            check(helper, player.getMainHandItem().getDamageValue() == damageBefore,
                    "超距包居然走到了执行阶段：打火石耐久从 " + damageBefore + " 变成 "
                            + player.getMainHandItem().getDamageValue() + "；"
                            + diagnose(helper, fixture, layout));
            check(helper, player.getMainHandItem().is(Items.FLINT_AND_STEEL),
                    "手里的物品被换掉了：" + player.getMainHandItem());

            // (4) 对照：同一份 payload、同一目标，把玩家放回合法距离后必须点着。
            backToLegalStandoff(fixture, layout);
            CrossPortalInteractionService.handle(player, interact(fixture, layout, HIT_FACE));
            check(helper, level.getBlockState(layout.fireCell()).is(Blocks.FIRE),
                    "对照失败：合法距离下同一份 payload 也没点着，落火格 " + describe(level, layout.fireCell())
                            + "；" + diagnose(helper, fixture, layout));
            check(helper, player.getMainHandItem().getDamageValue() == damageBefore + 1,
                    "对照：点火成功必须掉 1 点耐久（FlintAndSteelItem#useOn 的 hurtAndBreak），实际从 "
                            + damageBefore + " 变成 " + player.getMainHandItem().getDamageValue());
            helper.succeed();
        } finally {
            cleanup(helper, fixture, layout);
        }
    }

    /**
     * 错面必须被拒：几何完全合法，只把 payload 上报的面改成与实际命中面不同的 {@link #WRONG_FACE}，
     * 目标格是<b>下界岩</b>（不是门/活板门/栅栏门），落火格不许出现火。
     *
     * <h2>这条钉住的是「本轮刻意不放宽」的那一档</h2>
     * <p>{@code targetsPos} 在面不一致时会再查一次方块类型：只有 {@code DoorBlock} / {@code TrapDoorBlock} /
     * {@code FenceGateBlock} 被宽容（它们的 {@code useWithoutItem} 完全不读命中面）。楼梯、箱子、活塞、
     * 拉杆、告示牌、火把，以及本用例的下界岩（打火石读的正是命中面）必须严格匹配 —— 否则等于把
     * 「过门后朝向/落点错」的裁决权交回客户端。
     *
     * <h2>为什么「被 targetsPos 拒」可以被单独归因</h2>
     * <p>前提里把其它每一道闸都自证成立：{@code find} 有命中（射线穿洞）、预算 ok（所以不是 reach 那条）、
     * 出口侧原版射线<b>正好命中上报格且命中面是 SOUTH</b>（所以坐标与几何都对）。唯一不成立的就是
     * payload 上报的面 —— 而 {@code resolve} 里排在 {@code targetsPos} 之后的只有执行阶段。
     * 再加一组对照：同一玩家、同一 pos，只把面改回真实的 SOUTH，必须点着。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "reach2")
    public static void flintWrongFaceRejected(GameTestHelper helper) {
        Layout layout = layout(helper);
        Fixture fixture = null;
        try {
            fixture = fixture(helper, layout, Blocks.NETHERRACK, new ItemStack(Items.FLINT_AND_STEEL));
            ServerLevel level = helper.getLevel();
            ServerPlayer player = fixture.player();
            int damageBefore = player.getMainHandItem().getDamageValue();

            // 前提 1：几何成立、真实命中面就是 HIT_FACE（顺带把预算与出口侧射线一起自证）。
            CrossPortalRay.Hit hit = assertAimPremise(helper, fixture, layout, HIT_FACE, Blocks.NETHERRACK);
            check(helper, HIT_FACE != WRONG_FACE,
                    "夹具前提：上报的错误面必须与真实命中面不同（" + HIT_FACE + " vs " + WRONG_FACE + "）");
            check(helper, hit.remainingReach() > 1.0,
                    "前提：出口段剩余触及额度 " + hit.remainingReach() + " 不足 1 格，出口射线打不到落火格");
            // 前提 2：目标方块必须落在「面宽容」名单之外，否则这条用例测的就不是本轮不放宽的那一档。
            BlockState targetState = level.getBlockState(layout.target());
            check(helper, !(targetState.getBlock() instanceof DoorBlock)
                            && !(targetState.getBlock() instanceof TrapDoorBlock)
                            && !(targetState.getBlock() instanceof FenceGateBlock),
                    "前提：目标方块 " + targetState + " 必须不是门/活板门/栅栏门 —— "
                            + "targetsPos 的面宽容只给这三类，用它们会让本用例失去判别力");
            // 前提 3：错误面的落点必须能存火（否则「没有火」可能只是落点本来就点不着）。
            check(helper, level.getBlockState(layout.target().relative(WRONG_FACE)).isAir(),
                    "前提：错误面的落点 " + layout.target().relative(WRONG_FACE) + " 必须是空气，实际 "
                            + level.getBlockState(layout.target().relative(WRONG_FACE)));

            // 被验证的一步：坐标对、面不对。
            CrossPortalInteractionService.handle(player, interact(fixture, layout, WRONG_FACE));

            String fire = fireInBox(level, layout.target());
            check(helper, fire == null,
                    "上报面与实际命中面不符时仍然点着了火：" + fire + "（上报 " + WRONG_FACE
                            + "，真实 " + HIT_FACE + "）——targetsPos 的面校验失效；"
                            + diagnose(helper, fixture, layout));
            check(helper, level.getBlockState(layout.fireCell()).isAir(),
                    "落火格 " + layout.fireCell() + " 出现了 " + level.getBlockState(layout.fireCell())
                            + "；" + diagnose(helper, fixture, layout));
            check(helper, level.getBlockState(layout.target()).is(Blocks.NETHERRACK),
                    "错面包改动了被点的方块：" + describe(level, layout.target()) + "；"
                            + diagnose(helper, fixture, layout));
            check(helper, player.getMainHandItem().getDamageValue() == damageBefore,
                    "错面包居然走到了执行阶段：打火石耐久从 " + damageBefore + " 变成 "
                            + player.getMainHandItem().getDamageValue() + "；"
                            + diagnose(helper, fixture, layout));

            // 对照：同一玩家、同一 pos、同一几何，只把面改回真实值 → 必须点着。
            CrossPortalInteractionService.handle(player, interact(fixture, layout, HIT_FACE));
            check(helper, level.getBlockState(layout.fireCell()).is(Blocks.FIRE),
                    "对照失败（夹具/前提问题，不是面校验）：同一份 payload 只把面改回 " + HIT_FACE
                            + " 也没点着，落火格 " + describe(level, layout.fireCell()) + "；"
                            + diagnose(helper, fixture, layout));
            helper.succeed();
        } finally {
            cleanup(helper, fixture, layout);
        }
    }

    /**
     * 超距舀水必须被拒：目标格是<b>水源</b>，持空桶、玩家抬到门上方 {@link #BEYOND_REACH_LIFT} 格，
     * 发 {@code place=false}，水源不许被舀走、手里的空桶不许变成水桶。
     *
     * <h2>为什么单独一条而不是「超距那条通了就够」</h2>
     * <p>桶走的是完全不同的执行分支：{@code BucketItem} 在 1.21.1 没有 {@code useOn}，
     * 交互链路由 {@code CrossPortalBucketSupport#tryUse} 在<b>目标维度</b>重算一次
     * {@code SOURCE_ONLY} 射线再重放语义。也就是说「超距被拒」这件事必须在<b>进入执行之前</b>发生，
     * 否则水会被真的舀走；只测打火石证明不了这条路径也被同一道闸挡住。
     *
     * <h2>前提里为什么要先把 SOURCE_ONLY 那一遍也自证掉</h2>
     * <p>{@code targetsPos} 对液体格是「NONE 打空 + 追加 SOURCE_ONLY 命中」才放行，
     * 而 {@code tryUse} 自己那一遍也用 SOURCE_ONLY。所以合法站位下必须自证：
     * NONE 那一遍<b>不</b>命中目标格、SOURCE_ONLY 那一遍<b>命中</b>目标格且命中面是 SOUTH。
     * 少了它，「对照失败」与「服务端拒绝」在日志里长得一样。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "reach3")
    public static void bucketBeyondReachRejected(GameTestHelper helper) {
        Layout layout = layout(helper);
        Fixture fixture = null;
        try {
            fixture = fixture(helper, layout, Blocks.WATER, new ItemStack(Items.BUCKET));
            ServerLevel level = helper.getLevel();
            ServerPlayer player = fixture.player();

            BlockState before = level.getBlockState(layout.target());
            check(helper, before.is(Blocks.WATER) && before.getFluidState().isSource(),
                    "前提：目标格 " + layout.target() + " 必须是水源（LEVEL=0），实际 " + before);
            check(helper, player.getMainHandItem().is(Items.BUCKET),
                    "前提：主手必须是空桶，实际 " + player.getMainHandItem());

            // (1) 合法站位下把整条链自证一遍（含 targetsPos 的两遍 clip）。
            assertFluidAimPremise(helper, fixture, layout);

            // (2) 抬高到超距，并自证「瞄准仍合法、但服务端那把尺子判否」。
            liftBeyondReach(fixture, layout);
            CrossPortalRay.Hit far = premiseAim(helper, fixture, 64.0);
            double expectedEntry = Math.hypot(BEYOND_REACH_LIFT, PLAYER_STANDOFF);
            check(helper, near(far.entryDistance(), expectedEntry, 0.01),
                    "前提：抬高后进入距离应为 " + expectedEntry + " 格，实际 " + far.entryDistance()
                            + "（pitch=" + player.getXRot() + "）");
            double limit = reach(fixture);
            check(helper, findHit(fixture, limit).isEmpty(),
                    "前提：超距状态下仍能拿到门面命中，求交与预算不一致（reach=" + limit + "）");
            CrossPortalReach.Budget budget = reachBudget(fixture, far, layout);
            check(helper, !budget.ok() && budget.entryDistance() > budget.limit(),
                    "前提：这个站位必须在触及预算之外，且超限发生在进入段（entry="
                            + budget.entryDistance() + " limit=" + budget.limit() + " ok=" + budget.ok() + "）");

            // 被验证的一步。
            CrossPortalInteractionService.handle(player, interact(fixture, layout, HIT_FACE));

            BlockState after = level.getBlockState(layout.target());
            check(helper, after.is(Blocks.WATER) && after.getFluidState().isSource(),
                    "超距舀水被放行了：水源 " + describe(level, layout.target()) + " 被改成了 " + after
                            + "；" + diagnose(helper, fixture, layout));
            check(helper, player.getMainHandItem().is(Items.BUCKET),
                    "超距舀水被放行了：手里的空桶变成了 " + player.getMainHandItem() + "；"
                            + diagnose(helper, fixture, layout));

            // 对照：同一份 payload，把玩家放回合法距离 → 水必须被舀走、手里变成水桶。
            backToLegalStandoff(fixture, layout);
            CrossPortalInteractionService.handle(player, interact(fixture, layout, HIT_FACE));
            check(helper, level.getBlockState(layout.target()).isAir(),
                    "对照失败：合法距离下同一份 payload 也没舀到水，目标格 "
                            + describe(level, layout.target()) + "（期望空气）；"
                            + diagnose(helper, fixture, layout));
            check(helper, player.getMainHandItem().is(Items.WATER_BUCKET),
                    "对照：舀到水之后主手必须变成水桶 minecraft:water_bucket，实际 "
                            + player.getMainHandItem() + "；" + diagnose(helper, fixture, layout));
            helper.succeed();
        } finally {
            cleanup(helper, fixture, layout);
        }
    }

    /**
     * 源维度不符必须被拒：门对是<b>跨维度</b>的（A 在主世界结构内、B 声明在下界），玩家站在<b>主世界</b>
     * 却用 {@code fromSideA=false}（声称自己在下界那一侧）发包，落火格不许出现火。
     *
     * <h2>为什么这条拒绝可以被单独归因</h2>
     * <p>{@code resolve} 的校验顺序是「门记录 → 维度非空 → <b>玩家所在维度 == 声明的那一侧</b> →
     * 目标维度解析 → 区块加载 → 门几何 → 穿门射线 → 触及预算 → 出口侧射线」。本用例的
     * {@code srcDim} 取的是 {@code link.dimB()}（下界），而玩家在主世界，所以拒绝发生在<b>第四道闸</b>，
     * 排在所有几何/区块动作之前 —— 前提里断言 {@code dimB} 非空且等于下界、{@code dimA} 等于玩家维度，
     * 于是「被拒」不可能是别的闸造成的，也不可能靠碰巧的射线失败来解释。
     *
     * <h2>为什么对照用另一对门</h2>
     * <p>同一份 payload 只要把 {@code fromSideA} 翻转成 {@code true}，目标就会变成下界的
     * {@code (0,64,0)} 一带 —— 那需要真的加载/生成下界区块（冷世界里正是「本机绿、CI 卡十几分钟」的来源），
     * 而本用例要证明的只是「这份 pos/face/物品在合法一侧确实会点着火」。所以对照改用<b>另一对同维度门</b>，
     * 它的 A 侧几何与本用例完全相同：同一玩家、同一位置、同一 pos/face/物品，只换门 id 并声明
     * {@code fromSideA=true} —— 必须点着。两条合起来说明拒绝只来自维度声明。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "reach4")
    public static void wrongSourceDimensionRejected(GameTestHelper helper) {
        Layout layout = layout(helper);
        Fixture fixture = null;
        PortalLinkManager.PortalPair crossDim = null;
        try {
            fixture = fixture(helper, layout, Blocks.NETHERRACK, new ItemStack(Items.FLINT_AND_STEEL));
            ServerLevel level = helper.getLevel();
            ServerPlayer player = fixture.player();
            PortalLinkManager links = fixture.links();
            int damageBefore = player.getMainHandItem().getDamageValue();

            // 跨维度门对：A 侧与本用例的结构几何完全一致，B 侧只是「下界 (0,64,0)」这个维度声明的载体。
            // 它永远不会被解析成几何：wrong-side 那道闸排在几何解析之前。
            check(helper, level.getServer().getLevel(Level.NETHER) != null,
                    "前提：下界 ServerLevel 不存在，跨维度门对的维度声明就没有意义"
                            + "（WorldPresets.FLAT 应声明三个 LevelStem）");
            crossDim = links.createPair(
                    PortalEndpoint.world(layout.aOrigin(), AXIS_W, AXIS_H, WIDTH, HEIGHT),
                    PortalEndpoint.world(new Vector3d(NETHER_X, NETHER_Y, NETHER_Z), AXIS_W, AXIS_H,
                            WIDTH, HEIGHT),
                    level.dimension(), Level.NETHER);

            // 前提：门记录在表里、两侧维度都非空、玩家所在维度等于 dimA 而不是 dimB。
            PortalLink link = links.get(crossDim.forward().id()).orElse(null);
            check(helper, link != null, "前提：跨维度门记录没有进管理器");
            check(helper, link.dimA() != null && link.dimB() != null,
                    "前提：门对两侧维度都必须非空（否则会先被 dim-null 那道闸拒掉）");
            check(helper, link.dimA().equals(level.dimension()),
                    "前提：dimA 必须是玩家所在维度 " + level.dimension().location() + "，实际 "
                            + (link.dimA() == null ? "null" : link.dimA().location()));
            check(helper, Level.NETHER.equals(link.dimB()),
                    "前提：dimB 必须是下界，实际 "
                            + (link.dimB() == null ? "null" : link.dimB().location()));

            // 被验证的一步：fromSideA=false ⇒ 声明自己在 dimB（下界），但玩家实际在主世界。
            CrossPortalInteractPayload forged = interact(fixture, crossDim.forward().id(), layout,
                    HIT_FACE, false);
            check(helper, !forged.fromSideA(), "前提：这份伪造包必须声明 fromSideA=false");
            CrossPortalInteractionService.handle(player, forged);

            String fire = fireInBox(level, layout.target());
            check(helper, fire == null,
                    "源维度校验失效：主世界的玩家用 fromSideA=false 发包，目标区出现了火 " + fire
                            + "；" + diagnose(helper, fixture, layout));
            check(helper, level.getBlockState(layout.fireCell()).isAir(),
                    "源维度校验失效：落火格 " + layout.fireCell() + " 出现了 "
                            + level.getBlockState(layout.fireCell()) + "；"
                            + diagnose(helper, fixture, layout));
            check(helper, level.getBlockState(layout.target()).is(Blocks.NETHERRACK),
                    "源维度校验失效：被点的方块被改动了：" + describe(level, layout.target()) + "；"
                            + diagnose(helper, fixture, layout));
            check(helper, player.getMainHandItem().getDamageValue() == damageBefore,
                    "源维度校验失效：打火石耐久从 " + damageBefore + " 变成 "
                            + player.getMainHandItem().getDamageValue() + "；"
                            + diagnose(helper, fixture, layout));

            // 对照：同一玩家、同一位置、同一 pos/face/物品，改指一对几何完全相同的同维度门并声明
            // fromSideA=true —— 必须点着。
            assertAimPremise(helper, fixture, layout, HIT_FACE, Blocks.NETHERRACK);
            CrossPortalInteractionService.handle(player, interact(fixture, fixture.link().id(), layout,
                    HIT_FACE, true));
            check(helper, level.getBlockState(layout.fireCell()).is(Blocks.FIRE),
                    "对照失败（夹具/前提问题，不是维度隔离判定）：同一份 payload 在合法一侧也没点着，"
                            + "落火格 " + describe(level, layout.fireCell()) + "；"
                            + diagnose(helper, fixture, layout));
            helper.succeed();
        } finally {
            try {
                cleanup(helper, fixture, layout);
            } finally {
                if (crossDim != null) {
                    AeroPortals.links().removePair(crossDim.pairId());
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // 夹具
    // ------------------------------------------------------------------

    /**
     * 结构内的固定几何。
     *
     * <p>{@code base} 是「平台上表面上方一格」：{@link GameTestHelper#absolutePos} 的 y 比结构 NBT 的 y 大 1
     * （结构方块摆在西北角下方一格），所以 NBT 里 {@code (1,0,1)} 的平台方块对应 {@code absolutePos(1,1,1)}，
     * 其上方一格就是 {@code absolutePos(1,2,1)}——门就立在这里，底面与平台表面齐平。
     *
     * @param target      出口射线命中的那一格（payload 上报的就是它）
     * @param fireCell    落火格 = {@code target.relative(SOUTH)}：出口点正落在它的最小 Z 边界上，
     *                    同时也是打火石 {@code getClickedPos().relative(face)} 的落点
     * @param fireSupport 落火格下方那一格：火要存活必须有 {@code below.isFaceSturdy(UP)}
     * @param behind      射线穿过目标格之后进入的那一格（舀水用例里必须空气，NONE 那一遍才会打空）
     */
    private record Layout(BlockPos base, Vector3d aOrigin, Vector3d bOrigin, BlockPos target,
                          BlockPos fireCell, BlockPos fireSupport, BlockPos behind) {
    }

    private static Layout layout(GameTestHelper helper) {
        BlockPos base = helper.absolutePos(new BlockPos(1, 2, 1));
        Vector3d aOrigin = new Vector3d(base.getX(), base.getY(), base.getZ());
        // B 的原点 = A 的原点 + (2, PAIR_GAP, 2)：x 加 2 让 B 的矩形与 A 的矩形横向重合
        // （B 的宽度轴是 -X），z 加 2 把门面挪到结构内的另一侧，y 加 PAIR_GAP 是间距。
        Vector3d bOrigin = new Vector3d(base.getX() + 2.0, base.getY() + PAIR_GAP, base.getZ() + 2.0);
        BlockPos target = base.offset(TARGET_DX, TARGET_DY, TARGET_DZ);
        BlockPos fireCell = target.relative(HIT_FACE);
        return new Layout(base, aOrigin, bOrigin, target, fireCell, fireCell.below(),
                target.relative(HIT_FACE.getOpposite()));
    }

    /** 一套真实玩家 + 一对同维度门。{@link #close()} 幂等：构造失败路径与 finally 都会调用它。 */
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

        private PortalLinkManager links() {
            return this.links;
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
     * 搭夹具：布置射线经过的四格、挂一对同维度门、造一个真实 {@code ServerPlayer} 并塞好手里的物品。
     *
     * <p>构造过程中任何一步失败（含前提断言）都会先把自己造出来的东西拆干净再抛：这个工厂在用例的
     * {@code try} 之外被调用，调用方拿不到半成品夹具，一次失败的构造不能把门记录、假玩家与残留方块
     * 留在同一个服务端里污染后面的用例。
     */
    private static Fixture fixture(GameTestHelper helper, Layout layout, Block targetBlock, ItemStack held) {
        ServerLevel level = helper.getLevel();
        MinecraftServer server = level.getServer();
        PortalLinkManager links = AeroPortals.links();
        check(helper, links != null, "portal link manager not initialised");

        // 前提：目标格必须落在已加载区块里。门对沿 Y 拉开、目标格留在结构 5x5 足迹内，
        // 就是为了让这句话恒成立（Y 不参与区块键，结构所在区块由 GameTest 强制加载）。
        check(helper, level.isLoaded(layout.target()),
                "前提：目标格所在区块未加载 " + layout.target() + "（夹具几何跑出结构足迹了）");

        // 射线经过的两格清成空气：fireCell 是射线起点所在的那一格（出口点正落在它的最小 Z 边界上，
        // 若它是实心方块，原版 clip 会以距离 0 命中它），behind 必须空气，舀水用例里
        // targetsPos 的 NONE 那一遍才会打空（那正是被验证的 SOURCE_ONLY 第二遍的成因）。
        level.setBlockAndUpdate(layout.behind(), Blocks.AIR.defaultBlockState());
        level.setBlockAndUpdate(layout.fireCell(), Blocks.AIR.defaultBlockState());
        // 落火格的下方必须是坚实面：BaseFireBlock.canBePlacedAt 的条件是「这一格是空气」且
        // 「getState(...).canSurvive(...)」，而 FireBlock.canSurvive 只有两条成立路径——
        // below.isFaceSturdy(UP)，或相邻格能着火（isValidFireLocation 读的是 flammability，
        // 下界岩是「火源」但 flammability 为 0，靠它撑不起火）。
        level.setBlockAndUpdate(layout.fireSupport(), Blocks.DIRT.defaultBlockState());
        level.setBlockAndUpdate(layout.target(), targetBlock.defaultBlockState());
        check(helper, level.getBlockState(layout.target()).is(targetBlock),
                "前提：目标格没能布置成 " + targetBlock + "（实际 " + describe(level, layout.target()) + "）");

        PortalLinkManager.PortalPair pair = links.createPair(
                PortalEndpoint.world(layout.aOrigin(), AXIS_W, AXIS_H, WIDTH, HEIGHT),
                PortalEndpoint.world(layout.bOrigin(), AXIS_W_FLIPPED, AXIS_H, WIDTH, HEIGHT),
                level.dimension(), level.dimension());

        GameProfile profile = new GameProfile(UUID.randomUUID(), "APUseOnReach");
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
            // yaw=180 ⇒ 视线 (0,0,-1)；pitch=0 ⇒ 水平。这正是「站在门前正对着门洞」。
            player.setYRot(180.0F);
            player.setXRot(0.0F);
            player.setNoGravity(true);
            player.setDeltaMovement(Vec3.ZERO);
            level.addNewPlayer(player);
            // 原版第一包会带一次隐式位置重置，先跑一次 tick 把这类无关流量吃掉。
            listener.tick();
            check(helper, !player.gameMode.isCreative() && !player.isSpectator() && !player.noPhysics,
                    "前提：本测试要求原版生存交互语义（打火石的 hurtAndBreak 必须真的掉耐久、"
                            + "舀水必须走 createFilledResult），实际 gameMode="
                            + player.gameMode.getGameModeForPlayer() + " spectator=" + player.isSpectator()
                            + " noPhysics=" + player.noPhysics);
            connection.packets.clear();
            player.setItemInHand(InteractionHand.MAIN_HAND, held);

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
                    try {
                        links.removePair(pair.pairId());
                    } finally {
                        clearBlocks(level, layout);
                        resetServices();
                    }
                }
            }
            throw failure;
        }
    }

    /**
     * 把玩家抬到门上方 {@link #BEYOND_REACH_LIFT} 格，并把 pitch 精确解成「仍然对准门洞里的同一个进入点」。
     *
     * <p>视线方向 = {@code (0, -20, -2)} 归一化 ⇒ {@code pitch = atan2(20, 2)}；yaw 保持 180。
     * 于是进入距离变成 {@code sqrt(20^2 + 2^2)}，远超交互距离，但「瞄准」本身仍然合法 ——
     * 这正是能把「够不着」与「没瞄准」分开的前提。
     */
    private static void liftBeyondReach(Fixture fixture, Layout layout) {
        ServerPlayer player = fixture.player();
        player.setPos(layout.base().getX() + 1.5, layout.base().getY() + BEYOND_REACH_LIFT,
                layout.base().getZ() + PLAYER_STANDOFF);
        player.setXRot((float) Math.toDegrees(Math.atan2(BEYOND_REACH_LIFT, PLAYER_STANDOFF)));
    }

    /** 把玩家放回合法站位（脚位回到 {@link #PLAYER_STANDOFF}，水平视线）：对照组复用同一份 payload。 */
    private static void backToLegalStandoff(Fixture fixture, Layout layout) {
        ServerPlayer player = fixture.player();
        player.setPos(layout.base().getX() + 1.5, layout.base().getY(),
                layout.base().getZ() + PLAYER_STANDOFF);
        player.setXRot(0.0F);
    }

    // ------------------------------------------------------------------
    // 前提自证
    // ------------------------------------------------------------------

    /**
     * 自证「这一格确实在射程内、且正是出口射线打中的那一格那一面」。
     *
     * <p>四件事全部用与服务端<b>同一份数学</b>算出来（{@link CrossPortalRay} / {@link CrossPortalReach} /
     * 同一条 {@code level.clip}），所以它证明的是「夹具让服务端可能接受」，而不是「服务端接受了」——
     * 后者由各用例自己的方块/物品断言负责。一旦失败，日志能区分「夹具坏了」与「产品坏了」。
     */
    private static CrossPortalRay.Hit assertAimPremise(GameTestHelper helper, Fixture fixture, Layout layout,
                                                       Direction expectedFace, Block expectedTarget) {
        ServerLevel level = helper.getLevel();
        check(helper, level.getBlockState(layout.target()).is(expectedTarget),
                "前提：目标格 " + describe(level, layout.target()) + " 应为 " + expectedTarget);

        double limit = reach(fixture);
        CrossPortalRay.Hit hit = premiseAim(helper, fixture, limit);
        Vector3d eye = eyeOf(fixture.player());
        check(helper, near(hit.entryDistance(), PLAYER_STANDOFF),
                "前提：眼睛到 A 门面应为 " + PLAYER_STANDOFF + " 格，实际 " + hit.entryDistance());
        // 刚性映射的两个不变式（用眼睛坐标表述，不写死任何格数）：
        //   x 不变 —— A 与 B 的矩形横向重合，且 (W-u) 与 -X 轴恰好抵消；
        //   y 抬 PAIR_GAP —— v 不变，B 的原点只比 A 高一个间距。
        check(helper, near(hit.exitPoint().x, eye.x) && near(hit.exitPoint().y, eye.y + PAIR_GAP),
                "前提：出口点应为 (" + eye.x + ", " + (eye.y + PAIR_GAP) + ", …)，实际 "
                        + describe(hit.exitPoint()) + "（映射或门对朝向变了？）");

        CrossPortalReach.Budget budget = reachBudget(fixture, hit, layout);
        check(helper, budget.ok(), "前提：触及预算不成立 " + describe(budget)
                + "（两段都必须 <= 上限，且两段之和 <= 上限）");

        BlockHitResult clip = clipExit(level, fixture.player(), hit, ClipContext.Fluid.NONE);
        check(helper, clip.getType() == HitResult.Type.BLOCK && clip.getBlockPos().equals(layout.target()),
                "前提：出口射线没有命中目标格 " + layout.target() + "，实际 " + clip.getType()
                        + " @ " + clip.getBlockPos() + "（射线 " + describe(hit.exitPoint()) + " 方向 "
                        + describe(hit.exitDirection()) + " 长度 " + hit.remainingReach() + "）");
        check(helper, clip.getDirection() == expectedFace,
                "前提：出口射线的命中面应为 " + expectedFace + "，实际 " + clip.getDirection()
                        + "——targetsPos() 会因朝向不符而拒绝");
        return hit;
    }

    /**
     * 液体目标的同一份自证，但把 {@code targetsPos} 的<b>两遍</b> clip 都算出来。
     *
     * <p>液体方块 outline 为空，所以 NONE 那一遍必须<b>打不到</b>目标格（否则第二遍永远不会跑，
     * 用例退化成空断言），而 SOURCE_ONLY 那一遍必须命中目标格且命中面是 {@link #HIT_FACE}。
     * {@code CrossPortalBucketSupport#tryUse} 自己那一遍用的也是 SOURCE_ONLY，所以这条前提同时
     * 保证「合法站位下舀水能成」。
     */
    private static CrossPortalRay.Hit assertFluidAimPremise(GameTestHelper helper, Fixture fixture, Layout layout) {
        ServerLevel level = helper.getLevel();
        double limit = reach(fixture);
        CrossPortalRay.Hit hit = premiseAim(helper, fixture, limit);
        check(helper, near(hit.entryDistance(), PLAYER_STANDOFF),
                "前提：眼睛到 A 门面应为 " + PLAYER_STANDOFF + " 格，实际 " + hit.entryDistance());
        CrossPortalReach.Budget budget = reachBudget(fixture, hit, layout);
        check(helper, budget.ok(), "前提：触及预算不成立 " + describe(budget));
        check(helper, hit.remainingReach() > 1.0,
                "前提：出口段剩余触及额度 " + hit.remainingReach() + " 不足 1 格，射线长度不够打到目标格");

        BlockHitResult solid = clipExit(level, fixture.player(), hit, ClipContext.Fluid.NONE);
        check(helper, solid.getType() != HitResult.Type.BLOCK || !solid.getBlockPos().equals(layout.target()),
                "前提：NONE 那一遍已经命中目标格 " + layout.target()
                        + "，本条用例就测不到 targetsPos 的 SOURCE_ONLY 第二遍");
        BlockHitResult fluid = clipExit(level, fixture.player(), hit, ClipContext.Fluid.SOURCE_ONLY);
        check(helper, fluid.getType() == HitResult.Type.BLOCK && fluid.getBlockPos().equals(layout.target()),
                "前提：SOURCE_ONLY 那一遍没有命中目标格 " + layout.target() + "，实际 "
                        + describe(level, layout.target()) + "（clip=" + fluid.getType()
                        + " @ " + fluid.getBlockPos() + "）");
        check(helper, fluid.getDirection() == HIT_FACE,
                "前提：SOURCE_ONLY 的命中面应为 " + HIT_FACE + "，实际 " + fluid.getDirection()
                        + "——targetsPos() 会因朝向不符而拒绝");
        return hit;
    }

    /** 用给定的 maxReach 求一次穿门命中；拿不到就带完整姿态信息失败（说明夹具的瞄准不成立）。 */
    private static CrossPortalRay.Hit premiseAim(GameTestHelper helper, Fixture fixture, double maxReach) {
        Optional<CrossPortalRay.Hit> maybe = findHit(fixture, maxReach);
        check(helper, maybe.isPresent(),
                "前提：视线没有穿过 A 门洞（eye=" + describe(eyeOf(fixture.player()))
                        + " look=" + describe(lookOf(fixture.player())) + " maxReach=" + maxReach
                        + " src.origin=" + describe(fixture.source().origin())
                        + " dst.origin=" + describe(fixture.destination().origin()) + "）");
        return maybe.get();
    }

    /** 与 {@code CrossPortalInteractionService#resolve} 完全同一段调用：单侧、给定 reach。 */
    private static Optional<CrossPortalRay.Hit> findHit(Fixture fixture, double maxReach) {
        return CrossPortalRay.find(fixture.link(), true, fixture.source(), fixture.destination(),
                eyeOf(fixture.player()), lookOf(fixture.player()), maxReach);
    }

    /** 与服务端同一把尺子的双段预算：目标点取上报格的中心（{@code Vec3.atCenterOf}）。 */
    private static CrossPortalReach.Budget reachBudget(Fixture fixture, CrossPortalRay.Hit hit, Layout layout) {
        return CrossPortalReach.evaluate(eyeOf(fixture.player()), hit.entryPoint(), hit.exitPoint(),
                centerOf(layout.target()), reach(fixture));
    }

    /**
     * 出口侧的原版方块射线（与服务端 {@code targetsPos} 完全同一段代码）。
     *
     * <p>长度取 {@code remainingReach}（= 触及上限 − 眼睛到门面的距离），所以它与
     * {@link CrossPortalReach} 的判定是同一把尺子：预算说够得着，这条射线就一定能打到。
     */
    private static BlockHitResult clipExit(ServerLevel level, ServerPlayer player, CrossPortalRay.Hit hit,
                                           ClipContext.Fluid fluid) {
        Vec3 from = vec(hit.exitPoint());
        Vec3 to = from.add(vec(hit.exitDirection()).scale(Math.max(0.0, hit.remainingReach())));
        return level.clip(new ClipContext(from, to, ClipContext.Block.OUTLINE, fluid, player));
    }

    /** 服务端实际使用的触及上限（同一把尺子：玩家属性经 {@link CrossPortalReach#clampLimit} 夹取）。 */
    private static double reach(Fixture fixture) {
        return CrossPortalReach.clampLimit(fixture.player().blockInteractionRange());
    }

    // ------------------------------------------------------------------
    // payload
    // ------------------------------------------------------------------

    /** 本类的 payload：全部走交互分支（{@code place=false}）、主手、声明自己在 A 侧。 */
    private static CrossPortalInteractPayload interact(Fixture fixture, Layout layout, Direction face) {
        return interact(fixture, fixture.link().id(), layout, face, true);
    }

    /**
     * 构造一次隔门右键 payload。
     *
     * <p>{@code pos} 取「射线命中的那一格」（= 目标格），{@code face} 取上报的命中面，
     * {@code hitX/Y/Z} 是命中点在方块内的相对坐标。服务端只用命中点决定朝向与放置细节，
     * 坐标与面才是判据。
     *
     * @param portalId  门记录 id（错维度用例要指向另一对门）
     * @param fromSideA 声明自己站在 A 侧还是 B 侧；错维度用例故意报错这一位
     */
    private static CrossPortalInteractPayload interact(Fixture fixture, UUID portalId, Layout layout,
                                                       Direction face, boolean fromSideA) {
        return new CrossPortalInteractPayload(portalId, fromSideA, layout.target(), face,
                HIT_X, HIT_Y, HIT_Z, false, false);
    }

    // ------------------------------------------------------------------
    // 断言 / 诊断
    // ------------------------------------------------------------------

    /**
     * 带消息的断言。
     *
     * <p>抛的是 {@link GameTestAssertException}（{@code RuntimeException}），<b>不是</b> {@code AssertionError}：
     * GameTest 框架只把 {@code RuntimeException} 收成"用例失败"，{@code Error} 会一路逃出 server tick
     * 直接杀掉 GameTestServer —— 那样整个套件都不再产出结果，而不是只红一条。
     * 同时也不直接用 {@code helper.assertTrue}：它的重载在不同版本间不一致（第二个参数有时是
     * "失败前等待的 tick 数"而不是消息）。
     */
    private static void check(GameTestHelper helper, boolean condition, String message) {
        if (!condition) {
            throw new GameTestAssertException(message);
        }
    }

    /**
     * 在目标格周围 3×4×3 的观察盒里找火，返回第一处（坐标 + 状态），没有则返回 {@code null}。
     *
     * <p>盒子覆盖了打火石在三种「面」下可能落火的全部位置：{@code target.relative(SOUTH)}（正确面）、
     * {@code target.above()}（错面用例上报的 UP）、以及 x/z 两侧。
     */
    private static String fireInBox(ServerLevel level, BlockPos target) {
        for (BlockPos pos : BlockPos.betweenClosed(target.offset(-1, -1, -1), target.offset(1, 2, 1))) {
            BlockState state = level.getBlockState(pos);
            if (state.getBlock() instanceof BaseFireBlock) {
                return pos.toShortString() + " -> " + state;
            }
        }
        return null;
    }

    /**
     * 失败诊断串。
     *
     * <p>没有它时「没点着/没舀到」与「压根没进到服务端校验」在日志里长得一样。这里把服务端校验的
     * 每一环都打出来：门还在不在、玩家姿态与 reach、穿门命中（含两段距离与预算）、剩余额度。
     */
    private static String diagnose(GameTestHelper helper, Fixture fixture, Layout layout) {
        ServerLevel level = helper.getLevel();
        StringBuilder message = new StringBuilder();
        message.append("link=").append(fixture.link().id())
                .append(" alive=").append(AeroPortals.links().get(fixture.link().id()).isPresent())
                .append("；target=").append(layout.target()).append(" state=")
                .append(level.getBlockState(layout.target()))
                .append("；fireCell=").append(layout.fireCell()).append(" state=")
                .append(level.getBlockState(layout.fireCell()))
                .append("；fireSupport=").append(level.getBlockState(layout.fireSupport()))
                .append("；eye=").append(describe(eyeOf(fixture.player())))
                .append(" look=").append(describe(lookOf(fixture.player())))
                .append(" reach=").append(reach(fixture))
                .append(" gameMode=").append(fixture.player().gameMode.getGameModeForPlayer())
                .append(" held=").append(fixture.player().getMainHandItem());

        Optional<CrossPortalRay.Hit> maybe = findHit(fixture, Math.max(64.0, reach(fixture)));
        if (maybe.isEmpty()) {
            message.append("；穿门求交=未命中门洞");
        } else {
            CrossPortalRay.Hit hit = maybe.get();
            message.append("；entryDistance=").append(hit.entryDistance())
                    .append(" remainingReach=").append(hit.remainingReach())
                    .append(" budget=").append(describe(reachBudget(fixture, hit, layout)))
                    .append(" exit=").append(describe(hit.exitPoint()));
        }
        return message.toString();
    }

    private static String describe(CrossPortalReach.Budget budget) {
        return "(entry=" + budget.entryDistance() + ", exit=" + budget.exitDistance()
                + ", limit=" + budget.limit() + ", ok=" + budget.ok() + ")";
    }

    private static String describe(Vector3d vector) {
        return String.format("(%.3f,%.3f,%.3f)", vector.x, vector.y, vector.z);
    }

    /** 失败信息用的方块读数：维度 + 坐标 + 状态 + 是否已加载。 */
    private static String describe(ServerLevel level, BlockPos pos) {
        return level.dimension().location() + " " + pos.toShortString() + " -> "
                + level.getBlockState(pos) + "（loaded=" + level.isLoaded(pos) + "）";
    }

    private static boolean near(double actual, double expected) {
        return near(actual, expected, EPS);
    }

    /** 带容差的近似比较：几何量按 EPS，涉及 float 姿态（pitch/yaw 是 float）的量放宽到 0.01。 */
    private static boolean near(double actual, double expected, double tolerance) {
        return Math.abs(actual - expected) <= tolerance;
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

    // ------------------------------------------------------------------
    // 清场
    // ------------------------------------------------------------------

    /** 夹具会写到的四格：目标格、落火格、落火格下方的支撑格、目标格背后那格。 */
    private static BlockPos[] touched(Layout layout) {
        return new BlockPos[] {layout.target(), layout.fireCell(), layout.fireSupport(), layout.behind()};
    }

    /** 把夹具改过的格子清回空气。 */
    private static void clearBlocks(ServerLevel level, Layout layout) {
        for (BlockPos pos : touched(layout)) {
            level.setBlockAndUpdate(pos, Blocks.AIR.defaultBlockState());
        }
    }

    /** 清掉两张按玩家存的静态表：任何一张留着都会污染后续用例（门表由 {@link Fixture#close} 负责）。 */
    private static void resetServices() {
        CrossPortalDiggingService.reset();
        CrossPortalContainerSession.reset();
    }

    /**
     * 全套清场：方块清回空气 → 会话表复位 → 关玩家/通道并解链。
     *
     * <p>顺序刻意是「先世界、后表、最后门」：任何一步抛异常，后面的步骤仍然会被执行
     * （层层 {@code finally}），不会因为一次清理失败就把门或假玩家留在这个服务端里。
     */
    private static void cleanup(GameTestHelper helper, Fixture fixture, Layout layout) {
        ServerLevel level = helper.getLevel();
        try {
            clearBlocks(level, layout);
        } finally {
            try {
                resetServices();
            } finally {
                if (fixture != null) {
                    fixture.close();
                }
            }
        }
    }

    /**
     * 只记录出站包的连接：服务端会往这个"客户端"发位置包/方块更新包/门列表同步包，全部吞掉即可
     * （本类不校验下行流量，只要求发送路径不抛异常）。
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
