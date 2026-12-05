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
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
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
 * 隔门用桶：倒水 / 舀水 / 倒岩浆 / 创造不消耗。
 *
 * <h2>被验证的链路</h2>
 * <p>桶走的是 {@code CrossPortalInteractionService} 的第 ③ 步 → {@code CrossPortalBucketSupport#tryUse}：
 * {@code BucketItem} 在 1.21.1 <b>没有 {@code useOn}</b>，它全部逻辑在 {@code use(Level, Player, Hand)} 里，
 * 而那里用 {@code Item#getPlayerPOVHitResult} 按<b>玩家真实眼位</b>在<b>传入的 level</b> 里重新 clip。
 * 跨门时玩家站在源维度、眼睛盯着源门面，那条射线与"门后那格水/那面墙"毫无关系。
 * 所以 {@code tryUse} 的做法是「只搬射线不搬人」：拿穿门命中结果的
 * <b>出口点</b>（{@code hit.exitPoint()}）、<b>出口方向</b>（{@code hit.exitDirection()}，与
 * {@code InteractionService} 传给它的 {@code rotatedLook} 是同一个值）与
 * <b>剩余触及额度</b>（{@code hit.remainingReach() = 触及上限 − 眼睛到门面}）在<b>目标维度</b>重新
 * {@code level.clip} 一次，再逐条重放 {@code BucketItem#use} 里与射线无关的部分。
 *
 * <p>所以本类每一条用例的前提自证都必须钉住那三样东西：<b>出口点落在出口门平面上</b>、
 * <b>出口方向仍是 -Z</b>（映射是绕 Y 的刚体旋转）、<b>剩余额度足够走完到目标的距离</b>。
 * 少了其中任何一条，失败会表现成"桶没反应"而读不出原因。
 *
 * <h2>为什么这个几何能让出口射线打到目标</h2>
 * <p>夹具与 {@code CrossPortalInteractionGameTest} / {@code CrossPortalPlaceIdempotencyGameTest}
 * 完全同构——那是已被绿色门禁证明能让 {@code resolve()} 六道校验全通过的<b>唯一</b>几何，
 * 换一套只会引入新的静默丢包来源：
 * <pre>
 *   base = absolutePos(1,2,1)（平台上表面上方一格）
 *   A: origin=base             axisW=+X axisH=+Y  W=2 H=3  normal=+Z
 *   玩家: 脚 (base.x+1.5, base.y, base.z+2)，yaw=180（视线 -Z），pitch=0
 *         眼 (base.x+1.5, base.y+1.62, base.z+2) → 进入点 (…, base.z)，进入距离 2.0 格
 *   B: origin=base+(2,10,2)    axisW=-X（法向 -Z）  ⇒ 出口点 (base.x+1.5, base.y+11.62, base.z+2)
 *   出口方向 -Z，剩余额度 4.5 − 2.0 = 2.5 格
 *   target = base+(1,11,0)      ← 出口射线最先打中的那一格（距离 1.0 格）
 *   landing = target + SOUTH(+Z) ← 倒液体时液体落进去的那一格（距离 0 格，射线起点所在格的邻格）
 *   corridor = target + (0,0,2)  ← 出口点正好落在它的最小 Z 边界上，必须空气
 * </pre>
 * <p><b>为什么倒液体的落点是 target 的 +Z 邻格而不是 target 本身：</b>
 * {@code tryUse} 的 {@code pour()} 用「被点格可替换吗？可替换就倒在这里，否则倒进
 * {@code pos.relative(命中面)}」这条与直觉一致的判据。用例刻意把 target 放成<b>实心石头</b>
 * （贴着它倒），于是液体必须落在 {@code target.relative(SOUTH)}——也就是"贴着墙面倒水"的真实形状。
 * 若落点判据被写反（例如对着空气也顺延一格），断言立刻变红。
 *
 * <h2>舀水这条为什么专门检验 {@code targetsPos} 的两遍 clip</h2>
 * <p>{@code resolve()} 的 {@code targetsPos} 先用 {@code ClipContext.Fluid.NONE} 复核上报格，
 * 而液体方块的 <b>outline 是空形状</b>——NONE 那一遍会直接穿过水面打到水底/打空。
 * 手持空桶时客户端 {@code CrossPortalPick} 用的是 {@code SOURCE_ONLY}，上报的是<b>水面那一格</b>，
 * 于是服务端追加了第二遍 {@code SOURCE_ONLY} 作为候选（只追加、不替换）。
 * {@link #emptyBucketPicksUpWater} 因此<b>先自证 NONE 那一遍打不到目标格</b>：
 * 若哪天有人把第一遍换成 SOURCE_ONLY，这条自证会先红，提示"第二遍已经变成空跑"。
 *
 * <h2>为什么必须是 GameTest</h2>
 * <p>{@code tryUse} 的输入全部是真实服务端状态：真实 {@code ServerLevel} 的方块与流体、
 * 真实 {@code ServerPlayer}（权限 {@code mayInteract}/{@code mayUseItemAt}、统计、背包写回、
 * 以及 {@code ItemUtils#createFilledResult} 读的 {@code hasInfiniteMaterials()}）。
 * 空桶分支里还有 {@code CriteriaTriggers.FILLED_BUCKET.trigger((ServerPlayer) player, …)} 这种硬强转，
 * 假 Player 会在那一行直接 {@code ClassCastException}。纯 JUnit 连"水有没有被舀走"都读不到。
 *
 * <h2>为什么每条用例用不同的 batch</h2>
 * <p>同一 batch 的 GameTest 是<b>并行 tick</b> 的，而门表、{@code CrossPortalDiggingService.SESSIONS}、
 * {@code CrossPortalContainerSession} 都是进程级静态状态。本类四条用例分别是
 * {@code bucket1}..{@code bucket4}，串行执行，互不抢时序。
 *
 * <h2>断言为什么抛 {@link GameTestAssertException}</h2>
 * <p>{@link GameTestAssertException} 是 {@code RuntimeException}，被 GameTest 框架接住后记成
 * 「这一条用例失败」；{@code AssertionError} 是 {@code Error}，会穿出整个 server tick 把
 * GameTestServer 一起带走。断言条件本身没有任何放宽。
 *
 * <h2>模板</h2>
 * <p>{@code @GameTest(template = "portal_platform")} 由 NeoForge 按类名小写加前缀，解析成
 * {@code aeroportal:crossportaluseonbucketgametest.portal_platform}，资源目录里必须有同名 nbt
 * （{@code data/aeroportal/structure/crossportaluseonbucketgametest.portal_platform.nbt}，已就绪）。
 * 少了它会直接 {@code IllegalStateException: Missing test structure} 让整个 GameTestServer 崩掉。
 *
 * <h2>清场纪律</h2>
 * <p>每个用例的 {@code finally} 都做全套：改过的四格清回空气 + 清掉落物 +
 * {@code CrossPortalDiggingService.reset()} + {@code CrossPortalContainerSession.reset()} +
 * {@code links.removePair(pairId)}。{@code CrossPortalInteractionService.RECENT}（放置去重表）
 * <b>不需要</b>清：四条用例全部 {@code place=false}，那张表只在放置成功后才写入。
 */
@GameTestHolder("aeroportal")
public class CrossPortalUseOnBucketGameTest {

    /** A 侧宽度轴（+X）。 */
    private static final Vector3d AXIS_W = new Vector3d(1, 0, 0);

    /** B 侧宽度轴（-X）：法向 = axisW x axisH = -Z，两扇门才正面相对。 */
    private static final Vector3d AXIS_W_FLIPPED = new Vector3d(-1, 0, 0);

    /** 两侧共用的高度轴（+Y）。 */
    private static final Vector3d AXIS_H = new Vector3d(0, 1, 0);

    private static final double WIDTH = 2.0;
    private static final double HEIGHT = 3.0;

    /** 门对间距（格），沿 Y：横向拉开会把门面送出结构 5x5 足迹（见类注释）。 */
    private static final int PAIR_GAP = 10;

    /** 玩家脚位到 A 门面的水平距离（格）：进入 2.0 + 出口 ≈ 1.5 = 3.5，留在 4.5 的预算内。 */
    private static final double PLAYER_STANDOFF = 2.0;

    /** 目标格相对锚点 {@code base} 的偏移：门对另一端的门面后 1 格、沿射线 1 格。 */
    private static final int TARGET_DX = 1;
    private static final int TARGET_DY = PAIR_GAP + 1;
    private static final int TARGET_DZ = 0;

    /** 出口射线的命中面：恒为 SOUTH(+Z)。{@code targetsPos} 会连同朝向一起校验。 */
    private static final Direction HIT_FACE = Direction.SOUTH;

    /**
     * payload 里的命中点（方块内部相对坐标）。
     *
     * <p>出口点高度恒为 {@code target.y + 0.62}，命中面是 +Z 那一面，所以 z 取 1.0（真正的命中位置）。
     * 服务端只用命中点决定朝向与放置细节，坐标与命中面才是判据，但取值必须落在方块内部/表面。
     */
    private static final float HIT_X = 0.5F;
    private static final float HIT_Y = 0.62F;
    private static final float HIT_Z = 1.0F;

    /** 几何量的比较容差（格）。 */
    private static final double EPS = 1.0e-6;

    // ------------------------------------------------------------------
    // 用例
    // ------------------------------------------------------------------

    /**
     * 隔门倒水：目标格是空气、旁边（-Z 侧）贴着实心石头，持水桶右键石头，水必须出现在
     * {@code target.relative(SOUTH)} 那一格，且手上换成空桶（生存）。
     *
     * <p>三条断言缺一不可：
     * <ol>
     *   <li>液体真的出现在<b>落点</b>（不是被点格、也不是别的邻格）——这条钉住 {@code pour()} 的落点判据；</li>
     *   <li>落点是<b>液体源</b>（{@code LEVEL=0}）——流动水同样"是 water"，只断言 {@code is(Blocks.WATER)}
     *       会让"倒出半格流动水"也变绿；</li>
     *   <li>手上换成空桶——这条同时证明整条 {@code tryUse} 真的跑完了（{@code createFilledResult} 在最后一步），
     *       而不是"方块被别的路径改了、桶其实没动"。</li>
     * </ol>
     * <p>被点的石头必须<b>原样还在</b>：它若被替换，说明落点判据把 {@code canBeReplaced} 用反了。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "bucket1")
    public static void waterBucketPlacesWater(GameTestHelper helper) {
        Layout layout = layout(helper);
        Fixture fixture = null;
        try {
            fixture = fixture(helper, layout, GameType.SURVIVAL, new ItemStack(Items.WATER_BUCKET),
                    Blocks.STONE);
            ServerLevel level = helper.getLevel();
            assertAimPremise(helper, fixture, layout, false);

            check(helper, level.getBlockState(layout.landing()).isAir(),
                    "前提：落点 " + layout.landing() + " 必须是空气，实际 "
                            + level.getBlockState(layout.landing()) + "（否则倒不进去，本条用例失去意义）");
            check(helper, fixture.player().getMainHandItem().is(Items.WATER_BUCKET),
                    "前提：主手必须是水桶，实际 " + fixture.player().getMainHandItem());

            CrossPortalInteractionService.handle(fixture.player(), interact(fixture, layout));

            BlockState landed = level.getBlockState(layout.landing());
            check(helper, landed.is(Blocks.WATER),
                    "隔门倒水没有落地：落点 " + layout.landing() + " 是 " + landed
                            + "（期望 minecraft:water）。" + diagnose(helper, fixture, layout, false));
            check(helper, landed.getFluidState().isSource(),
                    "落点必须是液体源（LEVEL=0），实际流体 " + landed.getFluidState()
                            + "——倒出的是流动水，玩家舀不起来");
            check(helper, level.getBlockState(layout.target()).is(Blocks.STONE),
                    "被点的支撑格 " + layout.target() + " 不该被替换，实际 "
                            + level.getBlockState(layout.target())
                            + "——pour() 的 canBeReplaced 判据用反了");
            check(helper, fixture.player().getMainHandItem().is(Items.BUCKET),
                    "生存模式倒完水，手上应变成空桶 minecraft:bucket，实际 "
                            + fixture.player().getMainHandItem());
            check(helper, fixture.player().getMainHandItem().getCount() == 1,
                    "倒完水手上应正好 1 个空桶，实际 " + fixture.player().getMainHandItem().getCount());
            helper.succeed();
        } finally {
            cleanup(helper, fixture, layout);
        }
    }

    /**
     * 隔门舀水：目标格是水源方块，持空桶右键它，水必须消失、手上变成水桶。
     *
     * <p><b>这条专门检验 {@code targetsPos} 的两遍 clip</b>（见类注释）：液体方块 outline 为空，
     * {@code resolve()} 的 NONE 那一遍打不到水面格，必须靠追加的 SOURCE_ONLY 那一遍才放行。
     * 所以前提自证里有一条"负断言"——NONE 那一遍<b>不能</b>命中目标格。
     * 少了它，哪天实现把第一遍换成 SOURCE_ONLY，本用例会静默退化成空断言。
     *
     * <p>{@code tryUse} 自己那一遍用的是 {@code SOURCE_ONLY}（空桶分支），必须同样命中水面格，
     * 否则 {@code scoop()} 会拿到空气格、{@code BucketPickup} 判否、整条交互什么都不做。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "bucket2")
    public static void emptyBucketPicksUpWater(GameTestHelper helper) {
        Layout layout = layout(helper);
        Fixture fixture = null;
        try {
            fixture = fixture(helper, layout, GameType.SURVIVAL, new ItemStack(Items.BUCKET),
                    Blocks.WATER);
            ServerLevel level = helper.getLevel();
            BlockState before = level.getBlockState(layout.target());
            check(helper, before.is(Blocks.WATER) && before.getFluidState().isSource(),
                    "前提：目标格必须是液体源 " + layout.target() + "，实际 " + before);
            assertAimPremise(helper, fixture, layout, true);

            check(helper, fixture.player().getMainHandItem().is(Items.BUCKET),
                    "前提：主手必须是空桶，实际 " + fixture.player().getMainHandItem());

            CrossPortalInteractionService.handle(fixture.player(), interact(fixture, layout));

            BlockState after = level.getBlockState(layout.target());
            check(helper, after.isAir(),
                    "隔门舀水没有生效：目标格 " + layout.target() + " 仍是 " + after
                            + "（期望空气）。" + diagnose(helper, fixture, layout, true));
            check(helper, fixture.player().getMainHandItem().is(Items.WATER_BUCKET),
                    "舀完水手上应变成水桶 minecraft:water_bucket，实际 "
                            + fixture.player().getMainHandItem());
            check(helper, fixture.player().getMainHandItem().getCount() == 1,
                    "舀完水手上应正好 1 个水桶，实际 "
                            + fixture.player().getMainHandItem().getCount());
            helper.succeed();
        } finally {
            cleanup(helper, fixture, layout);
        }
    }

    /**
     * 隔门倒岩浆：与倒水同一条路径，只换物品与期望方块。
     *
     * <p>单独留一条而不是"水通过就够了"：岩浆桶的 {@code content} 也是 {@code FlowingFluid}，
     * 但它的流体标签、方块、以及 {@code emptyContents} 里
     * {@code dimensionType().ultraWarm() && content.is(FluidTags.WATER)} 那条分支的判据都不同
     * （主世界不是 ultraWarm，所以必须真的落岩浆而不是蒸发/拒绝）。断言与水那条一一对应。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "bucket3")
    public static void lavaBucketPlacesLava(GameTestHelper helper) {
        Layout layout = layout(helper);
        Fixture fixture = null;
        try {
            fixture = fixture(helper, layout, GameType.SURVIVAL, new ItemStack(Items.LAVA_BUCKET),
                    Blocks.STONE);
            ServerLevel level = helper.getLevel();
            assertAimPremise(helper, fixture, layout, false);

            check(helper, level.getBlockState(layout.landing()).isAir(),
                    "前提：落点 " + layout.landing() + " 必须是空气，实际 "
                            + level.getBlockState(layout.landing()));

            CrossPortalInteractionService.handle(fixture.player(), interact(fixture, layout));

            BlockState landed = level.getBlockState(layout.landing());
            check(helper, landed.is(Blocks.LAVA),
                    "隔门倒岩浆没有落地：落点 " + layout.landing() + " 是 " + landed
                            + "（期望 minecraft:lava）。" + diagnose(helper, fixture, layout, false));
            check(helper, landed.getFluidState().isSource(),
                    "落点必须是液体源（LEVEL=0），实际流体 " + landed.getFluidState());
            check(helper, level.getBlockState(layout.target()).is(Blocks.STONE),
                    "被点的支撑格 " + layout.target() + " 不该被替换，实际 "
                            + level.getBlockState(layout.target()));
            check(helper, fixture.player().getMainHandItem().is(Items.BUCKET),
                    "生存模式倒完岩浆，手上应变成空桶 minecraft:bucket，实际 "
                            + fixture.player().getMainHandItem());
            helper.succeed();
        } finally {
            cleanup(helper, fixture, layout);
        }
    }

    /**
     * 创造模式不消耗：创造玩家隔门倒水后手上<b>仍是水桶</b>。
     *
     * <p>判据不在本模组里，而在原版工具方法：{@code pour()} 用
     * {@code BucketItem#getEmptySuccessItem(stack, player)}（无限材料时原样返回手里的堆）与
     * {@code ItemUtils#createFilledResult(…)}（无限材料时保留原栈、把新桶塞进背包）。
     * 所以这条用例真正钉住的是"没有自己写 {@code isCreative()} 判断"——
     * 一旦有人在 {@code CrossPortalBucketSupport} 里硬写 {@code player.isCreative()} 或反过来
     * 无条件换桶，创造玩家的桶会被真的用掉/凭空多出一个。
     *
     * <p>同时保留"水确实落下了"的断言：只有水落下了，"手上还是水桶"才是"没消耗"而不是"根本没做成事"。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "bucket4")
    public static void bucketNotConsumedInCreative(GameTestHelper helper) {
        Layout layout = layout(helper);
        Fixture fixture = null;
        try {
            fixture = fixture(helper, layout, GameType.CREATIVE, new ItemStack(Items.WATER_BUCKET),
                    Blocks.STONE);
            ServerLevel level = helper.getLevel();
            check(helper, fixture.player().hasInfiniteMaterials(),
                    "前提：创造玩家必须 hasInfiniteMaterials()==true（原版工具方法读的就是它），"
                            + "实际 gameMode=" + fixture.player().gameMode.getGameModeForPlayer()
                            + " instabuild=" + fixture.player().getAbilities().instabuild);
            assertAimPremise(helper, fixture, layout, false);

            CrossPortalInteractionService.handle(fixture.player(), interact(fixture, layout));

            check(helper, level.getBlockState(layout.landing()).is(Blocks.WATER),
                    "前提：创造模式倒水也必须真的落下水，落点 " + layout.landing() + " 是 "
                            + level.getBlockState(layout.landing()) + "。"
                            + diagnose(helper, fixture, layout, false));
            check(helper, fixture.player().getMainHandItem().is(Items.WATER_BUCKET),
                    "创造模式倒完水手上应仍是水桶，实际 " + fixture.player().getMainHandItem()
                            + "——有人自己写了 isCreative 判断，绕过了原版 getEmptySuccessItem");
            check(helper, fixture.player().getMainHandItem().getCount() == 1,
                    "创造模式手上的水桶数量应保持 1，实际 "
                            + fixture.player().getMainHandItem().getCount());
            helper.succeed();
        } finally {
            cleanup(helper, fixture, layout);
        }
    }

    // ------------------------------------------------------------------
    // 夹具
    // ------------------------------------------------------------------

    /**
     * 结构内的固定几何（映射算术见类注释）。
     *
     * <p>{@code base} 是"平台上表面上方一格"：{@link GameTestHelper#absolutePos} 的 y 比结构 NBT 的 y 大 1
     * （结构方块摆在西北角下方一格），所以 NBT 里 {@code (1,0,1)} 的平台方块对应 {@code absolutePos(1,1,1)}，
     * 其上方一格就是 {@code absolutePos(1,2,1)}——门就立在这里，底面与平台表面齐平。
     *
     * @param target   出口射线最先打中的那一格（payload 上报的就是它）
     * @param landing  倒液体时的落点 = {@code target.relative(SOUTH)}（射线起点所在格的邻格）
     * @param corridor 出口点正好落在它的最小 Z 边界上，必须空气
     * @param behind   射线继续前进会进入的那一格（舀水用例里必须空气，NONE 那一遍才打空）
     */
    private record Layout(BlockPos base, Vector3d aOrigin, Vector3d bOrigin,
                          BlockPos target, BlockPos landing, BlockPos corridor, BlockPos behind) {
    }

    private static Layout layout(GameTestHelper helper) {
        BlockPos base = helper.absolutePos(new BlockPos(1, 2, 1));
        Vector3d aOrigin = new Vector3d(base.getX(), base.getY(), base.getZ());
        // B 的原点 = A 的原点 + (2, 10, 2)：x 加 2 让 B 的矩形与 A 的矩形横向重合
        // （B 的宽度轴是 -X），z 加 2 把门面挪到结构内的另一侧，y 加 10 是间距。
        Vector3d bOrigin = new Vector3d(base.getX() + 2.0, base.getY() + PAIR_GAP, base.getZ() + 2.0);
        BlockPos target = base.offset(TARGET_DX, TARGET_DY, TARGET_DZ);
        return new Layout(base, aOrigin, bOrigin, target,
                target.relative(HIT_FACE),          // 落点：贴着被点格的 +Z 面
                target.offset(0, 0, 2),             // 出口点所在格
                target.relative(HIT_FACE.getOpposite())); // 射线穿过去之后的那一格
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
     * 搭夹具：布置四格、挂一对同维度门、造一个真实 {@code ServerPlayer}（指定游戏模式与主手）。
     *
     * <p>逐行照 {@code CrossPortalPlaceIdempotencyGameTest#fixture} 搭：真实 {@code ServerPlayer} +
     * {@code EmbeddedChannel} + {@code NetworkRegistry.configureMockConnection}（模拟完成协商的
     * modded 客户端，否则真实追踪包会在 {@code checkPacket} 处失败）+ 真实
     * {@code ServerGamePacketListenerImpl} + {@code addNewPlayer} + 一次 {@code listener.tick()}
     * 吃掉首包的隐式位置重置。不伪造玩家身份，只替换网络传输。
     *
     * <p>模式切换用 {@code gameMode.changeGameModeForPlayer(CREATIVE)} 而不是
     * {@code ServerPlayer#setGameMode}：后者那一串相机/可见性重算对无客户端夹具纯属噪声，
     * 而 {@code hasInfiniteMaterials()} 读的是 {@code abilities.instabuild}，前者已经把它置上。
     *
     * <p>构造过程中任何一步失败（含前提断言）都会先把自己造出来的东西拆干净再抛出，
     * 否则一次失败的构造会把门记录、假玩家和残留方块留在同一个服务端里污染后面的用例。
     */
    private static Fixture fixture(GameTestHelper helper, Layout layout, GameType gameType,
                                   ItemStack held, Block targetBlock) {
        ServerLevel level = helper.getLevel();
        MinecraftServer server = level.getServer();
        PortalLinkManager links = AeroPortals.links();
        check(helper, links != null, "portal link manager not initialised");

        // 前提：目标格必须落在已加载区块里。门对沿 Y 拉开、目标格留在结构 5x5 足迹内，
        // 就是为了让这句话恒成立（Y 不参与区块键，结构所在区块由 GameTest 强制加载）。
        check(helper, level.isLoaded(layout.target()),
                "前提：目标格所在区块未加载 " + layout.target() + "（夹具几何跑出结构足迹了）");

        // 射线经过的三格清成空气：corridor 的最小 Z 边界正是出口点，若它是实心方块，
        // 原版 clip 会以距离 0 命中它；landing 必须空气才能装下倒出来的液体；
        // behind 必须空气，舀水用例里 NONE 那一遍才会打空（那正是被验证的第二遍的成因）。
        level.setBlockAndUpdate(layout.corridor(), Blocks.AIR.defaultBlockState());
        level.setBlockAndUpdate(layout.landing(), Blocks.AIR.defaultBlockState());
        level.setBlockAndUpdate(layout.behind(), Blocks.AIR.defaultBlockState());
        level.setBlockAndUpdate(layout.target(), targetBlock.defaultBlockState());
        check(helper, level.getBlockState(layout.target()).is(targetBlock),
                "前提：目标格没能布置成 " + targetBlock + "（实际 "
                        + describe(level, layout.target()) + "）");

        PortalLinkManager.PortalPair pair = links.createPair(
                PortalEndpoint.world(layout.aOrigin(), AXIS_W, AXIS_H, WIDTH, HEIGHT),
                PortalEndpoint.world(layout.bOrigin(), AXIS_W_FLIPPED, AXIS_H, WIDTH, HEIGHT),
                level.dimension(), level.dimension());

        GameProfile profile = new GameProfile(UUID.randomUUID(), "APBucketUse");
        ServerPlayer player = null;
        EmbeddedChannel channel = null;
        try {
            player = new ServerPlayer(server, level, profile, ClientInformation.createDefault());
            RecordingConnection connection = new RecordingConnection();
            channel = new EmbeddedChannel(connection);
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
            connection.packets.clear();

            if (gameType == GameType.CREATIVE) {
                player.gameMode.changeGameModeForPlayer(GameType.CREATIVE);
            }
            check(helper, player.gameMode.getGameModeForPlayer() == gameType,
                    "前提：夹具玩家的游戏模式必须是 " + gameType + "，实际 "
                            + player.gameMode.getGameModeForPlayer());
            check(helper, !player.isSpectator(),
                    "前提：观察者模式会跳过全部交互校验，实际 spectator=" + player.isSpectator());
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
                        // 半成品夹具也要把方块与静态表收干净：这个结构位置会被后续用例复用。
                        clearBlocks(level, layout);
                        resetServices();
                    }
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
     * <p>不直接用 {@code helper.assertTrue}：它的重载在不同版本间不一致（第二个参数有时是
     * "失败前等待的 tick 数"而不是消息）。
     *
     * <p>抛 {@link GameTestAssertException}（{@link RuntimeException}）而不是 {@code AssertionError}：
     * 前者会被 GameTest 框架接住并记成"这一条用例失败"；后者是 {@code Error}，会穿出整个 server tick
     * 把 GameTestServer 一起带走，让其余用例的结果全部丢失。断言条件本身没有任何放宽。
     */
    private static void check(GameTestHelper helper, boolean condition, String message) {
        if (!condition) {
            throw new GameTestAssertException(message);
        }
    }

    /**
     * 前提自证：视线穿过 A 门洞、出口点满足映射不变式、两段预算成立、
     * 出口侧的两遍 clip 各自命中"该命中的那一格那一面"。
     *
     * <p>全部用与服务端<b>同一份数学</b>算出来（{@link CrossPortalRay} / {@link CrossPortalReach} /
     * 同一条 {@code level.clip}），所以它证明的是"夹具让服务端可能接受"，而不是"服务端接受了"——
     * 后者由各用例自己的方块与物品断言负责。一旦失败，日志能区分"夹具坏了"与"产品坏了"。
     *
     * @param fluidTarget 目标格是否是液体源。液体方块 outline 为空，{@code targetsPos} 的
     *                    NONE 那一遍必须打不到它，本方法会把这件事故意断言下来。
     */
    private static CrossPortalRay.Hit assertAimPremise(GameTestHelper helper, Fixture fixture,
                                                       Layout layout, boolean fluidTarget) {
        ServerLevel level = helper.getLevel();
        double reach = reach(fixture);
        Vector3d eye = toVector(fixture.player().getEyePosition());
        Vector3d look = toVector(fixture.player().getLookAngle());
        Optional<CrossPortalRay.Hit> maybe = CrossPortalRay.find(fixture.link(), true, fixture.source(),
                fixture.destination(), eye, look, reach);
        check(helper, maybe.isPresent(),
                "前提：视线没有穿过 A 门洞（eye=" + describe(eye) + " look=" + describe(look)
                        + " maxReach=" + reach + "）");
        CrossPortalRay.Hit hit = maybe.get();

        check(helper, near(hit.entryDistance(), PLAYER_STANDOFF),
                "前提：眼睛到 A 门面应为 " + PLAYER_STANDOFF + " 格，实际 " + hit.entryDistance());
        // 刚性映射的两个不变式（用眼睛坐标表述，不写死任何格数）：
        //   x 不变 —— A 与 B 的矩形横向重合，且 (W-u) 与 -X 轴恰好抵消；
        //   y 抬 PAIR_GAP —— v 不变，B 的原点只比 A 高一个间距。
        check(helper, near(hit.exitPoint().x, eye.x) && near(hit.exitPoint().y, eye.y + PAIR_GAP),
                "前提：出口点应为 (" + eye.x + ", " + (eye.y + PAIR_GAP) + ", …)，实际 "
                        + describe(hit.exitPoint()) + "（映射或门对朝向变了？）");
        // 出口点按定义落在**出口门平面**上（d' = -d）：门面是零厚度薄片，有符号距离必须为 0。
        check(helper, near(fixture.destination().signedDistance(hit.exitPoint()), 0.0),
                "前提：出口点必须落在出口门平面上，实际有符号距离 "
                        + fixture.destination().signedDistance(hit.exitPoint()));
        // 出口方向必须仍是 -Z：bucket 支持类拿它当 clip 方向，方向错了就是"打到别处"。
        check(helper, near(hit.exitDirection().x, 0.0) && near(hit.exitDirection().y, 0.0)
                        && near(hit.exitDirection().z, -1.0),
                "前提：出口方向应为 (0,0,-1)，实际 " + describe(hit.exitDirection()));
        // 剩余额度就是 bucket 支持类那条射线的长度：不足 1 格就到不了 1 格外的目标格。
        check(helper, hit.remainingReach() > 1.0,
                "前提：出口段剩余触及额度 " + hit.remainingReach() + " 不足 1 格，射线长度不够打到目标格");

        CrossPortalReach.Budget budget = CrossPortalReach.evaluate(eye, hit.entryPoint(), hit.exitPoint(),
                toVector(Vec3.atCenterOf(layout.target())), reach);
        check(helper, budget.ok(), "前提：触及预算不成立 " + describe(budget)
                + "（两段都必须 <= 上限，且两段之和 <= 上限）");

        BlockHitResult solid = clipExit(level, fixture.player(), hit, ClipContext.Fluid.NONE);
        BlockHitResult fluid = clipExit(level, fixture.player(), hit, ClipContext.Fluid.SOURCE_ONLY);
        if (fluidTarget) {
            // 这条用例要验证的正是 targetsPos 的第二遍：水面方块没有 outline，
            // NONE 那一遍必须打空（否则第二遍永远不会跑，用例就退化成空断言）。
            check(helper, solid.getType() != HitResult.Type.BLOCK
                            || !solid.getBlockPos().equals(layout.target()),
                    "前提：NONE 那一遍已经命中目标格 " + layout.target()
                            + "，本条用例就测不到 SOURCE_ONLY 的第二遍");
            check(helper, fluid.getType() == HitResult.Type.BLOCK
                            && fluid.getBlockPos().equals(layout.target()),
                    "前提：SOURCE_ONLY 那一遍没有命中目标格 " + layout.target()
                            + "，实际 " + describe(fluid));
            check(helper, fluid.getDirection() == HIT_FACE,
                    "前提：SOURCE_ONLY 的命中面应为 " + HIT_FACE + "，实际 " + fluid.getDirection()
                            + "——targetsPos() 会因朝向不符而拒绝");
        } else {
            check(helper, solid.getType() == HitResult.Type.BLOCK
                            && solid.getBlockPos().equals(layout.target()),
                    "前提：出口射线没有命中被点格 " + layout.target() + "，实际 " + describe(solid));
            check(helper, solid.getDirection() == HIT_FACE,
                    "前提：命中面应为 " + HIT_FACE + "，实际 " + solid.getDirection()
                            + "——targetsPos() 会因朝向不符而拒绝");
        }
        return hit;
    }

    /**
     * 出口侧的原版方块射线。
     *
     * <p>两遍的模式与服务端完全一致：{@code targetsPos} 先 NONE、再追加 SOURCE_ONLY；
     * {@code CrossPortalBucketSupport} 则按桶的内容选（空桶 SOURCE_ONLY、液桶 NONE）。
     */
    private static BlockHitResult clipExit(ServerLevel level, ServerPlayer player, CrossPortalRay.Hit hit,
                                           ClipContext.Fluid fluid) {
        Vec3 from = toVec(hit.exitPoint());
        Vec3 to = from.add(toVec(hit.exitDirection()).scale(Math.max(0.0, hit.remainingReach())));
        return level.clip(new ClipContext(from, to, ClipContext.Block.OUTLINE, fluid, player));
    }

    /** 服务端实际使用的触及上限（同一把尺子：玩家属性经 {@link CrossPortalReach#clampLimit} 夹取）。 */
    private static double reach(Fixture fixture) {
        return CrossPortalReach.clampLimit(fixture.player().blockInteractionRange());
    }

    /**
     * 构造一次隔门右键 payload（{@code place=false}、主手）。
     *
     * <p>{@code pos} 取"射线命中的那一格"（= 目标格），{@code face} 取命中面。
     * 桶全部走交互分支：{@code place=true} 会先进放置分支的两道幂等闸，测不到桶。
     */
    private static CrossPortalInteractPayload interact(Fixture fixture, Layout layout) {
        return new CrossPortalInteractPayload(fixture.link().id(), true, layout.target(), HIT_FACE,
                HIT_X, HIT_Y, HIT_Z, false, false);
    }

    // ------------------------------------------------------------------
    // 清场
    // ------------------------------------------------------------------

    /** 清掉两张按玩家存的静态表：任何一张留着都会污染后续用例（门表由 {@link Fixture#close} 负责）。 */
    private static void resetServices() {
        CrossPortalDiggingService.reset();
        CrossPortalContainerSession.reset();
    }

    /**
     * 全套清场：方块清回空气 → 掉落物清掉 → 会话表复位 → 关玩家/通道并解链。
     *
     * <p>顺序刻意是"先世界、后表、最后门"：任何一步抛异常，后面的步骤仍然会被执行
     * （层层 {@code finally}），不会因为一次清理失败就把门或假玩家留在这个服务端里。
     */
    private static void cleanup(GameTestHelper helper, Fixture fixture, Layout layout) {
        ServerLevel level = helper.getLevel();
        try {
            clearBlocks(level, layout);
            clearDrops(level, layout.target());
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

    /** 用例动过的四格清回空气（它们都在结构上方的空中，不会自己消失）。 */
    private static void clearBlocks(ServerLevel level, Layout layout) {
        for (BlockPos pos : new BlockPos[]{layout.target(), layout.landing(), layout.corridor(),
                layout.behind()}) {
            level.setBlockAndUpdate(pos, Blocks.AIR.defaultBlockState());
        }
    }

    /** 清掉落物：舀水/倒液体都不产生掉落，但一旦实现改成 {@code destroyBlock(…, true)} 就会有。 */
    private static void clearDrops(ServerLevel level, BlockPos center) {
        for (ItemEntity item : level.getEntitiesOfClass(ItemEntity.class, new AABB(center).inflate(4.0))) {
            item.discard();
        }
    }

    // ------------------------------------------------------------------
    // 诊断
    // ------------------------------------------------------------------

    /**
     * 失败诊断串。
     *
     * <p>没有它时"桶没反应"至少有四类成因长得一样：包被 {@code resolve()} 拒了、穿门射线没命中门洞、
     * 触及预算不成立、{@code targetsPos} 的坐标/朝向不符。这里把服务端校验的每一环都打出来，
     * 外加桶支持类自己要用的三样东西（出口点 / 出口方向 / 剩余额度）与两遍 clip 的结果。
     */
    private static String diagnose(GameTestHelper helper, Fixture fixture, Layout layout,
                                   boolean fluidTarget) {
        StringBuilder message = new StringBuilder();
        ServerLevel level = helper.getLevel();
        message.append("link=").append(fixture.link().id())
                .append(" alive=").append(AeroPortals.links().get(fixture.link().id()).isPresent())
                .append("；target=").append(layout.target())
                .append(" state=").append(describe(level, layout.target()))
                .append("；landing=").append(layout.landing())
                .append(" state=").append(describe(level, layout.landing()))
                .append("；hand=").append(fixture.player().getMainHandItem())
                .append("；eye=").append(describe(toVector(fixture.player().getEyePosition())))
                .append(" look=").append(describe(toVector(fixture.player().getLookAngle())))
                .append(" reach=").append(reach(fixture))
                .append(" gameMode=").append(fixture.player().gameMode.getGameModeForPlayer())
                .append(" infinite=").append(fixture.player().hasInfiniteMaterials())
                .append(" fluidTarget=").append(fluidTarget);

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
                    .append(" remainingReach=").append(hit.remainingReach())
                    .append(" budget=").append(describe(CrossPortalReach.evaluate(eye, hit.entryPoint(),
                            hit.exitPoint(), toVector(Vec3.atCenterOf(layout.target())), reach(fixture))))
                    .append("；NONE=").append(describe(clipExit(level, fixture.player(), hit,
                            ClipContext.Fluid.NONE)))
                    .append("；SOURCE_ONLY=").append(describe(clipExit(level, fixture.player(), hit,
                            ClipContext.Fluid.SOURCE_ONLY)));
        }
        return message.toString();
    }

    private static String describe(ServerLevel level, BlockPos pos) {
        return level.getBlockState(pos) + " @" + pos.toShortString();
    }

    private static String describe(BlockHitResult result) {
        if (result.getType() != HitResult.Type.BLOCK) {
            return result.getType().name();
        }
        return "BLOCK @" + result.getBlockPos().toShortString() + " face=" + result.getDirection();
    }

    private static String describe(CrossPortalReach.Budget budget) {
        return "(entry=" + budget.entryDistance() + ", exit=" + budget.exitDistance()
                + ", limit=" + budget.limit() + ", ok=" + budget.ok() + ")";
    }

    private static String describe(Vector3d vector) {
        return String.format("(%.3f,%.3f,%.3f)", vector.x, vector.y, vector.z);
    }

    private static boolean near(double actual, double expected) {
        return Math.abs(actual - expected) <= EPS;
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
