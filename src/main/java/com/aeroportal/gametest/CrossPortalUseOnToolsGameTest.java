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
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RotatedPillarBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.network.registration.NetworkRegistry;
import org.joml.Vector3d;

/**
 * 隔门「对已放置方块使用工具」的服务端全链路：<b>斧去皮、铲压草径、锄耕地</b>，以及工具耐久的
 * 生存/创造差异。
 *
 * <h2>为什么这四条必须走 GameTest</h2>
 * <p>这三件工具的全部判定都在<b>物品实现</b>里，而且读的都是"服务端才知道"的东西：
 * {@code AxeItem#useOn} 读玩家副手与潜行（{@code AxeItem.java:85-88}）、
 * {@code ShovelItem#useOn} 读命中面与上方是否空气（{@code ShovelItem.java:43/49}）、
 * {@code HoeItem#useOn} 读可耕状态与上方是否空气（{@code HoeItem.java:55/94-96}），
 * 耐久则落在 {@code ItemStack#hurtAndBreak} 的 {@code hasInfiniteMaterials()} 分支
 * （{@code ItemStack.java:452-476}）。这些既不是纯函数，也不是几何：纯 JUnit 只能证明
 * "某个映射表里有这一项"，证明不了"隔门点下去之后目标格真的换了状态、手里那件真的掉了一点耐久"。
 *
 * <p>更关键的是<b>上下文语义</b>：这三件工具都靠 {@code UseOnContext#getClickedPos()}
 * 决定作用在哪一格。原版第 4 步传的是 plain {@code UseOnContext}（{@code getClickedPos()} =
 * 命中格本身），而 {@code BlockPlaceContext} 在 {@code replaceClicked == false} 时给出的是
 * {@code pos.relative(face)}——<b>相邻那一格</b>。用错上下文的症状是"斧头削到空气、锄头耕不了地、
 * 且恒失败"，没有任何异常，只有方块状态没变。所以这里的断言是"目标格的状态变成了什么"，
 * 而目标格与它前面那一格是<b>两格不同的方块</b>，混用上下文会立刻现形。
 *
 * <h2>几何：与 {@code CrossPortalPlaceIdempotencyGameTest} 完全同构（已被门禁证明能全绿的那一套）</h2>
 * <p>换一套几何只会引入新的静默丢包来源（结构足迹、屏障环、区块强制加载），所以逐字照抄：
 * 一对 180° 正面相对、沿 <b>Y</b> 拉开 10 格的门，目标格留在结构 5x5 足迹内。
 * <pre>
 *   A: origin=base=(bx,by,bz)  axisW=+X axisH=+Y  W=2 H=3  normal=+Z
 *   B: origin=(bx+2, by+10, bz+2)  axisW=-X  normal=-Z
 *   玩家: 脚 (bx+1.5, by, bz+2)，yaw=180（视线 -Z），眼 (bx+1.5, by+1.62, bz+2)
 *   进入点 = (bx+1.5, by+1.62, bz)，进入距离 2.0 格
 *   出口点 = (bx+1.5, by+11.62, bz+2)，出口方向仍为 -Z
 *   目标格 = base+(1,11,0) = (bx+1, by+11, bz)，出口段距离 ≈ 1.505
 *   两段合计 ≈ 3.505 ≤ 4.5（原版交互距离）  ⇒ 触及预算成立
 * </pre>
 * <p>{@code base} 是"平台上表面上方一格"：{@code helper.absolutePos} 的 y 比结构 NBT 的 y 大 1
 * （结构方块摆在西北角下方一格），所以 NBT 里 {@code (1,0,1)} 的平台对应 {@code absolutePos(1,1,1)}。
 *
 * <h2>目标格为什么是"满方块"，与放置用例正好相反</h2>
 * <p>放置路径要求目标格<b>可替换</b>（矮草），因为 {@code BlockItem#place} 只在
 * {@code replaceClicked} 为真时落在被点的那一格。工具路径的要求相反：{@code targetsPos}
 * 要求出口侧原版射线<b>正好命中</b>上报格，而射线要打得中就必须有实心外形盒。
 * 原木 / 草方块 / 泥土都是满方块，射线在 {@code z=bz+1} 处命中 {@code SOUTH} 面，
 * 于是"命中格 = 目标格、命中面 = SOUTH"两侧一致，服务端校验全通过。
 *
 * <h2>三条必须知道的坑（每一条都对应一条前提自证）</h2>
 * <ol>
 *   <li><b>斧头：副手必须是空的。</b>{@code AxeItem#playerHasShieldUseIntent}
 *       （{@code AxeItem.java:85-88}）在「主手 + 副手是盾 + 没有潜行」时直接返回
 *       {@code InteractionResult.PASS}，<b>方块一动不动、也不报错</b>。副手留着任何东西都可能
 *       让这条用例在"夹具看起来没问题"的情况下恒绿/恒红，所以夹具显式把副手置空，用例里再断言一次；</li>
 *   <li><b>铲与锄：目标格上方必须是空气。</b>{@code ShovelItem.java:49} 与
 *       {@code HoeItem.onlyIfAirAbove}（{@code HoeItem.java:94-96}）都要求
 *       {@code pos.above().isAir()}，否则返回 {@code PASS}。结构上方的空中空间本来就被
 *       {@code clearSpaceForStructure} 清过，但这里仍然显式写一遍并断言——依赖"结构清空"这种
 *       隐含前提，一旦 NBT 换了就是一条查不出原因的假红；</li>
 *   <li><b>铲：命中面不能是 {@code DOWN}。</b>{@code ShovelItem.java:43} 直接 PASS。
 *       本夹具的命中面恒为 {@code SOUTH}，前提里断言了一次。</li>
 * </ol>
 *
 * <h2>为什么一条用例一个 batch</h2>
 * <p>同一 batch 的 GameTest 是<b>并行 tick</b> 的，而门表（{@code PortalLinkManager}）、
 * 两张按玩家存的会话表（{@code CrossPortalDiggingService} / {@code CrossPortalContainerSession}）
 * 都是<b>进程级静态状态</b>；本类还要靠"目标格变成了什么"这种世界读数来判定，
 * 并行跑会让别的用例的门出现在本用例的射线里。四条用例分别是
 * {@code useontools1}..{@code useontools4}，串行执行，读数可复现。
 *
 * <h2>为什么断言抛 {@link GameTestAssertException} 而不是 {@code AssertionError}</h2>
 * <p>{@code GameTestInfo#tickInternal} 与 {@code #startTest} 都只 {@code catch (Exception)}；
 * {@code AssertionError} 是 {@code Error}，会穿出整个 server tick、<b>直接崩掉 GameTestServer</b>，
 * 把其余用例的结果一起带走。{@link GameTestAssertException} 是 {@link RuntimeException}，
 * 两处都会被记成"这一条用例失败"。断言强度没有任何放宽（{@code assert} 同样禁用：
 * 它随 JVM 参数可能整个消失）。
 *
 * <h2>模板</h2>
 * <p>{@code @GameTest(template = "portal_platform")} 由 NeoForge 按<b>类名小写</b>加前缀，
 * 解析成 {@code aeroportal:crossportaluseontoolsgametest.portal_platform}；资源目录里同名 nbt
 * （{@code data/aeroportal/structure/crossportaluseontoolsgametest.portal_platform.nbt}）已就绪。
 * 少了它会直接 {@code IllegalStateException: Missing test structure} 让整个 GameTestServer 崩掉。
 *
 * <h2>清场纪律</h2>
 * <p>每个用例的 {@code finally} 都做全套：{@code CrossPortalDiggingService.reset()} +
 * {@code CrossPortalContainerSession.reset()} + {@code links.removePair(pairId)} +
 * 改过的格子清回空气 + 关玩家与网络通道。三者都是进程内/全局状态，漏一个就会污染后续用例。
 * {@code CrossPortalInteractionService.RECENT}（放置去重表）不需要清：本类四条用例全是
 * {@code place=false}，那张表只在<b>放置成功</b>后写入，工具路径一次都不碰它。
 *
 * <h2>本类覆盖不到的部分（明确写出来，避免误以为已覆盖）</h2>
 * <ul>
 *   <li>客户端准星拾取（{@code CrossPortalPick}）：GameTest 跑在专用服务端，客户端 tick 从不发生；</li>
 *   <li>音效/粒子：{@code AxeItem}/{@code ShovelItem}/{@code HoeItem} 的 {@code playSound} 走
 *       {@code ServerLevel#playSound}，跨维度时由 {@code CrossPortalSoundForwarder} 转发，
 *       那条链路由 {@code CrossPortalDigFeedbackGameTest} 一类的用例负责；本类只断言世界状态与耐久；</li>
 *   <li>跨维度：本类用同维度门对（工具路径不涉及维度语义），跨维度的工具行为由
 *       {@code CrossPortalCrossDimOperationGameTest} 覆盖；</li>
 *   <li>创造模式的物品栏补货（{@code ServerPlayerGameMode} 的 count 复原）：工具不可堆叠，
 *       count 恒为 1，这条路径在本类里不可观测。</li>
 * </ul>
 */
@GameTestHolder("aeroportal")
public class CrossPortalUseOnToolsGameTest {

    /** A 侧宽度轴（+X）。 */
    private static final Vector3d AXIS_W = new Vector3d(1, 0, 0);

    /**
     * B 侧宽度轴（-X）。
     *
     * <p>取 -X 才让 B 的法向成为 {@code axisW x axisH = -Z}：A 的进入侧朝 +Z、B 的进入侧朝 -Z，
     * 两扇门正面相对、绕 Y 相对旋转 180°。宽度轴同时决定了映射后的横向位置，
     * 于是"沿 +Z 平移 10 格"是这条几何唯一可能的解释（出口点与进入点同 x 同 y，只有 z 变了）。
     */
    private static final Vector3d AXIS_W_FLIPPED = new Vector3d(-1, 0, 0);

    /** 两侧共用的高度轴（+Y）。 */
    private static final Vector3d AXIS_H = new Vector3d(0, 1, 0);

    private static final double WIDTH = 2.0;
    private static final double HEIGHT = 3.0;

    /** 门对间距（格），沿 Y。理由见类注释：横向拉开会把门面与目标格送出已加载的结构足迹。 */
    private static final int PAIR_GAP = 10;

    /** 玩家脚位到 A 门面的水平距离（格）：进入 2.0 + 出口 ≈ 1.5 = 3.5，留在 4.5 的交互距离预算内。 */
    private static final double PLAYER_STANDOFF = 2.0;

    /** 目标格相对锚点 {@code base} 的偏移：门对另一端的门面后 2 格、沿射线 1 格。 */
    private static final int TARGET_DX = 1;
    private static final int TARGET_DY = PAIR_GAP + 1;
    private static final int TARGET_DZ = 0;

    /** 出口射线的命中面：恒为 SOUTH(+Z)。服务端 {@code targetsPos} 会连同朝向一起校验。 */
    private static final Direction HIT_FACE = Direction.SOUTH;

    /**
     * payload 里的命中点（方块内部相对坐标）。
     *
     * <p>出口点高度 12.62 落在格内 0.62；满方块的命中点只要落在方块内部即可。
     * 服务端只用命中点决定朝向与工具细节，坐标与命中面才是判据。
     */
    private static final float HIT_X = 0.5F;
    private static final float HIT_Y = 0.62F;
    private static final float HIT_Z = 0.875F;

    /** 浮点比较容差（格）。 */
    private static final double EPS = 1.0e-6;

    /** 原木的轴向：取 X（非默认的 Y），这样"去皮保留了 AXIS"才是一条有判别力的断言。 */
    private static final Direction.Axis LOG_AXIS = Direction.Axis.X;

    // ------------------------------------------------------------------
    // 用例
    // ------------------------------------------------------------------

    /**
     * 隔门斧去皮：目标格是<b>轴向 X</b> 的橡木原木，玩家主手持铁斧、副手空，{@code place=false}。
     *
     * <p>三条断言互补，缺一条都会留下假绿的口子：
     * <ol>
     *   <li>目标格变成 {@code stripped_oak_log}——证明整条 useOn 链路真的通（射线/预算/命中格/
     *       命中面/上下文语义全部成立），而不是"包被 {@code resolve()} 静默丢了"；</li>
     *   <li>{@code AXIS} 仍是 <b>X</b>——{@code AxeItem#getAxeStrippingState}
     *       （{@code AxeItem.java:114-120}）用 {@code withPropertiesOf(originalState)} 保留属性；
     *       若某天实现退化成 {@code defaultBlockState()}，轴向会被打回 Y，这条立刻红。
     *       把原木的轴向设成非默认的 X，正是为了让这条断言有判别力；</li>
     *   <li>命中格前方那一格仍是空气——{@code CrossPortalUseOnContext} 存在的<b>全部理由</b>
     *       就是让 {@code getClickedPos()} 保持"命中格本身"。若把放置上下文塞进 {@code useOn}，
     *       {@code getClickedPos()} 会变成 {@code pos.relative(face)}，工具作用到相邻的空中，
     *       去皮静默失败（这也是"斧头隔着门没反应"的经典形状）。</li>
     * </ol>
     *
     * <p><b>修复前必红</b>：这三条里任何一条不成立，都说明隔门工具路径没有真正打通。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "useontools1")
    public static void axeStripsLog(GameTestHelper helper) {
        Fixture fixture = null;
        try {
            Layout layout = layout(helper);
            fixture = fixture(helper, layout, logState(), new ItemStack(Items.IRON_AXE));
            ServerLevel level = helper.getLevel();

            assertAimPremise(helper, fixture, layout);
            // 前提 1：斧头在"副手是盾且非潜行"时会静默 PASS（AxeItem.java:85-88），副手必须空。
            check(fixture.player().getOffhandItem().isEmpty(),
                    "前提：本用例要求副手为空，实际 " + fixture.player().getOffhandItem()
                            + "（AxeItem#playerHasShieldUseIntent 会在主手 + 副手盾 + 非潜行时直接返回 PASS，"
                            + "去皮静默不发生，用例会红在一个与产品无关的原因上）");
            check(!fixture.player().isSecondaryUseActive(),
                    "前提：本用例要求玩家没有潜行（潜行会让 AxeItem 走另一条分支）");
            check(level.getBlockState(layout.target()).is(Blocks.OAK_LOG),
                    "前提：目标格应为橡木原木，实际 " + describe(level, layout.target()));

            CrossPortalInteractionService.handle(fixture.player(), useOn(fixture, layout));

            BlockState after = level.getBlockState(layout.target());
            check(after.is(Blocks.STRIPPED_OAK_LOG),
                    "隔门斧去皮没有生效：目标格 " + describe(level, layout.target())
                            + "（期望 minecraft:stripped_oak_log，轴向 " + LOG_AXIS + "）。"
                            + "仍是原木说明这条 useOn 链路没有走通——服务端的第 4 步用错了上下文"
                            + "（getClickedPos() 变成 pos.relative(face)，工具作用到相邻的空中）、"
                            + "射线/预算/命中格校验把包静默丢了，或副手不是空的导致 AxeItem 直接 PASS；"
                            + diagnose(helper, fixture, layout));
            check(after.getValue(RotatedPillarBlock.AXIS) == LOG_AXIS,
                    "去皮没有保留 AXIS：原木轴向是 " + LOG_AXIS + "，去皮后变成 "
                            + after.getValue(RotatedPillarBlock.AXIS) + "（" + after + "）。"
                            + "AxeItem#getAxeStrippingState 用 withPropertiesOf 保留属性，"
                            + "退化成 defaultBlockState() 就会打回默认的 Y 轴");
            check(level.getBlockState(layout.target().relative(HIT_FACE)).isAir(),
                    "去皮作用到了命中格前方那一格：" + describe(level, layout.target().relative(HIT_FACE))
                            + "（期望空气）——这正是 getClickedPos() 被放置上下文污染的症状");
            helper.succeed();
        } finally {
            resetServices();
            if (fixture != null) {
                fixture.close();
            }
        }
    }

    /**
     * 隔门铲压草径：目标格是草方块、<b>上方是空气</b>，主手持铁锹，{@code place=false}。
     *
     * <p>原版 {@code ShovelItem#useOn}（{@code ShovelItem.java:39-73}）的判据是三条：
     * 命中面不是 {@code DOWN}、{@code getToolModifiedState(SHOVEL_FLATTEN)} 非空、
     * <b>上方那一格是空气</b>。本夹具的命中面恒为 {@code SOUTH}，上方那格由夹具显式清空并断言，
     * 于是"目标格变成 {@code dirt_path}"有唯一解。
     *
     * <p>为什么不能只断言"草方块没了"：换错上下文时铲子会去压相邻那一格（空气），
     * 目标格<b>一动不动</b>；而如果夹具漏了"上方空气"这条前提，目标格同样一动不动——
     * 两者在日志里长得一样。所以前提自证里把"上方是空气"单独断言一次。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "useontools2")
    public static void shovelFlattensGrass(GameTestHelper helper) {
        Fixture fixture = null;
        try {
            Layout layout = layout(helper);
            fixture = fixture(helper, layout, Blocks.GRASS_BLOCK.defaultBlockState(),
                    new ItemStack(Items.IRON_SHOVEL));
            ServerLevel level = helper.getLevel();

            assertAimPremise(helper, fixture, layout);
            check(level.getBlockState(layout.target()).is(Blocks.GRASS_BLOCK),
                    "前提：目标格应为草方块，实际 " + describe(level, layout.target()));
            check(level.getBlockState(layout.target().above()).isAir(),
                    "前提：目标格上方必须是空气，实际 " + describe(level, layout.target().above())
                            + "（ShovelItem.java:49 要求 pos.above().isAir()，否则整条交互 PASS）");
            check(HIT_FACE != Direction.DOWN,
                    "前提：命中面不能是 DOWN（ShovelItem.java:43 直接 PASS），实际 " + HIT_FACE);

            CrossPortalInteractionService.handle(fixture.player(), useOn(fixture, layout));

            BlockState after = level.getBlockState(layout.target());
            check(after.is(Blocks.DIRT_PATH),
                    "隔门铲压草径没有生效：目标格 " + describe(level, layout.target())
                            + "（期望 minecraft:dirt_path）。仍是草方块说明这条 useOn 链路没有走通——"
                            + "上下文用错（getClickedPos() 落到相邻的空中）、上方不是空气、"
                            + "命中面是 DOWN，或射线/预算校验把包静默丢了；"
                            + diagnose(helper, fixture, layout));
            helper.succeed();
        } finally {
            resetServices();
            if (fixture != null) {
                fixture.close();
            }
        }
    }

    /**
     * 隔门锄耕地：目标格是泥土、<b>上方是空气</b>，主手持铁锄，{@code place=false}。
     *
     * <p>原版 {@code HoeItem#useOn}（{@code HoeItem.java:51-77}）先问
     * {@code getToolModifiedState(HOE_TILL)}，再跑 {@code onlyIfAirAbove}
     * （{@code HoeItem.java:94-96}：命中面不是 {@code DOWN} 且上方是空气），
     * 两条都成立才 {@code setBlock(farmland)}。所以"目标格变成 {@code farmland}"同样有唯一解。
     *
     * <p>这条与铲那条刻意分成两个用例而不是一个"工具总表"：两者失败的原因集合不同
     * （锄多一条 {@code HOE_TILL} 的映射，铲多一条灭火/压路的分支），
     * 合成一条会在失败时丢掉一半归因信息。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "useontools3")
    public static void hoeTillsDirt(GameTestHelper helper) {
        Fixture fixture = null;
        try {
            Layout layout = layout(helper);
            fixture = fixture(helper, layout, Blocks.DIRT.defaultBlockState(),
                    new ItemStack(Items.IRON_HOE));
            ServerLevel level = helper.getLevel();

            assertAimPremise(helper, fixture, layout);
            check(level.getBlockState(layout.target()).is(Blocks.DIRT),
                    "前提：目标格应为泥土，实际 " + describe(level, layout.target()));
            check(level.getBlockState(layout.target().above()).isAir(),
                    "前提：目标格上方必须是空气，实际 " + describe(level, layout.target().above())
                            + "（HoeItem.onlyIfAirAbove 要求 pos.above().isAir()，否则整条交互 PASS）");

            CrossPortalInteractionService.handle(fixture.player(), useOn(fixture, layout));

            BlockState after = level.getBlockState(layout.target());
            check(after.is(Blocks.FARMLAND),
                    "隔门锄耕地没有生效：目标格 " + describe(level, layout.target())
                            + "（期望 minecraft:farmland）。仍是泥土说明这条 useOn 链路没有走通——"
                            + "上下文用错（getClickedPos() 落到相邻的空中）、上方不是空气、"
                            + "命中面是 DOWN，或射线/预算校验把包静默丢了；"
                            + diagnose(helper, fixture, layout));
            helper.succeed();
        } finally {
            resetServices();
            if (fixture != null) {
                fixture.close();
            }
        }
    }

    /**
     * 工具耐久：<b>生存模式</b>隔门去皮一次后主手斧的 {@code getDamageValue()} 必须是 1；
     * 同一次去皮在<b>创造模式</b>下必须是 0。
     *
     * <h2>为什么这两半必须放在同一条用例里</h2>
     * <p>它们共用同一份夹具、同一格目标、同一件工具，唯一变量是 {@code gameMode}。
     * 拆成两条就要各建一套门对与假玩家，而两者的差别只在
     * {@code ItemStack#hurtAndBreak} 的一个分支（{@code ItemStack.java:452-476}：
     * {@code if (entity == null || !entity.hasInfiniteMaterials())} 才累加 damage）。
     * 放在一起，"生存扣 1、创造扣 0"就成了一次对照实验：<b>创造那半为 0 不是"没生效"，
     * 而是"确实生效了但被 hasInfiniteMaterials 挡住"</b>——所以创造那半必须先断言
     * 方块真的变成了去皮原木，否则"damage 仍是 0"与"整条链路没跑"无法区分。
     *
     * <h2>为什么读数取 {@code player.getMainHandItem()} 而不是夹具里存的那一份</h2>
     * <p>创造那半会换一只新的 {@link ItemStack} 进主手（damage 必须从 0 起算），
     * 夹具构造期存下的引用在那一刻就过期了。{@code getMainHandItem()} 永远返回"此刻手上那一份"，
     * 而 {@code hurtAndBreak} 正是直接改这个对象。
     *
     * <h2>为什么切创造之后要重新摆正玩家</h2>
     * <p>{@code ServerPlayerGameMode#changeGameModeForPlayer} 会通过
     * {@code GameType#updatePlayerAbilities} 改飞行/无敌等属性。夹具的瞄准依赖"脚位与朝向逐位不变"
     * （出口点由眼睛位置决定），所以切完之后显式把脚位/朝向/速度写回原值，再重新自证一次瞄准前提——
     * 否则一次属性副作用会表现成"射线没穿过门洞"这种与耐久毫无关系的失败。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "useontools4")
    public static void toolDurabilityConsumedInSurvival(GameTestHelper helper) {
        Fixture fixture = null;
        try {
            Layout layout = layout(helper);
            fixture = fixture(helper, layout, logState(), new ItemStack(Items.IRON_AXE));
            ServerLevel level = helper.getLevel();
            ServerPlayer player = fixture.player();

            assertAimPremise(helper, fixture, layout);
            ItemStack survivalAxe = player.getMainHandItem();
            check(survivalAxe.is(Items.IRON_AXE),
                    "前提：主手必须是铁斧，实际 " + survivalAxe);
            check(survivalAxe.isDamageableItem(),
                    "前提：铁斧必须是有耐久物品（否则本用例无法验证耐久消耗）");
            check(survivalAxe.getDamageValue() == 0,
                    "前提：新造的铁斧 damage 必须为 0，实际 " + survivalAxe.getDamageValue());
            check(!player.gameMode.isCreative() && !player.hasInfiniteMaterials(),
                    "前提：这一段必须是生存模式，实际 gameMode="
                            + player.gameMode.getGameModeForPlayer()
                            + " hasInfiniteMaterials=" + player.hasInfiniteMaterials());

            // ---- 生存：一次去皮必须扣 1 点耐久 ----
            CrossPortalInteractionService.handle(player, useOn(fixture, layout));
            check(level.getBlockState(layout.target()).is(Blocks.STRIPPED_OAK_LOG),
                    "前提：生存模式这一下必须先真的去皮（否则谈不上扣耐久），目标格 "
                            + describe(level, layout.target()) + "；" + diagnose(helper, fixture, layout));
            check(survivalAxe.getDamageValue() == 1,
                    "生存模式隔门去皮一次后铁斧 damage 应为 1，实际 " + survivalAxe.getDamageValue()
                            + "。为 0 说明这条 useOn 链路没走到 ItemStack#hurtAndBreak"
                            + "（ItemStack.java:452-476 是唯一累加 damage 的地方），"
                            + "玩家于是可以无限隔门去皮；大于 1 说明一次点击被结算了不止一次");

            // ---- 创造：同一次去皮必须一点耐久都不掉 ----
            player.gameMode.changeGameModeForPlayer(GameType.CREATIVE);
            check(player.hasInfiniteMaterials(),
                    "前提：切到创造之后 hasInfiniteMaterials() 必须为 true，实际 "
                            + player.hasInfiniteMaterials() + "（gameMode="
                            + player.gameMode.getGameModeForPlayer() + "）");
            // 把玩家摆回夹具的原始姿态：瞄准依赖脚位/朝向逐位不变（理由见方法注释）。
            player.setPos(layout.base().getX() + 1.5, layout.base().getY(),
                    layout.base().getZ() + PLAYER_STANDOFF);
            player.setYRot(180.0F);
            player.setXRot(0.0F);
            player.setDeltaMovement(Vec3.ZERO);
            level.setBlockAndUpdate(layout.target(), logState());
            ItemStack creativeAxe = new ItemStack(Items.IRON_AXE);
            player.setItemInHand(InteractionHand.MAIN_HAND, creativeAxe);
            check(creativeAxe.getDamageValue() == 0,
                    "前提：创造那半用的新斧 damage 必须为 0，实际 " + creativeAxe.getDamageValue());
            assertAimPremise(helper, fixture, layout);

            CrossPortalInteractionService.handle(player, useOn(fixture, layout));
            check(level.getBlockState(layout.target()).is(Blocks.STRIPPED_OAK_LOG),
                    "前提：创造模式这一下也必须真的去皮（否则'不扣耐久'可能是整条链路没跑），目标格 "
                            + describe(level, layout.target()) + "；" + diagnose(helper, fixture, layout));
            check(creativeAxe.getDamageValue() == 0,
                    "创造模式隔门去皮不应消耗耐久，实际 damage=" + creativeAxe.getDamageValue()
                            + "。ItemStack#hurtAndBreak（ItemStack.java:455）在 hasInfiniteMaterials 时"
                            + "必须跳过累加——若这里非 0，说明外层的 count 复原逻辑把耐久也一起改了，"
                            + "创造模式玩家的工具会在背包里慢慢坏掉");
            helper.succeed();
        } finally {
            resetServices();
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
     * @param base    平台上表面上方一格（门 A 的原点，也是所有偏移的锚点）
     * @param target  出口射线正好命中的那一格（工具作用的目标）
     * @param support 目标格下方那一格（垫底，让夹具看起来像正常地形；本类四条用例都不读它）
     */
    private record Layout(BlockPos base, Vector3d aOrigin, Vector3d bOrigin, BlockPos target,
                          BlockPos support) {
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

    /** 目标原木的状态：轴向取 X（非默认），让"去皮保留 AXIS"这条断言有判别力。 */
    private static BlockState logState() {
        return Blocks.OAK_LOG.defaultBlockState().setValue(RotatedPillarBlock.AXIS, LOG_AXIS);
    }

    /** 一套真实玩家 + 一对同维度门。{@link #close()} 幂等：异常路径与正常路径都可能调用它。 */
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
     * 搭夹具：布置目标格与出口走廊、挂一对门、造一个真实 {@code ServerPlayer} 并把工具塞进主手。
     *
     * <p>逐行照 {@code CrossPortalPlaceIdempotencyGameTest#fixture}：真实 {@link ServerPlayer} +
     * {@link EmbeddedChannel} + {@link NetworkRegistry#configureMockConnection} +
     * 真实 {@link ServerGamePacketListenerImpl} + {@code addNewPlayer} + 一次 {@code listener.tick()}
     * 吃掉首包的隐式位置重置。不伪造玩家身份，只替换网络传输。
     *
     * <p>三处与放置夹具的差别，都是本类专有的：
     * <ol>
     *   <li><b>目标格放满方块</b>而不是可替换的矮草（理由见类注释：工具路径要求出口射线打得中）；</li>
     *   <li><b>显式清空目标格上方那一格</b>——铲与锄都要求 {@code pos.above().isAir()}，
     *       不能依赖"结构清空"这种隐含前提；</li>
     *   <li><b>显式清空副手并确保没有潜行</b>——斧头在"副手盾 + 非潜行"时静默 PASS
     *       （{@code AxeItem.java:85-88}）。</li>
     * </ol>
     *
     * <p>构造过程中任何一步失败（含前提断言）都会先把自己造出来的东西拆干净再抛出：
     * 方块清回空气、门记录删掉、玩家与网络通道关掉、会话表复位。这个工厂在用例的 {@code try}
     * 之外被调用，调用方拿不到半成品夹具。
     */
    private static Fixture fixture(GameTestHelper helper, Layout layout, BlockState targetState,
                                   ItemStack held) {
        ServerLevel level = helper.getLevel();
        MinecraftServer server = level.getServer();
        PortalLinkManager links = AeroPortals.links();
        check(links != null, "portal link manager not initialised");

        // 前提：目标格必须落在已加载区块里。门对沿 Y 拉开、目标格留在结构 5x5 足迹内，
        // 就是为了让这句话恒成立（Y 不参与区块键，结构所在区块由 GameTest 强制加载）。
        check(level.isLoaded(layout.target()),
                "前提：目标格所在区块未加载 " + layout.target() + "（夹具几何跑出结构足迹了）");

        // 出口射线经过的两格（x 不变、y 为目标行、z 由出口点向目标方向）清成空气，
        // 否则原版 clip 会先命中它们，targetsPos 的"正好命中上报格"就过不去。
        level.setBlockAndUpdate(layout.base().offset(TARGET_DX, TARGET_DY, 1), Blocks.AIR.defaultBlockState());
        level.setBlockAndUpdate(layout.base().offset(TARGET_DX, TARGET_DY, 2), Blocks.AIR.defaultBlockState());
        level.setBlockAndUpdate(layout.support(), Blocks.DIRT.defaultBlockState());
        level.setBlockAndUpdate(layout.target(), targetState);
        // 铲/锄都要求上方空气（ShovelItem.java:49 / HoeItem.onlyIfAirAbove），显式清一遍。
        level.setBlockAndUpdate(layout.target().above(), Blocks.AIR.defaultBlockState());
        try {
            check(level.getBlockState(layout.target()).equals(targetState),
                    "前提：目标格没能布置成 " + targetState + "（实际 " + describe(level, layout.target())
                            + "）——方块自己把状态改掉了（例如落沙/植物 updateShape），后面的断言会读错东西");
        } catch (RuntimeException | Error failure) {
            // 这一格已经写过了，但门还没建、夹具还没返回：调用方的 finally 拿不到东西，
            // 就地清干净再抛，别把半成品留给后续用例。
            clearBlocks(level, layout);
            throw failure;
        }

        PortalLinkManager.PortalPair pair = links.createPair(
                PortalEndpoint.world(layout.aOrigin(), AXIS_W, AXIS_H, WIDTH, HEIGHT),
                PortalEndpoint.world(layout.bOrigin(), AXIS_W_FLIPPED, AXIS_H, WIDTH, HEIGHT),
                level.dimension(), level.dimension());

        GameProfile profile = new GameProfile(UUID.randomUUID(), "APUseOnTools");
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
            check(!player.gameMode.isCreative() && !player.isSpectator() && !player.noPhysics,
                    "前提：本测试要求原版生存交互语义（工具耐久会真的被扣），实际 gameMode="
                            + player.gameMode.getGameModeForPlayer() + " spectator=" + player.isSpectator()
                            + " noPhysics=" + player.noPhysics);
            connection.packets.clear();
            // 主手放工具；副手显式清空（AxeItem.java:85-88 的静默 PASS 只在副手是盾时触发，
            // 但"副手必须为空"是本类的一条硬前提，写成代码而不是靠默认值）。
            player.setItemInHand(InteractionHand.MAIN_HAND, held);
            player.setItemInHand(InteractionHand.OFF_HAND, ItemStack.EMPTY);
            player.setShiftKeyDown(false);
            check(player.getMainHandItem().is(held.getItem()),
                    "前提：主手必须持有夹具传入的工具 " + held.getItem() + "，实际 "
                            + player.getMainHandItem() + "（否则耐久断言读的是别的栈）");
            check(player.getOffhandItem().isEmpty(),
                    "前提：副手必须为空，实际 " + player.getOffhandItem());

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
     * <p>不直接用 {@code helper.assertTrue}：它的重载在不同版本间不一致
     * （第二个参数有时是"失败前等待的 tick 数"而不是消息），传字符串会编译失败。
     *
     * <p>抛 {@link GameTestAssertException}（{@link RuntimeException}）而不是 {@code AssertionError}：
     * 前者会被 {@code GameTestInfo#tickInternal} 与 {@code #startTest} 的 {@code catch (Exception)} 接住，
     * 记成"这一条用例失败"；后者是 {@code Error}，会穿出整个 server tick 崩掉 GameTestServer，
     * 把其余用例的结果一起带走。断言条件本身没有任何放宽。
     *
     * <p>签名与 {@code CrossPortalCrossDimOperationGameTest#check(boolean, String)} 一致
     * （那边已经是 {@code GameTestAssertException} 的写法），本类不重复发明。
     */
    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new GameTestAssertException(message);
        }
    }

    /**
     * 前提自证：视线穿过 A 门洞、出口点满足映射不变式、两段距离在预算内、出口射线
     * <b>正好命中目标格</b>且命中面是 {@link #HIT_FACE}。
     *
     * <p>这四件事全部用与服务端<b>同一份数学</b>算出来（{@link CrossPortalRay} /
     * {@link CrossPortalReach} / 同一条 {@code level.clip}），所以它证明的是
     * "夹具让服务端可能接受"，而不是"服务端接受了"——后者由各用例自己的方块断言负责。
     * 一旦失败，日志能区分"夹具坏了"与"产品坏了"。
     *
     * @return 穿门命中结果（调用方目前不需要，留着方便后续加断言）
     */
    private static CrossPortalRay.Hit assertAimPremise(GameTestHelper helper, Fixture fixture,
                                                       Layout layout) {
        ServerLevel level = helper.getLevel();
        double reach = reach(fixture);
        Vector3d eye = toVector(fixture.player().getEyePosition());
        Vector3d look = toVector(fixture.player().getLookAngle());
        Optional<CrossPortalRay.Hit> maybe = CrossPortalRay.find(fixture.link(), true, fixture.source(),
                fixture.destination(), eye, look, reach);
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
        check(near(fixture.destination().signedDistance(hit.exitPoint()), 0.0),
                "前提：出口点必须落在出口门平面上，实际有符号距离 "
                        + fixture.destination().signedDistance(hit.exitPoint()));

        CrossPortalReach.Budget budget = CrossPortalReach.evaluate(eye, hit.entryPoint(), hit.exitPoint(),
                toVector(Vec3.atCenterOf(layout.target())), reach);
        check(budget.ok(), "前提：触及预算不成立 " + describe(budget)
                + "（两段都必须 <= 上限，且两段之和 <= 上限）");

        BlockHitResult clip = clipExit(level, fixture.player(), hit);
        check(clip.getType() == HitResult.Type.BLOCK && clip.getBlockPos().equals(layout.target()),
                "前提：出口射线没有命中目标格 " + layout.target() + "，实际 " + clip.getType()
                        + " @ " + clip.getBlockPos() + "（工具路径要求目标格有实心外形盒）");
        check(clip.getDirection() == HIT_FACE,
                "前提：出口射线的命中面应为 " + HIT_FACE + "，实际 " + clip.getDirection()
                        + "——targetsPos() 会因朝向不符而拒绝（铲还会因 DOWN 直接 PASS）");
        return hit;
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

    /**
     * 构造一次隔门"对已放置方块使用物品"的 payload：{@code offhand=false}、{@code place=false}。
     *
     * <p>{@code place=false} 是本类的全部前提：这三件工具都不是 {@code BlockItem}，
     * 客户端按 {@code CrossPortalUsePolicy#isPlacement} 也会判成"交互"。走放置分支的话，
     * 服务端只会调 {@code BlockItem#place}，工具一次都不会被 {@code useOn}。
     */
    private static CrossPortalInteractPayload useOn(Fixture fixture, Layout layout) {
        return new CrossPortalInteractPayload(fixture.link().id(), true, layout.target(), HIT_FACE,
                HIT_X, HIT_Y, HIT_Z, false, false);
    }

    /** 清掉两张按玩家存的静态表：任何一张留着都会污染后续用例（门表由 {@link Fixture#close} 负责）。 */
    private static void resetServices() {
        CrossPortalDiggingService.reset();
        CrossPortalContainerSession.reset();
    }

    /** 把夹具改过的格子一起清回空气：目标格、目标格上方、出口走廊两格、支撑格。 */
    private static void clearBlocks(ServerLevel level, Layout layout) {
        for (BlockPos pos : touched(layout)) {
            level.setBlockAndUpdate(pos, Blocks.AIR.defaultBlockState());
        }
    }

    /** 夹具会写到的五格。顺序固定，便于失败时对照。 */
    private static List<BlockPos> touched(Layout layout) {
        List<BlockPos> cells = new ArrayList<>();
        cells.add(layout.target());
        cells.add(layout.target().above());
        cells.add(layout.base().offset(TARGET_DX, TARGET_DY, 1));
        cells.add(layout.base().offset(TARGET_DX, TARGET_DY, 2));
        cells.add(layout.support());
        return cells;
    }

    /**
     * 失败诊断串。
     *
     * <p>没有它时"工具没生效"与"压根没进到服务端校验"在日志里长得一样。这里把服务端校验的
     * 每一环都打出来：门还在不在、目标格与上方那格的状态、视线有没有穿过门洞、两段距离与预算、
     * 出口射线的命中格与命中面、玩家姿态/交互距离/游戏模式/主副手。
     */
    private static String diagnose(GameTestHelper helper, Fixture fixture, Layout layout) {
        ServerLevel level = helper.getLevel();
        StringBuilder message = new StringBuilder();
        message.append("link=").append(fixture.link().id())
                .append(" alive=").append(AeroPortals.links().get(fixture.link().id()).isPresent())
                .append("；target=").append(layout.target())
                .append(" state=").append(level.getBlockState(layout.target()))
                .append("；above=").append(level.getBlockState(layout.target().above()))
                .append("；corridor=").append(level.getBlockState(layout.base().offset(TARGET_DX, TARGET_DY, 1)))
                .append("；eye=").append(describe(toVector(fixture.player().getEyePosition())))
                .append(" look=").append(describe(toVector(fixture.player().getLookAngle())))
                .append(" reach=").append(reach(fixture))
                .append(" gameMode=").append(fixture.player().gameMode.getGameModeForPlayer())
                .append(" main=").append(fixture.player().getMainHandItem())
                .append(" off=").append(fixture.player().getOffhandItem())
                .append(" sneaking=").append(fixture.player().isSecondaryUseActive());

        Vector3d eye = toVector(fixture.player().getEyePosition());
        Vector3d look = toVector(fixture.player().getLookAngle());
        Optional<CrossPortalRay.Hit> maybe = CrossPortalRay.find(fixture.link(), true, fixture.source(),
                fixture.destination(), eye, look, Math.max(64.0, reach(fixture)));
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
        return message.toString();
    }

    private static String describe(CrossPortalReach.Budget budget) {
        return "(entry=" + budget.entryDistance() + ", exit=" + budget.exitDistance()
                + ", limit=" + budget.limit() + ", ok=" + budget.ok() + ")";
    }

    /** 方块读数：维度 + 坐标 + 状态（坐标用短格式，失败日志才读得下去）。 */
    private static String describe(ServerLevel level, BlockPos pos) {
        return level.dimension().location() + " " + pos.toShortString() + " -> " + level.getBlockState(pos);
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
     * 只记录出站包的连接：服务端会往这个"客户端"发位置包/音效包/挥手包，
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
