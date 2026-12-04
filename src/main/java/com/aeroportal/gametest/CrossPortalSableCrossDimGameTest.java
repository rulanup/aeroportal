package com.aeroportal.gametest;

import com.aeroportal.AeroPortals;
import com.aeroportal.compat.SableCompat;
import com.aeroportal.net.CrossPortalDigPayload;
import com.aeroportal.net.CrossPortalInteractPayload;
import com.aeroportal.net.DigPhase;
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
 * 隔门操作的回归：<b>普通环境</b>与 {@code -PsableMod} 环境都必须绿。
 *
 * <h2>本类守的是「环境差异」这条轴，不是「功能是否正确」</h2>
 * <p>隔门放置与挖掘的正确性已由 {@code CrossPortalCrossDimensionGameTest} /
 * {@code CrossPortalCrossDimIdempotencyGameTest} / {@code CrossPortalDiggingGameTest} 等用例钉住。
 * 本类只回答一个额外问题：<b>装了 Sable（物理子层级库）之后，这些链路还是不是同一条</b>。
 * 之所以需要单独一条用例，是因为 Sable 会改写世界里的实体/载具语义，并把
 * {@code SableCompat} 里的每一次 companion 调用变成<b>可能抛异常的</b>外部调用
 * （见 {@link SableCompat} 的类注释：一律降级为「不在场」）。
 *
 * <p><b>硬性要求：本类必须在两种环境下都绿。</b>
 * <ul>
 *   <li>普通环境（{@code ./gradlew runGameTestServer}）：{@code SableCompat.isAvailable()} 为假，
 *       {@code SableCompat.companionProbe()} 返回 {@code sable-absent}；</li>
 *   <li>{@code -PsableMod} 环境：Sable 本体被拷进 {@code run/mods}，启动日志里会出现
 *       {@code Sable loaded!}，{@code companionProbe()} 应为 {@code ok}。</li>
 * </ul>
 * <p>两种环境的<b>唯一</b>合法差异是那两行日志与 {@code companionProbe()} 的返回值；
 * 任何一条业务断言（方块变化、会话出表、维度隔离）都不允许按环境分支。
 *
 * <h2>本类<b>不</b>依赖 Sable 的具体行为</h2>
 * <p>{@code -PsableMod} 下确实会看到 {@code Sable loaded!}，但本类不做下面这些事：
 * 不创建子层级、不放置载具、不断言 {@code SableCompanion} 的任何返回值、不读取 Sable 的索引规模。
 * 它只断言两件与 Sable 实现无关的事：
 * <ol>
 *   <li><b>世界坐标系端点不触碰 Sable 姿态。</b>跨维度门对的两端都是 {@link FrameSpace.World}，
 *       {@code WorldFrameProvider#poseOf(World)} 直接返回 {@link Pose#IDENTITY}，<b>不会</b>走到
 *       {@code SableCompat.poseOfSubLevel}。所以 {@code PortalEndpoint#resolve} 在 Sable 在场时
 *       与不在场时必须给出<b>逐位相同</b>的几何——这条用 {@link #assertWorldEndpointsIgnoreSable} 自证；</li>
 *   <li><b>缺姿态不抛异常。</b>{@code resolve} 的降级契约是「姿态查不到就按恒等处理」
 *       （{@code PortalEndpoint#resolve} 里 {@code provider.poseOf(space).orElse(Pose.IDENTITY)}）。
 *       同一个方法再拿一个<b>索引里不存在</b>的子层级 UUID 解析一次：Sable 在场时这会真的走到
 *       {@code SableCompat.poseOfSubLevel}（CACHE 里没有 ⇒ 触发一次 miss 信号 ⇒ 返回 empty），
 *       Sable 不在场时 {@code isAvailable()} 直接短路。两条路都必须<b>正常返回恒等几何而不是抛异常</b>，
 *       因为服务端的 {@code CrossPortalInteractionService#resolve} /
 *       {@code CrossPortalDiggingService#validate} 都用 {@code try/catch (RuntimeException)} 兜住
 *       「几何解析失败」——一旦它变成 Error 或换成别的异常类型，那道兜底就失效了。</li>
 * </ol>
 *
 * <h2>用例与它们各自的判别力</h2>
 * <ul>
 *   <li>{@link #sableEnvCrossDimPlaceAndBreak}：跨维度（主世界 → 下界）隔门<b>放置 1 块</b>再<b>生存挖碎</b>同一块。
 *       断言「下界那一格真的变了」「主世界同坐标一格没动」「会话出表」。这条同时覆盖了 Sable 在场时
 *       跨维度两端的几何解析、区块强制加载（{@code resolve} 在 {@code isLoaded} 之前先 {@code getChunk}）、
 *       以及挖掘那条会临时 {@code setLevel(target)} 的执行路径；</li>
 *   <li>{@link #sableEnvSameDimPlaceUnaffected}：同维度隔门放置 1 块，断言「只落下 1 块」
 *       （观察盒内该方块数 == 1）。这条是「跨维度用例红了但同维度绿」时的对照组——
 *       它把「Sable 环境把放置链路整体搞坏了」与「只有跨维度那条路坏了」分开。</li>
 * </ul>
 *
 * <h2>几何全部复用已被绿色门禁证明的两套夹具，一个数都没改</h2>
 * <p>换一套几何只会引入新的静默丢包来源，让「方块没变」变成无法归因的假绿。所以：
 * <ul>
 *   <li>跨维度那套逐字取自 {@code CrossPortalCrossDimensionGameTest}：门 A 在结构内
 *       {@code absolutePos(1,1,1)}、门 B 在下界近原点 {@code (0,64,0)}，两扇门基底都是
 *       {@code axisW=+X, axisH=+Y}（法向 +Z，映射 {@code (u,v,d) -> (W-u, v, -d)}），
 *       玩家站在门 A 正前方 2.0 格、眼位取门矩形内 {@code (1.5, 1.5)}；</li>
 *   <li>同维度那套逐字取自 {@code CrossPortalPlaceIdempotencyGameTest}：门对沿 <b>Y</b> 拉开 10 格、
 *       B 的宽度轴取 {@code -X}（法向 -Z，两扇门正面相对），映射在这里恰好是「沿 +Z 平移 10 格」。
 *       沿 Y 而不是横向拉开，是因为 GameTest 结构足迹只有 5×5，横向拉 10 格会把门面与目标格
 *       送出已加载区块（冷世界里同步生成极远区块 = CI 十几分钟）。</li>
 * </ul>
 * <p>跨维度落点一律用 {@code NETHER_*} 常量，<b>绝不</b>从 {@code helper.absolutePos(...)} 推导：
 * GameTest 把结构摆在 ±7.2M，用那组坐标去下界要同步生成一片极远区块。
 * 也<b>不用</b> {@code setChunkForced}（会写进 {@code ForcedChunksSavedData} 落盘，下一次跑测试时
 * 区块在启动阶段就加载好了 ⇒ 本地绿、CI 红的热世界假绿）；改用只在内存里生效的
 * {@code addRegionTicket}，再用一个<b>探针方块</b>把「区块真的加载且可写」自证出来。
 *
 * <h2>断言为什么抛 {@link GameTestAssertException}</h2>
 * <p>同目录多数用例的 {@code check} 抛 {@link AssertionError}。那是 {@link Error}，而
 * {@code GameTestInfo#tickInternal} 与 {@code #startTest} 都只 {@code catch (Exception)}——
 * 它会穿出整个 server tick、<b>直接崩掉 GameTestServer</b>，其余用例的结果一并丢失。
 * {@link GameTestAssertException} 是 {@link RuntimeException}，会被记成「该用例失败」而其余用例继续跑。
 * 断言强度没有任何放宽：条件为假照样立刻失败，只是失败被正确归因到这一条用例。
 *
 * <h2>每个用例一个独立 batch</h2>
 * <p>{@code CrossPortalDiggingService.SESSIONS}、{@code CrossPortalContainerSession}、
 * {@code CrossPortalInteractionService.RECENT}（放置去重表）与全局门表都是<b>进程级静态状态</b>，
 * 而下界那几格更是所有跨维度用例共用的固定坐标。同一 batch 的 GameTest 是<b>并行 tick</b> 的，
 * 共用 batch 会让 {@code activeSessions()} 读到别的用例的会话。两个用例分别是
 * {@code sablexdim1}/{@code sablexdim2}，串行执行、计数可复现。
 *
 * <h2>清场纪律（五件事，缺一件就污染后续用例）</h2>
 * <p>{@link CrossPortalDiggingService#reset()} + {@link CrossPortalContainerSession#reset()} +
 * {@code links.removePair(pairId)} + 方块清回空气 + 清 {@link ItemEntity} 掉落物。
 * <p><b>异常路径</b>：{@code runAfterDelay} 的回调在 {@code tickInternal} 的 {@code catch (Exception)}
 * 里执行；断言一旦失败，该用例立刻 {@code done}，<b>后续回调不再执行</b>。所以清场必须同时挂在
 * 「最后一个回调的 {@code finally}」与「每一个中途回调的 {@link #guarded} 异常路径」上，
 * 并用 {@link Once} 保证世界、玩家与静态表只被收一次。
 *
 * <h2>模板</h2>
 * <p>{@code @GameTest(template = "portal_platform")} 由 NeoForge 按<b>类名小写</b>加前缀，解析成
 * {@code aeroportal:crossportalsablecrossdimgametest.portal_platform}；资源目录里同名 nbt
 * （{@code data/aeroportal/structure/crossportalsablecrossdimgametest.portal_platform.nbt}）已就绪。
 * 少了它会直接 {@code IllegalStateException: Missing test structure} 让整个 GameTestServer 崩掉。
 */
@GameTestHolder("aeroportal")
public class CrossPortalSableCrossDimGameTest {

    // ------------------------------------------------------------------
    // 跨维度夹具常量（逐字取自 CrossPortalCrossDimensionGameTest）
    // ------------------------------------------------------------------

    /** 门 A / 门 B 的宽度轴（+X）。法向 = {@code axisW x axisH} = +Z（指向进入侧）。 */
    private static final Vector3d AXIS_W = new Vector3d(1, 0, 0);

    /** 两侧共用的高度轴（+Y）。 */
    private static final Vector3d AXIS_H = new Vector3d(0, 1, 0);

    /** 门矩形尺寸：局部 u∈[0,WIDTH]、v∈[0,HEIGHT]。 */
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
     * <p>{@code EYE_U=1.5} 映射到出口 {@code u'=W-1.5=0.5}，落在下界方块列 {@code NETHER_X+0} 的
     * <b>中心线</b>上；取 1.0 会让射线贴着两格的公共面走，原版 {@code clip} 命中哪一格就不确定了。
     * {@code EYE_V=1.5} 同理落在 {@code NETHER_Y+1} 那一行的中线（65.5）。
     */
    private static final double EYE_U = 1.5;
    private static final double EYE_V = 1.5;

    /** 眼睛到入口门面的距离（格）。与出口段 1.5 相加 = 3.5，仍在 {@code MAX_BLOCK_REACH}=4.5 内。 */
    private static final double ENTRY_DISTANCE = 2.0;

    /** 下界目标格：出口点 {@code (0.5, 65.5, 0)} 沿 +Z 的第一格。放置与挖掘都作用于这一格。 */
    private static final BlockPos NETHER_TARGET = new BlockPos(NETHER_X, NETHER_Y + 1, NETHER_Z + 1);

    /** 目标格的支撑方块：可替换植物（SHORT_GRASS）的存活前提是脚下属于 DIRT 系。 */
    private static final BlockPos NETHER_TARGET_SUPPORT = new BlockPos(NETHER_X, NETHER_Y, NETHER_Z + 1);

    /** 出口点所在的那一格（射线起点正落在它的最小 Z 边界上）：必须是空气。 */
    private static final BlockPos NETHER_CORRIDOR = new BlockPos(NETHER_X, NETHER_Y + 1, NETHER_Z);

    /** 目标格之外的第二格：同样必须是空气，否则「顺延放置」的读数是脏的。 */
    private static final BlockPos NETHER_CORRIDOR_2 = new BlockPos(NETHER_X, NETHER_Y + 1, NETHER_Z + 2);

    private static final ChunkPos NETHER_CHUNK = new ChunkPos(0, 0);

    /** 探针方块：只用来证明落点区块真的加载且可写，位置远在门搜索盒之外。 */
    private static final BlockPos NETHER_PROBE = new BlockPos(8, NETHER_Y, 8);

    /** 清场时要还原的下界格子。 */
    private static final BlockPos[] NETHER_TOUCHED = {
            NETHER_CORRIDOR, NETHER_TARGET, NETHER_CORRIDOR_2, NETHER_TARGET_SUPPORT, NETHER_PROBE,
    };

    /**
     * 测试自建的区块票据类型。
     *
     * <p>两参 {@code TicketType.create(name, comparator)} 的 timeout 是 0（永不过期），
     * 比 {@code TicketType.PORTAL} 的 300 tick 超时更可控；比较器必须与 {@code PLAYER}/{@code FORCED}
     * 一致用 {@code ChunkPos::toLong}，否则同一个 key 会被当成两个条目。
     */
    private static final TicketType<ChunkPos> CROSS_DIMENSION_TICKET =
            TicketType.create("aeroportal_gametest_sable_cross_dim", Comparator.comparingLong(ChunkPos::toLong));

    // ------------------------------------------------------------------
    // 同维度夹具常量（逐字取自 CrossPortalPlaceIdempotencyGameTest）
    // ------------------------------------------------------------------

    /**
     * 同维度门对 B 侧的宽度轴（-X）。
     *
     * <p>取 -X 才让 B 的法向成为 {@code axisW x axisH = -Z}：A 的进入侧朝 +Z、B 的进入侧朝 -Z，
     * 两扇门正面相对、绕 Y 相对旋转 180°。宽度轴同时决定映射后的横向位置，于是
     * 「沿 +Z 平移 {@link #PAIR_GAP} 格」是这条几何唯一可能的解释。
     */
    private static final Vector3d AXIS_W_FLIPPED = new Vector3d(-1, 0, 0);

    /** 门对间距（格），沿 Y。理由见类注释：横向拉开会把门面送出已加载的结构足迹。 */
    private static final int PAIR_GAP = 10;

    /** 玩家脚位到 A 门面的水平距离（格）。进入 2.0 + 出口 ≈ 1.5 = 3.5，留在 4.5 的交互距离预算内。 */
    private static final double PLAYER_STANDOFF = 2.0;

    /** 目标格相对锚点（平台上方一格）的偏移：门对另一端的门面后 2 格、沿射线 1 格。 */
    private static final int TARGET_DX = 1;
    private static final int TARGET_DY = PAIR_GAP + 1;
    private static final int TARGET_DZ = 0;

    /** 同维度出口射线的命中面：恒为 SOUTH(+Z)。服务端 {@code targetsPos} 会连同朝向一起校验。 */
    private static final Direction SAME_DIM_HIT_FACE = Direction.SOUTH;

    /**
     * payload 里的命中点（方块内部相对坐标）。
     *
     * <p>矮草的外形盒在 z 方向止于 14/16 = 0.875、y 方向止于 13/16；出口点高度落在格内 0.62。
     * 服务端只用命中点决定朝向与放置细节，坐标与命中面才是判据，但取值必须落在方块内部，
     * 否则 {@link BlockHitResult} 的语义就被破坏了。
     */
    private static final float HIT_X = 0.5F;
    private static final float HIT_Y = 0.62F;
    private static final float HIT_Z = 0.875F;

    /** 手里那一堆方块的数量：取 8 而不是 1，才能用「消耗了几个」当第二道判据。 */
    private static final int HELD_COUNT = 8;

    /**
     * 「只落下一块」的观察盒半径（格）。
     *
     * <p>取 1：盒子恰好覆盖 {@code pos.relative(face)} 与其余五个邻居——被顺延的那一块只会落在
     * 其中一格。盒子内除了目标格外全是空气（平台在 10 格之下、屏障环更远），
     * 所以「盒子里该方块的数量 == 1」是可以直接断言的（不是靠数地形）。
     */
    private static final int PLACE_WATCH_RADIUS = 1;

    // ------------------------------------------------------------------
    // 延时序列常量
    // ------------------------------------------------------------------

    /** START 的延时：让夹具先过一 tick，避开原版首包的隐式位置重置。 */
    private static final int START_DELAY = 1;

    /** START 之后「会话必须已登记」的观察点。 */
    private static final int START_CHECK_DELAY = START_DELAY + 1;

    /** 第一次重发 FINISH 的延时（tick）。 */
    private static final int FINISH_FIRST_DELAY = 8;

    /**
     * 客户端在 {@code breakTicks + 40} 窗口内每 4 tick 重发一次 FINISH：这里照抄这个节奏。
     *
     * <p>服务端有<b>时间闸</b>（{@code TIME_GATE_TOLERANCE_TICKS=5}）：{@code elapsed + 5 < breakTicks}
     * 时 FINISH 被拒但<b>会话保留</b>，这条设计只有配合客户端的重发序列才收敛。只发一次时，
     * 一次「差 1 tick」就会永远不碎。
     */
    private static final int FINISH_RESEND_INTERVAL = 4;

    /** 最多重发次数（12 次 ⇒ 覆盖到第 52 tick）。夹具里石头 + 钻石镐的 breakTicks ≈ 26~29。 */
    private static final int FINISH_RESENDS = 12;

    /** 最终断言所在的 tick：一定晚于最后一次重发，也一定晚于 {@code breakTicks + 5}。 */
    private static final int FINAL_CHECK_DELAY = 60;

    /** 浮点比较容差（格）。 */
    private static final double EPS = 1.0e-6;

    // ------------------------------------------------------------------
    // 用例
    // ------------------------------------------------------------------

    /**
     * 跨维度（主世界 → 下界）隔门<b>放置 1 块</b> + <b>生存挖碎同一块</b>。
     *
     * <h2>断言链（每一步都为下一步的前提）</h2>
     * <ol>
     *   <li>下界目标格布置成 {@code SHORT_GRASS} 并读回——可替换植物的存活前提被破坏时要立刻失败，
     *       否则后面的「方块没变」会变成假红；</li>
     *   <li>{@link #assertAimPremise} 自证几何：视线穿洞、触及预算成立、出口侧原版射线正好命中
     *       目标格与 {@code NORTH} 面。少了它，一次前提回归会表现成「方块没变」而不是一条能读出原因的失败；</li>
     *   <li>{@link #assertWorldEndpointsIgnoreSable} 自证「Sable 在场不影响世界坐标系端点的解析」；</li>
     *   <li>放置：目标格必须变成 {@code STONE}，手里堆叠只减 1，<b>主世界同坐标一格没动</b>；</li>
     *   <li>挖掘：换成钻石镐后 START（会话必须登记 1 条）→ 每 4 tick 重发 FINISH（时间闸要求真的过完
     *       {@code breakTicks}）→ 目标格必须变空气、会话出表、主世界同坐标仍没动。</li>
     * </ol>
     *
     * <h2>为什么目标格先放 {@code SHORT_GRASS} 再放石头</h2>
     * <p>两条硬约束把放置前的目标格形态钉死了：{@code targetsPos} 要求出口侧原版射线<b>正好命中</b>
     * 上报格（空气打不出命中），而 {@code BlockItem#place} 要求 {@code replaceClicked} 为真才会把方块
     * 落在<b>被点的那一格</b>（目标不可替换时它会顺延到 {@code pos.relative(face)}）。
     * {@code SHORT_GRASS} 同时满足：{@code .replaceable()}、碰撞箱能被射线打到、脚下垫泥土即可存活。
     * 放置完成后那一格是石头，正好成为挖掘步骤的目标（硬度 1.5、可破坏）。
     *
     * <h2>为什么破坏必须落在目标维度（这条最可能红）</h2>
     * <p>破坏最终由 {@code player.gameMode.destroyBlock(pos)} 执行，而 {@code ServerPlayerGameMode.level}
     * 绑定的是<b>玩家自身维度</b>（主世界）。跨维度时若不临时 {@code setLevel(target)}，它会去改主世界
     * 同坐标那一格，而且对空气也返回 {@code true}，于是服务端的兜底分支永远不会触发——
     * 表现为「门对面的石头没动，自己脚下的地板没了」。若这里红了，修的是 main 侧的执行路径，不是这条断言。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 200, batch = "sablexdim1")
    public static void sableEnvCrossDimPlaceAndBreak(GameTestHelper helper) {
        PortalRig rig = openRig(helper);
        PlayerFixture player = null;
        boolean deferred = false;
        try {
            final ServerLevel nether = rig.nether();
            nether.setBlockAndUpdate(NETHER_TARGET_SUPPORT, Blocks.DIRT.defaultBlockState());
            nether.setBlockAndUpdate(NETHER_TARGET, Blocks.SHORT_GRASS.defaultBlockState());
            check(nether.getBlockState(NETHER_TARGET).is(Blocks.SHORT_GRASS),
                    "前提：下界目标格没保持 SHORT_GRASS（" + describe(nether, NETHER_TARGET)
                            + "）——可替换植物的存活前提被破坏，后面的断言会变成假红");

            // 维度隔离的对照读数：主世界绝对 (0,65,1) 与下界目标格同坐标。
            final BlockState overworldBefore = rig.overworld().getBlockState(NETHER_TARGET);

            player = openPlayer(helper, rig.overworld(), "APSableCrossDimPlaceBreak",
                    rig.entryBase().getX() + EYE_U, rig.entryBase().getY() + EYE_V,
                    rig.entryBase().getZ() + ENTRY_DISTANCE);
            assertAimPremise(rig, player.player(), nether, NETHER_TARGET, Direction.NORTH);
            assertWorldEndpointsIgnoreSable(rig.links(), rig.pair().forward(),
                    new Vector3d(rig.entryBase().getX(), rig.entryBase().getY(), rig.entryBase().getZ()),
                    new Vector3d(NETHER_X, NETHER_Y, NETHER_Z));

            // ---- 第一步：放置 ----
            final ItemStack held = new ItemStack(Items.STONE, HELD_COUNT);
            player.player().setItemInHand(InteractionHand.MAIN_HAND, held);
            CrossPortalInteractionService.handle(player.player(), new CrossPortalInteractPayload(
                    rig.pair().forward().id(), true, NETHER_TARGET, Direction.NORTH,
                    0.5F, 0.5F, 0.5F, false, true));

            check(nether.getBlockState(NETHER_TARGET).is(Blocks.STONE),
                    "隔门放置没有落到下界目标格：" + describe(nether, NETHER_TARGET)
                            + "（期望 minecraft:stone；仍是 SHORT_GRASS 说明 resolve() 的射线/触及/命中格校验"
                            + "把它拒了，或者 Sable 在场把几何解析搞坏了）");
            check(held.getCount() == HELD_COUNT - 1,
                    "隔门放置应只消耗 1 个方块，手里应剩 " + (HELD_COUNT - 1) + " 个，实际 " + held.getCount()
                            + "（更少说明放了两块）");
            check(rig.overworld().getBlockState(NETHER_TARGET).equals(overworldBefore),
                    "维度隔离失败：主世界同坐标被改动了 → " + describe(rig.overworld(), NETHER_TARGET)
                            + "，本应是 " + overworldBefore);

            // ---- 第二步：生存挖碎同一格 ----
            // 钻石镐：让原版破坏路径能正常走（否则 canHarvest 分支会掩盖真实行为）。
            player.player().setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.DIAMOND_PICKAXE));
            CrossPortalDiggingService.reset();

            final PlayerFixture pinned = player;
            final UUID portalId = rig.pair().forward().id();
            final Once once = new Once();
            final Runnable cleanup = () -> {
                if (once.mark()) {
                    try {
                        pinned.close();
                    } finally {
                        closeRig(helper, rig);
                    }
                }
            };
            deferred = true;
            try {
                helper.runAfterDelay(START_DELAY, guarded(once, cleanup, () -> CrossPortalDiggingService.handle(
                        pinned.player(), new CrossPortalDigPayload(portalId, true, NETHER_TARGET,
                                Direction.NORTH, DigPhase.START, 1))));
                helper.runAfterDelay(START_CHECK_DELAY, guarded(once, cleanup, () -> {
                    check(CrossPortalDiggingService.activeSessions() == 1,
                            "START 被静默丢弃：下界目标格没有通过 validate（穿门射线 / 触及预算 / "
                                    + "出口侧原版射线命中格 / 区块强制加载），activeSessions="
                                    + CrossPortalDiggingService.activeSessions());
                    check(nether.getBlockState(NETHER_TARGET).is(Blocks.STONE),
                            "START 只登记会话，不许动方块：" + describe(nether, NETHER_TARGET));
                }));
                for (int i = 0; i < FINISH_RESENDS; i++) {
                    final int delay = FINISH_FIRST_DELAY + FINISH_RESEND_INTERVAL * i;
                    final int sequence = 2 + i;
                    helper.runAfterDelay(delay, guarded(once, cleanup, () -> CrossPortalDiggingService.handle(
                            pinned.player(), new CrossPortalDigPayload(portalId, true, NETHER_TARGET,
                                    Direction.NORTH, DigPhase.FINISH, sequence))));
                }
                helper.runAfterDelay(FINAL_CHECK_DELAY, guarded(once, cleanup, () -> {
                    try {
                        check(nether.getBlockState(NETHER_TARGET).isAir(),
                                "重发 FINISH 之后下界目标格仍未挖掉：" + describe(nether, NETHER_TARGET)
                                        + "。跨维度破坏必须落在目标维度；若 main 侧用 "
                                        + "player.gameMode.destroyBlock(pos)，而 ServerPlayerGameMode.level "
                                        + "绑定的是玩家自身维度（主世界），破坏就会落到主世界同坐标，"
                                        + "且它对空气也返回 true，所以兜底的 target.destroyBlock 永远不会触发。"
                                        + "另一种可能是时间闸没被重发序列满足（activeSessions="
                                        + CrossPortalDiggingService.activeSessions() + "）");
                        check(CrossPortalDiggingService.activeSessions() == 0,
                                "FINISH 过闸之后会话必须出表，实际还剩 "
                                        + CrossPortalDiggingService.activeSessions());
                        check(rig.overworld().getBlockState(NETHER_TARGET).equals(overworldBefore),
                                "维度隔离失败：主世界同坐标被改动了 → "
                                        + describe(rig.overworld(), NETHER_TARGET)
                                        + "，本应是 " + overworldBefore);
                        helper.succeed();
                    } finally {
                        cleanup.run();
                    }
                }));
            } catch (RuntimeException | Error failure) {
                cleanup.run();
                throw failure;
            }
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
     * 同维度隔门放置 1 块：必须成功，而且<b>只落下 1 块</b>。
     *
     * <h2>判据为什么是「观察盒内该方块数 == 1」</h2>
     * <p>数绝对数量会把地形也算进去（一旦盒子里本来就有同类方块就假红）。这里的盒子（目标格 ±1）
     * 位于平台上空 11 格，<b>除了目标格外全是空气</b>，所以直接数「盒子里有几个 minecraft:stone」
     * 就是「这一次点击落下几块」的字面读法。另外补两条独立证据：
     * <ul>
     *   <li>快照差分：盒子内「从非 stone 变成 stone」的格子必须<b>恰好一个且就是目标格</b>——
     *       这同时排除了「顺延到 {@code pos.relative(face)}」；</li>
     *   <li>手里堆叠只减 1——生存模式下 {@code BlockItem#place} 每次只 shrink 1，
     *       这是独立于方块状态的第二票证据。</li>
     * </ul>
     *
     * <h2>这条用例与跨维度那条的分工</h2>
     * <p>它不测幂等闸（那由 {@code CrossPortalPlaceIdempotencyGameTest} 覆盖），只测「Sable 环境下
     * 放置链路本身没坏」。所以跨维度那条红了、这条绿了，就能把故障域收窄到跨维度路径上。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "sablexdim2")
    public static void sableEnvSameDimPlaceUnaffected(GameTestHelper helper) {
        SameDimRig rig = openSameDimRig(helper);
        try {
            final ServerLevel level = rig.level();
            assertSameDimAimPremise(rig, SAME_DIM_HIT_FACE, Blocks.SHORT_GRASS);
            assertWorldEndpointsIgnoreSable(rig.links(), rig.pair().forward(), rig.aOrigin(), rig.bOrigin());

            final Map<BlockPos, BlockState> before = snapshot(level, rig.target(), PLACE_WATCH_RADIUS);
            check(before.get(rig.target()).is(Blocks.SHORT_GRASS),
                    "前提：观察盒里没有目标格（" + rig.target() + "）");

            CrossPortalInteractionService.handle(rig.player(), new CrossPortalInteractPayload(
                    rig.pair().forward().id(), true, rig.target(), SAME_DIM_HIT_FACE,
                    HIT_X, HIT_Y, HIT_Z, false, true));

            check(level.getBlockState(rig.target()).is(Blocks.STONE),
                    "同维度隔门放置没有落到目标格：" + describe(level, rig.target())
                            + "（期望 minecraft:stone；仍是 SHORT_GRASS 说明 resolve() 的射线/触及/命中格校验"
                            + "把它拒了）");

            final List<BlockPos> grew = grownCells(level, before, Blocks.STONE);
            check(grew.size() == 1 && grew.get(0).equals(rig.target()),
                    "观察盒里从「非 minecraft:stone」变成 minecraft:stone 的格子是 " + grew
                            + "（期望恰好 [" + rig.target().toShortString() + "]）。出现相邻格说明"
                            + "BlockItem#place 顺着 pos.relative(face) 又放了一块；盒子变化 "
                            + describeBox(level, before));

            final int total = countIn(level, before.keySet(), Blocks.STONE);
            check(total == 1,
                    "观察盒内 minecraft:stone 的数量是 " + total + "（期望 1，即「只落下 1 块」）；"
                            + describeBox(level, before));

            final BlockPos forwarded = rig.target().relative(SAME_DIM_HIT_FACE);
            check(level.getBlockState(forwarded).isAir(),
                    "放置顺延到了 pos.relative(face)：" + describe(level, forwarded)
                            + "（期望空气）——这正是「一次点击多放一块、还往前一格」的症状");

            check(rig.held().getCount() == HELD_COUNT - 1,
                    "同维度放置应只消耗 1 个方块，手里应剩 " + (HELD_COUNT - 1) + " 个，实际 "
                            + rig.held().getCount() + "（更少说明放置执行了不止一次）");

            helper.succeed();
        } finally {
            closeSameDimRig(rig);
        }
    }

    // ------------------------------------------------------------------
    // Sable 环境断言（本类的存在理由）
    // ------------------------------------------------------------------

    /**
     * 自证「Sable 在场不改变世界坐标系端点的解析结果，且缺姿态时 resolve 不抛异常」。
     *
     * <h2>为什么这条不是空断言</h2>
     * <p>三件事合起来才有判别力：
     * <ol>
     *   <li><b>companion 自检</b>：{@code SableCompat.companionProbe()} 只允许是 {@code ok}
     *       （Sable 在场且接得上）或 {@code sable-absent}（没装）。任何 {@code failed:*} /
     *       {@code companion-null} 都意味着「装了 Sable 但 companion 调不通」——
     *       那会让船载门静默降级到恒等姿态，是 {@code -PsableMod} 回归里最该先发现的一类失效。
     *       <b>本断言不依赖 Sable 的具体行为</b>，只依赖「要么不在场，要么接得上」；</li>
     *   <li><b>世界端点</b>：两端 {@code space()} 必须是 {@link FrameSpace.World}，
     *       {@code provider.poseOf(World)} 必须返回恒等姿态，且 {@code resolve} 出的原点必须与端点
     *       {@code localOrigin} <b>逐位相等</b>。跨维度两端都是 World，本就不该触碰 Sable 姿态——
     *       若 Sable 在场改变了这条结果，说明 {@code WorldFrameProvider} 的分支被改坏了；</li>
     *   <li><b>缺姿态降级</b>：再拿一个<b>索引里不存在</b>的子层级 UUID 解析一次。Sable 在场时这会真的
     *       走到 {@code SableCompat.poseOfSubLevel}（CACHE 里没有 ⇒ 返回 empty），不在场时
     *       {@code isAvailable()} 直接短路。两条路都必须正常返回<b>恒等几何</b>而不是抛异常，
     *       因为服务端两个 service 都靠 {@code catch (RuntimeException)} 兜住「几何解析失败」。</li>
     * </ol>
     *
     * <p><b>副作用说明</b>：第 3 条会向 {@code SableCompat.MISS_HINTS} 记一条有界负缓存并置一次
     * {@code missPending}（下一次 {@code refresh} 多跑一次全量回扫）。两者都是设计内的降级信号，
     * 在没有任何子层级的 GameTest 世界里回扫是空操作。
     *
     * @param expectedA 门 A 端点原点的期望世界坐标（World 端点 + 恒等姿态 ⇒ 等于 localOrigin）
     * @param expectedB 门 B 端点原点的期望世界坐标
     */
    private static void assertWorldEndpointsIgnoreSable(PortalLinkManager links, PortalLink link,
                                                        Vector3d expectedA, Vector3d expectedB) {
        final String probe = SableCompat.companionProbe();
        check("ok".equals(probe) || "sable-absent".equals(probe),
                "SableCompat 自检异常：companionProbe()=" + probe
                        + "（普通环境应为 sable-absent，-PsableMod 下应为 ok）。"
                        + "既非 sable-absent 也非 ok 说明 Sable 在场但 companion 接不上——"
                        + "船载门会静默降级到恒等姿态。当前 " + SableCompat.describe());

        check(link.a().space() instanceof FrameSpace.World && link.b().space() instanceof FrameSpace.World,
                "前提：本用例两端都应是世界坐标系（FrameSpace.World），实际 a=" + link.a().space()
                        + " b=" + link.b().space() + "——跨维度 World 端点不应触碰 Sable 姿态");

        final PortalFrameProvider provider = links.frameProvider();
        final Optional<Pose> worldPose = provider.poseOf(FrameSpace.World.INSTANCE);
        check(worldPose.isPresent(),
                "前提：世界坐标系必须解析出恒等姿态，实际 empty（frame provider 实现变了？）");
        final Pose identity = worldPose.get();
        check(near(identity.position().x, 0.0) && near(identity.position().y, 0.0)
                        && near(identity.position().z, 0.0) && near(identity.rotation().w, 1.0),
                "前提：世界坐标系的姿态必须是恒等（position=" + describe(identity.position())
                        + " rotation.w=" + identity.rotation().w + "）");

        final PortalGeometry a = resolveOrFail(link.a(), provider, "门 A");
        final PortalGeometry b = resolveOrFail(link.b(), provider, "门 B");
        check(near(a.origin().x, expectedA.x) && near(a.origin().y, expectedA.y) && near(a.origin().z, expectedA.z),
                "门 A 的解析原点应逐位等于端点 localOrigin " + describe(expectedA)
                        + "（恒等姿态 ⇒ 不发生任何变换），实际 " + describe(a.origin())
                        + "；companionProbe=" + probe);
        check(near(b.origin().x, expectedB.x) && near(b.origin().y, expectedB.y) && near(b.origin().z, expectedB.z),
                "门 B 的解析原点应逐位等于端点 localOrigin " + describe(expectedB) + "，实际 "
                        + describe(b.origin()) + "；companionProbe=" + probe);

        // 缺姿态降级：索引里不存在的子层级 UUID 必须解析成恒等几何，而不是抛异常。
        final UUID unknown = UUID.randomUUID();
        final Vector3d local = new Vector3d(1.0, 2.0, 3.0);
        final PortalGeometry degraded = resolveOrFail(
                PortalEndpoint.onSubLevel(unknown, local, AXIS_W, AXIS_H, WIDTH, HEIGHT), provider,
                "缺姿态的子层级端点 " + unknown);
        check(near(degraded.origin().x, local.x) && near(degraded.origin().y, local.y)
                        && near(degraded.origin().z, local.z),
                "缺姿态的子层级端点没有按恒等姿态降级：localOrigin=" + describe(local)
                        + "，解析出的原点 " + describe(degraded.origin())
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
    // 跨维度门对与下界前提
    // ------------------------------------------------------------------

    /** 一对跨维度门：A 在主世界结构内（{@code entryBase} 是它的绝对原点），B 在下界近原点。 */
    private record PortalRig(ServerLevel overworld, ServerLevel nether, PortalLinkManager links,
                             PortalLinkManager.PortalPair pair, BlockPos entryBase) {
    }

    /**
     * 建门对 + 把下界落点区块抬到可用状态 + 用探针方块自证。
     *
     * <p>任何一步失败（含前提断言）都不会留下半成品：门对是最后一步，建好即返回，
     * 调用方负责 {@link #closeRig}；这里保证「要么全成立，要么直接抛出」。
     */
    private static PortalRig openRig(GameTestHelper helper) {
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
        check(nether.isLoaded(NETHER_PROBE) && nether.getBlockState(NETHER_PROBE).is(Blocks.STONE),
                "下界探针方块写不进去 → 落点区块没有真正加载，跨维度用例的前提不成立："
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

        return new PortalRig(overworld, nether, links, pair, base);
    }

    /**
     * 清场：下界格子还原成空气、清掉落物、撤票、解链、丢会话表（挖掘 + 容器）。
     *
     * <p>顺序刻意是「先世界、后表、最后门」：任何一步抛异常，后面的步骤仍然会被执行
     * （层层 {@code finally}），不会因为一次清理失败就把门或假玩家留在这个服务端里。
     */
    private static void closeRig(GameTestHelper helper, PortalRig rig) {
        try {
            ServerLevel nether = rig.nether();
            for (BlockPos pos : NETHER_TOUCHED) {
                nether.setBlockAndUpdate(pos, Blocks.AIR.defaultBlockState());
            }
            // 破坏会 spawn ItemEntity（原版 destroyBlock 的掉落），必须一起清掉：
            // 一颗掉在原点附近的下界石头会活到 5 分钟后，还会出现在后续用例的实体查询里。
            clearDrops(nether, NETHER_TARGET);
            nether.getChunkSource().removeRegionTicket(CROSS_DIMENSION_TICKET, NETHER_CHUNK, 2, NETHER_CHUNK);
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

    // ------------------------------------------------------------------
    // 跨维度几何前提自证
    // ------------------------------------------------------------------

    /** 穿门命中：视线必须真的穿过门洞，否则后面所有断言都无意义。 */
    private static CrossPortalRay.Hit rayThroughDoor(PortalRig rig, ServerPlayer player) {
        PortalLink link = rig.pair().forward();
        PortalGeometry a = link.a().resolve(rig.links().frameProvider());
        PortalGeometry b = link.b().resolve(rig.links().frameProvider());
        double reach = CrossPortalReach.clampLimit(player.blockInteractionRange());
        Optional<CrossPortalRay.Hit> found = CrossPortalRay.find(link, true, a, b,
                eyeOf(player), lookOf(player), reach);
        check(found.isPresent(),
                "前提：视线没有穿过门洞（eye=" + player.getEyePosition() + " look=" + player.getLookAngle()
                        + " src.origin=" + a.origin() + " dst.origin=" + b.origin()
                        + " reach=" + reach + "）");
        return found.get();
    }

    /**
     * 自证「这一格确实在射程内、且正是出口射线打中的那一格那一面」。
     *
     * <p>这三条正是服务端最容易静默丢包的地方（{@link CrossPortalReach} 预算、
     * {@code targetsPos} 的坐标与朝向）。少了它，一次前提回归会表现成「方块没变」。
     */
    private static void assertAimPremise(PortalRig rig, ServerPlayer player, ServerLevel targetLevel,
                                         BlockPos expectedPos, Direction expectedFace) {
        CrossPortalRay.Hit hit = rayThroughDoor(rig, player);
        double reach = CrossPortalReach.clampLimit(player.blockInteractionRange());
        CrossPortalReach.Budget budget = CrossPortalReach.evaluate(eyeOf(player), hit.entryPoint(),
                hit.exitPoint(), centerOf(expectedPos), reach);
        check(budget.ok(),
                "前提：触及预算不成立（entry=" + budget.entryDistance() + " exit=" + budget.exitDistance()
                        + " limit=" + budget.limit() + "）→ 服务端会在这一步静默丢弃");
        BlockHitResult real = clipExit(targetLevel, player, hit);
        check(real.getType() == HitResult.Type.BLOCK && real.getBlockPos().equals(expectedPos),
                "前提：出口侧原版射线没有命中期望格 " + expectedPos + "，实际 "
                        + (real.getType() == HitResult.Type.BLOCK ? real.getBlockPos().toShortString()
                        : real.getType().name())
                        + "（射线 " + vec(hit.exitPoint()) + " → "
                        + vec(hit.exitPoint()).add(vec(hit.exitDirection()).scale(
                        Math.max(0.0, hit.remainingReach()))) + "）");
        check(real.getDirection() == expectedFace,
                "前提：命中面是 " + real.getDirection() + "，payload 上报的是 " + expectedFace
                        + "——targetsPos() 会因朝向不符而拒绝");
    }

    /** 出口侧的原版方块射线：与服务端 {@code targetsPos} 完全同一段代码。 */
    private static BlockHitResult clipExit(ServerLevel level, ServerPlayer player, CrossPortalRay.Hit hit) {
        Vec3 from = vec(hit.exitPoint());
        Vec3 to = from.add(vec(hit.exitDirection()).scale(Math.max(0.0, hit.remainingReach())));
        return level.clip(new ClipContext(from, to, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
    }

    // ------------------------------------------------------------------
    // 同维度夹具
    // ------------------------------------------------------------------

    /**
     * 同维度门对 + 一个真实 {@link ServerPlayer} + 一个可放置的目标格。
     *
     * <p>{@code base} 是「平台上表面上方一格」：{@code helper.absolutePos} 的 y 比结构 NBT 的 y 大 1
     * （结构方块摆在西北角下方一格），所以 NBT 里 {@code (1,0,1)} 的平台方块对应 {@code absolutePos(1,1,1)}，
     * 其上方一格就是 {@code absolutePos(1,2,1)}——门就立在这里，底面与平台表面齐平。
     *
     * <p>{@link #close()} 幂等：异常路径与正常路径都可能调用它。
     */
    private static final class SameDimRig {

        private final ServerLevel level;
        private final PortalLinkManager links;
        private final PortalLinkManager.PortalPair pair;
        private final BlockPos target;
        private final Vector3d aOrigin;
        private final Vector3d bOrigin;
        private final ServerPlayer player;
        private final EmbeddedChannel channel;
        private final ItemStack held;
        private final PortalGeometry source;
        private final PortalGeometry destination;
        private boolean closed;

        private SameDimRig(ServerLevel level, PortalLinkManager links, PortalLinkManager.PortalPair pair,
                           BlockPos target, Vector3d aOrigin, Vector3d bOrigin, ServerPlayer player,
                           EmbeddedChannel channel, ItemStack held, PortalGeometry source,
                           PortalGeometry destination) {
            this.level = level;
            this.links = links;
            this.pair = pair;
            this.target = target;
            this.aOrigin = aOrigin;
            this.bOrigin = bOrigin;
            this.player = player;
            this.channel = channel;
            this.held = held;
            this.source = source;
            this.destination = destination;
        }

        private ServerLevel level() {
            return this.level;
        }

        private PortalLinkManager links() {
            return this.links;
        }

        private PortalLinkManager.PortalPair pair() {
            return this.pair;
        }

        private BlockPos target() {
            return this.target;
        }

        private Vector3d aOrigin() {
            return this.aOrigin;
        }

        private Vector3d bOrigin() {
            return this.bOrigin;
        }

        private ServerPlayer player() {
            return this.player;
        }

        /**
         * 手里那一格 {@link ItemStack} 的<b>同一个对象</b>（{@code setItemInHand} 存的就是它）。
         *
         * <p>用来读「消耗了几个方块」：{@code BlockItem#place} 直接在这个对象上 shrink，
         * 于是「只减 1」成了独立于方块状态的第二票证据。
         */
        private ItemStack held() {
            return this.held;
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
     * 搭同维度夹具：布置出口走廊与目标格、挂一对同维度门、造一个真实 {@code ServerPlayer}。
     *
     * <p>失败时自己先把已经建好的东西收干净再抛（这个工厂在用例的 {@code try} 之外被调用，
     * 调用方拿不到半成品夹具）。
     */
    private static SameDimRig openSameDimRig(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        MinecraftServer server = level.getServer();
        PortalLinkManager links = AeroPortals.links();
        check(links != null, "portal link manager not initialised");

        BlockPos base = helper.absolutePos(new BlockPos(1, 2, 1));
        Vector3d aOrigin = new Vector3d(base.getX(), base.getY(), base.getZ());
        // B 的原点 = A 的原点 + (2, PAIR_GAP, 2)：x 加 2 让 B 的矩形与 A 的矩形横向重合
        // （B 的宽度轴是 -X），z 加 2 把门面挪到结构内的另一侧，y 加间距。
        Vector3d bOrigin = new Vector3d(base.getX() + 2.0, base.getY() + PAIR_GAP, base.getZ() + 2.0);
        BlockPos target = base.offset(TARGET_DX, TARGET_DY, TARGET_DZ);
        BlockPos support = target.below();

        // 前提：目标格必须落在已加载区块里。门对沿 Y 拉开、目标格留在结构 5x5 足迹内，
        // 就是为了让这句话恒成立（Y 不参与区块键，结构所在区块由 GameTest 强制加载）。
        check(level.isLoaded(target),
                "前提：目标格所在区块未加载 " + target + "（夹具几何跑出结构足迹了）");

        // 出口射线经过的两格清成空气，再布置支撑格与目标格：
        // 矮草这类植物必须站在泥土上，否则 updateShape 会把它抹成空气。
        level.setBlockAndUpdate(base.offset(TARGET_DX, TARGET_DY, 1), Blocks.AIR.defaultBlockState());
        level.setBlockAndUpdate(base.offset(TARGET_DX, TARGET_DY, 2), Blocks.AIR.defaultBlockState());
        level.setBlockAndUpdate(support, Blocks.DIRT.defaultBlockState());
        level.setBlockAndUpdate(target, Blocks.SHORT_GRASS.defaultBlockState());
        check(level.getBlockState(target).is(Blocks.SHORT_GRASS),
                "前提：目标格没能布置成 SHORT_GRASS（实际 " + describe(level, target) + "）");

        PortalLinkManager.PortalPair pair = links.createPair(
                PortalEndpoint.world(aOrigin, AXIS_W, AXIS_H, WIDTH, HEIGHT),
                PortalEndpoint.world(bOrigin, AXIS_W_FLIPPED, AXIS_H, WIDTH, HEIGHT),
                level.dimension(), level.dimension());

        final ItemStack held = new ItemStack(Items.STONE, HELD_COUNT);
        GameProfile profile = new GameProfile(UUID.randomUUID(), "APSableSameDimPlace");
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
            level.addNewPlayer(player);
            // 原版第一包会带一次隐式位置重置，先跑一次 tick 把这类无关流量吃掉。
            listener.tick();
            connection.packets.clear();

            // 脚位直接取锚点（平台上方一格），眼位由 getEyeHeight() 现算——不硬编码 1.62，
            // 否则前提自证里的 eye.y 会随版本漂移，出口点与 HIT_Y 也跟着漂。
            player.setPos(base.getX() + 1.5, base.getY(), base.getZ() + PLAYER_STANDOFF);
            // yaw=180 ⇒ 视线 (0,0,-1)；pitch=0 ⇒ 水平。这正是「站在门前正对着门洞」。
            player.setYRot(180.0F);
            player.setXRot(0.0F);
            player.setNoGravity(true);
            player.setDeltaMovement(Vec3.ZERO);
            check(!player.gameMode.isCreative() && !player.isSpectator() && !player.noPhysics,
                    "前提：本测试要求原版生存放置语义（BlockItem#place 会 shrink 1），实际 gameMode="
                            + player.gameMode.getGameModeForPlayer() + " spectator=" + player.isSpectator()
                            + " noPhysics=" + player.noPhysics);
            player.setItemInHand(InteractionHand.MAIN_HAND, held);

            PortalGeometry source = pair.forward().a().resolve(links.frameProvider());
            PortalGeometry destination = pair.forward().b().resolve(links.frameProvider());
            return new SameDimRig(level, links, pair, target, aOrigin, bOrigin, player, channel, held,
                    source, destination);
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
                        clearSameDimBlocks(level, target);
                        resetServices();
                    }
                }
            }
            throw failure;
        }
    }

    /**
     * 同维度几何前提自证：视线穿过 A 门洞、出口点满足映射不变式、两段距离在预算内、
     * 出口射线<b>正好命中目标格</b>且命中面就是 payload 上报的那一面。
     *
     * <p>全部用与服务端<b>同一份数学</b>算出来（{@link CrossPortalRay} / {@link CrossPortalReach} /
     * 同一条 {@code level.clip}），所以它证明的是「夹具让服务端可能接受」，而不是「服务端接受了」——
     * 后者由用例自己的方块断言负责。一旦失败，日志能区分「夹具坏了」与「产品坏了」。
     */
    private static void assertSameDimAimPremise(SameDimRig rig, Direction expectedFace, Block expectedTarget) {
        ServerLevel level = rig.level();
        check(level.getBlockState(rig.target()).is(expectedTarget),
                "前提：目标格 " + describe(level, rig.target()) + " 应为 " + expectedTarget);

        double reach = CrossPortalReach.clampLimit(rig.player().blockInteractionRange());
        Vector3d eye = eyeOf(rig.player());
        Vector3d look = lookOf(rig.player());
        Optional<CrossPortalRay.Hit> maybe = CrossPortalRay.find(rig.pair().forward(), true, rig.source(),
                rig.destination(), eye, look, reach);
        check(maybe.isPresent(),
                "前提：视线没有穿过 A 门洞（eye=" + describe(eye) + " look=" + describe(look)
                        + " maxReach=" + reach + "）");
        CrossPortalRay.Hit hit = maybe.get();

        check(near(hit.entryDistance(), PLAYER_STANDOFF),
                "前提：眼睛到 A 门面应为 " + PLAYER_STANDOFF + " 格，实际 " + hit.entryDistance());
        // 刚性映射的两个不变式（用眼睛坐标表述，不写死任何格数）：
        //   x 不变 —— A 与 B 的矩形横向重合，且 (W-u) 与 -X 轴恰好抵消；
        //   y 抬 PAIR_GAP —— v 不变，B 的原点只比 A 高一个间距。
        check(near(hit.exitPoint().x, eye.x) && near(hit.exitPoint().y, eye.y + PAIR_GAP),
                "前提：出口点应为 (" + eye.x + ", " + (eye.y + PAIR_GAP) + ", ...)，实际 " + hit.exitPoint()
                        + "（映射或门对朝向变了？）");
        // 出口点按定义落在出口门平面上（d' = -d）：门面是零厚度薄片，有符号距离必须为 0。
        check(near(rig.destination().signedDistance(hit.exitPoint()), 0.0),
                "前提：出口点必须落在出口门平面上，实际有符号距离 "
                        + rig.destination().signedDistance(hit.exitPoint()));

        CrossPortalReach.Budget budget = CrossPortalReach.evaluate(eye, hit.entryPoint(), hit.exitPoint(),
                centerOf(rig.target()), reach);
        check(budget.ok(), "前提：触及预算不成立 (entry=" + budget.entryDistance()
                + ", exit=" + budget.exitDistance() + ", limit=" + budget.limit() + ")"
                + "（两段都必须 <= 上限，且两段之和 <= 上限）");

        BlockHitResult clip = clipExit(level, rig.player(), hit);
        check(clip.getType() == HitResult.Type.BLOCK && clip.getBlockPos().equals(rig.target()),
                "前提：出口射线没有命中目标格 " + rig.target() + "，实际 " + clip.getType()
                        + " @ " + clip.getBlockPos());
        check(clip.getDirection() == expectedFace,
                "前提：出口射线的命中面应为 " + expectedFace + "，实际 " + clip.getDirection()
                        + "——targetsPos() 会因朝向不符而拒绝");
    }

    /** 同维度夹具的全套清场：方块 → 掉落物 → 静态表 → 玩家/通道/门。 */
    private static void closeSameDimRig(SameDimRig rig) {
        try {
            clearSameDimBlocks(rig.level(), rig.target());
            clearDrops(rig.level(), rig.target());
        } finally {
            try {
                resetServices();
            } finally {
                rig.close();
            }
        }
    }

    /** 把夹具改过的四格一起清回空气：目标格、出口走廊两格、支撑格。 */
    private static void clearSameDimBlocks(ServerLevel level, BlockPos target) {
        BlockPos corridor = target.relative(SAME_DIM_HIT_FACE);
        BlockPos[] touched = {target, corridor, corridor.relative(SAME_DIM_HIT_FACE), target.below()};
        for (BlockPos pos : touched) {
            level.setBlockAndUpdate(pos, Blocks.AIR.defaultBlockState());
        }
    }

    /** 清掉两张按玩家存的静态表：任何一张留着都会污染后续用例（门表由夹具负责）。 */
    private static void resetServices() {
        CrossPortalDiggingService.reset();
        CrossPortalContainerSession.reset();
    }

    /** 清掉某一格附近的掉落物（破坏用例产生的 {@link ItemEntity}）。 */
    private static void clearDrops(ServerLevel level, BlockPos center) {
        AABB box = new AABB(center).inflate(8.0);
        for (ItemEntity item : level.getEntitiesOfClass(ItemEntity.class, box)) {
            item.discard();
        }
    }

    // ------------------------------------------------------------------
    // 真实 ServerPlayer 夹具
    // ------------------------------------------------------------------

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
    // 延时序列与幂等清场
    // ------------------------------------------------------------------

    /**
     * 一次性标记：延时序列里「清场」可能从多处置位（中途回调抛异常、最后一个回调的 {@code finally}），
     * 这里保证世界、玩家与静态表只被收一次；已清场之后到达的回调会直接返回，
     * 不会对着已关闭的玩家发包。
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
     * <p>延时序列一旦某一步抛异常就不再继续，挂在最后一步的清场回调也就永远不执行；
     * 而断言失败又会从 {@code runAfterDelay} 回调冒到 server tick。所以每个回调都必须自带
     * 「失败也收干净」的出口——这是本类清场纪律里最容易漏的一条。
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

    /** 以 {@code center} 为心、{@code radius} 为半边的立方体快照（键是不可变坐标）。 */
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

    /**
     * 快照里「从非 {@code expect} 变成 {@code expect}」的格子。
     *
     * <p>用差分而不是直接数方块数：判据是<b>这一次点击让哪几格长出了方块</b>，
     * 这样即使盒子外／盒子内本来就有同类方块（平台是石头）也不会误判。
     */
    private static List<BlockPos> grownCells(ServerLevel level, Map<BlockPos, BlockState> before, Block expect) {
        List<BlockPos> grew = new ArrayList<>();
        for (Map.Entry<BlockPos, BlockState> entry : before.entrySet()) {
            if (!entry.getValue().is(expect) && level.getBlockState(entry.getKey()).is(expect)) {
                grew.add(entry.getKey());
            }
        }
        return grew;
    }

    /** 快照盒里当前有多少格是 {@code expect}（「只有 1 个」的字面读法）。 */
    private static int countIn(ServerLevel level, Iterable<BlockPos> box, Block expect) {
        int total = 0;
        for (BlockPos pos : box) {
            if (level.getBlockState(pos).is(expect)) {
                total++;
            }
        }
        return total;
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

    /** 失败信息用的方块读数：维度 + 坐标 + 状态 + 是否已加载。 */
    private static String describe(ServerLevel level, BlockPos pos) {
        return level.dimension().location() + " " + pos.toShortString() + " -> "
                + level.getBlockState(pos) + "（loaded=" + level.isLoaded(pos) + "）";
    }

    private static String describe(Vector3d vector) {
        return String.format("(%.3f,%.3f,%.3f)", vector.x, vector.y, vector.z);
    }

    private static boolean near(double actual, double expected) {
        return Math.abs(actual - expected) <= EPS;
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
}
