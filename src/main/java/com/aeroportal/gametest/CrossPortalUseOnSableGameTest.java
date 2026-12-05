package com.aeroportal.gametest;

import com.aeroportal.AeroPortals;
import com.aeroportal.compat.SableCompat;
import com.aeroportal.net.CrossPortalInteractPayload;
import com.aeroportal.portal.CrossPortalRay;
import com.aeroportal.portal.CrossPortalReach;
import com.aeroportal.portal.FrameSpace;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalFrameProvider;
import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.portal.PortalLinkManager;
import com.aeroportal.portal.Pose;
import com.aeroportal.server.CrossPortalContainerSession;
import com.aeroportal.server.CrossPortalDiggingService;
import com.aeroportal.server.CrossPortalInteractionService;
import com.aeroportal.server.CrossPortalUseOnContext;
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
import net.minecraft.world.item.Items;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.item.context.UseOnContext;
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
 * {@code -PsableMod} 环境下的「隔门对已放置方块使用物品」：打火石点火、水桶倒水，
 * 以及 {@link CrossPortalUseOnContext} 的「上下文必须落在目标维度」这条契约。
 *
 * <h2>本类守的轴：Sable 在场时 useOn 那条链路还是不是同一条</h2>
 * <p>隔门 {@code useOn} 的正确性已由 {@code CrossPortalUseOnToolsGameTest} /
 * {@code CrossPortalUseOnBucketGameTest} 在同维度几何上钉住。本类只回答一个额外问题：
 * <b>装了 Sable（物理子层级库）之后</b>，跨维度那两条链路是否仍然落在同一条执行路径上——
 * 因为 Sable 把 {@code SableCompat} 的每次 companion 调用都变成<b>可能抛异常的</b>外部调用，
 * 而 {@code PortalEndpoint#resolve} 的降级契约（查不到姿态就按恒等处理）正是
 * {@code CrossPortalInteractionService#resolve} 里 {@code catch (RuntimeException)} 那道兜底的唯一依赖。
 *
 * <p><b>边界（刻意与 {@code CrossPortalSableCrossDimGameTest} 完全一致）：</b>本类
 * <b>不创建子层级、不放置载具、不造真船</b>，两端都只用 {@link FrameSpace.World} 端点。
 * 真船载子层级门仍未覆盖，理由与两条已确认缺口见类尾「未覆盖」一节。
 *
 * <h2>几何：为什么源门在下界、目标格在主世界（与参考夹具<b>方向相反</b>）</h2>
 * <p>参考夹具（{@code CrossPortalSableCrossDimGameTest}）是「玩家在主世界结构内、目标格在下界」。
 * 本类把方向翻了过来：<b>玩家站在下界近原点、目标格在主世界的结构里</b>。这不是审美选择，
 * 而是被原版行为钉死的：
 * <pre>
 *   BucketItem#emptyContents(...) 里有这一支：
 *     else if (level.dimensionType().ultraWarm() && this.content.is(FluidTags.WATER)) { 熄灭音效 + 烟; return true; }
 * </pre>
 * <p>下界的 {@code DimensionType} 是 {@code ultraWarm = true}，于是<b>朝下界倒水永远不会有水方块</b>：
 * {@code emptyContents} 返回 true（交互算成功、桶也换成空桶），但方块状态不变。
 * 也就是说「跨维度倒水 + 断言水出现」这两件事只有在<b>目标维度不是下界</b>时才可能同时成立。
 * 反过来，打火石在下界点火完全合法（火只看脚下是否 sturdy，不看维度），
 * 所以本类三条用例共用同一套「源 = 下界、目标 = 主世界」的夹具，一条几何、三种物品。
 *
 * <h2>映射算术（全部由代码自证，不硬编码任何格数）</h2>
 * <pre>
 *   S   = 结构原点；B = absolutePos(1,1,1) = S + (1,2,1)（平台上表面那一格）
 *   源门 A: origin=(0,64,0)  axisW=+X axisH=+Y  W=2 H=3  normal=+Z
 *   目标门 B: origin=B       axisW=+X axisH=+Y  W=2 H=3  normal=+Z
 *   玩家（下界）: 眼 (0.5, 65.5, 2.0)，yaw=180（视线 -Z），pitch=0
 *     进入点 = (0.5, 65.5, 0)，局部 (u=0.5, v=1.5, d=0)，进入距离 2.0 格
 *     映射 (u,v,d) -> (W-u, v, -d) ⇒ 出口点 = (B.x+1.5, B.y+1.5, B.z+0)
 *                                  ⇒ 出口方向 = +Z（法向分量取反）
 *   corridor = B + (1,1,0)   ← 出口点正落在它的最小 Z 边界上，必须空气
 *   target   = corridor + (0,0,1)  ← 出口射线走 1.0 格最先打中的那一格（命中面 NORTH）
 *   support  = corridor.below() = B + (1,0,0) ← 平台上表面，火的落脚点
 *   两段合计 2.0 + 1.5 = 3.5 ≤ 4.5（原版方块交互距离）
 * </pre>
 * <p><b>为什么打火石的火落在 {@code corridor} 而不是 {@code target}：</b>
 * {@code FlintAndSteelItem#useOn} 点的是 {@code clickedPos}，火放在
 * {@code clickedPos.relative(clickedFace)}。命中面是 NORTH（-Z），所以火落在 target 的 -Z 邻格，
 * 也就是 {@code corridor}——它正好压在平台那一格上，{@code BaseFireBlock.canBePlacedAt} 的
 * 「脚下 {@code isFaceSturdy(UP)}」当场成立。这条判据同时排除了「火放到了被点格本身」这种实现分叉。
 *
 * <p><b>为什么水也落在 {@code corridor}：</b>{@code CrossPortalBucketSupport#pour} 的落点判据是
 * 「被点格可替换吗？可替换就倒在这里，否则倒进 {@code pos.relative(命中面)}」。
 * target 刻意放成<b>实心石头</b>（贴着它倒），于是水必须出现在 {@code target.relative(NORTH)} = corridor。
 * 若落点判据被写反，断言立刻变红。
 *
 * <h2>第三条用例：{@link CrossPortalUseOnContext#getLevel()} 必须是目标维度</h2>
 * <p>这条不是"顺手加一句断言"，而是该类存在的全部理由：{@code UseOnContext} 的
 * <b>3 参构造器</b>把 {@code level} 写死成 {@code player.level()}（源维度），第三方模组的
 * {@code onItemUseFirst} / 物品实现普遍拿 {@code context.getLevel()} 去读方块、取方块实体、生成实体——
 * 传源维度等于让它在<b>错误的世界</b>里操作同一组坐标：读到的方块是门这边的，写下去的也落在门这边，
 * 而且不报错。本类因为把玩家放在下界、目标放在主世界，可以用<b>对象同一性</b>
 * （{@code getLevel() == 目标 ServerLevel} 且 {@code != player.level()}）直接断言这件事，
 * 而不是只比对维度键。
 *
 * <h2>断言为什么抛 {@link GameTestAssertException}</h2>
 * <p>同目录多数用例的 {@code check} 抛 {@code AssertionError}。那是 {@link Error}，而
 * {@code GameTestInfo#tickInternal} 与 {@code #startTest} 都只 {@code catch (Exception)}——
 * 它会穿出整个 server tick、<b>直接崩掉 GameTestServer</b>，其余用例的结果一并丢失。
 * {@link GameTestAssertException} 是 {@link RuntimeException}，会被记成「该用例失败」而其余用例继续跑。
 * 断言强度没有任何放宽。
 *
 * <h2>每个用例一个独立 batch</h2>
 * <p>门表、{@code CrossPortalDiggingService.SESSIONS}、{@code CrossPortalContainerSession} 都是
 * <b>进程级静态状态</b>，而下界那几格更是所有跨维度用例共用的固定坐标；同一 batch 的 GameTest 是
 * <b>并行 tick</b> 的。三条用例分别是 {@code sableuseon1}/{@code sableuseon2}/{@code sableuseon3}，
 * 串行执行、读数可复现。
 *
 * <h2>清场纪律</h2>
 * <p>每个用例的 {@code finally} 做全套：结构内改过的三格清回空气 + 清掉落物 +
 * 还原探针方块 + 撤 region ticket + {@code CrossPortalDiggingService.reset()} +
 * {@code CrossPortalContainerSession.reset()} + {@code links.removePair(pairId)} + 丢弃玩家/通道。
 * 顺序是「先世界、后表、最后门」，任何一步抛异常后面的步骤仍会执行。
 * <p>{@code CrossPortalInteractionService.RECENT}（放置去重表）<b>不需要</b>清：三条用例全部
 * {@code place=false}，那张表只在放置成功后才写入。
 *
 * <h2>模板</h2>
 * <p>{@code @GameTest(template = "portal_platform")} 由 NeoForge 按<b>类名小写</b>加前缀，解析成
 * {@code aeroportal:crossportaluseonsablegametest.portal_platform}；资源目录里必须有同名 nbt
 * （{@code data/aeroportal/structure/crossportaluseonsablegametest.portal_platform.nbt}）。
 * 少了它会直接 {@code IllegalStateException: Missing test structure} 让整个 GameTestServer 崩掉。
 *
 * <h2>未覆盖（明确不在本轮范围，供后续开任务）</h2>
 * <ol>
 *   <li><b>真船载子层级门完全未覆盖。</b>本类不创建子层级、不放置载具，两端都是世界坐标端点。
 *       本轮沿用 {@code CrossPortalSableCrossDimGameTest} 的边界。</li>
 *   <li><b>缺口①：{@code remotePos} 对子层级目标是 plot 局部坐标，而 {@code exitPoint} 是世界坐标。</b>
 *       {@link CrossPortalReach} 会把两者相减，得到<b>百万级</b>的"出口段距离"，于是整条交互在
 *       {@code reach-exceeded} 处被<b>静默吞掉</b>（没有任何日志、客户端也不收拒绝原因）。
 *       子层级门一旦接上真实目标，这条必然先炸。</li>
 *   <li><b>缺口②：{@code RemoteBlockView} 不是 {@link Level}。</b>Sable 的 {@code clip} 覆写以
 *       {@code Level} 为形参/接收者，传 {@code RemoteBlockView} 时会退回原版 {@code Level#clip}，
 *       于是跨维度船门在客户端表现为 <b>remote-miss</b>（准星没有框、右键被 {@code ray-miss} 拒）。</li>
 * </ol>
 * <p>两条缺口的共同前提是「真的存在子层级里的门」，而本轮刻意不造真船，所以它们不会在本类里变红——
 * 它们是下一轮子层级任务的前置输入，不是本类的遗漏。
 */
@GameTestHolder("aeroportal")
public class CrossPortalUseOnSableGameTest {

    // ------------------------------------------------------------------
    // 几何常量
    // ------------------------------------------------------------------

    /** 两侧共用的宽度轴（+X）。法向 = {@code axisW x axisH} = +Z。 */
    private static final Vector3d AXIS_W = new Vector3d(1, 0, 0);

    /** 两侧共用的高度轴（+Y）。 */
    private static final Vector3d AXIS_H = new Vector3d(0, 1, 0);

    /** 门矩形尺寸：局部 u∈[0,WIDTH]、v∈[0,HEIGHT]。 */
    private static final double WIDTH = 2.0;
    private static final double HEIGHT = 3.0;

    /**
     * 源门（下界）原点：<b>近原点常量</b>，绝不能从 {@code helper.absolutePos(...)} 推导。
     *
     * <p>GameTest 把结构摆在 ±7.2M 这种随机坐标上，拿那组坐标去下界要同步生成一片极远区块
     * （冷世界里就是"CI 卡十几分钟"）。所以下界一侧一律用 (0,64,0) 附近，并显式 force-load 那个区块。
     */
    private static final int SRC_X = 0;
    private static final int SRC_Y = 64;
    private static final int SRC_Z = 0;

    /**
     * 眼位在<b>源门矩形内</b>的局部坐标。
     *
     * <p>{@code EYE_U=0.5} 映射到出口 {@code u'=W-0.5=1.5}，落在主世界方块列 {@code B.x+1} 的
     * 格内偏右处（不贴公共面）；{@code EYE_V=1.5} 落在 {@code B.y+1} 那一行的中线（B.y+1.5）。
     * 两个值都刻意避开方块边界：贴边界时原版 {@code clip} 命中哪一格不确定，断言会变成掷硬币。
     */
    private static final double EYE_U = 0.5;
    private static final double EYE_V = 1.5;

    /** 眼睛到源门面的距离（格）。与出口段 1.5 相加 = 3.5，仍在 {@code MAX_BLOCK_REACH}=4.5 内。 */
    private static final double ENTRY_DISTANCE = 2.0;

    /** 玩家眼位的绝对坐标（下界）。 */
    private static final double EYE_X = SRC_X + EYE_U;
    private static final double EYE_Y = SRC_Y + EYE_V;
    private static final double EYE_Z = SRC_Z + ENTRY_DISTANCE;

    /** 目标门 B 在结构里的原点（相对坐标）：{@code portal_platform} 是 5×5 的石头平台，y=0 一层。 */
    private static final BlockPos B_ORIGIN_RELATIVE = new BlockPos(1, 1, 1);

    /** {@code corridor} 相对 B 原点的偏移：出口点正落在它的最小 Z 边界上。 */
    private static final int CORRIDOR_DX = 1;
    private static final int CORRIDOR_DY = 1;
    private static final int CORRIDOR_DZ = 0;

    /** 出口射线的命中面：恒为 NORTH(-Z)。服务端 {@code targetsPos} 会连同朝向一起校验。 */
    private static final Direction HIT_FACE = Direction.NORTH;

    /**
     * payload 里的命中点（方块内部相对坐标）。
     *
     * <p>命中面是 NORTH，真实命中点就在 {@code z=0} 那一面上；服务端只用它决定朝向与放置细节，
     * 坐标与命中面才是判据，但取值必须落在方块内部/表面，否则 {@link BlockHitResult} 的语义就坏了。
     */
    private static final float HIT_X = 0.5F;
    private static final float HIT_Y = 0.5F;
    private static final float HIT_Z = 0.0F;

    /** 源门所在的下界区块（玩家与源门都在这一个区块里）。 */
    private static final ChunkPos SOURCE_CHUNK = new ChunkPos(0, 0);

    /** 探针方块：只用来证明源门区块真的加载且可写，位置远在门搜索盒之外。 */
    private static final BlockPos SOURCE_PROBE = new BlockPos(8, SRC_Y, 8);

    /**
     * 测试自建的区块票据类型。
     *
     * <p>两参 {@code TicketType.create(name, comparator)} 的 timeout 是 0（永不过期），
     * 比 {@code TicketType.PORTAL} 的 300 tick 超时更可控；比较器必须与 {@code PLAYER}/{@code FORCED}
     * 一致用 {@code ChunkPos::toLong}，否则同一个 key 会被当成两个条目。
     * <b>不用</b> {@code setChunkForced}：那会写进 {@code ForcedChunksSavedData} 落盘，
     * 下一次跑测试时区块在启动阶段就加载好了 ⇒ 本地绿、CI 红的热世界假绿。
     */
    private static final TicketType<ChunkPos> SOURCE_TICKET =
            TicketType.create("aeroportal_gametest_sable_useon_source", Comparator.comparingLong(ChunkPos::toLong));

    /** 浮点比较容差（格）：只用于「应当逐位相等」的量（端点原点、恒等姿态）。 */
    private static final double EPS = 1.0e-6;

    /**
     * 几何前提的容差（格）：进入距离 / 出口点 / 门面有符号距离。
     *
     * <p>这些量由 {@code float} 视线反解得到，噪声在 1e-7 量级；真正的映射错误至少差 0.5 格。
     */
    private static final double GEOMETRY_TOLERANCE = 1.0e-4;

    /** 方向分量的比较容差：视线由 float yaw 反解，横向分量在 1e-7 量级。 */
    private static final double DIR_EPS = 1.0e-4;

    // ------------------------------------------------------------------
    // 用例
    // ------------------------------------------------------------------

    /**
     * 跨维度（下界 → 主世界）隔门用<b>打火石</b>点实心方块：火必须出现在 {@code corridor}。
     *
     * <h2>断言链（每一步都是下一步的前提）</h2>
     * <ol>
     *   <li>结构内三格布置成 {@code support=DIRT / corridor=AIR / target=STONE} 并读回——布置不成功时
     *       后面的「方块没变」会变成假红；</li>
     *   <li>{@link #assertAimPremise} 自证几何：视线穿洞、出口点/方向与映射一致、触及预算成立、
     *       出口侧原版射线<b>正好命中 target 的 NORTH 面</b>。少了它，一次前提回归会表现成
     *       「火没点着」而不是一条能读出原因的失败；</li>
     *   <li>{@link #assertSableEnvironment} 自证「Sable 在场不影响世界坐标系端点的解析」；</li>
     *   <li>交互后：{@code corridor} 必须是 {@code minecraft:fire}，{@code target} 必须<b>还是石头</b>
     *       （打火石不改被点格）。</li>
     * </ol>
     *
     * <p><b>为什么火不是放在 target 上：</b>{@code FlintAndSteelItem#useOn} 把火放在
     * {@code clickedPos.relative(clickedFace)}。这条断言因此同时钉住了两件事：服务端真的把
     * <b>目标格与目标面</b>传进了 {@code useOn}，以及 {@link CrossPortalUseOnContext} 的
     * {@code getClickedPos()} 仍是「被点的那一格」（若它退化成 {@code BlockPlaceContext} 的
     * 相邻落点语义，火会落到 {@code corridor.relative(NORTH)}——另一格）。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 200, batch = "sableuseon1")
    public static void sableFlintIgnitesAcrossDimension(GameTestHelper helper) {
        Rig rig = openRig(helper);
        PlayerFixture player = null;
        try {
            ServerLevel overworld = rig.overworld();
            prepareCells(overworld, rig);

            player = openPlayer(helper, rig.nether(), "APSableUseOnFlint", EYE_X, EYE_Y, EYE_Z);
            check(player.player().level().dimension().equals(Level.NETHER),
                    "前提：玩家必须站在源维度（下界），实际 " + player.player().level().dimension().location()
                            + "——本类守的就是「源维度与目标维度不同」这条轴");
            assertSableEnvironment(rig);
            assertAimPremise(rig, player.player());

            player.player().setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.FLINT_AND_STEEL));
            CrossPortalInteractionService.handle(player.player(), interactPayload(rig));

            BlockState corridorState = overworld.getBlockState(rig.corridor());
            if (!corridorState.is(Blocks.FIRE)) {
                throw new GameTestAssertException("隔门打火石没有点着：corridor " + rig.corridor() + " 是 "
                        + corridorState + "（期望 minecraft:fire）；" + diagnose(rig, player.player()));
            }
            check(overworld.getBlockState(rig.target()).is(Blocks.STONE),
                    "打火石不该改被点格：target " + rig.target() + " 是 "
                            + overworld.getBlockState(rig.target()) + "（期望 minecraft:stone）");
            helper.succeed();
        } finally {
            if (player != null) {
                player.close();
            }
            closeRig(helper, rig);
        }
    }

    /**
     * 跨维度（下界 → 主世界）隔门用<b>水桶</b>倒水：水必须是 {@code corridor} 上的<b>液体源</b>，
     * 且手上换成空桶。
     *
     * <h2>为什么目标维度必须是主世界（这条最容易被"顺手改回去"改坏）</h2>
     * <p>{@code BucketItem#emptyContents} 里有一支
     * {@code level.dimensionType().ultraWarm() && content.is(FluidTags.WATER)}：它<b>只熄灭、不放置</b>，
     * 然后返回 {@code true}。所以朝下界倒水永远是「交互成功、方块没变、桶换空桶」。
     * 若哪天有人把本类的源/目标方向改回参考夹具那样（玩家在主世界、目标在下界），
     * 这条断言会稳定变红，而红的原因在<b>原版</b>，不在本模组——类注释与这里的说明就是给那一刻的提示。
     *
     * <h2>三条断言缺一不可</h2>
     * <ol>
     *   <li>液体真的出现在<b>落点</b>（不是被点格、也不是别的邻格）——钉住 {@code pour()} 的落点判据；</li>
     *   <li>落点是<b>液体源</b>（{@code isSource()}）——流动水同样"是 water"，只断言
     *       {@code is(Blocks.WATER)} 会让"倒出半格流动水"也变绿；</li>
     *   <li>手上换成空桶——这条同时证明整条 {@code tryUse} 真的跑完了（{@code createFilledResult}
     *       在最后一步），而不是「方块被别的路径改了、桶其实没动」。</li>
     * </ol>
     * <p>被点的石头必须<b>原样还在</b>：它若被替换，说明落点判据把 {@code canBeReplaced} 用反了。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 200, batch = "sableuseon2")
    public static void sableWaterBucketPlaces(GameTestHelper helper) {
        Rig rig = openRig(helper);
        PlayerFixture player = null;
        try {
            ServerLevel overworld = rig.overworld();
            prepareCells(overworld, rig);

            player = openPlayer(helper, rig.nether(), "APSableUseOnBucket", EYE_X, EYE_Y, EYE_Z);
            check(player.player().level().dimension().equals(Level.NETHER),
                    "前提：玩家必须站在源维度（下界），实际 " + player.player().level().dimension().location());
            assertSableEnvironment(rig);
            assertAimPremise(rig, player.player());

            check(overworld.getBlockState(rig.corridor()).isAir(),
                    "前提：落点 " + rig.corridor() + " 必须是空气，实际 "
                            + overworld.getBlockState(rig.corridor()) + "（否则倒不进去，本条用例失去意义）");
            player.player().setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.WATER_BUCKET));

            CrossPortalInteractionService.handle(player.player(), interactPayload(rig));

            BlockState landed = overworld.getBlockState(rig.corridor());
            if (!landed.is(Blocks.WATER)) {
                throw new GameTestAssertException("隔门倒水没有落地：落点 " + rig.corridor() + " 是 " + landed
                        + "（期望 minecraft:water）。注意：若目标维度是下界，"
                        + "BucketItem#emptyContents 的 ultraWarm 分支只会熄灭不会放水；"
                        + diagnose(rig, player.player()));
            }
            check(landed.getFluidState().isSource(),
                    "落点必须是液体源（LEVEL=0），实际流体 " + landed.getFluidState()
                            + "——倒出的是流动水，玩家舀不起来");
            check(overworld.getBlockState(rig.target()).is(Blocks.STONE),
                    "被点的支撑格 " + rig.target() + " 不该被替换，实际 "
                            + overworld.getBlockState(rig.target())
                            + "——pour() 的 canBeReplaced 判据用反了");
            check(player.player().getMainHandItem().is(Items.BUCKET),
                    "生存模式倒完水，手上应变成空桶 minecraft:bucket，实际 "
                            + player.player().getMainHandItem());
            check(player.player().getMainHandItem().getCount() == 1,
                    "倒完水手上应正好 1 个空桶，实际 " + player.player().getMainHandItem().getCount());
            helper.succeed();
        } finally {
            if (player != null) {
                player.close();
            }
            closeRig(helper, rig);
        }
    }

    /**
     * {@link CrossPortalUseOnContext#getLevel()} 必须是<b>目标维度</b>的 {@link ServerLevel} 本体，
     * 而不是玩家所在的源维度。
     *
     * <h2>为什么这条能断言"对象同一性"而不是只比维度键</h2>
     * <p>本类的玩家在下界、目标格在主世界，两者是不同的 {@code ServerLevel} 实例。于是
     * {@code ctx.getLevel() == 目标 ServerLevel} 与 {@code ctx.getLevel() != player.level()}
     * 可以同时断言——只比 {@code dimension()} 的话，两个维度键本来就不同，断言仍然成立，
     * 但读不出"服务端有没有把 player.level() 传进来"这层意思。同一性断言把它变成不可混淆的事实。
     *
     * <h2>四组证据，缺一条就会退化成空断言</h2>
     * <ol>
     *   <li><b>正向</b>：{@code ctx.getLevel()} 与目标 {@code ServerLevel} 是同一个对象，
     *       且 {@code dimension()} 是主世界；</li>
     *   <li><b>负向对照</b>：原版 {@code UseOnContext} 的 <b>3 参</b>构造器把 level 写死成
     *       {@code player.level()}（下界）——这正是本类要绕开的坑，必须当场证明它确实错；</li>
     *   <li><b>{@code getClickedPos()} 语义</b>：必须是被点的那一格；而 {@code BlockPlaceContext}
     *       在 {@code replaceClicked == false}（石头）时给出 {@code pos.relative(face)}，差一格。
     *       这条是「打火石点不燃 / 骨粉催不动」类缺陷的根因，必须钉住；</li>
     *   <li><b>朝向来自过门后的视线</b>：{@code getHorizontalDirection()} 必须是 +Z（SOUTH）、
     *       {@code getRotation()} 必须是 0° 附近，而不是玩家真实朝向（-Z / 180°）。</li>
     * </ol>
     */
    @GameTest(template = "portal_platform", timeoutTicks = 200, batch = "sableuseon3")
    public static void sableUseOnContextUsesTargetLevel(GameTestHelper helper) {
        Rig rig = openRig(helper);
        PlayerFixture player = null;
        try {
            ServerLevel overworld = rig.overworld();
            prepareCells(overworld, rig);

            player = openPlayer(helper, rig.nether(), "APSableUseOnContext", EYE_X, EYE_Y, EYE_Z);
            ServerPlayer sp = player.player();
            check(sp.level().dimension().equals(Level.NETHER),
                    "前提：玩家必须站在源维度（下界），实际 " + sp.level().dimension().location()
                            + "——源/目标必须是两个不同的 ServerLevel 实例，本条才有判别力");

            CrossPortalRay.Hit hit = assertAimPremise(rig, sp);

            // 与服务端 execute() 里逐字同构：命中结果来自远端射线，rotatedLook 取出口方向。
            BlockPos target = rig.target();
            BlockHitResult hitResult = new BlockHitResult(
                    new Vec3(target.getX() + HIT_X, target.getY() + HIT_Y, target.getZ() + HIT_Z),
                    HIT_FACE, target, false);
            ItemStack stack = new ItemStack(Items.FLINT_AND_STEEL);
            CrossPortalUseOnContext ctx = new CrossPortalUseOnContext(
                    overworld, sp, InteractionHand.MAIN_HAND, stack, hitResult, hit.exitDirection());

            // ① 正向：level 就是目标维度那个 ServerLevel 本体
            check(ctx.getLevel() == overworld,
                    "CrossPortalUseOnContext#getLevel() 必须是目标 ServerLevel 本体（同一性），实际 "
                            + describeLevel(ctx.getLevel()) + "，期望 " + describeLevel(overworld));
            check(ctx.getLevel().dimension().equals(Level.OVERWORLD),
                    "CrossPortalUseOnContext#getLevel() 的维度必须是目标维度 minecraft:overworld，实际 "
                            + ctx.getLevel().dimension().location());
            check(ctx.getLevel() != sp.level(),
                    "CrossPortalUseOnContext#getLevel() 不能是玩家所在的源维度（下界）——"
                            + "5 参构造器的第一个参数必须是目标维度，3 参构造器会把 level 写死成 player.level()");

            // ② 负向对照：原版 3 参构造器确实是错的（这就是本类存在的理由）
            UseOnContext legacy = new UseOnContext(sp, InteractionHand.MAIN_HAND, hitResult);
            check(legacy.getLevel() == sp.level(),
                    "对照：UseOnContext(Player,Hand,Hit) 应把 level 写死成 player.level()（下界），实际 "
                            + describeLevel(legacy.getLevel()));
            check(legacy.getLevel() != overworld,
                    "对照：3 参 UseOnContext 不可能是目标维度（否则本类的正向断言没有判别力）");

            // ③ getClickedPos 语义：被点格 vs BlockPlaceContext 的相邻落点
            check(ctx.getClickedPos().equals(target),
                    "getClickedPos() 必须是被点的那一格 " + target + "，实际 " + ctx.getClickedPos()
                            + "——退回相邻落点会让打火石/骨粉/斧头全部作用到隔壁格");
            BlockPlaceContext placeCtx = new BlockPlaceContext(
                    overworld, sp, InteractionHand.MAIN_HAND, stack, hitResult);
            check(placeCtx.getClickedPos().equals(rig.corridor()),
                    "对照：BlockPlaceContext 在 replaceClicked=false 时落点应是相邻格 " + rig.corridor()
                            + "，实际 " + placeCtx.getClickedPos() + "（前提：target 必须是不可替换的实心方块）");
            check(!placeCtx.getClickedPos().equals(ctx.getClickedPos()),
                    "对照：两种上下文的 getClickedPos 必须差一格，否则本类的分流断言没有意义");

            // ④ 朝向来自过门后的视线（+Z / 0°），不是玩家真实朝向（-Z / 180°）
            check(ctx.getHorizontalDirection() == Direction.SOUTH,
                    "getHorizontalDirection() 必须来自过门后的视线（+Z ⇒ SOUTH），实际 "
                            + ctx.getHorizontalDirection() + "（玩家真实朝向是 NORTH）");
            check(Math.abs(ctx.getRotation()) < 1.0e-3,
                    "getRotation() 必须来自过门后的视线（+Z ⇒ 0°），实际 " + ctx.getRotation()
                            + "（玩家真实 yaw 是 180°）");
            helper.succeed();
        } finally {
            if (player != null) {
                player.close();
            }
            closeRig(helper, rig);
        }
    }

    // ------------------------------------------------------------------
    // Sable 环境断言（本类的存在理由）
    // ------------------------------------------------------------------

    /**
     * 自证「Sable 在场不改变世界坐标系端点的解析结果，且缺姿态时 resolve 不抛异常」。
     *
     * <h2>三件事合起来才有判别力</h2>
     * <ol>
     *   <li><b>companion 自检</b>：{@code SableCompat.companionProbe()} 只允许是 {@code ok}
     *       （Sable 在场且接得上）或 {@code sable-absent}（没装）。任何 {@code failed:*} /
     *       {@code companion-null} 都意味着「装了 Sable 但 companion 调不通」——那会让船载门静默降级到
     *       恒等姿态，是 {@code -PsableMod} 回归里最该先发现的一类失效。本断言<b>不依赖 Sable 的具体行为</b>，
     *       只依赖「要么不在场，要么接得上」；</li>
     *   <li><b>世界端点</b>：两端 {@code space()} 必须是 {@link FrameSpace.World}，
     *       {@code provider.poseOf(World)} 必须是恒等姿态，且 {@code resolve} 出的原点必须与端点
     *       {@code localOrigin} <b>逐位相等</b>。跨维度两端都是 World，本就不该触碰 Sable 姿态；</li>
     *   <li><b>缺姿态降级</b>：拿一个<b>索引里不存在</b>的子层级 UUID 再解析一次。Sable 在场时这会真的
     *       走到 {@code SableCompat.poseOfSubLevel}（CACHE 里没有 ⇒ 返回 empty），不在场时
     *       {@code isAvailable()} 直接短路。两条路都必须正常返回<b>恒等几何</b>而不是抛异常，
     *       因为 {@code CrossPortalInteractionService#resolve} 用 {@code catch (RuntimeException)}
     *       兜住「几何解析失败」——一旦它变成 Error 或换了异常类型，那道兜底就失效了。</li>
     * </ol>
     *
     * <p><b>副作用说明</b>：第 3 条会向 {@code SableCompat.MISS_HINTS} 记一条有界负缓存并置一次
     * {@code missPending}（下一次 {@code refresh} 多跑一次全量回扫）。两者都是设计内的降级信号，
     * 在没有任何子层级的 GameTest 世界里回扫是空操作。
     */
    private static void assertSableEnvironment(Rig rig) {
        final String probe = SableCompat.companionProbe();
        check("ok".equals(probe) || "sable-absent".equals(probe),
                "SableCompat 自检异常：companionProbe()=" + probe
                        + "（普通环境应为 sable-absent，-PsableMod 下应为 ok）。"
                        + "既非 sable-absent 也非 ok 说明 Sable 在场但 companion 接不上——"
                        + "船载门会静默降级到恒等姿态。当前 " + SableCompat.describe());

        PortalLink link = rig.pair().forward();
        check(link.a().space() instanceof FrameSpace.World && link.b().space() instanceof FrameSpace.World,
                "前提：本用例两端都应是世界坐标系（FrameSpace.World），实际 a=" + link.a().space()
                        + " b=" + link.b().space() + "——跨维度 World 端点不应触碰 Sable 姿态");

        PortalFrameProvider provider = rig.links().frameProvider();
        Optional<Pose> worldPose = provider.poseOf(FrameSpace.World.INSTANCE);
        check(worldPose.isPresent(),
                "前提：世界坐标系必须解析出恒等姿态，实际 empty（frame provider 实现变了？）");
        Pose identity = worldPose.get();
        check(near(identity.position().x, 0.0) && near(identity.position().y, 0.0)
                        && near(identity.position().z, 0.0) && near(identity.rotation().w, 1.0),
                "前提：世界坐标系的姿态必须是恒等（position=" + fmt(identity.position())
                        + " rotation.w=" + identity.rotation().w + "）");

        PortalGeometry a = resolveOrFail(link.a(), provider, "源门（下界）");
        PortalGeometry b = resolveOrFail(link.b(), provider, "目标门（主世界）");
        check(near(a.origin().x, SRC_X) && near(a.origin().y, SRC_Y) && near(a.origin().z, SRC_Z),
                "源门的解析原点应逐位等于端点 localOrigin (" + SRC_X + "," + SRC_Y + "," + SRC_Z
                        + ")（恒等姿态 ⇒ 不发生任何变换），实际 " + fmt(a.origin())
                        + "；companionProbe=" + probe);
        Vector3d expectedB = new Vector3d(rig.bOrigin().getX(), rig.bOrigin().getY(), rig.bOrigin().getZ());
        check(near(b.origin().x, expectedB.x) && near(b.origin().y, expectedB.y)
                        && near(b.origin().z, expectedB.z),
                "目标门的解析原点应逐位等于端点 localOrigin " + fmt(expectedB) + "，实际 " + fmt(b.origin())
                        + "；companionProbe=" + probe);

        // 缺姿态降级：索引里不存在的子层级 UUID 必须解析成恒等几何，而不是抛异常。
        UUID unknown = UUID.randomUUID();
        Vector3d local = new Vector3d(1.0, 2.0, 3.0);
        PortalGeometry degraded = resolveOrFail(
                PortalEndpoint.onSubLevel(unknown, local, AXIS_W, AXIS_H, WIDTH, HEIGHT), provider,
                "缺姿态的子层级端点 " + unknown);
        check(near(degraded.origin().x, local.x) && near(degraded.origin().y, local.y)
                        && near(degraded.origin().z, local.z),
                "缺姿态的子层级端点没有按恒等姿态降级：localOrigin=" + fmt(local)
                        + "，解析出的原点 " + fmt(degraded.origin())
                        + "。PortalEndpoint#resolve 的契约是「查不到姿态就 orElse(Pose.IDENTITY)」，"
                        + "服务端的 geometry-broken 兜底依赖这一点；companionProbe=" + probe);
    }

    /**
     * {@code resolve} 的异常被转成<b>该用例失败</b>而不是穿出 server tick。
     *
     * <p>这一步本身就是被验证的契约：Sable 在场时 {@code poseOfSubLevel} 会真的去碰 companion，
     * 任何未降级的异常都会在这里现形（而不是在实机上表现成「隔门右键毫无反应」）。
     */
    private static PortalGeometry resolveOrFail(PortalEndpoint endpoint, PortalFrameProvider provider,
                                                String what) {
        try {
            return endpoint.resolve(provider);
        } catch (RuntimeException | Error broken) {
            throw new GameTestAssertException(what + " 的 resolve 抛了异常：" + broken
                    + "——Sable 在场或缺姿态时都必须按恒等姿态降级，不能抛");
        }
    }

    // ------------------------------------------------------------------
    // 门对与结构内格子
    // ------------------------------------------------------------------

    /**
     * 一套夹具：一对跨维度门（源在下界近原点、目标在主世界结构内）+ 三个被改动的结构内格子。
     *
     * <p>{@code bOrigin} 是目标门的世界原点；{@code corridor} 是出口点所在格（火/水的落点），
     * {@code target} 是被点格，{@code support} 是 corridor 脚下的支撑格（火的落脚点）。
     */
    private record Rig(ServerLevel overworld, ServerLevel nether, PortalLinkManager links,
                       PortalLinkManager.PortalPair pair, BlockPos bOrigin, BlockPos corridor,
                       BlockPos target, BlockPos support) {
    }

    /**
     * 建门对 + 把源门所在的下界区块抬到可用状态 + 用探针方块自证。
     *
     * <p>失败时自己先把已经建好的东西（票据、探针）收干净再抛：这个工厂在用例的 {@code try} 之外被调用，
     * 调用方拿不到半成品夹具，也就不可能替它清场。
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

        // 1) 显式生成源门区块（玩家与源门都在这一个区块里）。
        nether.getChunk(SOURCE_CHUNK.x, SOURCE_CHUNK.z);
        // 2) region ticket：33 - distance = 31 → entity-ticking；只在内存里生效，不写盘。
        nether.getChunkSource().addRegionTicket(SOURCE_TICKET, SOURCE_CHUNK, 2, SOURCE_CHUNK);

        try {
            // 3) 探针方块自证：区块真的加载且可写。读不回来就直接失败，
            //    否则玩家会被加进一个没有加载的区块，后面所有读数都不可信。
            nether.setBlockAndUpdate(SOURCE_PROBE, Blocks.STONE.defaultBlockState());
            check(nether.isLoaded(SOURCE_PROBE) && nether.getBlockState(SOURCE_PROBE).is(Blocks.STONE),
                    "下界探针方块写不进去 → 源门区块没有真正加载，跨维度用例的前提不成立："
                            + describe(nether, SOURCE_PROBE));

            BlockPos bOrigin = helper.absolutePos(B_ORIGIN_RELATIVE);
            BlockPos corridor = bOrigin.offset(CORRIDOR_DX, CORRIDOR_DY, CORRIDOR_DZ);
            BlockPos target = corridor.offset(0, 0, 1);
            BlockPos support = corridor.below();
            // 前提：目标格必须落在已加载区块里。格子全在结构 5x5 足迹内（Y 不参与区块键），
            // 所以这句话恒成立；一旦不成立说明几何跑出结构足迹了。
            check(overworld.isLoaded(corridor) && overworld.isLoaded(target),
                    "前提：目标格所在区块未加载 corridor=" + corridor + " target=" + target
                            + "（夹具几何跑出结构足迹了）");

            Vector3d sourceOrigin = new Vector3d(SRC_X, SRC_Y, SRC_Z);
            Vector3d targetOrigin = new Vector3d(bOrigin.getX(), bOrigin.getY(), bOrigin.getZ());
            PortalLinkManager.PortalPair pair = links.createPair(
                    PortalEndpoint.world(sourceOrigin, AXIS_W, AXIS_H, WIDTH, HEIGHT),
                    PortalEndpoint.world(targetOrigin, AXIS_W, AXIS_H, WIDTH, HEIGHT),
                    nether.dimension(), overworld.dimension());

            return new Rig(overworld, nether, links, pair, bOrigin, corridor, target, support);
        } catch (RuntimeException | Error failure) {
            nether.setBlockAndUpdate(SOURCE_PROBE, Blocks.AIR.defaultBlockState());
            nether.getChunkSource().removeRegionTicket(SOURCE_TICKET, SOURCE_CHUNK, 2, SOURCE_CHUNK);
            throw failure;
        }
    }

    /**
     * 布置结构内三格并读回。
     *
     * <p>{@code support=DIRT} 是<b>火</b>的存活前提（{@code FireBlock#canSurvive} 要求脚下
     * {@code isFaceSturdy(UP)}）；{@code target=STONE} 同时满足两件事——出口侧原版射线能打到
     * 它的 NORTH 面（空气打不出命中），且它<b>不可替换</b>（于是 {@code pour()} 必须顺延到 corridor，
     * 打火石也必须把火放到 corridor）。两者都用 {@code setBlockAndUpdate} 显式写入，
     * 不依赖 NBT 模板里那一层到底是什么方块。
     */
    private static void prepareCells(ServerLevel level, Rig rig) {
        level.setBlockAndUpdate(rig.support(), Blocks.DIRT.defaultBlockState());
        level.setBlockAndUpdate(rig.corridor(), Blocks.AIR.defaultBlockState());
        level.setBlockAndUpdate(rig.target(), Blocks.STONE.defaultBlockState());
        check(level.getBlockState(rig.support()).is(Blocks.DIRT),
                "前提：支撑格没保持 DIRT（" + describe(level, rig.support()) + "）");
        check(level.getBlockState(rig.corridor()).isAir(),
                "前提：落点没保持空气（" + describe(level, rig.corridor()) + "）");
        check(level.getBlockState(rig.target()).is(Blocks.STONE),
                "前提：被点格没保持 STONE（" + describe(level, rig.target()) + "）");
    }

    /**
     * 清场：结构内三格还原成空气、清掉落物、还原探针、撤票、解链、丢会话表。
     *
     * <p>顺序刻意是「先世界、后表、最后门」：任何一步抛异常，后面的步骤仍然会被执行
     * （层层 {@code finally}），不会因为一次清理失败就把门或假玩家留在这个服务端里。
     */
    private static void closeRig(GameTestHelper helper, Rig rig) {
        try {
            ServerLevel overworld = rig.overworld();
            for (BlockPos pos : new BlockPos[]{rig.corridor(), rig.target(), rig.support()}) {
                overworld.setBlockAndUpdate(pos, Blocks.AIR.defaultBlockState());
            }
            // 火/水本身不产生掉落，但门内交互历史上会 spawn ItemEntity；一并清掉，
            // 一颗掉在结构附近的方块会活到 5 分钟后，还会出现在后续用例的实体查询里。
            clearDrops(overworld, rig.target());

            ServerLevel nether = rig.nether();
            nether.setBlockAndUpdate(SOURCE_PROBE, Blocks.AIR.defaultBlockState());
            nether.getChunkSource().removeRegionTicket(SOURCE_TICKET, SOURCE_CHUNK, 2, SOURCE_CHUNK);
        } finally {
            try {
                rig.links().removePair(rig.pair().pairId());
            } finally {
                resetServices();
            }
        }
    }

    // ------------------------------------------------------------------
    // 几何前提自证
    // ------------------------------------------------------------------

    /**
     * 自证「这条几何让服务端六道校验全通过」，并返回穿门命中结果。
     *
     * <p>全部用与服务端<b>同一份数学</b>算出来（{@link CrossPortalRay} / {@link CrossPortalReach} /
     * 同一条 {@code level.clip}），所以它证明的是「夹具让服务端可能接受」，而不是「服务端接受了」——
     * 后者由各用例自己的方块断言负责。一旦失败，日志能区分「夹具坏了」与「产品坏了」。
     */
    private static CrossPortalRay.Hit assertAimPremise(Rig rig, ServerPlayer player) {
        ServerLevel overworld = rig.overworld();
        double reach = CrossPortalReach.clampLimit(player.blockInteractionRange());
        Vector3d eye = eyeOf(player);
        Vector3d look = lookOf(player);

        PortalGeometry a = rig.pair().forward().a().resolve(rig.links().frameProvider());
        PortalGeometry b = rig.pair().forward().b().resolve(rig.links().frameProvider());
        Optional<CrossPortalRay.Hit> maybe = CrossPortalRay.find(rig.pair().forward(), true, a, b,
                eye, look, reach);
        check(maybe.isPresent(),
                "前提：视线没有穿过源门洞（eye=" + fmt(eye) + " look=" + fmt(look)
                        + " src.origin=" + fmt(a.origin()) + " dst.origin=" + fmt(b.origin())
                        + " maxReach=" + reach + "）");
        CrossPortalRay.Hit hit = maybe.get();

        check(near(hit.entryDistance(), ENTRY_DISTANCE, GEOMETRY_TOLERANCE),
                "前提：眼睛到源门面应为 " + ENTRY_DISTANCE + " 格，实际 " + hit.entryDistance());

        // 刚性映射的三个不变式（全部用几何量表述，不写死任何格数）：
        //   出口点 = B 原点 + (W-EYE_U, EYE_V, 0) —— 横向位置由 (W-u) 与 +X 宽度轴决定；
        //   出口点的 z 必须逐位等于 B 原点的 z —— 门面是零厚度薄片，d'=0；
        //   出口方向的法向分量取反（-Z ⇒ +Z）。
        Vector3d expectedExit = new Vector3d(
                rig.bOrigin().getX() + (WIDTH - EYE_U),
                rig.bOrigin().getY() + EYE_V,
                rig.bOrigin().getZ());
        check(near(hit.exitPoint().x, expectedExit.x, GEOMETRY_TOLERANCE)
                        && near(hit.exitPoint().y, expectedExit.y, GEOMETRY_TOLERANCE)
                        && near(hit.exitPoint().z, expectedExit.z, GEOMETRY_TOLERANCE),
                "前提：出口点应为 " + fmt(expectedExit) + "，实际 " + fmt(hit.exitPoint())
                        + "（映射 (u,v,d)->(W-u,v,-d) 或门对朝向变了？）");
        check(near(b.signedDistance(hit.exitPoint()), 0.0, GEOMETRY_TOLERANCE),
                "前提：出口点必须落在目标门平面上，实际有符号距离 "
                        + b.signedDistance(hit.exitPoint()));

        Vector3d exitDir = hit.exitDirection();
        check(Math.abs(exitDir.x) < DIR_EPS && Math.abs(exitDir.y) < DIR_EPS && exitDir.z > 0.5,
                "前提：出口方向应为 +Z（法向分量取反），实际 " + fmt(exitDir));

        CrossPortalReach.Budget budget = CrossPortalReach.evaluate(eye, hit.entryPoint(), hit.exitPoint(),
                centerOf(rig.target()), reach);
        check(budget.ok(), "前提：触及预算不成立 (entry=" + budget.entryDistance()
                + ", exit=" + budget.exitDistance() + ", limit=" + budget.limit() + ")"
                + "（两段都必须 <= 上限，且两段之和 <= 上限）");

        BlockHitResult clip = clipExit(overworld, player, hit);
        check(clip.getType() == HitResult.Type.BLOCK && clip.getBlockPos().equals(rig.target()),
                "前提：出口射线没有命中目标格 " + rig.target() + "，实际 " + clip.getType()
                        + " @ " + clip.getBlockPos()
                        + "（射线 " + fmt(hit.exitPoint()) + " → "
                        + fmt(vec(hit.exitPoint()).add(vec(hit.exitDirection())
                        .scale(Math.max(0.0, hit.remainingReach())))) + "）");
        check(clip.getDirection() == HIT_FACE,
                "前提：出口射线的命中面应为 " + HIT_FACE + "，实际 " + clip.getDirection()
                        + "——targetsPos() 会因朝向不符而拒绝");
        return hit;
    }

    /** 出口侧的原版方块射线：与服务端 {@code targetsPos} 第一遍完全同一段代码。 */
    private static BlockHitResult clipExit(ServerLevel level, ServerPlayer player, CrossPortalRay.Hit hit) {
        Vec3 from = vec(hit.exitPoint());
        Vec3 to = from.add(vec(hit.exitDirection()).scale(Math.max(0.0, hit.remainingReach())));
        return level.clip(new ClipContext(from, to, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
    }

    // ------------------------------------------------------------------
    // payload
    // ------------------------------------------------------------------

    /**
     * 一条「对已放置方块使用物品」的 payload：{@code place=false}（交互分支），主手，命中目标格 NORTH 面。
     *
     * <p>{@code place} 必须是 false：本类三条用例全部走 {@code interact()}（第 ①→④ 步），
     * 而不是 {@code place()} 那条会写 {@code CrossPortalInteractionService.RECENT} 的分支。
     */
    private static CrossPortalInteractPayload interactPayload(Rig rig) {
        return new CrossPortalInteractPayload(rig.pair().forward().id(), true, rig.target(), HIT_FACE,
                HIT_X, HIT_Y, HIT_Z, false, false);
    }

    // ------------------------------------------------------------------
    // 真实 ServerPlayer 夹具（源维度 = 下界）
    // ------------------------------------------------------------------

    /**
     * 一个「够用」的真实 {@link ServerPlayer}，逐行照抄 {@code PortalTeleportGameTest#predictionFixture}：
     * {@code ServerPlayer} + {@code EmbeddedChannel} + {@code NetworkRegistry.configureMockConnection}
     * （模拟完成协商的 modded 客户端，否则真实追踪包会在 {@code checkPacket} 处失败）+
     * {@code ServerGamePacketListenerImpl} + {@code addNewPlayer}，然后 {@code listener.tick()} 并清包
     * （丢掉原版那一次隐式位置重置）。
     *
     * <p>与参考夹具的唯一差别是 {@code level} 可以是<b>下界</b>：本类需要玩家站在源维度、
     * 目标格在另一个维度，才能让 {@code getLevel()} 的同一性断言有判别力。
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
            player.setYRot(180.0F);   // yaw 180 = 朝 -Z，正对法向 +Z 的源门面（进入侧）
            player.setXRot(0.0F);     // 水平视线，v 才等于 eyeY 与门原点的高度差
            player.setNoGravity(true);
            player.setDeltaMovement(0.0, 0.0, 0.0);
            check(!player.gameMode.isCreative() && !player.isSpectator(),
                    "夹具前提：这条链路必须在原版生存语义下成立（打火石消耗耐久、水桶换成空桶），"
                            + "实际 gameMode=" + player.gameMode.getGameModeForPlayer());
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
            this.packets.add(packet);
        }
    }

    // ------------------------------------------------------------------
    // 小工具
    // ------------------------------------------------------------------

    /**
     * 带消息的断言。
     *
     * <p>抛 {@link GameTestAssertException}（{@link RuntimeException}）而不是 {@link AssertionError}：
     * 后者是 {@link Error}，会穿出 {@code GameTestInfo#tickInternal} 的 {@code catch (Exception)}，
     * <b>崩掉整个 GameTestServer</b>。也不直接用 {@code helper.assertTrue}：它的重载在不同版本间
     * 不一致（第二个参数有时是「失败前等待的 tick 数」而不是消息），传字符串会编译失败。
     */
    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new GameTestAssertException(message);
        }
    }

    /** 失败信息用的方块读数：维度 + 坐标 + 状态 + 是否已加载。 */
    private static String describe(ServerLevel level, BlockPos pos) {
        return level.dimension().location() + " " + pos.toShortString() + " -> "
                + level.getBlockState(pos) + "（loaded=" + level.isLoaded(pos) + "）";
    }

    /** 失败信息用的维度读数（带对象身份，便于区分"同一维度不同实例"这类问题）。 */
    private static String describeLevel(Level level) {
        return level.dimension().location() + "@" + Integer.toHexString(System.identityHashCode(level));
    }

    private static String fmt(Vector3d vector) {
        return String.format("(%.3f,%.3f,%.3f)", vector.x, vector.y, vector.z);
    }

    private static String fmt(Vec3 vector) {
        return String.format("(%.3f,%.3f,%.3f)", vector.x, vector.y, vector.z);
    }

    private static boolean near(double actual, double expected) {
        return Math.abs(actual - expected) <= EPS;
    }

    /**
     * 带容差的几何比较。
     *
     * <p>「格数」类前提（进入距离、出口点、门面有符号距离）都是从 float 视线反解出来的，
     * 噪声在 1e-7 量级；用 {@link #EPS} 判它们会把一次浮点抖动误判成「夹具坏了」。
     * 真正的映射错误至少差 0.5 格，所以 1e-4 的容差不会有任何判别力损失。
     */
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

    /** 清掉两张按玩家存的静态表：任何一张留着都会污染后续用例（门表由夹具负责）。 */
    private static void resetServices() {
        CrossPortalDiggingService.reset();
        CrossPortalContainerSession.reset();
    }

    /** 清掉某一格附近的掉落物。 */
    private static void clearDrops(ServerLevel level, BlockPos center) {
        AABB box = new AABB(center).inflate(8.0);
        for (ItemEntity item : level.getEntitiesOfClass(ItemEntity.class, box)) {
            item.discard();
        }
    }

    /**
     * 失败时的诊断读数：把「哪一环没通」一次性摊开。
     *
     * <p>隔门交互的失败形态都是「方块没变」，而至少有三类完全不同的成因（门没了 / 射线没穿门 /
     * 预算被拒 / 出口射线没打到上报格 / 目标维度写错）。只报「期望 fire 实际 air」无法归因，
     * 所以这里把玩家眼位、视线、触及上限、门是否还在、几何解析结果、射线是否命中、三格方块状态
     * 一起塞进失败信息。
     */
    private static String diagnose(Rig rig, ServerPlayer player) {
        StringBuilder sb = new StringBuilder("诊断：");
        sb.append("playerDim=").append(player.level().dimension().location())
                .append(" eye=").append(fmt(player.getEyePosition()))
                .append(" look=").append(fmt(player.getLookAngle()))
                .append(" reach=").append(CrossPortalReach.clampLimit(player.blockInteractionRange()))
                .append(" linkPresent=").append(rig.links().get(rig.pair().forward().id()).isPresent());
        try {
            PortalGeometry a = rig.pair().forward().a().resolve(rig.links().frameProvider());
            PortalGeometry b = rig.pair().forward().b().resolve(rig.links().frameProvider());
            sb.append(" aOrigin=").append(fmt(a.origin())).append(" bOrigin=").append(fmt(b.origin()));
            sb.append(" rayHit=").append(CrossPortalRay.find(rig.pair().forward(), true, a, b,
                    eyeOf(player), lookOf(player),
                    CrossPortalReach.clampLimit(player.blockInteractionRange())).isPresent());
        } catch (RuntimeException broken) {
            sb.append(" geometryBroken=").append(broken);
        }
        sb.append(" corridor=").append(describe(rig.overworld(), rig.corridor()))
                .append(" target=").append(describe(rig.overworld(), rig.target()))
                .append(" support=").append(describe(rig.overworld(), rig.support()));
        return sb.toString();
    }
}
