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
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.NoteBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.network.registration.NetworkRegistry;
import org.joml.Vector3d;

/**
 * 隔门放置的<b>服务端幂等防线</b>：一次右键只能落下一块，而且必须落在上报的那一格上。
 *
 * <h2>被验证的缺陷形状</h2>
 * <p>原版 {@code Minecraft#handleKeybinds} 在按下右键的那一 tick 会从两条路径各调一次
 * {@code startUseItem}（{@code while (keyUse.consumeClick())} 与
 * {@code keyUse.isDown() && rightClickDelay == 0}），原版靠随后置上的 {@code rightClickDelay = 4}
 * 挡掉第二条。跨门链路走的是自己的包，没有那道延迟，于是<b>同一个 (pos, face) 会到服务端两次</b>。
 * 第一次落下之后目标格已经实心，第二个包的 {@code BlockPlaceContext} 在构造期算出的
 * {@code replaceClicked} 为 {@code false}，{@code getClickedPos()} 于是变成 {@code pos.relative(face)}，
 * {@code canPlace()} 为真——<b>它会在相邻格再放一块，玩家的观感就是「一次右键放 2 个、还往前一格」</b>。
 * 服务端为此有两道闸（见 {@code CrossPortalInteractionService}）：
 * <ol>
 *   <li><b>可遮蔽闸</b>：{@code payload.place() && !context.replacingClickedOnBlock()
 *       && target.getBlockState(pos).canOcclude()} ⇒ 丢弃（「客户端说往这一格放，服务端看到的却是实心」）；</li>
 *   <li><b>短窗去重闸</b>：同一玩家对同一 {@code (pos, face)} 在 {@code PLACE_DEDUPE_TICKS} 内的第二个包直接丢，
 *       <b>且只在放置成功之后才记录</b>。</li>
 * </ol>
 * 本类四条用例分别钉住：单次点击只落一块、去重窗口内重发被丢、<b>被拒的点击不会吃掉合法的重试</b>、
 * 以及<b>闸只作用于放置</b>（{@code place=false} 的交互包必须照常走完交互路径）。
 *
 * <h2>为什么必须是 GameTest</h2>
 * <p>两道闸的判据全在真实世界状态上：{@code BlockPlaceContext} 的 {@code replaceClicked} 由
 * {@code level.getBlockState(命中格).canBeReplaced(context)} 在构造期算出，{@code canOcclude} 读真实方块属性，
 * 落点由 {@code BlockItem#place} 真正写进 {@link ServerLevel}。纯 JUnit 只能测「表里有没有记录」，
 * 测不出「这次右键到底改了几格」。夹具因此必须是一个真实 {@link ServerPlayer}：服务端校验读的是
 * {@code getEyePosition()} / {@code getLookAngle()} / {@code blockInteractionRange()} / {@code gameMode}。
 *
 * <h2>几何：一对 180° 正面相对、间距 10 格的门，沿 Y 拉开</h2>
 * <p>夹具与 {@code CrossPortalInteractionGameTest} 完全同构（那是已被绿色门禁证明能让
 * {@code resolve()} 六道校验全通过的唯一几何），换一套只会引入新的静默丢包来源。要点：
 * <ul>
 *   <li>门对沿 <b>Y</b> 拉开 10 格而不是横向：{@code GameTestServer} 把结构摆在
 *       {@code ±14999992} 量级的随机坐标上，只有结构包围盒相交的区块会被强制加载；横向拉 10 格
 *       会把门面与目标格送出 5x5 足迹（相邻结构的屏障环正好落在 x+9 / z+10 上，且足迹外区块未加载
 *       ⇒ 冷世界里同步生成极远区块）。Y 不参与区块键，所以竖直通道既已加载又无遮挡；</li>
 *   <li>B 的宽度轴取 {@code -X}，法向才是 {@code axisW x axisH = -Z}，两扇门才真正「正面相对」；</li>
 *   <li>映射 {@code (u,v,d) -> (W-u, v, -d)} 在这里恰好是「沿 +Z 平移 10 格」：进入 {@code u=1.5}
 *       → 出口 {@code u'=0.5}，出口点与进入点同 x 同 y，只有 z 变了——于是每条位置断言都只有唯一解。</li>
 * </ul>
 * <pre>
 *   A: origin=base=(bx,by,bz)  axisW=+X axisH=+Y  W=2 H=3  normal=+Z
 *   玩家: 脚 (bx+1.5, by, bz+2)，yaw=180（视线 -Z），眼 (bx+1.5, by+1.62, bz+2)
 *   进入点 = (bx+1.5, by+1.62, bz)，进入距离 2.0 格
 *   B: origin=(bx+2, by+10, bz+2)  axisW=-X  normal=-Z
 *   出口点 = (bx+2.5, by+11.62, bz+2)，出口方向仍为 -Z
 *   目标格 = base+(1,11,0) = (bx+1, by+11, bz)，出口段距离 ≈ 1.505
 *   两段合计 ≈ 3.505 ≤ 4.5（原版交互距离）  ⇒ 触及预算成立
 * </pre>
 * <p>目标格故意放<b>可替换</b>的矮草（{@code minecraft:short_grass}，{@code canBeReplaced} 为真、
 * {@code canOcclude} 为假、碰撞箱能被射线打到）：{@code targetsPos} 要求出口侧原版射线<b>正好命中</b>
 * 上报格（空气打不出命中），而 {@code BlockItem#place} 要求 {@code replaceClicked} 为真才把方块落在
 * <b>被点的那一格</b>。换成实心方块，方块就会落到相邻格，断言不再是「目标格变成了手里的方块」。
 *
 * <h2>为什么每条用例都用不同的 batch</h2>
 * <p>{@code CrossPortalInteractionService.RECENT}（放置去重表）、{@code CrossPortalDiggingService.SESSIONS}
 * 与全局门表都是<b>进程级静态状态</b>，而同一 batch 的 GameTest 是<b>并行 tick</b> 的。共用 batch 会让
 * 「有几块」「还剩几条会话」这类计数失去意义，也会让别的用例的门记录出现在本用例的射线里。
 * 四条用例分别是 {@code pidem1}..{@code pidem4}，串行执行，计数可复现。
 *
 * <h2>清场纪律（三条硬要求）</h2>
 * <ol>
 *   <li>每个用例的 {@code finally} 都做全套：{@code CrossPortalDiggingService.reset()} +
 *       {@code CrossPortalContainerSession.reset()} + {@code links.removePair(pairId)} +
 *       改过的方块清回空气 + 清掉落物；</li>
 *   <li><b>断言失败会从 {@code runAfterDelay} 回调冒到 server tick 直接崩服</b>，而挂在方法末尾的
 *       {@code finally} 在回调执行之前就跑完了。所以延时用例把清场放进<b>最后一个回调</b>的
 *       {@code finally}，且每个中途回调都用 {@link #guarded} 包一层（失败时先清场再抛），
 *       并用 {@link Once} 保证世界与玩家只被收一次；</li>
 *   <li>目标格、出口走廊两格、支撑格都清回空气——它们都在结构上方的空中，不会自己消失。</li>
 * </ol>
 * <p>{@code CrossPortalInteractionService.RECENT} 没有 {@code reset()}（主源集没暴露测试钩子），
 * 靠「每条用例新建一个随机 UUID 的玩家」天然隔离：这张表按 UUID 索引，历史玩家的一条记录
 * 只会被他自己下一次放置覆盖。这一点在报告里单独标注。
 *
 * <h2>模板</h2>
 * <p>{@code @GameTest(template = "portal_platform")} 由 NeoForge 按类名小写加前缀，解析成
 * {@code aeroportal:crossportalplaceidempotencygametest.portal_platform}，资源目录里必须有同名 nbt
 * （{@code data/aeroportal/structure/} 下已就绪）。少了它会直接
 * {@code IllegalStateException: Missing test structure} 让整个 GameTestServer 崩掉。
 */
@GameTestHolder("aeroportal")
public class CrossPortalPlaceIdempotencyGameTest {

    /** A 侧宽度轴（+X）。 */
    private static final Vector3d AXIS_W = new Vector3d(1, 0, 0);

    /**
     * B 侧宽度轴（-X）。
     *
     * <p>取 -X 才让 B 的法向成为 {@code axisW x axisH = -Z}：A 的进入侧朝 +Z、B 的进入侧朝 -Z，
     * 两扇门正面相对、绕 Y 相对旋转 180°。宽度轴同时决定了映射后的横向位置，
     * 于是「沿 +Z 平移 10 格」是这条几何唯一可能的解释。
     */
    private static final Vector3d AXIS_W_FLIPPED = new Vector3d(-1, 0, 0);

    /** 两侧共用的高度轴（+Y）。 */
    private static final Vector3d AXIS_H = new Vector3d(0, 1, 0);

    private static final double WIDTH = 2.0;
    private static final double HEIGHT = 3.0;

    /** 门对间距（格），沿 Y。理由见类注释：横向拉开会把门面送出已加载的结构足迹。 */
    private static final int PAIR_GAP = 10;

    /** 玩家脚位到 A 门面的水平距离（格）。进入 2.0 + 出口 ≈ 1.5 = 3.5，留在 4.5 的交互距离预算内。 */
    private static final double PLAYER_STANDOFF = 2.0;

    /** 目标格相对锚点 {@code base}=平台上方一格的偏移：门对另一端的门面后 2 格、沿射线 1 格。 */
    private static final int TARGET_DX = 1;
    private static final int TARGET_DY = PAIR_GAP + 1;
    private static final int TARGET_DZ = 0;

    /** 出口射线的命中面：恒为 SOUTH(+Z)。服务端 {@code targetsPos} 会连同朝向一起校验。 */
    private static final Direction HIT_FACE = Direction.SOUTH;

    /**
     * payload 里的命中点（方块内部相对坐标）。
     *
     * <p>矮草的外形盒在 z 方向止于 14/16 = 0.875、y 方向止于 13/16；出口点高度 12.62 落在格内 0.62。
     * 服务端只用命中点决定朝向与放置细节，坐标与命中面才是判据，但取值必须落在方块内部，
     * 否则 {@code BlockHitResult} 的语义就被破坏了。
     */
    private static final float HIT_X = 0.5F;
    private static final float HIT_Y = 0.62F;
    private static final float HIT_Z = 0.875F;

    /** 手里的方块数量：取 8 而不是 1，才能用「消耗了几个」当第二道判据（1 个的话第二次放置不会改变数量）。 */
    private static final int HELD_COUNT = 8;

    /**
     * 「只落下一块」的观察盒半径（格）。
     *
     * <p>取 1：盒子恰好覆盖 {@code pos.relative(face)} 与其余五个邻居——被顺延的那一块只会落在
     * 其中一格。盒子内除了目标格外全是空气（平台在 12 格之下、屏障环在 8 格之下），
     * 所以「盒子里该方块的数量 == 1」是可以直接断言的（不是靠数地形）。
     */
    private static final int PLACE_WATCH_RADIUS = 1;

    /**
     * 服务端放置去重窗口（tick）的<b>镜像</b>。
     *
     * <p>必须与 {@code CrossPortalInteractionService.PLACE_DEDUPE_TICKS} 同值（它是 private，
     * GameTest 读不到）。本类用它选「窗口内」与「窗口外」的重发时刻：实现一旦改动这个常量，
     * 这里的前提自证与时刻选取会先变红，提示同步——而不是让断言悄悄失去判别力。
     */
    private static final int PLACE_DEDUPE_TICKS = 4;

    /** 窗口内重发的延时（tick）：1/2/3 全部落在 {@link #PLACE_DEDUPE_TICKS} 之内。 */
    private static final int[] DEDUPE_RESENDS = {1, 2, 3};

    /** 窗口<b>外</b>的重发延时（tick）：用来证明「去重窗口过期后仍有可遮蔽闸兜底」。 */
    private static final int POST_WINDOW_DELAY = PLACE_DEDUPE_TICKS + 2;

    /** 最终断言所在的 tick：一定晚于最后一次重发。 */
    private static final int FINAL_CHECK_DELAY = POST_WINDOW_DELAY + 2;

    /** 浮点比较容差（格）。 */
    private static final double EPS = 1.0e-6;

    // ------------------------------------------------------------------
    // 用例
    // ------------------------------------------------------------------

    /**
     * 单次点击的幂等：同一份放置 payload（place=true，同一 pos/face）在<b>同一 tick</b> 连发两次，
     * 只能落下<b>一块</b>，而且必须是玩家手里那块、落在上报格上；{@code pos.relative(face)} 仍是空气。
     *
     * <p>四条判据互补，缺一条就会留下假绿的口子：
     * <ol>
     *   <li>目标格变成手里的方块（{@code SHORT_GRASS → STONE}）——证明这条链路真的通，
     *       而不是「两次都被 {@code resolve()} 静默丢了」；</li>
     *   <li>观察盒里<b>从非该方块变成该方块</b>的格子恰好一个，且就是目标格——直接编码
     *       「只多出一块、没顺延」；</li>
     *   <li>{@code pos.relative(face)} 仍是空气——任务点名的「第二次落到相邻格」症状；</li>
     *   <li>手里堆叠只减 1——第二次放置若真的发生，会再消耗一个（生存模式下
     *       {@code BlockItem#place} 每次只 shrink 1）。这条是独立于方块状态的第二票证据。</li>
     * </ol>
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "pidem1")
    public static void singlePlacementPerClick(GameTestHelper helper) {
        Layout layout = layout(helper);
        Fixture fixture = fixture(helper, layout, Blocks.SHORT_GRASS, new ItemStack(Items.STONE, HELD_COUNT));
        try {
            ServerLevel level = helper.getLevel();
            assertAimPremise(helper, fixture, layout, HIT_FACE, Blocks.SHORT_GRASS);
            Map<BlockPos, BlockState> before = snapshot(level, layout.target(), PLACE_WATCH_RADIUS);

            CrossPortalInteractPayload payload = interact(fixture, layout, HIT_FACE, true);
            // 同一 tick 连发两次：这就是原版 handleKeybinds 在按下那一 tick 从两条路径各调一次
            // startUseItem 的形状（原版靠随后置上的 rightClickDelay=4 挡掉第二条；跨门链路没有那道延迟）。
            CrossPortalInteractionService.handle(fixture.player(), payload);
            CrossPortalInteractionService.handle(fixture.player(), payload);

            assertExactlyOnePlacement(helper, level, layout, before, fixture.held(), HELD_COUNT - 1,
                    Blocks.STONE, "同一 tick 连发两次放置包");
            helper.succeed();
        } finally {
            cleanup(helper, fixture, layout);
        }
    }

    /**
     * 去重窗口内的重发必须被丢弃：第一次放置成功之后，同一份 payload 在第 1/2/3 tick 各再发一次
     * （全部落在 {@code PLACE_DEDUPE_TICKS = 4} 之内），最终仍然只有 1 块，相邻格仍是空气。
     *
     * <p>为什么必须<b>跨 tick</b> 再测一遍：同 tick 的那条用例（{@link #singlePlacementPerClick}）
     * 里，可遮蔽闸与去重闸<b>任意一道</b>都能给出「只有一块」的结果；而真实链路上重复包可能落在
     * 同一个 tick，也可能落在紧随其后的几个 tick（网络延迟、客户端补发）。跨 tick 场景下
     * 可遮蔽闸依然有效，但去重闸的存在才有可观测差异：窗口内的第二个包连 {@code resolve()}
     * 都不该跑（那是每 tick 都可能被调到的热点路径）。
     *
     * <p>另外补一发<b>窗口外</b>的重发（第 {@link #POST_WINDOW_DELAY} tick）：这时去重记录已过期，
     * 只剩可遮蔽闸兜底——它必须仍然挡住，否则「等 4 tick 再点一次同一点就多一块」就是新的实机缺陷。
     *
     * <p>清场纪律：断言在最后一个回调里，清场就挂在它的 {@code finally}；中途回调一旦抛异常，
     * {@link #guarded} 会先清场再把异常抛出去（一次性的，见 {@link Once}）。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "pidem2")
    public static void duplicateWithinDedupeWindowDropped(GameTestHelper helper) {
        Layout layout = layout(helper);
        Fixture fixture = fixture(helper, layout, Blocks.SHORT_GRASS, new ItemStack(Items.STONE, HELD_COUNT));
        boolean deferred = false;
        try {
            ServerLevel level = helper.getLevel();
            assertAimPremise(helper, fixture, layout, HIT_FACE, Blocks.SHORT_GRASS);
            Map<BlockPos, BlockState> before = snapshot(level, layout.target(), PLACE_WATCH_RADIUS);
            CrossPortalInteractPayload payload = interact(fixture, layout, HIT_FACE, true);

            // 第一次放置必须在用例体里就成功：否则「后面的重发被丢」无从归因（可能是 resolve 一直没通过）。
            CrossPortalInteractionService.handle(fixture.player(), payload);
            check(helper, level.getBlockState(layout.target()).is(Blocks.STONE),
                    "第一次放置没有落下：目标格 " + describe(level, layout.target())
                            + "（期望 minecraft:stone；仍是 SHORT_GRASS 说明 resolve() 的射线/触及/命中格校验"
                            + "把它拒了，后面所有「重发被丢」的断言都会变成假绿）");

            final Fixture pinned = fixture;
            final Once once = new Once();
            final Runnable cleanup = () -> {
                if (once.mark()) {
                    cleanupWorldAndServices(helper, pinned, layout);
                }
            };
            // 从这一行起清场责任交给 cleanup（Once 兜一次）。调度本身也可能失败（helper 已不在
            // tick 阶段之类），所以调度整体再包一层 try：失败时就地清场再抛，已排上的回调看到
            // Once 已标记会自动变成空操作，不会对着已关闭的玩家发包。
            deferred = true;
            try {
                // 窗口内重发：1/2/3 tick，全部 <= PLACE_DEDUPE_TICKS。
                for (int delay : DEDUPE_RESENDS) {
                    helper.runAfterDelay(delay, guarded(once, cleanup, () -> {
                        CrossPortalInteractionService.handle(pinned.player(), payload);
                        check(helper, level.getBlockState(layout.target()).is(Blocks.STONE),
                                "窗口内重发（第 " + delay + " tick）把目标格改掉了："
                                        + describe(level, layout.target()));
                    }));
                }
                // 窗口外的重发：去重记录已过期，只剩可遮蔽闸。
                helper.runAfterDelay(POST_WINDOW_DELAY, guarded(once, cleanup, () -> {
                    CrossPortalInteractionService.handle(pinned.player(), payload);
                    check(helper, level.getBlockState(layout.target()).is(Blocks.STONE),
                            "窗口外重发把目标格改掉了：" + describe(level, layout.target()));
                }));
                helper.runAfterDelay(FINAL_CHECK_DELAY, guarded(once, cleanup, () -> {
                    try {
                        assertExactlyOnePlacement(helper, level, layout, before, pinned.held(), HELD_COUNT - 1,
                                Blocks.STONE, "去重窗口内 " + DEDUPE_RESENDS.length + " 次重发 + 窗口外 1 次重发之后");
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
                cleanupWorldAndServices(helper, fixture, layout);
            }
        }
    }

    /**
     * 「被拒的点击不能吃掉合法的重试」：先发一个<b>必然失败</b>的放置，再恢复合法条件、
     * 用<b>同一份 payload（同一 pos/face）在同一 tick 内</b>重发，必须成功。
     *
     * <h2>为什么这条才是「去重只在成功后记录」的正题</h2>
     * <p>去重闸如果记在「收包那一刻」或「即将调用 place 那一刻」，一次失败的点击会把接下来
     * {@code PLACE_DEDUPE_TICKS} 内对同一格的合法操作全部静默吃掉——玩家看到的是「点一下没反应，
     * 再点一下还是没反应」。这里把两次尝试压在同一 tick（时间差 0），失败态一旦被记进表，
     * 重试就必然被丢，断言立刻红。
     *
     * <h2>失败态怎么造，为什么要用 DIRT 而不是 STONE</h2>
     * <p>把目标格换成<b>不可替换的实心方块</b>：{@code resolve()} 的每一环仍然成立（出口侧原版射线
     * 照常命中这一格、这一面），但 {@code BlockPlaceContext} 的 {@code replaceClicked} 变成 false，
     * 于是服务端看到「客户端说往这一格放，这一格却已经站着实心方块」——正是要丢的过期/重复包。
     * 若没有可遮蔽闸，{@code BlockItem#place} 会顺着 {@code pos.relative(face)} 在相邻格落下第二块
     * （这条缺陷的原始形状）。
     * <p>取 <b>DIRT</b> 而不是 STONE：下面的成功判据是「目标格变成了手里那块 STONE」，
     * 若失败态与成功态同为 STONE，两次读数就分不开，断言会退化成恒真。
     *
     * <p>拒绝的归因靠 {@link #assertAimPremise} 事先自证：射线穿洞、两段预算、出口侧原版射线
     * <b>正好命中这一格、这一面</b>——所以「什么都没发生」只可能来自执行阶段的闸，不是 resolve 丢包。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "pidem3")
    public static void legitRetryAfterFailureStillWorks(GameTestHelper helper) {
        Layout layout = layout(helper);
        Fixture fixture = fixture(helper, layout, Blocks.SHORT_GRASS, new ItemStack(Items.STONE, HELD_COUNT));
        try {
            ServerLevel level = helper.getLevel();

            // 失败态：不可替换的实心方块。
            level.setBlockAndUpdate(layout.target(), Blocks.DIRT.defaultBlockState());
            check(helper, level.getBlockState(layout.target()).is(Blocks.DIRT),
                    "前提：目标格没能换成 DIRT（" + describe(level, layout.target()) + "）");
            assertAimPremise(helper, fixture, layout, HIT_FACE, Blocks.DIRT);
            Map<BlockPos, BlockState> beforeFailure = snapshot(level, layout.target(), PLACE_WATCH_RADIUS);

            CrossPortalInteractPayload payload = interact(fixture, layout, HIT_FACE, true);
            CrossPortalInteractionService.handle(fixture.player(), payload);

            check(helper, level.getBlockState(layout.target()).is(Blocks.DIRT),
                    "实心目标格上的放置必须被拒，目标格却被改成了 " + describe(level, layout.target()));
            check(helper, grownCells(level, beforeFailure, Blocks.STONE).isEmpty(),
                    "被拒的放置仍然落下了方块：观察盒变化 " + describeBox(level, beforeFailure));
            check(helper, level.getBlockState(layout.target().relative(HIT_FACE)).isAir(),
                    "被拒的放置顺延到了 pos.relative(face)：" + describe(level, layout.target().relative(HIT_FACE))
                            + "（期望空气）——可遮蔽闸没拦住过期包");
            check(helper, fixture.held().getCount() == HELD_COUNT,
                    "被拒的放置不许消耗物品：手里应仍是 " + HELD_COUNT + " 个，实际 " + fixture.held().getCount());

            // 恢复合法条件：同一 (pos, face)，同一 tick 之内立刻重试。
            level.setBlockAndUpdate(layout.target(), Blocks.SHORT_GRASS.defaultBlockState());
            check(helper, level.getBlockState(layout.target()).is(Blocks.SHORT_GRASS),
                    "前提：目标格没能恢复成 SHORT_GRASS（" + describe(level, layout.target()) + "）");
            Map<BlockPos, BlockState> beforeRetry = snapshot(level, layout.target(), PLACE_WATCH_RADIUS);

            CrossPortalInteractionService.handle(fixture.player(), payload);

            assertExactlyOnePlacement(helper, level, layout, beforeRetry, fixture.held(), HELD_COUNT - 1,
                    Blocks.STONE, "被拒之后同一 tick 内的合法重试");
            helper.succeed();
        } finally {
            cleanup(helper, fixture, layout);
        }
    }

    /**
     * 幂等闸<b>只作用于放置</b>：对同一个 {@code (pos, face)}（而且正是刚刚成功放置过的那一格、
     * 那一个面）连发两个 {@code place=false} 的交互包，两次都必须走到交互路径。
     *
     * <h2>为什么这条不能只断言「方块没变」</h2>
     * <p>「没变」在两种完全相反的实现下都成立：闸根本没作用于交互包（正确），或者闸把两个包都吃了
     * （缺陷）。所以这里需要一个<b>可数的交互副作用</b>当读数：目标格放一个<b>音符盒</b>
     * （{@code minecraft:note_block}），它的 {@code useWithoutItem} 会把 {@code NOTE} 属性 +1
     * （0..24 循环）并 {@code setBlock}。于是「走了几次交互路径」直接读成 {@code NOTE} 的增量：
     * 两次 ⇒ {@code +2}；只走一次 ⇒ {@code +1}（第一次之后被闸丢了）；两次都被丢 ⇒ {@code +0}。
     *
     * <h2>为什么先真的放一块</h2>
     * <p>去重表只在<b>放置成功之后</b>写一条 {@code (pos, face)}。不先放一块，交互包压根撞不到这条记录，
     * 用例就退化成「闸的靶子是空的」。所以顺序是：先用 {@code place=true} 把音符盒放到目标格
     * （这一格、这一面正是随后的两次交互上报的那一对），再发两个 {@code place=false}。
     *
     * <p>顺带覆盖两条与闸无关但同样要紧的性质：{@code place=false} 不许改动手里的堆叠
     * （交互步骤在方块接住之后就不再往下走，不会顺带放置），也不许把方块换成别的。
     *
     * <p><b>副作用说明：</b>音符盒的 {@code useWithoutItem} 会 {@code awardStat(TUNE_NOTEBLOCK)}，
     * 假玩家因此有一条 {@code ServerStatsCounter} 记录（只在服务器停止时落盘到 run 世界的 stats 目录）。
     * 这是本类唯一会写盘的读数，比「另造一个可数副作用」代价小得多，且不参与任何断言。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "pidem4")
    public static void nonPlacementInteractionsUnaffected(GameTestHelper helper) {
        Layout layout = layout(helper);
        Fixture fixture = fixture(helper, layout, Blocks.SHORT_GRASS, new ItemStack(Items.NOTE_BLOCK, HELD_COUNT));
        try {
            ServerLevel level = helper.getLevel();
            assertAimPremise(helper, fixture, layout, HIT_FACE, Blocks.SHORT_GRASS);
            Map<BlockPos, BlockState> beforePlace = snapshot(level, layout.target(), PLACE_WATCH_RADIUS);

            // (0) 先用一次放置把音符盒落到目标格：这会在服务端给 (pos, face) 记一条去重记录，
            //     下面两个 place=false 的包正好撞在靶心上。
            CrossPortalInteractionService.handle(fixture.player(), interact(fixture, layout, HIT_FACE, true));
            assertExactlyOnePlacement(helper, level, layout, beforePlace, fixture.held(), HELD_COUNT - 1,
                    Blocks.NOTE_BLOCK, "作为前提的放置");
            // 放置之后几何前提必须仍然成立（音符盒是满方块，出口射线仍命中同一格同一面），
            // 否则「交互包没生效」会被错误地归因到闸上。
            assertAimPremise(helper, fixture, layout, HIT_FACE, Blocks.NOTE_BLOCK);

            int cycle = NoteBlock.NOTE.getPossibleValues().size();
            BlockState placedState = level.getBlockState(layout.target());
            int noteBefore = placedState.getValue(NoteBlock.NOTE);
            check(helper, noteBefore == 0,
                    "前提：刚放下的音符盒 NOTE 应为 0，实际 " + noteBefore + "（读数基线不对）");

            int heldBefore = fixture.held().getCount();
            CrossPortalInteractPayload interactPayload = interact(fixture, layout, HIT_FACE, false);
            CrossPortalInteractionService.handle(fixture.player(), interactPayload);
            CrossPortalInteractionService.handle(fixture.player(), interactPayload);

            BlockState after = level.getBlockState(layout.target());
            check(helper, after.is(Blocks.NOTE_BLOCK),
                    "交互包把目标格换掉了：" + describe(level, layout.target()) + "（期望仍是音符盒）");
            int noteAfter = after.getValue(NoteBlock.NOTE);
            int expected = (noteBefore + 2) % cycle;
            check(helper, noteAfter == expected,
                    "place=false 的交互包没有两次都走到交互路径：音符盒 NOTE 从 " + noteBefore + " 变成 "
                            + noteAfter + "（期望 " + expected + "，即 +2；只 +1 说明第二个包被去重闸吃了，"
                            + "+0 说明两个包都被吃了）。幂等闸只能作用于 place=true");

            // 交互路径不许顺带放置：相邻格仍是空气、方块没变、手里堆叠没被消耗。
            check(helper, level.getBlockState(layout.target().relative(HIT_FACE)).isAir(),
                    "交互包在 pos.relative(face) 落下了方块："
                            + describe(level, layout.target().relative(HIT_FACE)) + "（期望空气）");
            check(helper, fixture.held().getCount() == heldBefore,
                    "交互包消耗了手里的音符盒：交互前 " + heldBefore + " 个，现在 " + fixture.held().getCount());
            helper.succeed();
        } finally {
            cleanup(helper, fixture, layout);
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
        private final ItemStack held;
        private final PortalGeometry source;
        private final PortalGeometry destination;
        private boolean closed;

        private Fixture(PortalLinkManager links, PortalLinkManager.PortalPair pair, ServerPlayer player,
                        EmbeddedChannel channel, ItemStack held, PortalGeometry source,
                        PortalGeometry destination) {
            this.links = links;
            this.pair = pair;
            this.link = pair.forward();
            this.player = player;
            this.channel = channel;
            this.held = held;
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

        /**
         * 手里那一格 {@link ItemStack} 的<b>同一个对象</b>（{@code setItemInHand} 存的就是它）。
         *
         * <p>用来读「消耗了几个方块」：{@code BlockItem#place} 直接在这个对象上 shrink，
         * 于是「只减 1」就成了独立于方块状态的第二票幂等证据。
         */
        private ItemStack held() {
            return this.held;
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
     * 搭夹具：布置目标格与出口走廊、挂一对门、造一个真实 {@code ServerPlayer} 并塞好手里的方块。
     *
     * <p>失败时自己先把已经建好的东西收干净再抛（这个工厂在用例的 {@code try} 之外被调用，
     * 调用方拿不到半成品夹具）：方块清回空气、门记录删掉、玩家与网络通道关掉、会话表复位。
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

        // 出口射线经过的两格（x 不变、y 为目标行、z 由出口点向目标方向）清成空气，
        // 再布置支撑格与目标格：矮草这类植物必须站在泥土上，否则 updateShape 会把它抹成空气。
        level.setBlockAndUpdate(layout.base().offset(TARGET_DX, TARGET_DY, 1), Blocks.AIR.defaultBlockState());
        level.setBlockAndUpdate(layout.base().offset(TARGET_DX, TARGET_DY, 2), Blocks.AIR.defaultBlockState());
        level.setBlockAndUpdate(layout.support(), Blocks.DIRT.defaultBlockState());
        level.setBlockAndUpdate(layout.target(), targetBlock.defaultBlockState());
        check(helper, level.getBlockState(layout.target()).is(targetBlock),
                "前提：目标格没能布置成 " + targetBlock + "（实际 " + describe(level, layout.target()) + "）");

        PortalLinkManager.PortalPair pair = links.createPair(
                PortalEndpoint.world(layout.aOrigin(), AXIS_W, AXIS_H, WIDTH, HEIGHT),
                PortalEndpoint.world(layout.bOrigin(), AXIS_W_FLIPPED, AXIS_H, WIDTH, HEIGHT),
                level.dimension(), level.dimension());

        GameProfile profile = new GameProfile(UUID.randomUUID(), "APPlaceIdem");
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
                    "前提：本测试要求原版生存放置语义（BlockItem#place 会 shrink 1），实际 gameMode="
                            + player.gameMode.getGameModeForPlayer() + " spectator=" + player.isSpectator()
                            + " noPhysics=" + player.noPhysics);
            connection.packets.clear();
            // 手里必须有方块物品：放置分支读的就是这一格，也是「消耗了几个」的读数载体。
            player.setItemInHand(InteractionHand.MAIN_HAND, held);

            PortalGeometry source = pair.forward().a().resolve(links.frameProvider());
            PortalGeometry destination = pair.forward().b().resolve(links.frameProvider());
            return new Fixture(links, pair, player, channel, held, source, destination);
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
     * <p>不直接用 {@code helper.assertTrue}：它的重载在不同版本间不一致（有的第二个参数是
     * 「失败前等待的 tick 数」而不是消息）。自己抛 {@link AssertionError} 既能带消息，
     * 又不依赖具体重载。
     */
    private static void check(GameTestHelper helper, boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    /**
     * 「这一次点击只落下了一块，而且落在上报格」的四条判据（本类的公共断言）。
     *
     * @param before    放置之前对目标格周围 {@link #PLACE_WATCH_RADIUS} 立方体拍的快照
     * @param held      手里那一格（同一个 {@link ItemStack} 对象，{@code BlockItem#place} 会在它上面 shrink）
     * @param expectedHeld 期望剩余数量：只放下一次就应该是 {@code HELD_COUNT - 1}
     * @param placed    期望落地的那一种方块
     * @param scenario  失败信息里的场景名
     */
    private static void assertExactlyOnePlacement(GameTestHelper helper, ServerLevel level, Layout layout,
                                                  Map<BlockPos, BlockState> before, ItemStack held,
                                                  int expectedHeld, Block placed, String scenario) {
        BlockState after = level.getBlockState(layout.target());
        check(helper, after.is(placed),
                scenario + "：目标格 " + describe(level, layout.target()) + " 应变成 " + placed
                        + "（没有变化说明 resolve() 把包静默丢了：穿门射线 / 触及预算 / 出口侧命中格任一不成立）");

        List<BlockPos> grew = grownCells(level, before, placed);
        check(helper, grew.size() == 1 && grew.get(0).equals(layout.target()),
                scenario + "：观察盒里从「非 " + placed + "」变成 " + placed + " 的格子是 " + grew
                        + "（期望恰好 [" + layout.target().toShortString() + "]）。出现相邻格说明重复包被放行、"
                        + "BlockItem#place 顺着 pos.relative(face) 又放了一块；盒子变化 "
                        + describeBox(level, before));

        int total = countIn(level, before.keySet(), placed);
        check(helper, total == 1,
                scenario + "：观察盒里 " + placed + " 的格子数为 " + total + "（期望 1，即「只有一块」）；"
                        + describeBox(level, before));

        BlockPos forwarded = layout.target().relative(HIT_FACE);
        check(helper, level.getBlockState(forwarded).isAir(),
                scenario + "：重复放置顺延到了 pos.relative(face) " + describe(level, forwarded)
                        + "（期望空气）——这正是「第二次落到相邻格」的症状");

        check(helper, held.getCount() == expectedHeld,
                scenario + "：手里方块应剩 " + expectedHeld + " 个，实际 " + held.getCount()
                        + "（数量再少说明第二次放置也真的执行了）");
    }

    /**
     * 前提自证：视线穿过 A 门洞、出口点满足映射不变式、两段距离在预算内、出口射线
     * <b>正好命中目标格</b>且命中面就是 payload 上报的那一面。
     *
     * <p>这四件事全部用与服务端<b>同一份数学</b>算出来（{@link CrossPortalRay} / {@link CrossPortalReach} /
     * 同一条 {@code level.clip}），所以它证明的是「夹具让服务端可能接受」，而不是「服务端接受了」——
     * 后者由各用例自己的方块断言负责。一旦失败，日志能区分「夹具坏了」与「产品坏了」。
     */
    private static CrossPortalRay.Hit assertAimPremise(GameTestHelper helper, Fixture fixture, Layout layout,
                                                       Direction expectedFace, Block expectedTarget) {
        ServerLevel level = helper.getLevel();
        check(helper, level.getBlockState(layout.target()).is(expectedTarget),
                "前提：目标格 " + describe(level, layout.target()) + " 应为 " + expectedTarget);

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
        // 刚性映射的两个不变式（这里用眼睛坐标表述，不写死任何格数）：
        //   x 不变 —— A 与 B 的矩形横向重合，且 (W-u) 与 -X 轴恰好抵消；
        //   y 抬 PAIR_GAP —— v 不变，B 的原点只比 A 高一个间距。
        check(helper, near(hit.exitPoint().x, eye.x) && near(hit.exitPoint().y, eye.y + PAIR_GAP),
                "前提：出口点应为 (" + eye.x + ", " + (eye.y + PAIR_GAP) + ", ...)，实际 " + hit.exitPoint()
                        + "（映射或门对朝向变了？）");
        // 出口点按定义落在**出口门平面**上（d' = -d）：门面是零厚度薄片，有符号距离必须为 0。
        check(helper, near(fixture.destination().signedDistance(hit.exitPoint()), 0.0),
                "前提：出口点必须落在出口门平面上，实际有符号距离 "
                        + fixture.destination().signedDistance(hit.exitPoint()));

        CrossPortalReach.Budget budget = CrossPortalReach.evaluate(eye, hit.entryPoint(), hit.exitPoint(),
                toVector(Vec3.atCenterOf(layout.target())), reach);
        check(helper, budget.ok(), "前提：触及预算不成立 " + describe(budget)
                + "（两段都必须 <= 上限，且两段之和 <= 上限）");

        BlockHitResult clip = clipExit(level, fixture.player(), hit);
        check(helper, clip.getType() == HitResult.Type.BLOCK && clip.getBlockPos().equals(layout.target()),
                "前提：出口射线没有命中目标格 " + layout.target() + "，实际 " + clip.getType()
                        + " @ " + clip.getBlockPos());
        check(helper, clip.getDirection() == expectedFace,
                "前提：出口射线的命中面应为 " + expectedFace + "，实际 " + clip.getDirection()
                        + "——targetsPos() 会因朝向不符而拒绝");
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
     * 构造一次隔门右键 payload。
     *
     * <p>{@code pos} 取「射线命中的那一格」（= 目标格），{@code face} 取命中面；
     * {@code hitX/Y/Z} 是命中点在方块内的相对坐标。服务端只用命中点决定朝向与放置细节，
     * 坐标与面才是判据。
     */
    private static CrossPortalInteractPayload interact(Fixture fixture, Layout layout, Direction face,
                                                       boolean place) {
        return new CrossPortalInteractPayload(fixture.link().id(), true, layout.target(), face,
                HIT_X, HIT_Y, HIT_Z, false, place);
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
     * <p>顺序刻意是「先世界、后表、最后门」：任何一步抛异常，后面的步骤仍然会被执行
     * （层层 {@code finally}），不会因为一次清理失败就把门或假玩家留在这个服务端里。
     */
    private static void cleanupWorldAndServices(GameTestHelper helper, Fixture fixture, Layout layout) {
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

    /** 用例体（非延时路径）的统一出口。 */
    private static void cleanup(GameTestHelper helper, Fixture fixture, Layout layout) {
        cleanupWorldAndServices(helper, fixture, layout);
    }

    /** 把夹具改过的四格一起清回空气：目标格、出口走廊两格、支撑格。 */
    private static void clearBlocks(ServerLevel level, Layout layout) {
        for (BlockPos pos : touched(layout)) {
            level.setBlockAndUpdate(pos, Blocks.AIR.defaultBlockState());
        }
    }

    /** 夹具会写到的四格（目标格、{@code pos.relative(face)} 及其再外一格、支撑格）。 */
    private static BlockPos[] touched(Layout layout) {
        BlockPos corridor = layout.target().relative(HIT_FACE);
        return new BlockPos[] {layout.target(), corridor, corridor.relative(HIT_FACE), layout.support()};
    }

    /** 清掉某一格附近的掉落物（本类不破坏方块，但约束要求清；顺便挡住任何意外的掉落）。 */
    private static void clearDrops(ServerLevel level, BlockPos center) {
        AABB box = new AABB(center).inflate(2.0);
        for (ItemEntity item : level.getEntitiesOfClass(ItemEntity.class, box)) {
            item.discard();
        }
    }

    // ------------------------------------------------------------------
    // 快照与读数
    // ------------------------------------------------------------------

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

    private static boolean near(double actual, double expected, double tolerance) {
        return Math.abs(actual - expected) <= tolerance;
    }

    private static Vector3d toVector(Vec3 vec) {
        return new Vector3d(vec.x, vec.y, vec.z);
    }

    private static Vec3 toVec(Vector3d vec) {
        return new Vec3(vec.x, vec.y, vec.z);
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
     * <p>{@code GameTest} 的延时序列一旦某一步抛异常就不再继续，挂在最后一步的清场回调也就
     * 永远不执行；断言失败又会从 {@code runAfterDelay} 回调冒到 server tick <b>直接崩服</b>。
     * 所以每个回调都必须自带「失败也收干净」的出口。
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

    /**
     * 只记录出站包的连接：服务端会往这个「客户端」发位置包/方块更新包/挥手动画，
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
