package com.aeroportal.gametest;

import com.aeroportal.AeroPortals;
import com.aeroportal.net.CrossPortalInteractPayload;
import com.aeroportal.net.CrossPortalSoundPayload;
import com.aeroportal.portal.CrossPortalRay;
import com.aeroportal.portal.CrossPortalReach;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.portal.PortalLinkManager;
import com.aeroportal.portal.PortalTransform;
import com.aeroportal.server.CrossPortalContainerSession;
import com.aeroportal.server.CrossPortalDiggingService;
import com.aeroportal.server.CrossPortalInteractionService;
import com.aeroportal.server.CrossPortalSoundForwarder;
import com.aeroportal.teleport.PortalChunkWarmer;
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
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ButtonBlock;
import net.minecraft.world.level.block.FaceAttachedHorizontalDirectionalBlock;
import net.minecraft.world.level.block.HorizontalDirectionalBlock;
import net.minecraft.world.level.block.LeverBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.AttachFace;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.PlayLevelSoundEvent;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.network.registration.NetworkRegistry;
import org.joml.Vector3d;

/**
 * 跨维度隔门「拉杆 / 按钮」交互，以及「目标维度的方块音应当被转发」这条链路里
 * <b>可被服务端观测到</b>的那一半。
 *
 * <h2>为什么这条用例必须跨维度</h2>
 * <p>{@code CrossPortalInteractionService} 的交互分支最后落到
 * {@code BlockState#useItemOn} → {@code useWithoutItem}，拉杆/按钮的翻转完全发生在
 * <b>目标维度</b>的 {@code ServerLevel} 上。同维度用例（{@code CrossPortalInteractionGameTest}）
 * 里"源维度"与"目标维度"是同一个对象，于是"到底在哪个 ServerLevel 上翻的"这件事
 * <b>结构上不可见</b>——写错维度也会绿。本类把门 B 放到下界近原点，让"玩家所在维度 ≠
 * 目标维度"成为常态。
 *
 * <h2>为什么拉杆/按钮要单独一条用例，而不是复用"放置"那条</h2>
 * <p>放置分支走 {@code BlockItem#place}，交互分支走 {@code useItemOn → useWithoutItem}。
 * 两条路径在 {@code CrossPortalInteractionService} 里是<b>不同分支</b>：
 * 交互分支还多一层 {@code ItemInteractionResult} 的状态机（
 * {@code consumesAction} / {@code PASS_TO_DEFAULT_BLOCK_INTERACTION}）。
 * 拉杆/按钮不覆写 {@code useItemOn}，所以它们只能靠
 * "默认返回值恰好是 {@code PASS_TO_DEFAULT_BLOCK_INTERACTION}" 才进得了
 * {@code useWithoutItem}——这条依赖一旦被上游改掉，隔门拉杆会静默失效，
 * 而放置用例永远发现不了。本类两条用例就是钉住这条依赖。
 *
 * <h2>几何：所有数字都是算出来的</h2>
 * <p>门 A 在结构内（{@code absolutePos(1,1,1)}），门 B 在下界 {@code (0,64,0)}；两扇门的基底都是
 * {@code axisW=+X, axisH=+Y}，门面法向 = {@code axisW × axisH} = <b>+Z</b>，
 * 映射是刚体旋转 {@code (u,v,d) -> (W-u, v, -d)}。
 * <p>玩家站在门 A 正前方 2 格、眼位取门矩形内 {@code (u,v)=(1.5,1.5)}：
 * 入口距离 2.0；出口点 = {@code (0.5, 65.5, 0)}；出口方向 +Z；剩余额度 2.5。
 * 出口射线沿 +Z 走，第一格就是 {@code (0,65,1)}。
 *
 * <h2>拉杆/按钮的「朝向」为什么必须显式写成 WALL + NORTH</h2>
 * <p>方块状态默认就是 {@code face=wall, facing=north}，但这里刻意显式写出来并断言，
 * 原因是<b>外形盒</b>由这两个属性决定，而外形盒决定出口射线能不能打中它：
 * <ul>
 *   <li>拉杆 {@code NORTH_AABB = box(5,4,10,11,12,16)} → 局部 z∈[0.625,1.0]，
 *       即板子贴在本格 <b>+Z 面</b>，手柄朝 -Z（NORTH）；</li>
 *   <li>按钮 {@code NORTH_AABB = box(5,6,14,11,10,16)} → 局部 z∈[0.875,1.0]，同一侧。</li>
 * </ul>
 * <p>两者的外形都覆盖 {@code (x,y)=(0.5,0.5)}（也就是出口射线穿过的高度），
 * 所以射线会在局部 z=0.625 / 0.875 处命中，命中面是 <b>NORTH</b>（-Z 面）。
 * <p>顺带解释了"支撑格为什么在 z+1"：{@code FaceAttachedHorizontalDirectionalBlock#canSurvive}
 * 对 {@code WALL} 取 {@code getConnectedDirection(state)=FACING}，再取反得到支撑方向，
 * 于是 {@code facing=NORTH} 的支撑格是 {@code (0,65,2)}——正好在射线打中目标之后，
 * 不会挡路。所以本类给拉杆/按钮都放了真实的石头支撑格，而不是靠"setBlockAndUpdate 不校验
 * canSurvive"蒙过去。
 *
 * <h2>音效这条用例到底证明了什么、没证明什么</h2>
 * <p>被验证的链路是：隔门拉杆 → 目标维度 {@code ServerLevel#playSound} →
 * NeoForge 把 {@code PlayLevelSoundEvent.AtPosition} 抛到 game bus →
 * {@code CrossPortalSoundForwarder} 用 {@link PortalTransform#mapPosition} 把声源映回源维度
 * → 定向发给源侧听众 → 客户端 {@code CrossPortalSoundClient} 落音。
 * <p>GameTest 跑在专用服务端上、没有客户端，所以本类<b>不断言包到达客户端</b>；
 * 它断言的是这条链路里服务端那一半：
 * <ol>
 *   <li>事件确实在<b>下界</b>的 ServerLevel 上抛出（不是主世界、也不是别的位置）；</li>
 *   <li>用门对几何 + {@code mapPosition(dst→src)} 手工算出的源侧坐标落在源门面附近
 *       （&lt; {@link PortalChunkWarmer#ACTIVATION_RANGE} 格，与转发器自己的听众半径同一把尺子），
 *       且落在源门面的<b>背面</b>（局部 d&lt;0）——参数顺序反了会立刻变成 d&gt;0。</li>
 * </ol>
 * <p>这两条合起来钉住了转发器的输入与它唯一的那段数学；"包有没有真的发出去"由
 * {@code CrossPortalDigFeedbackGameTest} 那条同维度负向用例覆盖，本类不重复造第二份。
 *
 * <h2>下界落点为什么必须是近原点坐标</h2>
 * <p>GameTest 会把结构摆到极远位置（本机实测 ~-7.2M）。一旦下界也用那组坐标，
 * {@code ServerLevel#getChunk} 就要在冷世界里同步生成一片极远的下界区块——CI 上是十几分钟。
 * 原点附近的区块属于下界出生点区块带，最坏也是最便宜的那一片。所以下界坐标一律是
 * {@code NETHER_*} 常量，<b>绝不</b>从 {@code helper.absolutePos(...)} 推导。
 *
 * <h2>为什么用 region ticket 而不是 {@code setChunkForced}</h2>
 * <p>{@code setChunkForced} 会把坐标写进 {@code ForcedChunksSavedData} 并落盘：下一次跑测试时
 * 那些区块在服务端启动阶段就被加载好了，测试于是"本地绿、CI 红"（热世界假绿）。
 * 这里用只在内存里生效的 {@code addRegionTicket}，再用一个<b>探针方块</b>把"区块真的加载且可写"
 * 自证出来——探针读不回来就直接失败，而不是让后面所有"方块没变"的断言退化成假绿。
 *
 * <h2>为什么每个用例一个独立 batch</h2>
 * <p>{@code CrossPortalDiggingService.SESSIONS} / {@code CrossPortalContainerSession} /
 * {@code CrossPortalSoundForwarder} 的限流表都是进程级静态表，{@code PortalSavedData} 里的门记录
 * 也是全局的，而下界那几格更是四个用例共用的固定坐标。同 batch 的 GameTest 是并行 tick 的，
 * 共用状态会让断言互相污染。一个用例一个 batch ⇒ 串行执行 ⇒ 可复现。
 *
 * <h2>断言为什么抛 {@link GameTestAssertException} 而不是 {@code AssertionError}</h2>
 * <p>原版 {@code GameTestAssertException} 是 {@code RuntimeException}，被 GameTest 框架捕获后
 * 只让<b>这一条</b>用例失败。而 {@code AssertionError} 是 {@code Error}，会穿出 server tick，
 * 把整个 GameTestServer 带走——一条断言失败会变成"全部用例都没跑"。
 *
 * <h2>模板</h2>
 * <p>{@code @GameTest(template = "portal_platform")} 会被 NeoForge 按<b>类名小写</b>加前缀，
 * 解析成 {@code aeroportal:crossportalcrossdimcontainergametest.portal_platform}，
 * 因此资源目录里必须有同名的 nbt（{@code data/aeroportal/structure/} 下已有）。
 * 少了它会直接 {@code IllegalStateException: Missing test structure} 让整个 GameTestServer 崩掉。
 */
@GameTestHolder("aeroportal")
public class CrossPortalCrossDimContainerGameTest {

    // ------------------------------------------------------------------ 跨维度夹具几何

    private static final Vector3d AXIS_W = new Vector3d(1, 0, 0);
    private static final Vector3d AXIS_H = new Vector3d(0, 1, 0);

    /** 门矩形尺寸：局部 u∈[0,WIDTH]、v∈[0,HEIGHT]，法向 = axisW × axisH = +Z。 */
    private static final double WIDTH = 2.0;
    private static final double HEIGHT = 3.0;

    /** 下界落点：近原点（理由见类注释，绝不能从结构坐标推导）。 */
    private static final int NETHER_X = 0;
    private static final int NETHER_Y = 64;
    private static final int NETHER_Z = 0;

    /** 门 A 在结构里的原点（相对坐标）：portal_platform 是 5×5 的石头平台。 */
    private static final BlockPos ENTRY_RELATIVE = new BlockPos(1, 1, 1);

    /** 眼位在门矩形内的局部坐标：取两格公共面的中线，避免射线贴边。 */
    private static final double EYE_U = 1.5;
    private static final double EYE_V = 1.5;

    /** 眼睛到入口门面的距离（格）：与出口段 1.625/1.875 相加仍 &lt; 4.5。 */
    private static final double ENTRY_DISTANCE = 2.0;

    /** 下界目标格：出口点 {@code (0.5, 65.5, 0)} 沿 +Z 的第一格，就是任务指定的 {@code (0,65,1)}。 */
    private static final BlockPos NETHER_TARGET = new BlockPos(NETHER_X, NETHER_Y + 1, NETHER_Z + 1);

    /**
     * 目标格的支撑格 {@code (0,65,2)}。
     *
     * <p>必须存在：{@code face=wall, facing=north} 的拉杆/按钮，其板子贴在<b>本格 +Z 面</b>上，
     * {@code canSurvive} 要求的支撑格正是 {@code z+1}。它在射线命中目标之后，不会挡路。
     */
    private static final BlockPos NETHER_SUPPORT = new BlockPos(NETHER_X, NETHER_Y + 1, NETHER_Z + 2);

    /** 出口点所在的那一格（射线起点正落在它的最小 Z 边界上）：必须是空气。 */
    private static final BlockPos NETHER_CORRIDOR = new BlockPos(NETHER_X, NETHER_Y + 1, NETHER_Z);

    /** 探针方块：只用来证明落点区块真的加载且可写，位置远在门搜索盒之外。 */
    private static final BlockPos NETHER_PROBE = new BlockPos(8, NETHER_Y, 8);

    private static final ChunkPos NETHER_CHUNK = new ChunkPos(0, 0);

    /**
     * 测试自建的区块票据类型。
     *
     * <p>两参 {@code TicketType.create(name, comparator)} 的 timeout 是 0（永不过期），
     * 比 {@code TicketType.PORTAL} 的 300 tick 超时更可控；比较器必须与 {@code PLAYER}/{@code FORCED}
     * 一致用 {@code ChunkPos::toLong}，否则同一个 key 会被当成两个条目。
     */
    private static final TicketType<ChunkPos> CROSS_DIMENSION_TICKET =
            TicketType.create("aeroportal_gametest_cross_dim_container", Comparator.comparingLong(ChunkPos::toLong));

    /** 清场时要还原成空气的下界格子。 */
    private static final BlockPos[] NETHER_TOUCHED = {
            NETHER_CORRIDOR, NETHER_TARGET, NETHER_SUPPORT, NETHER_PROBE,
    };

    // ------------------------------------------------------------------ 同维度夹具几何

    /** B 侧宽度轴（-X）：取 -X 才让 B 的法向成为 {@code axisW × axisH = -Z}，两扇门正面相对。 */
    private static final Vector3d AXIS_W_FLIPPED = new Vector3d(-1, 0, 0);

    /** 门对间距（格），沿 Y 拉开。理由见 {@code CrossPortalInteractionGameTest} 类注释。 */
    private static final int PAIR_GAP = 10;

    /** 玩家脚位到 A 门面的水平距离（格）。 */
    private static final double PLAYER_STANDOFF = 2.0;

    /** 同维度布局里目标格相对锚点的偏移（与 {@code CrossPortalInteractionGameTest} 同一套算术）。 */
    private static final int TARGET_DX = 1;
    private static final int TARGET_DY = PAIR_GAP + 1;
    private static final int TARGET_DZ = 0;

    /** 几何量比较容差（格）。 */
    private static final double EPS = 1.0e-6;

    // ------------------------------------------------------------------ 音效夹具常量

    /**
     * 源侧听众半径（格）：直接复用转发器自己用的那把尺子。
     *
     * <p>不写死 24 的副本，是为了让"映射点到源门面的距离"这条断言与
     * {@code CrossPortalSoundForwarder#LISTENER_RANGE} 永远同一口径——它调大调小都只是
     * "站得更远还听不听得见"，不该让本用例变红。
     */
    private static final double LISTENER_RANGE = PortalChunkWarmer.ACTIVATION_RANGE;

    /** 拉杆音的音量：{@code LeverBlock#playSound} 写死 0.3F，用它算可听半径。 */
    private static final float LEVER_VOLUME = 0.3F;

    // ------------------------------------------------------------------ 用例

    /**
     * 隔门拉杆：主世界朝门 A 发 {@code place=false}，下界 {@code (0,65,1)} 的 LEVER 的
     * {@code POWERED} 必须从 false 翻成 true，主世界同坐标一动不动。
     *
     * <p>翻转是唯一可靠的判据：{@code LeverBlock#useWithoutItem} 在服务端做的第一件事就是
     * {@code state.cycle(POWERED)}，随后才 {@code setBlock} 与 {@code playSound}。
     * 断言的是<b>读回来的世界状态</b>，不是返回值，所以"服务端以为自己做完了但世界没变"这类
     * 缺陷（写错维度、写错格）跑不掉。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 200, batch = "xdcontainer1")
    public static void crossDimLeverToggle(GameTestHelper helper) {
        PortalRig rig = openRig(helper);
        PlayerFixture player = null;
        try {
            ServerLevel nether = rig.nether();
            placeWallDevice(nether, Blocks.LEVER, NETHER_TARGET, NETHER_SUPPORT, Direction.NORTH);
            checkLeverPremise(helper, nether, NETHER_TARGET, Direction.NORTH);
            // 维度隔离的对照读数：主世界绝对 (0,65,1) 与下界目标格同坐标。
            BlockState overworldBefore = rig.overworld().getBlockState(NETHER_TARGET);

            player = openPlayer(helper, rig.overworld(), "APCrossDimLever");
            standAtEye(player, rig.entryBase().getX() + EYE_U, rig.entryBase().getY() + EYE_V,
                    rig.entryBase().getZ() + ENTRY_DISTANCE);
            assertAimPremise(helper, rig.links(), rig.pair(), player.player(), true, nether,
                    NETHER_TARGET, Direction.NORTH);

            interact(rig, player.player(), NETHER_TARGET, Direction.NORTH, 0.5F, 0.5F, 0.625F);

            check(helper, powered(nether, NETHER_TARGET, true),
                    "隔门拉杆没有翻起：下界 " + describe(nether, NETHER_TARGET)
                            + "（期望 powered=true）。服务端交互分支的顺序是 "
                            + "useItemOn → (PASS_TO_DEFAULT_BLOCK_INTERACTION) → useWithoutItem；"
                            + "若这里仍是 powered=false，说明这条交互没有落到目标维度的 useWithoutItem 上"
                            + "（被 resolve() 拒了、或 useItemOn 的返回值不再是 PASS_TO_DEFAULT_BLOCK_INTERACTION）");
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
     * 隔门按钮：下界 {@code (0,65,1)} 的 STONE_BUTTON 被隔门按下后 {@code POWERED} 必须为 true。
     *
     * <p>只断言 true、不断言"20 tick 后自动弹回"：{@code ButtonBlock#press} 里
     * {@code scheduleTick} 的弹回是原版自己的调度，与本模组无关；在本用例里多等 20 tick
     * 只会把"隔门能不能按下去"这条断言稀释成"原版按钮计时器准不准"。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 200, batch = "xdcontainer2")
    public static void crossDimButtonPress(GameTestHelper helper) {
        PortalRig rig = openRig(helper);
        PlayerFixture player = null;
        try {
            ServerLevel nether = rig.nether();
            placeWallDevice(nether, Blocks.STONE_BUTTON, NETHER_TARGET, NETHER_SUPPORT, Direction.NORTH);
            checkButtonPremise(helper, nether, NETHER_TARGET, Direction.NORTH);
            BlockState overworldBefore = rig.overworld().getBlockState(NETHER_TARGET);

            player = openPlayer(helper, rig.overworld(), "APCrossDimButton");
            standAtEye(player, rig.entryBase().getX() + EYE_U, rig.entryBase().getY() + EYE_V,
                    rig.entryBase().getZ() + ENTRY_DISTANCE);
            assertAimPremise(helper, rig.links(), rig.pair(), player.player(), true, nether,
                    NETHER_TARGET, Direction.NORTH);

            interact(rig, player.player(), NETHER_TARGET, Direction.NORTH, 0.5F, 0.5F, 0.875F);

            check(helper, powered(nether, NETHER_TARGET, false),
                    "隔门按钮没有被按下：下界 " + describe(nether, NETHER_TARGET)
                            + "（期望 powered=true）。ButtonBlock#useWithoutItem 的第一行就是"
                            + "\"已按下则直接 CONSUME\"，所以 powered=false 意味着它根本没被调到");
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
     * 音效转发的事件面：隔门拉杆在下界真的响了一声 {@code LEVER_CLICK}，且它的源侧镜像点
     * 落在源门面附近、门后一侧。
     *
     * <h2>为什么临时监听器要用 register/unregister 而不是 addListener(Consumer)</h2>
     * <p>{@code IEventBus#unregister(Object)} 的实现是"按 owner 对象从 listeners 表里摘掉"，
     * 而 {@code register(instance)} 的 owner 就是那个实例本身，语义最直白。
     * 监听器注册后必须反注册：{@code NeoForge.EVENT_BUS} 是进程级单例，
     * 泄漏一个监听器会让后面所有用例都多一份记录（还会多一次 {@code getLevel()} 判定）。
     *
     * <h2>为什么不断言包到达客户端</h2>
     * <p>GameTest 跑在专用服务端上，没有 {@code Minecraft} 实例、没有 {@code SoundManager}，
     * {@code CrossPortalSoundClient#play} 根本不会被调用。断"包到了客户端"在这里只能是伪造。
     * 见类注释里的分工说明。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 200, batch = "xdcontainer3")
    public static void crossDimSoundForwardedToSourcePlayer(GameTestHelper helper) {
        PortalRig rig = openRig(helper);
        PlayerFixture player = null;
        SoundProbe probe = null;
        try {
            ServerLevel nether = rig.nether();
            placeWallDevice(nether, Blocks.LEVER, NETHER_TARGET, NETHER_SUPPORT, Direction.NORTH);
            checkLeverPremise(helper, nether, NETHER_TARGET, Direction.NORTH);

            player = openPlayer(helper, rig.overworld(), "APCrossDimSound");
            standAtEye(player, rig.entryBase().getX() + EYE_U, rig.entryBase().getY() + EYE_V,
                    rig.entryBase().getZ() + ENTRY_DISTANCE);
            assertAimPremise(helper, rig.links(), rig.pair(), player.player(), true, nether,
                    NETHER_TARGET, Direction.NORTH);

            probe = new SoundProbe();
            NeoForge.EVENT_BUS.register(probe);
            interact(rig, player.player(), NETHER_TARGET, Direction.NORTH, 0.5F, 0.5F, 0.625F);

            // 前提：交互真的生效了。少了这一步，"没有音效"无法与"交互压根没执行"区分开。
            check(helper, powered(nether, NETHER_TARGET, true),
                    "前提：隔门拉杆没有翻起（" + describe(nether, NETHER_TARGET)
                            + "），后面的音效断言就失去意义了");

            // (1) 事件必须在**下界**的 ServerLevel 上抛出，且位置就是那一格的中心。
            List<PlayLevelSoundEvent.AtPosition> clicks = probe.leverClicks(nether, NETHER_TARGET);
            check(helper, !clicks.isEmpty(),
                    "下界没有抛出 LEVER_CLICK 事件：转发器的输入都不存在。"
                            + "探针记录到的事件=" + probe.summary()
                            + "；下界方块=" + describe(nether, NETHER_TARGET));
            PlayLevelSoundEvent.AtPosition event = clicks.get(0);
            Vec3 soundPos = event.getPosition();
            check(helper, near(soundPos.x, NETHER_TARGET.getX() + 0.5)
                            && near(soundPos.y, NETHER_TARGET.getY() + 0.5)
                            && near(soundPos.z, NETHER_TARGET.getZ() + 0.5),
                    "LEVER_CLICK 的位置不是那一格的中心：" + soundPos
                            + "（期望 " + (NETHER_TARGET.getX() + 0.5) + ","
                            + (NETHER_TARGET.getY() + 0.5) + "," + (NETHER_TARGET.getZ() + 0.5) + "）");
            check(helper, event.getSource() == net.minecraft.sounds.SoundSource.BLOCKS,
                    "LEVER_CLICK 的音源类别应为 BLOCKS，实际 " + event.getSource());

            // (2) 转发器唯一的数学：把声源从**出口门**映回**源门**。
            //     参数顺序必须是 mapPosition(dst, src, p)（见 CrossPortalDiggingService 同一处用法）；
            //     反了就得到门对另一侧的一组坐标，距离立刻爆掉。
            PortalGeometry srcGate = rig.pair().forward().a().resolve(rig.links().frameProvider());
            PortalGeometry dstGate = rig.pair().forward().b().resolve(rig.links().frameProvider());
            Vector3d mapped = PortalTransform.mapPosition(dstGate, srcGate,
                    new Vector3d(soundPos.x, soundPos.y, soundPos.z));
            double distance = gateCenter(srcGate).distance(mapped);
            check(helper, distance < LISTENER_RANGE,
                    "映射后的源侧坐标离源门面 " + distance + " 格，超出听众半径 " + LISTENER_RANGE
                            + "：转发器会把这条声音丢掉。mapped=" + describe(mapped)
                            + " srcGate.origin=" + describe(srcGate.origin())
                            + " dstGate.origin=" + describe(dstGate.origin()));
            // 声音必须从"门后"传来：局部 d<0 是门面背面（玩家看不到的一侧），
            // 正是隔着门看到/听到对侧世界的方向。d>0 说明映射把声音放到了玩家这一侧。
            Vector3d local = srcGate.toLocal(mapped);
            check(helper, local.z < 0.0,
                    "映射点落在源门面的正面（局部 d=" + local.z + " >= 0）："
                            + "mapPosition 的参数顺序反了，或门对的 a/b 侧取反了。mapped=" + describe(mapped));
        } finally {
            if (probe != null) {
                NeoForge.EVENT_BUS.unregister(probe);
            }
            if (player != null) {
                player.close();
            }
            closeRig(helper, rig);
        }
        helper.succeed();
    }

    /**
     * 同维度门对：拉杆音响起在**同一个**维度里，转发器必须跳过（否则玩家听到两遍）。
     *
     * <h2>这条为什么只能"间接 + 一条可观测的负断言"</h2>
     * <p>转发器的跳过条件是 {@code srcDim.equals(dstDim)}，而 {@code srcDim/dstDim} 只由门记录
     * 的 {@code dimA()/dimB()} 决定，不依赖玩家或声音。所以第一条断言钉的是<b>前提</b>：
     * 这对门的 {@code dimA().equals(dimB())} 为真——少了它，"没转发"可能只是门对恰好跨维度。
     * <p>在此之上加一条真正可观测的负断言：{@code CrossPortalSoundForwarder} 的发包出口是
     * {@code PacketDistributor#sendToPlayer}，它必然落进夹具的 {@link RecordingConnection}
     * （本仓 {@code PortalTeleportGameTest} / {@code CrossPortalDigFeedbackGameTest} 都已用同一条路
     * 观测过自定义负载），所以"玩家连接上一条 {@link CrossPortalSoundPayload} 都没有"是
     * 转发器跳过的直接证据，而不是"看不到所以断言不了"。
     * <p>为了让这条负断言不空转，还先自证转发器自己会用的两道粗筛都成立：
     * 听众（玩家眼睛）离源门面 &lt; 听众半径、声源离出口门面 &lt; 声音自身的可听半径。
     * 两道都过、却仍没有包 ⇒ 只可能是同维度跳过这条分支。
     * <p>残余的不可观测面（如实记在这里）：如果转发器压根没被注册到 game bus，
     * 或者发包路径本身抛异常被它自己的 {@code catch (RuntimeException)} 吞掉，
     * 这条负断言同样会绿——它只能证伪"发了包"，不能证明"转发器活着"。
     * 后者由跨维度那条链路在实机/其它用例里覆盖。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 200, batch = "xdcontainer4")
    public static void sameDimensionDoesNotForward(GameTestHelper helper) {
        SameDimRig rig = openSameDimRig(helper);
        PlayerFixture player = null;
        SoundProbe probe = null;
        try {
            ServerLevel level = rig.level();
            PortalLink link = rig.pair().forward();

            // 前提 1：这对门两侧是同一个维度。转发器的跳过分支就是拿它做判据的。
            check(helper, link.dimA() != null && link.dimA().equals(link.dimB()),
                    "前提：同维度门对的两侧维度必须相等，实际 dimA=" + link.dimA() + " dimB=" + link.dimB()
                            + "——不相等时「没转发」就证明不了任何事");

            placeWallDevice(level, Blocks.LEVER, rig.target(), rig.support(), Direction.SOUTH);
            checkLeverPremise(helper, level, rig.target(), Direction.SOUTH);

            player = openPlayer(helper, level, "APSameDimSound");
            standAtFeet(player, rig.base().getX() + 1.5, rig.base().getY(), rig.base().getZ() + PLAYER_STANDOFF);
            assertAimPremise(helper, rig.links(), rig.pair(), player.player(), true, level,
                    rig.target(), Direction.SOUTH);

            probe = new SoundProbe();
            NeoForge.EVENT_BUS.register(probe);
            interact(rig.links(), rig.pair(), player.player(), rig.target(), Direction.SOUTH, 0.5F, 0.5F, 0.125F);

            // 前提 2：交互真的执行了（否则根本没有声音，负断言变成空转）。
            check(helper, powered(level, rig.target(), true),
                    "前提：同维度隔门拉杆没有翻起（" + describe(level, rig.target())
                            + "），下面的音效断言会失去意义");

            // 前提 3：声音确实在**这个**维度里响过（转发器的输入存在）。
            List<PlayLevelSoundEvent.AtPosition> clicks = probe.leverClicks(level, rig.target());
            check(helper, !clicks.isEmpty(),
                    "同维度拉杆没有抛出 LEVER_CLICK 事件：探针记录=" + probe.summary()
                            + "；方块=" + describe(level, rig.target()));

            // 前提 4/5：转发器自己的两道粗筛都成立，唯一能让它不发包的就是同维度跳过。
            PortalGeometry srcGate = link.a().resolve(rig.links().frameProvider());
            PortalGeometry dstGate = link.b().resolve(rig.links().frameProvider());
            Vector3d eye = toVector(player.player().getEyePosition());
            double eyeDistance = gateCenter(srcGate).distance(eye);
            check(helper, eyeDistance < LISTENER_RANGE,
                    "前提：玩家眼睛离源门面 " + eyeDistance + " 格，已经超出听众半径 " + LISTENER_RANGE
                            + "——那样「没有包」是因为够不着，而不是因为同维度跳过");
            Vec3 soundPos = clicks.get(0).getPosition();
            float audible = SoundEvents.LEVER_CLICK.getRange(LEVER_VOLUME);
            double soundDistance = gateCenter(dstGate).distance(new Vector3d(soundPos.x, soundPos.y, soundPos.z));
            check(helper, soundDistance <= audible,
                    "前提：声源离出口门面 " + soundDistance + " 格，超出它自己的可听半径 " + audible
                            + "——转发器会在粗筛那一步就返回，测不到同维度跳过");

            // 结论：同维度门对不该产生任何转发包。
            List<CrossPortalSoundPayload> forwarded = player.soundPackets();
            check(helper, forwarded.isEmpty(),
                    "同维度门对仍然转发了 " + forwarded.size() + " 条跨门音效包 → 玩家会听到两遍"
                            + "（原版 broadcast 已经发过一次）。"
                            + "首条=" + (forwarded.isEmpty() ? "-" : forwarded.get(0))
                            + "；连接上的包=" + player.describePackets());
        } finally {
            if (probe != null) {
                NeoForge.EVENT_BUS.unregister(probe);
            }
            if (player != null) {
                player.close();
            }
            closeSameDimRig(helper, rig);
        }
        helper.succeed();
    }

    // ------------------------------------------------------------------ 门对夹具

    /** 一对跨维度门：A 在主世界结构内（{@code entryBase} 是它的绝对原点），B 在下界近原点。 */
    private record PortalRig(ServerLevel overworld, ServerLevel nether, PortalLinkManager links,
                             PortalLinkManager.PortalPair pair, BlockPos entryBase) {
    }

    /**
     * 建门对 + 把下界落点区块抬到可用状态 + 用探针方块自证。
     *
     * <p>任何一步失败（含前提断言）都不会留下半成品：门对在返回前才建好，
     * 之后不再做可能抛异常的事，调用方负责 {@link #closeRig}。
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

        // 1) 显式生成落点区块；2) region ticket：33 - distance = 31 → entity-ticking（不用 setChunkForced，会写盘）。
        nether.getChunk(NETHER_CHUNK.x, NETHER_CHUNK.z);
        nether.getChunkSource().addRegionTicket(CROSS_DIMENSION_TICKET, NETHER_CHUNK, 2, NETHER_CHUNK);
        // 3) 探针方块自证：区块真的加载且可写。读不回来就直接失败，
        //    否则后面所有"方块没变/变了"的断言都会退化成"根本没写进去"。
        nether.setBlockAndUpdate(NETHER_PROBE, Blocks.STONE.defaultBlockState());
        check(helper, nether.isLoaded(NETHER_PROBE) && nether.getBlockState(NETHER_PROBE).is(Blocks.STONE),
                "下界探针方块写不进去 → 落点区块没有真正加载，跨维度用例的前提不成立："
                        + describe(nether, NETHER_PROBE));

        // 出口点到目标格之间的那一格必须是空气：射线起点正落在它的最小 Z 边界上，
        // 那格若是实心方块，原版 clip 会以距离 0 命中它，"必须正好命中上报坐标"就过不去。
        nether.setBlockAndUpdate(NETHER_CORRIDOR, Blocks.AIR.defaultBlockState());

        // 维度隔离断言读的是"主世界绝对 (0,65,1)"这一格：它就是下界目标格的同坐标对照，
        // 必须可读（否则隔离断言读到的是未加载区块的默认值）。原点区块属于出生点区块带，最便宜。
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

    /** 清场：下界格子还原成空气、丢掉落物、撤票、解链、丢会话表。任何一步抛异常也要把门对删掉。 */
    private static void closeRig(GameTestHelper helper, PortalRig rig) {
        try {
            ServerLevel nether = rig.nether();
            discardItems(nether, NETHER_TARGET, 8.0);
            for (BlockPos pos : NETHER_TOUCHED) {
                nether.setBlockAndUpdate(pos, Blocks.AIR.defaultBlockState());
            }
            nether.getChunkSource().removeRegionTicket(CROSS_DIMENSION_TICKET, NETHER_CHUNK, 2, NETHER_CHUNK);
        } finally {
            try {
                rig.links().removePair(rig.pair().pairId());
            } finally {
                resetServices();
            }
        }
    }

    /** 同维度门对：A 在结构内、B 沿 +Y 抬高 {@link #PAIR_GAP} 格（几何与交互用例完全一致）。 */
    private record SameDimRig(ServerLevel level, PortalLinkManager links, PortalLinkManager.PortalPair pair,
                              BlockPos base, BlockPos target, BlockPos support) {
    }

    /**
     * 建一对同维度门 + 造玩家站位所需的空腔。
     *
     * <p>门对沿 <b>Y</b> 拉开而不是横向：横向拉 10 格必然把门面与目标格送出结构 5x5 足迹，
     * 那里既可能撞上相邻结构的屏障环，也会触发冷世界的远坐标同步区块生成。
     * Y 不参与区块键，所以两扇门与目标格仍全在结构自己那一列区块里。
     */
    private static SameDimRig openSameDimRig(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        PortalLinkManager links = AeroPortals.links();
        check(helper, links != null, "portal link manager not initialised");

        BlockPos base = helper.absolutePos(new BlockPos(1, 2, 1));
        Vector3d aOrigin = new Vector3d(base.getX(), base.getY(), base.getZ());
        // B 的原点 = A 的原点 + (2, PAIR_GAP, 2)：x 加 2 让 B 的矩形与 A 的矩形横向重合
        // （B 的宽度轴是 -X），z 加 2 把门面挪到结构内的另一侧。
        Vector3d bOrigin = new Vector3d(base.getX() + 2.0, base.getY() + PAIR_GAP, base.getZ() + 2.0);
        BlockPos target = base.offset(TARGET_DX, TARGET_DY, TARGET_DZ);
        // face=wall、facing=SOUTH 的外形盒贴在本格 -Z 面，支撑格因此在 z-1；
        // 它落在目标格「后面」，出口射线（从 +Z 向 -Z）打中目标之后才轮到它。
        BlockPos support = target.offset(0, 0, -1);

        check(helper, level.isLoaded(target),
                "前提：目标格所在区块未加载 " + target + "（夹具几何跑出结构足迹了）");
        // 出口点到目标格之间的那一格必须是空气：射线起点正落在它的最大 Z 边界上。
        level.setBlockAndUpdate(base.offset(TARGET_DX, TARGET_DY, 2), Blocks.AIR.defaultBlockState());
        level.setBlockAndUpdate(base.offset(TARGET_DX, TARGET_DY, 1), Blocks.AIR.defaultBlockState());

        PortalLinkManager.PortalPair pair = links.createPair(
                PortalEndpoint.world(aOrigin, AXIS_W, AXIS_H, WIDTH, HEIGHT),
                PortalEndpoint.world(bOrigin, AXIS_W_FLIPPED, AXIS_H, WIDTH, HEIGHT),
                level.dimension(), level.dimension());
        return new SameDimRig(level, links, pair, base, target, support);
    }

    /** 同维度清场：目标格/支撑格/射线走廊还原成空气、丢掉落物、解链、丢会话表。 */
    private static void closeSameDimRig(GameTestHelper helper, SameDimRig rig) {
        try {
            ServerLevel level = rig.level();
            discardItems(level, rig.target(), 8.0);
            level.setBlockAndUpdate(rig.target(), Blocks.AIR.defaultBlockState());
            level.setBlockAndUpdate(rig.support(), Blocks.AIR.defaultBlockState());
            level.setBlockAndUpdate(rig.base().offset(TARGET_DX, TARGET_DY, 1), Blocks.AIR.defaultBlockState());
            level.setBlockAndUpdate(rig.base().offset(TARGET_DX, TARGET_DY, 2), Blocks.AIR.defaultBlockState());
        } finally {
            try {
                rig.links().removePair(rig.pair().pairId());
            } finally {
                resetServices();
            }
        }
    }

    // ------------------------------------------------------------------ 方块夹具

    /**
     * 放一个「贴墙」的拉杆/按钮，并把它的支撑格一起放好。
     *
     * <p>顺序不能反：{@code FaceAttachedHorizontalDirectionalBlock#canSurvive} 要求
     * {@code pos.relative(FACING.getOpposite())} 那一格是坚实面；而 {@code setBlockAndUpdate}
     * 会触发邻居的 {@code updateShape}，所以先放设备再放支撑时，设备会被判成悬空而弹掉。
     *
     * <p>{@code FACE/FACING} 显式写出来（默认值恰好也是 WALL/NORTH）：外形盒由它们决定，
     * 而外形盒决定出口射线能不能打中、以及命中面是哪个方向。
     */
    private static void placeWallDevice(ServerLevel level, Block device, BlockPos pos, BlockPos support,
                                        Direction facing) {
        level.setBlockAndUpdate(support, Blocks.STONE.defaultBlockState());
        BlockState state = device.defaultBlockState()
                .setValue(FaceAttachedHorizontalDirectionalBlock.FACE, AttachFace.WALL)
                .setValue(HorizontalDirectionalBlock.FACING, facing);
        level.setBlockAndUpdate(pos, state);
    }

    /**
     * 拉杆前提：状态是 {@code face=wall}、朝向为期望值、且未通电。
     *
     * <p>朝向必须自证：外形盒由 {@code FACE/FACING} 决定，而外形盒决定出口射线能不能打中它、
     * 打中的是哪一个面。朝向写错时后面的失败会表现成"射线没命中目标格"，读不出原因。
     */
    private static void checkLeverPremise(GameTestHelper helper, ServerLevel level, BlockPos pos,
                                          Direction facing) {
        BlockState state = level.getBlockState(pos);
        check(helper, state.is(Blocks.LEVER), "前提：目标格应为拉杆，" + describe(level, pos));
        check(helper, state.getValue(LeverBlock.FACE) == AttachFace.WALL
                        && state.getValue(LeverBlock.FACING) == facing,
                "前提：拉杆必须是 face=wall/facing=" + facing + "（外形盒由它决定），实际 "
                        + state.getValue(LeverBlock.FACE) + "/" + state.getValue(LeverBlock.FACING));
        check(helper, !state.getValue(LeverBlock.POWERED),
                "前提：拉杆初始必须是未通电状态，否则翻转断言会退化成「按了一下还是 true」");
    }

    /** 按钮前提：状态是 {@code face=wall}、朝向为期望值、且未按下。朝向的意义同拉杆。 */
    private static void checkButtonPremise(GameTestHelper helper, ServerLevel level, BlockPos pos,
                                           Direction facing) {
        BlockState state = level.getBlockState(pos);
        check(helper, state.is(Blocks.STONE_BUTTON), "前提：目标格应为石按钮，" + describe(level, pos));
        check(helper, state.getValue(ButtonBlock.FACE) == AttachFace.WALL
                        && state.getValue(ButtonBlock.FACING) == facing,
                "前提：按钮必须是 face=wall/facing=" + facing + "（外形盒由它决定），实际 "
                        + state.getValue(ButtonBlock.FACE) + "/" + state.getValue(ButtonBlock.FACING));
        check(helper, !state.getValue(ButtonBlock.POWERED),
                "前提：按钮初始必须是未按下状态");
    }

    /** 读回拉杆/按钮的 POWERED。{@code lever=true} 读 LeverBlock 的属性，否则读 ButtonBlock 的。 */
    private static boolean powered(ServerLevel level, BlockPos pos, boolean lever) {
        BlockState state = level.getBlockState(pos);
        return lever ? state.getValue(LeverBlock.POWERED) : state.getValue(ButtonBlock.POWERED);
    }

    // ------------------------------------------------------------------ 几何前提自证

    /**
     * 自证"这一格确实在射程内、且正是出口射线打中的那一格那一面"。
     *
     * <p>这三条正是服务端最容易静默丢包的地方（{@link CrossPortalReach} 预算、
     * {@code targetsPos} 的坐标与朝向）。少了它，一次前提回归会表现成"方块没变"，
     * 而不是一条能直接读出原因的失败。
     */
    private static void assertAimPremise(GameTestHelper helper, PortalLinkManager links,
                                         PortalLinkManager.PortalPair pair, ServerPlayer player, boolean fromSideA,
                                         ServerLevel targetLevel, BlockPos expectedPos, Direction expectedFace) {
        PortalLink link = pair.forward();
        PortalGeometry a = link.a().resolve(links.frameProvider());
        PortalGeometry b = link.b().resolve(links.frameProvider());
        PortalGeometry src = fromSideA ? a : b;
        PortalGeometry dst = fromSideA ? b : a;
        double reach = CrossPortalReach.clampLimit(player.blockInteractionRange());
        Vector3d eye = toVector(player.getEyePosition());
        Vector3d look = toVector(player.getLookAngle());
        Optional<CrossPortalRay.Hit> found = CrossPortalRay.find(link, fromSideA, src, dst, eye, look, reach);
        check(helper, found.isPresent(),
                "前提：视线没有穿过门洞（eye=" + describe(eye) + " look=" + describe(look)
                        + " src.origin=" + describe(src.origin()) + " dst.origin=" + describe(dst.origin())
                        + " fromSideA=" + fromSideA + " reach=" + reach + "）");
        CrossPortalRay.Hit hit = found.get();
        CrossPortalReach.Budget budget = CrossPortalReach.evaluate(eye, hit.entryPoint(), hit.exitPoint(),
                centerOf(expectedPos), reach);
        check(helper, budget.ok(),
                "前提：触及预算不成立（entry=" + budget.entryDistance() + " exit=" + budget.exitDistance()
                        + " limit=" + budget.limit() + "）→ 服务端会在这一步静默丢弃");
        Vec3 from = toVec(hit.exitPoint());
        Vec3 to = from.add(toVec(hit.exitDirection()).scale(Math.max(0.0, hit.remainingReach())));
        BlockHitResult real = targetLevel.clip(new ClipContext(from, to, ClipContext.Block.OUTLINE,
                ClipContext.Fluid.NONE, player));
        check(helper, real.getType() == HitResult.Type.BLOCK && real.getBlockPos().equals(expectedPos),
                "前提：出口侧原版射线没有命中期望格 " + expectedPos + "，实际 "
                        + (real.getType() == HitResult.Type.BLOCK ? real.getBlockPos().toShortString()
                        : real.getType().name())
                        + "（射线 " + from + " → " + to + "；期望格的方块=" + describe(targetLevel, expectedPos)
                        + "）");
        check(helper, real.getDirection() == expectedFace,
                "前提：命中面是 " + real.getDirection() + "，payload 上报的是 " + expectedFace
                        + "——targetsPos() 会因朝向不符而拒绝");
    }

    // ------------------------------------------------------------------ 交互

    /** 跨维度门对的隔门右键（{@code place=false}）。 */
    private static void interact(PortalRig rig, ServerPlayer player, BlockPos pos, Direction face,
                                 float hitX, float hitY, float hitZ) {
        interact(rig.links(), rig.pair(), player, pos, face, hitX, hitY, hitZ);
    }

    /**
     * 构造一次隔门右键并交给服务端入口。
     *
     * <p>手必须空着：拉杆/按钮的右键逻辑在 {@code useWithoutItem} 里，而方块物品会先让
     * {@code useItemOn} 之外的放置分支有机会介入（{@code interact} 的第 4 步）。
     * 空手也让"这一步真的走了 useWithoutItem"这件事只有一种可能。
     */
    private static void interact(PortalLinkManager links, PortalLinkManager.PortalPair pair, ServerPlayer player,
                                 BlockPos pos, Direction face, float hitX, float hitY, float hitZ) {
        player.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
        CrossPortalInteractionService.handle(player, new CrossPortalInteractPayload(
                pair.forward().id(), true, pos, face, hitX, hitY, hitZ, false, false));
    }

    // ------------------------------------------------------------------ 真实 ServerPlayer 夹具

    /**
     * 一个"够用"的真实 {@link ServerPlayer}：GameTest 里拿不到客户端连接，只能自建。
     *
     * <p>逐行照抄 {@code PortalTeleportGameTest#predictionFixture}：{@code ServerPlayer} +
     * {@code EmbeddedChannel} + {@code NetworkRegistry.configureMockConnection}（模拟完成协商的
     * modded 客户端，否则真实追踪包会在 {@code checkPacket} 处失败）+ {@code ServerGamePacketListenerImpl}
     * + {@code addNewPlayer}，然后 {@code listener.tick()} 并清包（丢掉原版那一次隐式位置重置）。
     *
     * <p>站位由调用方在返回后设：{@code getEyeHeight()} 只有建好玩家才知道，
     * 先定眼位再反推脚位，{@code getEyePosition()} 才会逐位等于期望值。
     */
    private static PlayerFixture openPlayer(GameTestHelper helper, ServerLevel level, String name) {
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
            check(helper, !player.gameMode.isCreative() && !player.isSpectator(),
                    "夹具前提：这条链路必须在原版生存交互校验下成立，实际 gameMode="
                            + player.gameMode.getGameModeForPlayer());
            return new PlayerFixture(player, connection, channel);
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

    /** 站到指定眼位：yaw=180（视线 -Z，正对法向 +Z 的进入侧）、水平视线、无重力、无初速。 */
    private static void standAtEye(PlayerFixture fixture, double x, double eyeY, double z) {
        ServerPlayer player = fixture.player();
        applyPose(player, x, eyeY - player.getEyeHeight(), z);
    }

    /** 站到指定脚位：用于"门对沿 Y 抬高、目标格高度由玩家真实眼高决定"的同维度布局。 */
    private static void standAtFeet(PlayerFixture fixture, double x, double feetY, double z) {
        applyPose(fixture.player(), x, feetY, z);
    }

    private static void applyPose(ServerPlayer player, double x, double y, double z) {
        player.setPos(x, y, z);
        player.setYRot(180.0F);
        player.setXRot(0.0F);
        player.setNoGravity(true);
        player.setDeltaMovement(0.0, 0.0, 0.0);
    }

    private static final class PlayerFixture {

        private final ServerPlayer player;
        private final RecordingConnection connection;
        private final EmbeddedChannel channel;

        private PlayerFixture(ServerPlayer player, RecordingConnection connection, EmbeddedChannel channel) {
            this.player = player;
            this.connection = connection;
            this.channel = channel;
        }

        private ServerPlayer player() {
            return this.player;
        }

        /** 连接上所有「跨门音效」包：这是"转发器有没有发包"的直接观测点。 */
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

        /** 失败诊断：连接上到底有些什么包（用来区分"没发包"与"发的是别的包"）。 */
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

        private void close() {
            try {
                this.player.discard();
                this.player.getTextFilter().leave();
            } finally {
                this.channel.finishAndReleaseAll();
            }
        }
    }

    /** 只记录、不真的写网络的连接：服务端的发包在这条路径上全是噪声（除了我们要找的那一条）。 */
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

    // ------------------------------------------------------------------ 音效探针

    /**
     * 临时挂在 game bus 上的 {@code PlayLevelSoundEvent.AtPosition} 记录器。
     *
     * <p>用实例 + {@code register/unregister} 而不是 lambda：{@code IEventBus#unregister(Object)}
     * 是按 owner 对象摘除的，{@code register(instance)} 的 owner 就是这个实例，
     * 语义最直白、也不依赖 lambda 的推断。
     *
     * <p>方法声明成 {@code public}、类声明成 {@code public static}：事件分发是通过反射
     * {@code Method#invoke} 调的，非 public 的类/方法在不开 {@code setAccessible} 的路径上会
     * 抛 {@code IllegalAccessException}，那会把一次正常的服务端 tick 变成失败。
     *
     * <p>{@code try/catch(Throwable)} 是最后一道保险：监听器抛异常会走 bus 的异常处理器，
     * 在一个正在 tick 的服务端上代价远大于"少记一条事件"。
     */
    public static final class SoundProbe {

        private final List<PlayLevelSoundEvent.AtPosition> events = new ArrayList<>();

        @SubscribeEvent
        public void onSoundAtPosition(PlayLevelSoundEvent.AtPosition event) {
            try {
                if (event != null) {
                    this.events.add(event);
                }
            } catch (Throwable ignored) {
                // 记录失败绝不该把服务端 tick 带走。
            }
        }

        /**
         * 这个维度里、这一格上响过的 LEVER_CLICK。
         *
         * <p>按 {@code level == level}（同一对象）过滤：跨维度时"主世界也响了一声"正是要被排除的情况，
         * 只比维度 key 会漏掉同 key 的不同实例。位置容差 0.05 格足够区分相邻格。
         */
        private List<PlayLevelSoundEvent.AtPosition> leverClicks(ServerLevel level, BlockPos pos) {
            List<PlayLevelSoundEvent.AtPosition> found = new ArrayList<>();
            double cx = pos.getX() + 0.5;
            double cy = pos.getY() + 0.5;
            double cz = pos.getZ() + 0.5;
            for (PlayLevelSoundEvent.AtPosition event : this.events) {
                if (event.getLevel() != level) {
                    continue;
                }
                if (!isLeverClick(event)) {
                    continue;
                }
                Vec3 at = event.getPosition();
                if (at != null && Math.abs(at.x - cx) < 0.05 && Math.abs(at.y - cy) < 0.05
                        && Math.abs(at.z - cz) < 0.05) {
                    found.add(event);
                }
            }
            return found;
        }

        /** 失败诊断：把所有记录到的事件压成一行（维度 + 音效 id + 位置）。 */
        private String summary() {
            List<String> names = new ArrayList<>();
            for (PlayLevelSoundEvent.AtPosition event : this.events) {
                String sound = event.getSound() == null || event.getSound().value() == null
                        ? "null" : event.getSound().value().getLocation().toString();
                names.add((event.getLevel() == null ? "null-level" : event.getLevel().dimension().location())
                        + "/" + sound + "@" + event.getPosition());
            }
            return names.isEmpty() ? "[]" : names.toString();
        }

        private static boolean isLeverClick(PlayLevelSoundEvent.AtPosition event) {
            if (event.getSound() == null || event.getSound().value() == null) {
                return false;
            }
            return SoundEvents.LEVER_CLICK.getLocation().equals(event.getSound().value().getLocation());
        }
    }

    // ------------------------------------------------------------------ 小工具

    /**
     * 带消息的断言。
     *
     * <p>抛 {@link GameTestAssertException}（{@code RuntimeException}）而不是 {@code AssertionError}：
     * 后者是 {@code Error}，会穿出 server tick 把整个 GameTestServer 带走。
     */
    private static void check(GameTestHelper helper, boolean condition, String message) {
        if (!condition) {
            throw new GameTestAssertException(message);
        }
    }

    /** 丢掉目标附近的掉落物：本类不产生掉落物，但清场纪律要求把"可能残留的"也清掉。 */
    private static void discardItems(ServerLevel level, BlockPos center, double radius) {
        for (ItemEntity item : level.getEntitiesOfClass(ItemEntity.class, new AABB(center).inflate(radius))) {
            item.discard();
        }
    }

    /**
     * 清掉三张进程级静态表。
     *
     * <p>{@code CrossPortalDiggingService} / {@code CrossPortalContainerSession} 是按玩家存的会话表，
     * {@code CrossPortalSoundForwarder} 是每玩家每 tick 的转发窗口——任何一张留着都会污染后续用例
     * （转发窗口尤其阴险：上一局的 tick 计数会让下一局的头几条声音被误判成超限）。
     */
    private static void resetServices() {
        CrossPortalDiggingService.reset();
        CrossPortalContainerSession.reset();
        CrossPortalSoundForwarder.reset();
    }

    /** 门面中心：与 {@code CrossPortalSoundForwarder} 同一口径（origin 是门框下沿角点，不是中心）。 */
    private static Vector3d gateCenter(PortalGeometry gate) {
        return new Vector3d(gate.origin())
                .fma(gate.width() * 0.5, gate.axisW())
                .fma(gate.height() * 0.5, gate.axisH());
    }

    private static Vector3d centerOf(BlockPos pos) {
        return new Vector3d(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
    }

    private static Vector3d toVector(Vec3 vec) {
        return new Vector3d(vec.x, vec.y, vec.z);
    }

    private static Vec3 toVec(Vector3d vec) {
        return new Vec3(vec.x, vec.y, vec.z);
    }

    private static boolean near(double actual, double expected) {
        return Math.abs(actual - expected) <= EPS;
    }

    private static String describe(Vector3d vector) {
        return String.format("(%.3f,%.3f,%.3f)", vector.x, vector.y, vector.z);
    }

    /** 失败信息用的方块读数：维度 + 坐标 + 状态 + 是否已加载。 */
    private static String describe(ServerLevel level, BlockPos pos) {
        return level.dimension().location() + " " + pos.toShortString() + " -> "
                + level.getBlockState(pos) + "（loaded=" + level.isLoaded(pos) + "）";
    }
}
