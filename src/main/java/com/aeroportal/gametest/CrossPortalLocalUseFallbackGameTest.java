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
import net.minecraft.world.InteractionResultHolder;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.projectile.Arrow;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ClipContext;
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
 * 「手持食物 / 弓右键不该被吞、也不该在服务端被多执行一遍」的服务端钉子。
 *
 * <h2>被验证的缺陷形状</h2>
 * <p>隔门右键对「只作用于玩家自己」的物品（吃、喝、拉弓、举盾、望远镜、装填弩……）是
 * <b>整条远端链路都不该参与</b>的：客户端 {@code CrossPortalInteraction#startLocalUse}
 * 直接把这次右键交还给原版 {@code gameMode.useItem}，一个 {@code CrossPortalInteractPayload} 都不发。
 * 服务端这条路上因此有两条必须同时成立的结论：
 * <ol>
 *   <li><b>正向</b>：服务端收到原版的 {@code ServerboundUseItemPacket} 之后，那条
 *       {@code stack.use(level, player, hand)} 真的能把玩家推进「使用态」——否则实机上就是
 *       「拿着食物右键门里毫无反应」，而不是「吃了但没吃成」；</li>
 *   <li><b>反向</b>：万一还是有一个 {@code place=false} 的交互包到了服务端（旧客户端、被节流
 *       放行的包、或将来有人把 {@code localUseEligible} 改坏），服务端的四步
 *       （{@code onItemUseFirst} / {@code useItemOn} / {@code useWithoutItem} / {@code useOn}）
 *       必须对它<b>全部 PASS</b>，不消耗物品、不改方块、不进使用态。这条是防止「将来在服务端
 *       补一次 use」造成双倍消耗的护栏——客户端已经跑过一遍预测，服务端再跑一遍就是两次。</li>
 * </ol>
 *
 * <h2>为什么第 2、3 条用例先自证前提</h2>
 * <p>{@code CrossPortalInteractionService#handle} 对校验失败<b>静默 return</b>（玩家每 tick 都可能
 * 触发，刷日志会掩盖真问题）。只断言「目标格没变」是无法与「{@code resolve()} 在第一步就把包拒了」
 * 区分的——那样的用例在任何实现下都是绿的。所以两条反向用例都先用与服务端<b>完全同一份数学</b>
 * 自证：穿门射线命中、两段距离在预算内、出口侧原版 {@code clip} 正好命中目标格且命中面是 SOUTH。
 * 前提成立 + {@code place=false}（不经过放置幂等闸）+ 结果为零 ⇒ 四步确实跑了且全部 PASS。
 * 第 2 条还额外带一组<b>对照</b>：同一几何、同一 payload 形状换成方块物品并允许放置必须真的落下
 * 方块，证明夹具与执行链路都是活的。
 *
 * <h2>夹具几何</h2>
 * <p>与 {@code CrossPortalInteractionGameTest} / {@code CrossPortalPlaceIdempotencyGameTest}
 * <b>完全同构</b>（那是已被绿色门禁证明能让 {@code resolve()} 六道校验全通过的几何，换一套只会
 * 引入新的静默丢包来源）。门对沿 Y 拉开 10 格（Y 不参与区块键，竖直通道既已加载又无遮挡）：
 * <pre>
 *   A: origin=base=(bx,by,bz)  axisW=+X axisH=+Y  W=2 H=3  normal=+Z
 *   玩家: 脚 (bx+1.5, by, bz+2)，yaw=180（视线 -Z），眼 (bx+1.5, by+1.62, bz+2)
 *   B: origin=(bx+2, by+10, bz+2)  axisW=-X  normal=-Z
 *   出口点 = (bx+2.5, by+11.62, bz+2)，出口方向仍为 -Z
 *   目标格 = base+(1,11,0) = (bx+1, by+11, bz)，出口段距离 ≈ 1.505，两段合计 ≈ 3.505 ≤ 4.5
 * </pre>
 *
 * <h2>为什么每条用例用不同的 batch</h2>
 * <p>{@code CrossPortalDiggingService.SESSIONS}、{@code CrossPortalContainerSession} 与全局门表
 * 都是<b>进程级静态状态</b>，而同一 batch 的 GameTest 是<b>并行 tick</b> 的。共用 batch 会让
 * 「有没有箭」「使用态是什么」这类读数被邻居的 tick 改写。三条用例分别是
 * {@code localuse1} / {@code localuse2} / {@code localuse3}，串行执行。
 *
 * <h2>本类<b>没有</b>覆盖的部分（不要当成已覆盖）</h2>
 * <p>客户端分流本身（{@code CrossPortalUsePolicy#startsLocalUse} 的判据、{@code localUseEligible}
 * 的两道防御、{@code startLocalUse} 是否绕过节流、{@code MinecraftUseItemMixin} 是否真的取消了
 * 原版 {@code startUseItem}）<b>无法</b>被 GameTest 覆盖：{@code GameTestServer} 是专用服务端，
 * 没有 {@code LocalPlayer}、没有 {@code Minecraft} 实例、{@code mc.gameMode} 也不存在，
 * 客户端 tick 从不发生。本类只钉服务端那一半。客户端判据是纯函数
 * （{@code CrossPortalUsePolicy} 的四个 static 方法），应由 {@code src/test} 的纯 JUnit 覆盖；
 * 「分流后这一次右键到底发没发包」则只能靠实机（真实客户端 + 日志 {@code cross-portal local-use}）。
 *
 * <h2>模板</h2>
 * <p>{@code @GameTest(template = "portal_platform")} 由 NeoForge 按类名小写加前缀，解析成
 * {@code aeroportal:crossportallocalusefallbackgametest.portal_platform}，资源目录里必须有同名 nbt
 * （已复制）。少了它会直接 {@code IllegalStateException: Missing test structure} 让整个
 * GameTestServer 崩掉。
 *
 * <p><b>清场纪律：</b>每个用例的 {@code finally} 都做三件事——
 * {@code CrossPortalDiggingService.reset()}、{@code CrossPortalContainerSession.reset()}、
 * {@code links.removePair(pairId)}。三者都是进程内静态状态/全局门表，漏一个就会污染后续用例。
 * {@code CrossPortalInteractionService.RECENT}（放置去重表）没有测试钩子，靠「每条用例新建一个
 * 随机 UUID 的玩家」天然隔离。
 */
@GameTestHolder("aeroportal")
public class CrossPortalLocalUseFallbackGameTest {

    /** A 侧宽度轴（+X）。 */
    private static final Vector3d AXIS_W = new Vector3d(1, 0, 0);

    /** 两侧共用的高度轴（+Y）。 */
    private static final Vector3d AXIS_H = new Vector3d(0, 1, 0);

    /** B 侧宽度轴（-X）：法向才是 {@code axisW x axisH = -Z}，两扇门正面相对。 */
    private static final Vector3d AXIS_W_FLIPPED = new Vector3d(-1, 0, 0);

    private static final double WIDTH = 2.0;
    private static final double HEIGHT = 3.0;

    /** 门对间距（格），沿 Y。理由见类注释。 */
    private static final int PAIR_GAP = 10;

    /** 玩家脚位到 A 门面的水平距离（格）：给出口段留出预算。 */
    private static final double PLAYER_STANDOFF = 2.0;

    /** 目标格相对 {@link #layout} 锚点的偏移（出口段 ≈ 1.505 格）。 */
    private static final int TARGET_DX = 1;
    private static final int TARGET_DY = PAIR_GAP + 1;
    private static final int TARGET_DZ = 0;

    /** 出口射线的命中面：玩家在 +Z 侧朝 -Z 看，射线打到目标格的 SOUTH 面。 */
    private static final Direction HIT_FACE = Direction.SOUTH;

    /** 几何量的比较容差（格）。 */
    private static final double EPS = 1.0e-6;

    // ------------------------------------------------------------------
    // 用例
    // ------------------------------------------------------------------

    /**
     * 服务端 {@code stack.use(...)} 必须真的把玩家推进使用态。
     *
     * <p>被测的那一行就是 {@code ServerPlayerGameMode#useItem} 里
     * {@code InteractionResultHolder<ItemStack> holder = stack.use(level, player, hand);}
     * ——也就是 {@code ServerboundUseItemPacket} 在服务端的落点。这里直接调它，而不是调
     * {@code player.gameMode.useItem(...)}：后者还套着 {@code onItemRightClick} 事件、
     * 冷却判定与「结果相等就早返回」三段与本用例无关的逻辑，一旦早返回，失败信息会指向
     * 那条无关的分支。
     *
     * <p><b>为什么要先喂饱 {@code foodLevel}</b>：原版 {@code Item#use} 的食物分支是
     * {@code if (player.canEat(food.canAlwaysEat())) startUsingItem(...) else return FAIL;}，
     * 而 {@code Player#canEat} 的判据是 {@code FoodData#needsFood()}（{@code foodLevel < 20}）。
     * 新建 {@code ServerPlayer} 的 {@code foodLevel} 恒为 20 —— 不喂这一行，苹果会走 FAIL 分支、
     * 压根不进使用态，用例就变成「测不到东西但永远是绿」。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "localuse1")
    public static void foodUseStartsUsingItemOnServer(GameTestHelper helper) {
        Fixture fixture = null;
        try {
            Layout layout = layout(helper);
            fixture = fixture(helper, layout, Blocks.STONE);
            ServerLevel level = helper.getLevel();
            ServerPlayer player = fixture.player();

            player.getFoodData().setFoodLevel(10);
            check(helper, player.canEat(false),
                    "前提：foodLevel=10 时 canEat(false) 必须为真，实际为假（gameMode="
                            + player.gameMode.getGameModeForPlayer() + " invulnerable="
                            + player.getAbilities().invulnerable
                            + " foodLevel=" + player.getFoodData().getFoodLevel() + "）——"
                            + "原版 Item#use 会走 FAIL 分支，本条用例测不到使用态");

            player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.APPLE, 3));
            check(helper, !player.isUsingItem(),
                    "前提：进入用例前玩家不该已经处在使用态（isUsingItem()=true）");
            int countBefore = player.getMainHandItem().getCount();

            // ServerPlayerGameMode#useItem 第 313 行：服务端对 ServerboundUseItemPacket 的唯一落点。
            InteractionResultHolder<ItemStack> result =
                    player.getMainHandItem().use(level, player, InteractionHand.MAIN_HAND);

            check(helper, result.getResult().consumesAction(),
                    "服务端 stack.use 对食物应返回消费型结果（CONSUME），实际 " + result.getResult()
                            + "——FAIL/PASS 都说明这条服务端路径没能进入使用态（食物数据组件丢了？"
                            + "canEat 判否？）");
            check(helper, player.isUsingItem(),
                    "服务端 stack.use 之后没有进入使用态：isUsingItem()=false，result="
                            + result.getResult() + "。实机表现就是「拿着食物隔着门右键毫无反应」"
                            + "——客户端把这次右键交还给了原版 gameMode.useItem，服务端必须能接住");
            check(helper, player.getUseItemRemainingTicks() > 0,
                    "进入使用态后剩余使用时长必须 > 0，实际 " + player.getUseItemRemainingTicks()
                            + "（0 意味着 startUsingItem 被事件取消或时长没算出来，"
                            + "下一 tick 就会被 updateUsingItem 直接结束）");
            check(helper, player.getUseItem().is(Items.APPLE),
                    "使用态里的物品应是手里的苹果，实际 " + player.getUseItem()
                            + "（使用态挂到了别的格子上：手持格与 startUsingItem 读的格不一致）");
            check(helper, player.getMainHandItem().getCount() == countBefore,
                    "进入使用态不等于已经吃掉：手里应从 " + countBefore + " 个变成 "
                            + player.getMainHandItem().getCount() + " 个，实际没变才对"
                            + "（真正扣除发生在 finishUsingItem）");
            helper.succeed();
        } finally {
            resetServices();
            if (fixture != null) {
                fixture.close();
            }
        }
    }

    /**
     * 反向钉子：{@code place=false} 的交互包遇到食物必须「四步全 PASS、什么都不做」。
     *
     * <p>断言三条：目标格不变、手里数量不变、{@code isUsingItem()} 仍为 false。
     * 三条合起来钉死「服务端不该为纯 use 物品做任何事」——包括<b>不要</b>顺手补一次
     * {@code Item#use}（那会让一次右键被吃两口：客户端已经预测跑过一遍）。
     *
     * <p>末尾带一组对照：同一几何、同一 payload 形状，换成方块物品 + {@code place=true}
     * 必须真的把方块落到目标格。没有它，「什么都没做」也可能只是夹具或 payload 坏了。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "localuse2")
    public static void serverInteractDoesNotConsumeFood(GameTestHelper helper) {
        Fixture fixture = null;
        try {
            Layout layout = layout(helper);
            fixture = fixture(helper, layout, Blocks.STONE);
            ServerLevel level = helper.getLevel();
            ServerPlayer player = fixture.player();

            // 前提自证：这一发 payload 在服务端眼里是合法的（射线穿门、预算成立、出口射线命中目标格 SOUTH 面）。
            premise(helper, fixture, layout, Blocks.STONE);

            player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.APPLE, 5));
            BlockState beforeState = level.getBlockState(layout.target());
            int countBefore = player.getMainHandItem().getCount();

            CrossPortalInteractionService.handle(player, interact(fixture, layout, HIT_FACE, false));

            check(helper, level.getBlockState(layout.target()).equals(beforeState),
                    "服务端为纯 use 物品（苹果）改动了目标格：" + describe(level, layout.target())
                            + "（期望仍是 " + beforeState + "）；" + diagnose(helper, fixture, layout));
            check(helper, player.getMainHandItem().getCount() == countBefore,
                    "服务端为纯 use 物品消耗了食物：交互前 " + countBefore + " 个，现在 "
                            + player.getMainHandItem().getCount()
                            + " 个。place=false 的交互包里不该有任何一条路径去调 Item#use"
                            + "（客户端已经预测跑过一遍，服务端再跑就是双倍消耗）");
            check(helper, !player.isUsingItem(),
                    "服务端为纯 use 物品置了使用态：isUsingItem()=true。"
                            + "使用态只该由原版 gameMode.useItem 那条路置，不该由跨门交互包置");

            // 对照：同一几何、同一姿态、同一 payload 形状，换成方块物品并允许放置 → 必须真的改世界。
            // 目标格临时换成可替换的矮草：BlockItem#place 只有在 replaceClicked 为真时才落在被点格上。
            level.setBlockAndUpdate(layout.target(), Blocks.SHORT_GRASS.defaultBlockState());
            player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.STONE, 2));
            CrossPortalInteractionService.handle(player, interact(fixture, layout, HIT_FACE, true));
            check(helper, level.getBlockState(layout.target()).is(Blocks.STONE),
                    "对照失败：同一份几何/姿态/payload 换成方块物品也没能放置，目标格 "
                            + describe(level, layout.target()) + "（期望 minecraft:stone）；"
                            + diagnose(helper, fixture, layout)
                            + "。这说明本用例前半段的「没变化」不能归因于四步全 PASS");
            helper.succeed();
        } finally {
            resetServices();
            if (fixture != null) {
                fixture.close();
            }
        }
    }

    /**
     * 反向钉子：{@code place=false} 的交互包遇到弓必须既不射箭、也不进使用态。
     *
     * <p>弓在 1.21.1 是「纯 use 物品」：{@code useOn} 恒 PASS，真正的逻辑在
     * {@code use}（拉弓）与 {@code releaseUsing}（射箭）里。所以服务端这条路上唯一可能的
     * 误执行就是「有人把第 4 步换成了 {@code Item#use} 或补了 {@code releaseUsing}」——
     * 症状是隔着门右键门内方块，凭空朝门内射出一支箭（还可能落在别的维度/未加载区块里）。
     * 本用例用「观察盒内没有 {@code minecraft:arrow} 实体」把它钉死。
     *
     * <p>观察盒取结构自身的包围盒（{@link GameTestHelper#getBounds()}）：玩家、门、目标格
     * 全在里面，而 GameTest 的结构是<b>互不重叠</b>的，所以这个盒子只装本用例的东西——
     * 并行 batch 的邻居不会造成假红。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "localuse3")
    public static void bowDoesNotShootWithoutUseItem(GameTestHelper helper) {
        Fixture fixture = null;
        try {
            Layout layout = layout(helper);
            fixture = fixture(helper, layout, Blocks.STONE);
            ServerLevel level = helper.getLevel();
            ServerPlayer player = fixture.player();

            premise(helper, fixture, layout, Blocks.STONE);

            AABB watch = helper.getBounds();
            List<Arrow> arrowsBefore = level.getEntities(EntityType.ARROW, watch, arrow -> true);
            check(helper, arrowsBefore.isEmpty(),
                    "前提：观察盒里本来就有 " + arrowsBefore.size() + " 支箭，"
                            + "「没有箭」这条断言失去判别力（" + arrowsBefore + "）");

            player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.BOW));
            check(helper, !player.isUsingItem(), "前提：进入用例前玩家不该已经处在使用态");
            int damageBefore = player.getMainHandItem().getDamageValue();

            CrossPortalInteractionService.handle(player, interact(fixture, layout, HIT_FACE, false));

            List<Arrow> arrowsAfter = level.getEntities(EntityType.ARROW, watch, arrow -> true);
            check(helper, arrowsAfter.isEmpty(),
                    "服务端为弓执行了 use/releaseUsing 并射出了 " + arrowsAfter.size() + " 支箭（"
                            + arrowsAfter + "）。place=false 的交互包只该跑 onItemUseFirst / useItemOn / "
                            + "useWithoutItem / useOn 四步，弓在这四步上全是 PASS；"
                            + "出现箭说明有人在服务端补了 Item#use 或 releaseUsing；"
                            + diagnose(helper, fixture, layout));
            check(helper, !player.isUsingItem(),
                    "服务端为弓置了使用态：isUsingItem()=true。拉弓只能由原版 gameMode.useItem 触发"
                            + "（客户端已经把这次右键交还给它），跨门交互包不该替玩家拉弓");
            check(helper, player.getMainHandItem().getDamageValue() == damageBefore,
                    "弓的耐久被扣了：交互前 " + damageBefore + "，现在 "
                            + player.getMainHandItem().getDamageValue()
                            + "（只有真正的一次射箭才会 hurtAndBreak）");
            check(helper, player.getMainHandItem().is(Items.BOW),
                    "手里的弓被换掉了，实际 " + player.getMainHandItem());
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
     * 搭夹具：布置目标格与支撑格、挂一对门、造一个真实 {@code ServerPlayer}。
     *
     * <p>手里<b>不</b>预设物品：三条用例各自 {@code setItemInHand}，避免「夹具塞了什么」与
     * 「用例要测什么」混在一起。
     *
     * <p>失败时自己先把已经建好的东西收干净再抛：这个工厂在用例的 {@code try} 之外被调用，
     * 调用方拿不到半成品夹具。
     */
    private static Fixture fixture(GameTestHelper helper, Layout layout, Block targetBlock) {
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

        GameProfile profile = new GameProfile(UUID.randomUUID(), "APLocalUse");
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
                    "前提：本测试要求原版生存语义（非创造、非旁观、非 noPhysics），实际 gameMode="
                            + player.gameMode.getGameModeForPlayer() + " spectator=" + player.isSpectator()
                            + " noPhysics=" + player.noPhysics);
            connection.packets.clear();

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
     * 带消息的断言，失败一律抛 {@link GameTestAssertException}（{@code RuntimeException}）。
     *
     * <p><b>绝不能换成 {@code AssertionError} 或 JUnit 的 {@code assert}</b>：{@code Error} 会逃出
     * server tick，把整个 GameTestServer 杀掉，表现为「一个用例红了、后面全没跑」，
     * 而 {@link GameTestAssertException} 会被框架当成"这条用例失败"记下来继续跑。
     * {@link GameTestHelper#fail(String)} 正是抛它，所以这里直接委托。
     */
    private static void check(GameTestHelper helper, boolean condition, String message) {
        if (!condition) {
            helper.fail(message);
        }
    }

    /**
     * 前提自证：这一发 payload 在服务端眼里必须是<b>合法</b>的。
     *
     * <p>四件事全部用与服务端同一份数学算出来（{@link CrossPortalRay} / {@link CrossPortalReach} /
     * 同一条 {@code level.clip}），所以它证明的是「夹具让服务端可能接受」，而不是「服务端接受了」——
     * 后者由各用例自己的断言负责。少了这一步，{@code handle} 的静默 {@code return null}
     * 会让「什么都没发生」的断言在任何实现下都成立。
     *
     * <p>出口点必须满足刚体映射的三个不变式（用"眼睛坐标"表述，不写死格数）：
     * x 不变（A 与 B 的矩形横向重合，且 {@code (W-u)} 与 -X 轴恰好抵消）、
     * y 抬 {@link #PAIR_GAP}（v 不变）、z 落在 B 门面上。
     */
    private static void premise(GameTestHelper helper, Fixture fixture, Layout layout, Block expectedTarget) {
        ServerLevel level = helper.getLevel();
        check(helper, level.getBlockState(layout.target()).is(expectedTarget),
                "前提：目标格 " + layout.target() + " 应为 " + expectedTarget
                        + "，实际 " + describe(level, layout.target()));

        double reach = reach(fixture);
        Vector3d eye = toVector(fixture.player().getEyePosition());
        Vector3d look = toVector(fixture.player().getLookAngle());
        Optional<CrossPortalRay.Hit> maybe = CrossPortalRay.find(fixture.link(), true,
                fixture.source(), fixture.destination(), eye, look, reach);
        check(helper, maybe.isPresent(),
                "前提：视线没有穿过 A 门洞（eye=" + describe(eye) + " look=" + describe(look)
                        + " reach=" + reach + "）");
        CrossPortalRay.Hit hit = maybe.get();

        check(helper, near(hit.exitPoint().x, eye.x)
                        && near(hit.exitPoint().y, eye.y + PAIR_GAP)
                        && near(hit.exitPoint().z, layout.bOrigin().z),
                "前提：出口点应为 (" + eye.x + ", " + (eye.y + PAIR_GAP) + ", " + layout.bOrigin().z
                        + ")，实际 " + describe(hit.exitPoint()) + "（映射或门对朝向变了？）");

        CrossPortalReach.Budget budget = CrossPortalReach.evaluate(eye, hit.entryPoint(), hit.exitPoint(),
                toVector(Vec3.atCenterOf(layout.target())), reach);
        check(helper, budget.ok(),
                "前提：触及预算不成立 " + describe(budget) + "（两段都必须 <= 上限，且两段之和 <= 上限）");

        BlockHitResult clip = clipExit(level, fixture.player(), hit);
        check(helper, clip.getType() == HitResult.Type.BLOCK && clip.getBlockPos().equals(layout.target()),
                "前提：出口射线没有命中目标格 " + layout.target() + "，实际 " + clip.getType()
                        + " @ " + clip.getBlockPos());
        check(helper, clip.getDirection() == HIT_FACE,
                "前提：出口射线的命中面应为 " + HIT_FACE + "，实际 " + clip.getDirection()
                        + "——targetsPos() 会因朝向不符而拒绝整条交互");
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
     * <p>{@code pos} 取"射线命中的那一格"（= 目标格），{@code face} 取命中面；
     * {@code hitX/Y/Z} 是命中点在方块内的相对坐标（出口点高度 11.62 ⇒ 方块内 y=0.62）。
     * 服务端只用命中点决定朝向，坐标与面才是判据。
     */
    private static CrossPortalInteractPayload interact(Fixture fixture, Layout layout, Direction face,
                                                       boolean place) {
        return new CrossPortalInteractPayload(fixture.link().id(), true, layout.target(), face,
                0.5F, 0.62F, 0.875F, false, place);
    }

    /** 清掉两张按玩家存的静态表：任何一张留着都会污染后续用例（门表由 close 负责）。 */
    private static void resetServices() {
        CrossPortalDiggingService.reset();
        CrossPortalContainerSession.reset();
    }

    /**
     * 失败诊断串。
     *
     * <p>没有它时「什么都没发生」与「压根没进到服务端校验」在日志里长得一样。这里把服务端校验的
     * 每一环都打出来：门还在不在、视线有没有穿过门洞、两段距离与预算、出口射线的命中格与命中面、
     * 玩家姿态与交互距离、手里是什么。
     */
    private static String diagnose(GameTestHelper helper, Fixture fixture, Layout layout) {
        StringBuilder message = new StringBuilder();
        ServerLevel level = helper.getLevel();
        ServerPlayer player = fixture.player();
        message.append("link=").append(fixture.link().id())
                .append(" alive=").append(AeroPortals.links().get(fixture.link().id()).isPresent())
                .append("；target=").append(layout.target())
                .append(" state=").append(level.getBlockState(layout.target()))
                .append("；support=").append(level.getBlockState(layout.support()))
                .append("；held=").append(player.getMainHandItem())
                .append("；using=").append(player.isUsingItem())
                .append(" remaining=").append(player.getUseItemRemainingTicks())
                .append("；eye=").append(describe(toVector(player.getEyePosition())))
                .append(" look=").append(describe(toVector(player.getLookAngle())))
                .append(" reach=").append(reach(fixture))
                .append(" gameMode=").append(player.gameMode.getGameModeForPlayer());

        Vector3d eye = toVector(player.getEyePosition());
        Optional<CrossPortalRay.Hit> maybe = CrossPortalRay.find(fixture.link(), true,
                fixture.source(), fixture.destination(), eye, toVector(player.getLookAngle()),
                Math.max(64.0, reach(fixture)));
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
            BlockHitResult clip = clipExit(level, player, hit);
            message.append("；出口射线=").append(clip.getType()).append(" @ ").append(clip.getBlockPos())
                    .append(" face=").append(clip.getDirection());
        }
        return message.toString();
    }

    private static String describe(CrossPortalReach.Budget budget) {
        return "(entry=" + budget.entryDistance() + ", exit=" + budget.exitDistance()
                + ", limit=" + budget.limit() + ", ok=" + budget.ok() + ")";
    }

    private static String describe(ServerLevel level, BlockPos pos) {
        return pos.toShortString() + " = " + level.getBlockState(pos);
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
