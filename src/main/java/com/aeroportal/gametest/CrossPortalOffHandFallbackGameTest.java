package com.aeroportal.gametest;

import com.aeroportal.AeroPortals;
import com.aeroportal.net.CrossPortalInteractPayload;
import com.aeroportal.portal.CrossPortalRay;
import com.aeroportal.portal.CrossPortalReach;
import com.aeroportal.portal.CrossPortalUsePolicy;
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
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.network.registration.NetworkRegistry;
import org.joml.Vector3d;

/**
 * 主手 / 副手的<b>回退</b>：{@code CrossPortalInteractionService#execute} 里那圈
 * 「主手 PASS 才换副手」的双手段循环。
 *
 * <h2>被测的那段实现</h2>
 * <p>一次隔门右键只带<b>一只</b>手（payload 的 {@code offhand} 由客户端
 * {@code CrossPortalUsePolicy#firstHand} 决定），服务端执行完这只手之后：
 * <pre>
 *   InteractionResult result = interact(target, player, hand, stack, ...);
 *   if (CrossPortalUsePolicy.shouldTryOffHand(result,
 *           !player.getItemInHand(InteractionHand.OFF_HAND).isEmpty())) {
 *       InteractionResult offResult = interact(target, player, OFF_HAND, offStack, ...);
 *       if (offResult.consumesAction()) { result = offResult; hand = OFF_HAND; }
 *   }
 * </pre>
 * <p>{@code shouldTryOffHand} 的判据是 {@code offHasItem && mainResult == PASS}——
 * 与原版 {@code Minecraft#startUseItem} 的 {@code for (InteractionHand : values())} 逐字同义：
 * {@code PASS} 是"我没意见"（不 return，继续试另一只手），{@code FAIL} 是"世界拒绝"（终止），
 * {@code SUCCESS/CONSUME} 是"做完了"（终止）。少了这一圈，
 * 「主手拿剑/方块、副手拿打火石」这类组合隔门时就<b>完全没有反应</b>。
 *
 * <h2>四条用例分别在钉什么</h2>
 * <ol>
 *   <li>{@link #mainHandSwordOffHandFlintStillIgnites}：主手剑返回 PASS → 必须换副手点火。
 *       这条是核心回归：只试主手就放弃的实现在这里必红。并且先跑一遍「副手空着」的<b>对照</b>，
 *       证明火只可能来自副手；</li>
 *   <li>{@link #mainHandEmptyOffHandFlintIgnites}：主手空 + 副手非空，客户端
 *       {@code firstHand} 会直接判给副手（{@code payload.offhand=true}），服务端必须用副手那件物品；</li>
 *   <li>{@link #mainHandSuccessSkipsOffHand}：主手斧去皮成功（SUCCESS）→ <b>不许</b>再换手；</li>
 *   <li>{@link #offHandNotTriedWhenMainConsumes}：主手骨粉把作物催熟（SUCCESS）→ 同样不许换手。</li>
 * </ol>
 * <p>后两条的负断言必须<b>可观测</b>：副手是打火石，一旦被错误地试过就会在落火格留下火。
 * 所以两条都先在落火格下方铺一块实心方块，让"错误地换手"真的能点着火——否则
 * "没有火"可能只是因为那一格本来就点不着（空断言）。
 *
 * <h2>为什么每条用例独占一个 batch</h2>
 * <p>{@code CrossPortalDiggingService} / {@code CrossPortalContainerSession} 是进程级静态表，
 * 门表 {@code AeroPortals.links()} 也是全局的；同一 batch 内的 GameTest 并行 tick，
 * 共用 batch 会让这些表互相污染，历史上就是这么稳定翻车的。四条用例各占一个 batch
 * （{@code offhand1}..{@code offhand4}），串行执行。
 *
 * <h2>为什么断言抛 {@link GameTestAssertException} 而不是 {@code AssertionError}</h2>
 * <p>{@code GameTestInfo#tickInternal} / {@code #startTest} 只 {@code catch (Exception)}；
 * {@code AssertionError} 是 {@code Error}，会穿出整个 server tick <b>直接杀掉 GameTestServer</b>，
 * 把其余用例的结果一并带走。{@link GameTestAssertException} 是 {@link RuntimeException}，
 * 只会被记成"这一条用例失败"。断言条件本身没有任何放宽。
 *
 * <h2>两套夹具几何，以及"火落在哪一格"</h2>
 * <p>两套都用同一条 5x5 平台上的门对：A 原点 = 锚点 {@code base}、宽度轴 +X、法向 +Z；
 * B 原点 = {@code base + (2, 10, 2)}、宽度轴 -X（法向 -Z）。玩家站在 A 门面正前方 2 格、
 * 视线穿门。这个布局与 {@code CrossPortalInteractionGameTest} 完全一致（沿 Y 拉开 10 格是为了
 * 让两扇门与目标格都留在结构自己那一列区块里，理由见那个类的注释）。
 * <ul>
 *   <li><b>俯视布局</b>（用例 1、2）：{@code setXRot(25)}，眼睛 {@code base.y+1.62}，
 *       进入点 y = {@code 1.62 - 2·tan25° = 0.687}（仍在门洞 3 格高内），
 *       出口点 = {@code (base.x+1.5, base.y+10.687, base.z+2)}，出口方向
 *       {@code (0, -sin25°, -cos25°)}。目标块放在 {@code base+(1, 9, 0)}：
 *       射线在 {@code z = base.z+1} 处高 10.221（还在目标块顶面之上 0.221 格），
 *       继续下降到 {@code y = 10} 时 {@code z = base.z+0.526}——正落在目标块的<b>顶面</b>中部。
 *       于是 {@code FlintAndSteelItem} 的 {@code pos.relative(getClickedFace())} 把火放到
 *       {@code target.above()}，即<b>目标格正上方</b>（其下方就是下界岩，火能存活）。</li>
 *   <li><b>平视布局</b>（用例 3、4）：{@code setXRot(0)}，出口点
 *       {@code (base.x+1.5, base.y+11.62, base.z+2)}，出口方向水平 -Z，
 *       目标块放在 {@code base+(1, 11, 0)}，命中面是 +Z（SOUTH）。
 *       打火石这时会把火放到 {@code target.relative(SOUTH)}，所以落火格是那一格，
 *       并在它下方铺实心方块让火能存活。</li>
 * </ul>
 * <p><b>注意：</b>平视布局里"落火格"必然在命中面的外侧而不是上方——
 * {@code FlintAndSteelItem} 用的是 {@code relative(getClickedFace())}，水平射线只可能打中水平面。
 * 想看"火在上方"就走俯视布局（用例 1、2）。
 *
 * <h2>模板</h2>
 * <p>{@code @GameTest(template = "portal_platform")} 由 NeoForge 按<b>类名小写</b>加前缀，解析成
 * {@code aeroportal:crossportaloffhandfallbackgametest.portal_platform}，资源目录里必须有同名 nbt
 * （复制自 {@code crossportalinteractiongametest.portal_platform.nbt}）。少了它会直接
 * {@code IllegalStateException: Missing test structure} 崩掉整个 GameTestServer。
 */
@GameTestHolder("aeroportal")
public class CrossPortalOffHandFallbackGameTest {

    // ------------------------------------------------------------------ 夹具几何

    /** A 侧宽度轴（+X）。 */
    private static final Vector3d AXIS_W = new Vector3d(1, 0, 0);

    /** 两侧共用的高度轴（+Y）。 */
    private static final Vector3d AXIS_H = new Vector3d(0, 1, 0);

    /** B 侧宽度轴（-X）：取 -X 才让 B 的法向成为 {@code axisW × axisH = -Z}，两扇门正面相对。 */
    private static final Vector3d AXIS_W_FLIPPED = new Vector3d(-1, 0, 0);

    private static final double WIDTH = 2.0;
    private static final double HEIGHT = 3.0;

    /** 门对间距（格），沿 Y。理由见 {@code CrossPortalInteractionGameTest} 类注释。 */
    private static final int PAIR_GAP = 10;

    /** 玩家脚位到 A 门面的水平距离（格）：进入距离 2.0，给出口段留下预算。 */
    private static final double PLAYER_STANDOFF = 2.0;

    /** 眼睛在门矩形内的横向位置（局部 u），取两格公共面的中线，避免射线贴边。 */
    private static final double EYE_U = 1.5;

    /** 目标格相对锚点的横向/纵向偏移。 */
    private static final int TARGET_DX = 1;
    private static final int TARGET_DZ = 0;

    /**
     * 俯视布局的俯仰角（度，正 = 向下）。
     *
     * <p>取 25° 的依据是"出口射线必须从目标块顶面上方进入它"：25° 时射线每前进 1 格下降
     * 0.466 格，从出口点 {@code y = base.y+10.687} 走到目标块 +Z 边界（{@code z = base.z+1}）
     * 时还有 {@code 10.221}，比顶面 10 高 0.221 格；再走 0.474 格 z 才落到顶面
     * （{@code z = base.z+0.526}，仍在块内）。两个余量都在 0.2 格以上，不是贴边解。
     */
    private static final float DOWN_PITCH = 25.0F;

    /**
     * 俯视布局的目标行（相对锚点）。
     *
     * <p>出口点 y = {@code base.y+10.687} 在行 10 内；射线下降到 {@code base.y+10} 正好是
     * 行 9 的顶面——所以目标块放在行 9，火落在行 10（= {@code target.above()}）。
     */
    private static final int DOWN_TARGET_DY = 9;

    /**
     * 平视布局的目标行（相对锚点）：脚位在 {@code base.y} 时眼睛 {@code base.y+1.62}，
     * 出口射线 y = {@code base.y+11.62}，落在行 11（{@code [11,12]}）内部 0.62 处。
     */
    private static final int LEVEL_TARGET_DY = PAIR_GAP + 1;

    /** 走廊清场范围（相对锚点的 y 偏移）：覆盖两套布局的目标块、落火格与它们的支撑格。 */
    private static final int CORRIDOR_MIN_DY = 8;
    private static final int CORRIDOR_MAX_DY = 12;

    /** 几何量比较容差（格）。 */
    private static final double EPS = 1.0e-6;

    // ------------------------------------------------------------------ 用例

    /**
     * 核心回归：主手 {@code iron_sword}（没有 {@code useOn}，{@code Item#useOn} 缺省返回 PASS）
     * + 副手 {@code flint_and_steel}，隔门点下界岩，目标格<b>正上方</b>必须变成火。
     *
     * <p><b>为什么修复前必红：</b>只试主手的实现在这里拿到 {@code PASS} 就放弃，
     * 一格火都不会出现。这条用例唯一可能的通过路径就是
     * {@code shouldTryOffHand(PASS, true) == true} 之后真的用副手再跑一遍 {@code interact}。
     *
     * <p><b>为什么先跑一遍"副手空着"的对照：</b>没有它，"出现火"仍然可能被解释成
     * "剑自己点着了"（夹具或原版行为变化）。对照里同一份 payload、同一个目标、只把副手清空，
     * 必须一格火都没有——于是后面那一次的火只能归因到副手，也就是回退分支。
     *
     * <p>断言：① 对照无火；② 塞上副手打火石后 {@code target.above()} 是 {@code minecraft:fire}；
     * ③ 被点的目标格仍是下界岩（火没覆盖它）。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "offhand1")
    public static void mainHandSwordOffHandFlintStillIgnites(GameTestHelper helper) {
        Rig rig = null;
        try {
            Layout layout = downLayout(helper);
            rig = openRig(helper, layout);
            ServerLevel level = rig.level();
            ServerPlayer player = rig.player();
            level.setBlockAndUpdate(layout.target(), Blocks.NETHERRACK.defaultBlockState());
            premise(helper, rig);

            player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.IRON_SWORD));
            // 前提：剑对下界岩"没意见"——这正是该换手的那一侧。判据与被测代码同一份纯函数。
            check(helper, CrossPortalUsePolicy.shouldTryOffHand(InteractionResult.PASS, true),
                    "前提：PASS + 副手非空必须判成「该换手」，否则本用例测不到回退分支");

            // 对照：副手空着，同一份 payload 必须什么都不做（剑自己绝不点火）
            player.setItemInHand(InteractionHand.OFF_HAND, ItemStack.EMPTY);
            CrossPortalInteractionService.handle(player, interact(rig, false));
            check(helper, firesNear(level, layout.target()).isEmpty(),
                    "对照失败：主手剑 + 空副手也点着了火（" + describeFires(level, layout.target())
                            + "）→ 本用例无法把后面的火归因到副手；" + diagnose(rig));

            // 被测：副手塞打火石，服务端必须换手
            player.setItemInHand(InteractionHand.OFF_HAND, new ItemStack(Items.FLINT_AND_STEEL));
            CrossPortalInteractionService.handle(player, interact(rig, false));

            BlockState above = level.getBlockState(layout.fireCell());
            check(helper, above.is(Blocks.FIRE),
                    "主手剑返回 PASS 后没有换副手打火石：目标格 " + layout.target() + " 正上方 "
                            + layout.fireCell() + " 是 " + above + "（期望 minecraft:fire）。"
                            + "说明 execute() 的 shouldTryOffHand 回退没有生效（只试了主手就放弃）；"
                            + diagnose(rig));
            check(helper, level.getBlockState(layout.target()).is(Blocks.NETHERRACK),
                    "被点的目标格不许被覆盖：实际 " + level.getBlockState(layout.target())
                            + "（期望仍是下界岩）；" + diagnose(rig));
        } finally {
            closeRig(rig);
        }
        helper.succeed();
    }

    /**
     * 主手空 + 副手打火石：{@code firstHand(false, true)} 直接判给副手，
     * 客户端于是上报 {@code offhand=true}，服务端必须用<b>副手那件物品</b>去点火。
     *
     * <p>这条钉的是"payload 里的 {@code offhand} 真的被当成手"——把
     * {@code payload.offhand()} 读反（或恒用主手）的实现，在这里会因为主手空而
     * 走成"空手点方块"，一格火都没有。
     *
     * <p>断言：① {@code firstHand} 与 {@code payload.offhand=true} 一致（前提）；
     * ② {@code target.above()} 是火；③ 目标格仍是下界岩。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "offhand2")
    public static void mainHandEmptyOffHandFlintIgnites(GameTestHelper helper) {
        Rig rig = null;
        try {
            Layout layout = downLayout(helper);
            rig = openRig(helper, layout);
            ServerLevel level = rig.level();
            ServerPlayer player = rig.player();
            level.setBlockAndUpdate(layout.target(), Blocks.NETHERRACK.defaultBlockState());
            premise(helper, rig);

            player.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
            player.setItemInHand(InteractionHand.OFF_HAND, new ItemStack(Items.FLINT_AND_STEEL));
            check(helper, player.getMainHandItem().isEmpty() && !player.getOffhandItem().isEmpty(),
                    "前提：主手必须空、副手必须有打火石，实际 main=" + player.getMainHandItem()
                            + " off=" + player.getOffhandItem());
            // 客户端 CrossPortalInteraction#onUseItem 就是用这个纯函数选手的：
            // 主手空 + 副手非空 ⇒ OFF_HAND ⇒ payload.offhand=true。
            InteractionHand chosen = CrossPortalUsePolicy.firstHand(false, true);
            check(helper, chosen == InteractionHand.OFF_HAND,
                    "前提：firstHand(主手空, 副手非空) 应给 OFF_HAND，实际 " + chosen);

            CrossPortalInteractionService.handle(player, interact(rig, true));

            BlockState above = level.getBlockState(layout.fireCell());
            check(helper, above.is(Blocks.FIRE),
                    "主手空 + 副手打火石没有点着：目标格 " + layout.target() + " 正上方 "
                            + layout.fireCell() + " 是 " + above + "（期望 minecraft:fire）。"
                            + "说明 payload.offhand=true 没有被当成「用副手那件物品」；" + diagnose(rig));
            check(helper, level.getBlockState(layout.target()).is(Blocks.NETHERRACK),
                    "被点的目标格不许被覆盖：实际 " + level.getBlockState(layout.target())
                            + "（期望仍是下界岩）；" + diagnose(rig));
        } finally {
            closeRig(rig);
        }
        helper.succeed();
    }

    /**
     * 主手斧去皮成功（SUCCESS）+ 副手打火石：只许去皮，<b>不许</b>再换手点火。
     *
     * <p>{@code shouldTryOffHand} 只放行 {@code PASS}；{@code SUCCESS} 意味着"这只手做完了"，
     * 换手再跑一遍会把一次成功变成两次副作用（原版 {@code startUseItem} 同样在此 return）。
     *
     * <p>负断言的可观测性：落火格 {@code target.relative(SOUTH)} 已被清空并在其下方铺了实心方块，
     * 所以"错误地换手"真的能点着火——不是空断言。
     *
     * <p>断言：① 目标原木变成去皮原木（主手确实做成了事）；
     * ② 目标附近<b>没有火</b>；③ 目标格本身也没有被火覆盖。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "offhand3")
    public static void mainHandSuccessSkipsOffHand(GameTestHelper helper) {
        Rig rig = null;
        try {
            Layout layout = levelLayout(helper);
            rig = openRig(helper, layout);
            ServerLevel level = rig.level();
            ServerPlayer player = rig.player();
            level.setBlockAndUpdate(layout.target(), Blocks.OAK_LOG.defaultBlockState());
            // 落火格的支撑：让"错误地换手"能真的点着火（否则负断言会退化成空断言）。
            level.setBlockAndUpdate(layout.fireCell().below(), Blocks.STONE.defaultBlockState());
            premise(helper, rig);

            player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.IRON_AXE));
            player.setItemInHand(InteractionHand.OFF_HAND, new ItemStack(Items.FLINT_AND_STEEL));
            // 前提：SUCCESS 不许换手。判据与被测代码同一份纯函数，两侧不会漂移。
            check(helper, !CrossPortalUsePolicy.shouldTryOffHand(InteractionResult.SUCCESS, true),
                    "前提：SUCCESS + 副手非空必须判成「不换手」，否则本用例测不到 SUCCESS 的终止语义");

            CrossPortalInteractionService.handle(player, interact(rig, false));

            BlockState after = level.getBlockState(layout.target());
            check(helper, after.is(Blocks.STRIPPED_OAK_LOG),
                    "主手斧没有隔门去皮：目标格 " + layout.target() + " 是 " + after
                            + "（期望 minecraft:stripped_oak_log）——这条断言同时也是"
                            + "「主手真的做成了事」的前提，它不成立时下面的「没有火」没有意义；"
                            + diagnose(rig));
            List<BlockPos> fires = firesNear(level, layout.target());
            check(helper, fires.isEmpty(),
                    "主手斧已经 SUCCESS，服务端却仍然换了副手：目标附近出现了火 " + fires
                            + "（副手是打火石，落火格 " + layout.fireCell() + " 已铺好支撑）→ "
                            + "shouldTryOffHand 的门槛不是「仅 PASS 换手」；" + diagnose(rig));
        } finally {
            closeRig(rig);
        }
        helper.succeed();
    }

    /**
     * 主手骨粉催熟作物成功（SUCCESS）+ 副手打火石：作物推进，且没有火。
     *
     * <p>与上一条同构，但用的是"消耗型"主手物品（{@code BoneMealItem} 返回
     * {@code sidedSuccess} 并且 {@code shrink(1)}），顺带证明回退判据不看
     * {@code CONSUME}/{@code SUCCESS} 的区别、只看"是不是 PASS"。
     *
     * <p>作物取 {@code wheat} 的 {@code age=6}：外形盒 {@code 14/16} 高，出口射线在块内
     * {@code 0.62} 处，能被打中；催熟后 {@code getAge + nextInt(2,5)} 被夹到 {@code maxAge=7}，
     * 所以结果<b>确定</b>是 7（不依赖随机）。
     *
     * <p>断言：① 作物 age 从 6 变成 7；② 目标附近没有火；③ 目标格仍是小麦（火没覆盖它）。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "offhand4")
    public static void offHandNotTriedWhenMainConsumes(GameTestHelper helper) {
        Rig rig = null;
        try {
            Layout layout = levelLayout(helper);
            rig = openRig(helper, layout);
            ServerLevel level = rig.level();
            ServerPlayer player = rig.player();
            // 作物必须站在耕地上（CropBlock#mayPlaceOn 只认 FarmBlock），否则会被 updateShape 抹掉。
            level.setBlockAndUpdate(layout.target().below(), Blocks.FARMLAND.defaultBlockState());
            level.setBlockAndUpdate(layout.target(), Blocks.WHEAT.defaultBlockState().setValue(CropBlock.AGE, 6));
            // 落火格的支撑：让"错误地换手"能真的点着火。
            level.setBlockAndUpdate(layout.fireCell().below(), Blocks.STONE.defaultBlockState());
            BlockState crop = level.getBlockState(layout.target());
            // CropBlock#canSurvive 额外要求 getRawBrightness(pos,0) >= 8，读不到就会自己弹掉；
            // 把读数写进消息里，失败时不必再猜是"耕地不对"还是"光照不够"。
            check(helper, crop.is(Blocks.WHEAT) && crop.getValue(CropBlock.AGE) == 6,
                    "前提：目标格 " + layout.target() + " 应是一株 age=6 的小麦，实际 " + crop
                            + "（支撑格=" + level.getBlockState(layout.target().below())
                            + "，rawBrightness=" + level.getRawBrightness(layout.target(), 0)
                            + "，CropBlock 要求 >= 8）——若这里是空气，说明夹具本身不成立");
            premise(helper, rig);

            player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.BONE_MEAL));
            player.setItemInHand(InteractionHand.OFF_HAND, new ItemStack(Items.FLINT_AND_STEEL));

            CrossPortalInteractionService.handle(player, interact(rig, false));

            BlockState after = level.getBlockState(layout.target());
            check(helper, after.is(Blocks.WHEAT) && after.getValue(CropBlock.AGE) == 7,
                    "主手骨粉没有把作物催熟：目标格 " + layout.target() + " 是 " + after
                            + "（期望 age=7 的小麦）——这条断言同时也是"
                            + "「主手真的做成了事」的前提；" + diagnose(rig));
            List<BlockPos> fires = firesNear(level, layout.target());
            check(helper, fires.isEmpty(),
                    "主手骨粉已经 SUCCESS，服务端却仍然换了副手：目标附近出现了火 " + fires
                            + "（副手是打火石，落火格 " + layout.fireCell() + " 已铺好支撑）→ "
                            + "shouldTryOffHand 的门槛不是「仅 PASS 换手」；" + diagnose(rig));
        } finally {
            closeRig(rig);
        }
        helper.succeed();
    }

    // ------------------------------------------------------------------ 布局

    /**
     * 结构内的一套布局。
     *
     * @param base     锚点 = 平台上表面上方一格（{@code absolutePos(1,2,1)}）
     * @param aOrigin  A 门原点（世界坐标）
     * @param bOrigin  B 门原点（世界坐标）
     * @param target   被点的目标格
     * @param face     出口射线的命中面（也是 payload 上报的面）
     * @param fireCell 打火石会落火的那一格（{@code target.relative(face)}）
     * @param pitch    玩家俯仰角（正 = 向下）
     */
    private record Layout(BlockPos base, Vector3d aOrigin, Vector3d bOrigin, BlockPos target,
                          Direction face, BlockPos fireCell, float pitch) {
    }

    /** 俯视布局：射线打目标块<b>顶面</b>，火落在 {@code target.above()}。 */
    private static Layout downLayout(GameTestHelper helper) {
        BlockPos base = helper.absolutePos(new BlockPos(1, 2, 1));
        BlockPos target = base.offset(TARGET_DX, DOWN_TARGET_DY, TARGET_DZ);
        return new Layout(base, aOrigin(base), bOrigin(base), target, Direction.UP, target.above(),
                DOWN_PITCH);
    }

    /** 平视布局：射线打目标块的 +Z 面（SOUTH），火落在 {@code target.relative(SOUTH)}。 */
    private static Layout levelLayout(GameTestHelper helper) {
        BlockPos base = helper.absolutePos(new BlockPos(1, 2, 1));
        BlockPos target = base.offset(TARGET_DX, LEVEL_TARGET_DY, TARGET_DZ);
        return new Layout(base, aOrigin(base), bOrigin(base), target, Direction.SOUTH,
                target.relative(Direction.SOUTH), 0.0F);
    }

    private static Vector3d aOrigin(BlockPos base) {
        return new Vector3d(base.getX(), base.getY(), base.getZ());
    }

    /**
     * B 的原点 = A 的原点 + {@code (2, PAIR_GAP, 2)}。
     *
     * <p>x 加 2 让 B 的矩形与 A 的矩形横向重合（B 的宽度轴是 -X），z 加 2 把门面挪到结构内的另一侧，
     * y 加 {@link #PAIR_GAP} 是间距。于是映射 {@code (u,v,d) -> (W-u, v, -d)} 在世界上表现为
     * "位置平移 {@code (0, +10, +2)}、方向不变"——两扇门正面相对，每一条位置断言都只有唯一解。
     */
    private static Vector3d bOrigin(BlockPos base) {
        return new Vector3d(base.getX() + 2.0, base.getY() + PAIR_GAP, base.getZ() + 2.0);
    }

    // ------------------------------------------------------------------ 夹具

    /**
     * 一套夹具：真实 {@link ServerPlayer} + 一对同维度门 + 清空的射线走廊。
     *
     * <p>{@link #closeRig} 幂等，任何一步失败都不会留下半成品：门对在玩家建好之后才返回，
     * 工厂内部的 {@code catch} 负责把自己建的东西收干净。
     */
    private record Rig(ServerLevel level, PortalLinkManager links, PortalLinkManager.PortalPair pair,
                       ServerPlayer player, EmbeddedChannel channel, Layout layout) {

        private PortalLink link() {
            return this.pair.forward();
        }
    }

    /**
     * 搭夹具。玩家姿态照 {@code CrossPortalInteractionGameTest#fixture} 逐行搭建：
     * 真实 {@code ServerPlayer} + {@code EmbeddedChannel} +
     * {@code NetworkRegistry.configureMockConnection}（模拟完成协商的模组客户端，否则真实追踪包会在
     * {@code checkPacket()} 处失败）+ 真实 {@code ServerGamePacketListenerImpl} + {@code addNewPlayer}，
     * 然后 {@code listener.tick()} 并清包（丢掉原版那一次隐式位置重置）。
     */
    private static Rig openRig(GameTestHelper helper, Layout layout) {
        ServerLevel level = helper.getLevel();
        MinecraftServer server = level.getServer();
        PortalLinkManager links = AeroPortals.links();
        check(helper, links != null, "portal link manager not initialised");
        // 前提：目标格必须落在已加载区块里。门对沿 Y 拉开、目标格留在结构 5x5 足迹内，
        // 就是为了让这句话恒成立（Y 不参与区块键，结构所在区块由 GameTest 强制加载）。
        check(helper, level.isLoaded(layout.target()),
                "前提：目标格所在区块未加载 " + layout.target() + "（夹具几何跑出结构足迹了）");

        clearCorridor(level, layout.base());

        PortalLinkManager.PortalPair pair = links.createPair(
                PortalEndpoint.world(layout.aOrigin(), AXIS_W, AXIS_H, WIDTH, HEIGHT),
                PortalEndpoint.world(layout.bOrigin(), AXIS_W_FLIPPED, AXIS_H, WIDTH, HEIGHT),
                level.dimension(), level.dimension());

        GameProfile profile = new GameProfile(UUID.randomUUID(), "APOffHandFallback");
        ServerPlayer player = null;
        EmbeddedChannel channel = null;
        try {
            player = new ServerPlayer(server, level, profile, ClientInformation.createDefault());
            RecordingConnection connection = new RecordingConnection();
            channel = new EmbeddedChannel(connection);
            NetworkRegistry.configureMockConnection(connection);
            ServerGamePacketListenerImpl listener = new ServerGamePacketListenerImpl(
                    server, connection, player, CommonListenerCookie.createInitial(profile, false));
            player.setPos(layout.base().getX() + EYE_U, layout.base().getY(),
                    layout.base().getZ() + PLAYER_STANDOFF);
            // yaw=180 ⇒ 水平视线指向 -Z（正对法向 +Z 的 A 门面）；pitch 由布局给出。
            player.setYRot(180.0F);
            player.setXRot(layout.pitch());
            player.setNoGravity(true);
            player.setDeltaMovement(Vec3.ZERO);
            level.addNewPlayer(player);
            listener.tick();
            check(helper, !player.gameMode.isCreative() && !player.isSpectator() && !player.noPhysics,
                    "前提：本测试要求原版生存交互语义，实际 gameMode="
                            + player.gameMode.getGameModeForPlayer() + " spectator=" + player.isSpectator()
                            + " noPhysics=" + player.noPhysics);
            connection.packets.clear();
            return new Rig(level, links, pair, player, channel, layout);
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

    /**
     * 清场：走廊还原成空气、丢掉掉落物、关玩家、解链、丢会话表。
     *
     * <p>顺序不能反：先还原世界再关玩家，否则玩家被移除时可能把手里/背包的东西掉在这一带。
     * 任何一步抛异常也要把门对删掉、把静态表清干净，否则会污染同一 batch 的后续用例。
     */
    private static void closeRig(Rig rig) {
        if (rig == null) {
            return;
        }
        try {
            ServerLevel level = rig.level();
            discardItems(level, rig.layout().target(), 8.0);
            clearCorridor(level, rig.layout().base());
        } finally {
            try {
                rig.player().discard();
                rig.player().getTextFilter().leave();
            } finally {
                try {
                    rig.channel().finishAndReleaseAll();
                } finally {
                    try {
                        rig.links().removePair(rig.pair().pairId());
                    } finally {
                        resetServices();
                    }
                }
            }
        }
    }

    /**
     * 把射线走廊清成空气。
     *
     * <p>范围是 {@code x ∈ [0,2] × y ∈ [8,12] × z ∈ [0,2]}（相对锚点）：两套布局的目标块、
     * 落火格与它们的支撑格都落在这个盒子里，所以"布置"与"清场"共用同一个函数，
     * 不会出现"布置时改了三格、清场时只还原两格"的泄漏。
     */
    private static void clearCorridor(ServerLevel level, BlockPos base) {
        for (int dx = 0; dx <= 2; dx++) {
            for (int dy = CORRIDOR_MIN_DY; dy <= CORRIDOR_MAX_DY; dy++) {
                for (int dz = 0; dz <= 2; dz++) {
                    level.setBlockAndUpdate(base.offset(dx, dy, dz), Blocks.AIR.defaultBlockState());
                }
            }
        }
    }

    /** 丢掉目标格附近的掉落物（作物被弹掉、方块被替换时留下的那些）。 */
    private static void discardItems(ServerLevel level, BlockPos center, double radius) {
        for (ItemEntity drop : level.getEntitiesOfClass(ItemEntity.class, new AABB(center).inflate(radius))) {
            drop.discard();
        }
    }

    /** 清掉两张按玩家存的静态表：任何一张留着都会污染同一 batch 的后续用例（门表由 closeRig 负责）。 */
    private static void resetServices() {
        CrossPortalDiggingService.reset();
        CrossPortalContainerSession.reset();
    }

    // ------------------------------------------------------------------ 交互

    /**
     * 构造一次隔门右键（{@code place=false}）。
     *
     * <p>{@code offhand} 由调用方给：它描述的是"客户端挑了哪只手"，与被测的回退分支是两件事——
     * 用例 1、3、4 传 {@code false}（主手有物品，客户端 {@code firstHand} 就报主手），
     * 用例 2 传 {@code true}（主手空、副手非空，客户端报副手）。
     *
     * <p>命中点按命中面给：顶面命中时 y 相对 1.0，+Z 面命中时 z 相对 1.0。服务端只用它构造
     * {@code BlockHitResult}（真正的判据是坐标与面），但写对能让失败日志更好读。
     */
    private static CrossPortalInteractPayload interact(Rig rig, boolean offhand) {
        Layout layout = rig.layout();
        boolean topFace = layout.face() == Direction.UP;
        return new CrossPortalInteractPayload(rig.link().id(), true, layout.target(), layout.face(),
                0.5F, topFace ? 1.0F : 0.62F, topFace ? 0.5F : 1.0F, offhand, false);
    }

    // ------------------------------------------------------------------ 前提自证 / 断言 / 诊断

    /**
     * 前提自证：这一格确实在射程内、且正是出口射线打中的那一格那一面。
     *
     * <p>全部用与服务端<b>同一份</b>数学（{@link CrossPortalRay} / {@link CrossPortalReach} /
     * 同一条 {@code level.clip}）算出来，所以它证明的是"夹具让服务端可能接受"，
     * 而不是"服务端接受了"——后者由各用例自己的方块断言负责。少了它，一次夹具回归会表现成
     * "方块没变"，而不是一条能直接读出原因的失败。
     *
     * <p>出口点的三条不变式（x 不变、y = {@code bOrigin.y + v}、z 落在 B 门面上）也一并自证：
     * 俯视布局里 y 这条是唯一能证明"俯仰角确实被映射到出口段"的断言。
     */
    private static void premise(GameTestHelper helper, Rig rig) {
        Layout layout = rig.layout();
        ServerLevel level = rig.level();
        ServerPlayer player = rig.player();
        check(helper, !level.getBlockState(layout.target()).isAir(),
                "前提：目标格 " + layout.target() + " 是空气（夹具布置失败或被邻居更新抹掉了）");
        check(helper, level.getBlockState(layout.fireCell()).isAir(),
                "前提：落火格 " + layout.fireCell() + " 必须是空气，实际 "
                        + level.getBlockState(layout.fireCell()));

        double reach = reach(player);
        Vector3d eye = toVector(player.getEyePosition());
        Vector3d look = toVector(player.getLookAngle());
        Optional<CrossPortalRay.Hit> found = CrossPortalRay.find(rig.link(), true, source(rig),
                destination(rig), eye, look, reach);
        check(helper, found.isPresent(),
                "前提：视线没有穿过 A 门洞（eye=" + describe(eye) + " look=" + describe(look)
                        + " reach=" + reach + " pitch=" + layout.pitch() + "）");
        CrossPortalRay.Hit hit = found.get();
        check(helper, near(hit.exitPoint().x, eye.x) && near(hit.exitPoint().z, layout.bOrigin().z),
                "前提：出口点应为 (x=" + eye.x + ", z=" + layout.bOrigin().z + ")，实际 "
                        + describe(hit.exitPoint()) + "（映射或门对朝向变了？）");
        double expectedExitY = layout.bOrigin().y + (hit.entryPoint().y - layout.aOrigin().y);
        check(helper, near(hit.exitPoint().y, expectedExitY),
                "前提：出口点 y 应为 " + expectedExitY + "（= B 原点 + 进入点的局部 v），实际 "
                        + hit.exitPoint().y);

        CrossPortalReach.Budget budget = CrossPortalReach.evaluate(eye, hit.entryPoint(), hit.exitPoint(),
                toVector(Vec3.atCenterOf(layout.target())), reach);
        check(helper, budget.ok(), "前提：触及预算不成立 " + describe(budget)
                + "（两段都必须 <= 上限，且两段之和 <= 上限）");

        BlockHitResult clip = clipExit(level, player, hit);
        check(helper, clip.getType() == HitResult.Type.BLOCK && clip.getBlockPos().equals(layout.target()),
                "前提：出口射线没有命中目标格 " + layout.target() + "，实际 " + clip.getType() + " @ "
                        + clip.getBlockPos() + "（夹具几何坏了，不是产品缺陷）；" + diagnose(rig));
        check(helper, clip.getDirection() == layout.face(),
                "前提：出口射线的命中面应为 " + layout.face() + "，实际 " + clip.getDirection()
                        + "（俯仰角/目标行写错了？命中点 " + clip.getLocation() + "）；" + diagnose(rig));
    }

    /** 出口侧的原版方块射线：与服务端 {@code targetsPos} 完全同一段代码。 */
    private static BlockHitResult clipExit(ServerLevel level, ServerPlayer player, CrossPortalRay.Hit hit) {
        Vec3 from = toVec(hit.exitPoint());
        Vec3 to = from.add(toVec(hit.exitDirection()).scale(Math.max(0.0, hit.remainingReach())));
        return level.clip(new ClipContext(from, to, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
    }

    private static PortalGeometry source(Rig rig) {
        return rig.pair().forward().a().resolve(rig.links().frameProvider());
    }

    private static PortalGeometry destination(Rig rig) {
        return rig.pair().forward().b().resolve(rig.links().frameProvider());
    }

    /** 服务端实际使用的触及上限（同一把尺子：玩家属性经 {@link CrossPortalReach#clampLimit} 夹取）。 */
    private static double reach(ServerPlayer player) {
        return CrossPortalReach.clampLimit(player.blockInteractionRange());
    }

    /**
     * 带消息的断言。
     *
     * <p>不直接用 {@code helper.assertTrue}：它的重载在不同版本间不一致（有的是
     * {@code assertTrue(boolean, int)}，第二个参数是失败前等待的 tick 数，不是消息）。
     * 自己抛 {@link GameTestAssertException}（{@link RuntimeException}）既能带消息，
     * 又只会让这一条用例失败——绝不能用 {@code AssertionError}，那是 {@code Error}，
     * 会穿出 server tick 直接杀掉 GameTestServer。
     */
    private static void check(GameTestHelper helper, boolean condition, String message) {
        if (!condition) {
            throw new GameTestAssertException(message);
        }
    }

    /**
     * 目标格附近的火。
     *
     * <p>扫描范围刻意只有 {@code x/z ∈ [-1,1] × y ∈ [-1,2]}：两套布局的落火格都落在
     * {@code ±1} 以内，而更大的范围会伸到结构足迹之外的区块——{@code getBlockState} 会触发
     * 冷世界远坐标的同步区块生成，那正是"本机绿、CI 卡十几分钟"的经典死法。
     */
    private static List<BlockPos> firesNear(ServerLevel level, BlockPos center) {
        List<BlockPos> found = new ArrayList<>();
        for (int dx = -1; dx <= 1; dx++) {
            for (int dy = -1; dy <= 2; dy++) {
                for (int dz = -1; dz <= 1; dz++) {
                    BlockPos pos = center.offset(dx, dy, dz);
                    if (level.getBlockState(pos).is(Blocks.FIRE)) {
                        found.add(pos);
                    }
                }
            }
        }
        return found;
    }

    private static String describeFires(ServerLevel level, BlockPos center) {
        List<BlockPos> fires = firesNear(level, center);
        return fires.isEmpty() ? "无" : fires.toString();
    }

    /**
     * 失败诊断串。
     *
     * <p>没有它时"没点着/多点了"与"压根没进到服务端校验"在日志里长得一样。这里把每一环都打出来：
     * 目标格与落火格的状态、两只手拿的是什么、玩家姿态与触及距离、附近所有火的位置。
     */
    private static String diagnose(Rig rig) {
        Layout layout = rig.layout();
        ServerLevel level = rig.level();
        ServerPlayer player = rig.player();
        return "；target=" + layout.target() + " state=" + level.getBlockState(layout.target())
                + "；face=" + layout.face()
                + "；fireCell=" + layout.fireCell() + " state=" + level.getBlockState(layout.fireCell())
                + "；fireSupport=" + level.getBlockState(layout.fireCell().below())
                + "；main=" + player.getMainHandItem() + " off=" + player.getOffhandItem()
                + "；eye=" + describe(toVector(player.getEyePosition()))
                + " look=" + describe(toVector(player.getLookAngle()))
                + " pitch=" + layout.pitch()
                + " reach=" + reach(player)
                + "；firesNear=" + describeFires(level, layout.target())
                + "；linkAlive=" + AeroPortals.links().get(rig.link().id()).isPresent();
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

    /** 带容差的近似比较：几何量按 {@link #EPS}，涉及 float 姿态（pitch/yaw 是 float）的量放宽到 0.01。 */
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
