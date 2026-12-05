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
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.network.registration.NetworkRegistry;
import org.joml.Vector3d;

/**
 * 同维度「隔门骨粉」的服务端全链路：催熟作物、催生草与花、生存/创造的数量语义、1505 的源侧补发。
 *
 * <p><b>为什么必须是 GameTest：</b>骨粉不是"读一个返回值"就能验的东西——它落在
 * {@code BoneMealItem#applyBonemeal} 里，真正的效果是 {@code BonemealableBlock#performBonemeal}
 * 对 {@code ServerLevel} 的方块写入（作物 {@code AGE} +2..5、草方块撒 128 次植被），
 * 数量语义又在 {@code ServerPlayerGameMode} 那一层（创造模式复原 count）。
 * 只有真实 {@code ServerLevel} + 真实 {@code ServerPlayer} 才能同时覆盖这三件事。
 *
 * <h2>夹具几何：照抄 {@link CrossPortalInteractionGameTest} 的 180° 相对门对</h2>
 * <p>一对正面相对、沿 <b>Y</b> 拉开 {@code gap} 格的门：沿 Y 而不是横向，是因为
 * {@code GameTestServer} 把结构摆在随机坐标上，只有结构包围盒相交的区块会被强制加载，
 * 横向拉开会把目标格送出足迹（见 {@code CrossPortalInteractionGameTest} 类注释里的完整推导）。
 * 映射是刚体旋转 {@code (u,v,d) -> (W-u, v, -d)}，所以出口点与进入点同 x、高一个 gap、落在 B 门面上；
 * 目标格取 {@code base.offset(1, gap+1, 0)}，出口射线从 B 门面沿 -Z 走 1 格正好打中它的 +Z 面。
 *
 * <h2>为什么瞄准不是"水平直视"，而要按方块外形盒解一次俯仰角</h2>
 * <p>这是本类唯一与既有用例不同的地方，也是<b>必须</b>不同的地方：默认姿态（pitch=0）下射线
 * 在目标格内的高度偏移恒为 <b>0.62</b>（眼睛 1.62 − 目标格底面 1）。矮草（13/16）、花这类
 * "外形盒够高"的方块能被这个高度打中，而 {@code minecraft:wheat} 的 {@code AGE=0} 外形盒只有
 * <b>2/16 = 0.125</b>（{@code CropBlock#SHAPE_BY_AGE[0] = Block.box(0,0,0,16,2,16)}）——
 * 水平射线会从作物头顶飞过去，{@code level.clip} 打空，服务端的 {@code targetsPos} 随即把整条交互
 * 静默丢掉。所以夹具先读目标格的<b>真实外形盒</b>，取竖直中点，再反解俯仰角：
 * <pre>
 *   眼 (x, base.y+1.62, base.z+2) → A 门面（z=base.z）走 2 格  ⇒ 进入点 y = base.y+1.62-2t
 *   映射后出口点 y = 进入点 y + gap（v 不变）；再沿 -Z 走 1 格到目标格 +Z 面
 *   ⇒ 命中 y = base.y+gap+1.62-3t，目标格底面 = base.y+gap+1
 *   ⇒ 盒内偏移 c = 0.62-3t，令 c = 外形盒竖直中点 ⇒ t = tan(pitch) = (0.62-c)/3
 * </pre>
 * <p>对 {@code AGE=0} 的小麦 c=0.0625 ⇒ pitch≈10.53°，进入点高度 1.248 仍在门洞 [0,3] 内；
 * 对满方块 c=0.5 ⇒ pitch≈2.29°。两个姿态都满足"进入距离 + 出口距离 ≤ 触及上限"。
 * 这个解不是估的：{@link #assertAimPremise} 会用服务端<b>同一条</b> {@code level.clip} 复核
 * 命中高度确实等于外形盒中点（容差 0.02 格），算术一旦写错，失败信息里会直接说"瞄准算术与外形盒对不上"。
 *
 * <h2>为什么支撑格有时是耕地</h2>
 * <p>{@code CropBlock#mayPlaceOn} 只认 {@code FarmBlock}（1.21.1），种在泥土上的小麦虽然当下不会掉
 * （{@code BushBlock} 不覆写 {@code updateShape}），但那是夹具造的假前提，不是真实玩法。
 * 所以小麦用例的支撑格用 {@code minecraft:farmland}，其余用例用 {@code minecraft:dirt}。
 *
 * <h2>为什么 1505 那条用例把门对间距改成 20 格</h2>
 * <p>{@code CrossPortalSoundForwarder#forwardThrough} 在同维度时按<b>可听半径</b>做划分式守卫：
 * 听众离声源小于 {@code SoundEvent#getRange(volume)}（骨粉是 16 格）时认为"原版 broadcast 已经
 * 送到他"，于是不再补发。标准间距 10 格时听众离目标格只有约 10 格，<b>任何</b>补发都会被这条守卫
 * 正确地吃掉——那样断言只能写成"没有包"，等于什么都没验。把间距拉到 20 格后听众离声源约 19.9 格
 * （> 16）而声源离出口门面仍只有约 1.6 格（< 16），两个守卫一过一不过，1505 的补发才真正可观测。
 * 结构预留空间是 {@code maxY + 20}（{@code StructureUtils#clearSpaceForStructure}，本模板 size=5），
 * 目标格在 {@code origin.y+22}，仍在预留区内。
 *
 * <h2>断言纪律</h2>
 * <p>全部断言抛 {@link GameTestAssertException}（RuntimeException）：{@code AssertionError} 会从
 * server tick 里逃出去直接杀掉 {@code GameTestServer}，整批用例一起消失，定位成本远高于一条红。
 *
 * <h2>清场纪律</h2>
 * <p>每个用例的 {@code finally} 都做四件事：方块清回空气（含骨粉撒出来的植被盒）、
 * {@code CrossPortalDiggingService.reset()}、{@code CrossPortalContainerSession.reset()}、
 * {@code links().removePair(pairId)}。三者都是进程内静态状态/全局门表，漏一个就会污染并行 batch。
 * {@code CrossPortalInteractionService} 的放置去重表不用清：本类所有包都是 {@code place=false}，
 * 那条闸只对放置写入。
 */
@GameTestHolder("aeroportal")
public class CrossPortalUseOnBoneMealGameTest {

    /** A 侧宽度轴（+X）。 */
    private static final Vector3d AXIS_W = new Vector3d(1, 0, 0);

    /** 两侧共用的高度轴（+Y）。 */
    private static final Vector3d AXIS_H = new Vector3d(0, 1, 0);

    /**
     * B 侧宽度轴（-X）：法向成为 {@code axisW x axisH = -Z}，两扇门正面相对、绕 Y 相对旋转 180°，
     * 且 {@code (W-u)} 与 -X 轴恰好抵消，映射后进入点与出口点同 x 同 y。
     */
    private static final Vector3d AXIS_W_FLIPPED = new Vector3d(-1, 0, 0);

    private static final double WIDTH = 2.0;
    private static final double HEIGHT = 3.0;

    /** 标准门对间距（格），沿 Y。理由见 {@link CrossPortalInteractionGameTest} 类注释。 */
    private static final int PAIR_GAP = 10;

    /**
     * 1505 补发用例专用的门对间距（格）。
     *
     * <p>必须让"听众到声源"大于骨粉的可听半径 16、同时"声源到出口门面"小于 16，
     * 否则同维度的划分式守卫会把补发包正确地吃掉（见类注释）。
     */
    private static final int AUDIBLE_GAP = 20;

    /** 玩家脚位到 A 门面的水平距离（格）：给出口段留下预算（entry + exit <= 4.5）。 */
    private static final double PLAYER_STANDOFF = 2.0;

    /** 站立姿态的眼睛高度（{@code Player#getStandingEyeHeight} 的 default 分支）。 */
    private static final double EYE_HEIGHT = 1.62;

    /** 目标格相对 {@code base} 的偏移：横向 1 格让它落在门洞中线上。 */
    private static final int TARGET_DX = 1;

    /** 骨粉连发次数（草方块用例）：{@code performBonemeal} 是随机的 128 次撒播，多来几次才不会假红。 */
    private static final int GRASS_ATTEMPTS = 8;

    /** 几何量比较容差（格）。 */
    private static final double EPS = 1.0e-6;

    // ------------------------------------------------------------------
    // 用例
    // ------------------------------------------------------------------

    /**
     * 核心回归：隔门对 {@code AGE=0} 的小麦用一次骨粉，{@code AGE} 必须变大。
     *
     * <p>修复前必红：骨粉走的是原版 {@code ServerPlayerGameMode#useItemOn} 的<b>第 4 步</b>
     * （{@code itemStack.useOn(context)}），而这一步的上下文一旦被塞进放置上下文
     * （{@link com.aeroportal.server.CrossPortalPlaceContext}），{@code getClickedPos()} 在
     * {@code replaceClicked == false} 时会变成 {@code pos.relative(face)}——骨粉就撒到了<b>相邻格</b>，
     * 作物一格都不长。反过来，如果第 4 步根本没被调用（早期实现只做到 {@code useItemOn} /
     * {@code useWithoutItem}），骨粉同样完全没反应。两条缺陷在这条用例上表现一致：AGE 不动。
     *
     * <p>顺带把"消耗一个"也断言掉：{@code applyBonemeal} 只在<b>真正生效</b>时 {@code shrink(1)}，
     * 所以"AGE 变大"与"数量 -1"是同一个事实的两票证据，缺一票都可能是假绿
     * （例如实现把骨粉换成了别的物品，AGE 变了但数量没动）。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "bonemeal1")
    public static void boneMealAdvancesCropAge(GameTestHelper helper) {
        Layout layout = layout(helper, PAIR_GAP);
        Fixture fixture = null;
        try {
            fixture = fixture(helper, layout, Blocks.FARMLAND, Blocks.WHEAT,
                    new ItemStack(Items.BONE_MEAL, 8), GameType.SURVIVAL);
            ServerLevel level = helper.getLevel();

            BlockState before = level.getBlockState(layout.target());
            check(helper, before.is(Blocks.WHEAT),
                    "前提：目标格 " + describe(level, layout.target()) + " 应是小麦（minecraft:wheat）");
            int ageBefore = before.getValue(CropBlock.AGE);
            check(helper, ageBefore == 0,
                    "前提：小麦 AGE 必须是 0（" + ageBefore + "），否则「催熟」没有可观察的增量");

            aimAtShapeCenter(helper, fixture, layout);
            assertAimPremise(helper, fixture, layout, Blocks.WHEAT);

            CrossPortalInteractionService.handle(fixture.player(), interact(helper, fixture, layout));

            BlockState after = level.getBlockState(layout.target());
            check(helper, after.is(Blocks.WHEAT),
                    "骨粉把目标格换掉了：" + describe(level, layout.target()) + "（期望仍是小麦）；"
                            + diagnose(helper, fixture, layout));
            int ageAfter = after.getValue(CropBlock.AGE);
            check(helper, ageAfter > ageBefore,
                    "隔门骨粉没有催熟作物：目标格 " + layout.target() + " 的 AGE 从 " + ageBefore
                            + " 变成 " + ageAfter + "（期望变大）。可能原因：①第 4 步 useOn 没被调用；"
                            + "②第 4 步传的是放置上下文，骨粉撒到了相邻格 " + layout.target().relative(Direction.SOUTH)
                            + "；③射线/预算被拒，包被静默丢弃；" + diagnose(helper, fixture, layout));
            check(helper, fixture.held().getCount() == 7,
                    "骨粉必须真的被消耗 1 个（applyBonemeal 只在生效时 shrink）：期望剩 7 个，实际 "
                            + fixture.held().getCount() + "；" + diagnose(helper, fixture, layout));
            helper.succeed();
        } finally {
            cleanup(helper, fixture, layout);
        }
    }

    /**
     * 草方块：隔门连发 {@code GRASS_ATTEMPTS} 次骨粉，目标格上方/四周必须出现植被（矮草或花）。
     *
     * <p>{@code GrassBlock#performBonemeal} 是 128 次随机撒播（每次先随机偏移 ±1，再要求"下方是草方块"），
     * 所以单次不保证落得下东西——这就是这里"连发 N 次再断言至少一格非空气"的原因，
     * 而不是去断言某一次的具体结果。多次连发把"一次都没落"的概率压到可忽略。
     *
     * <p>前提两条都要自证：目标格上方必须是空气（否则 {@code isValidBonemealTarget} 直接为 false，
     * 骨粉会 PASS 掉、一个都不消耗），以及射线确实打中草方块。
     * 注意撒播的偏移量能到 ±1，**可能把矮草撒进出口射线经过的那两格**，于是后续的包会被
     * {@code targetsPos} 拒掉——这对本条断言无害（已经长出东西了），但不要在这里断言"每次都被消耗"。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "bonemeal2")
    public static void boneMealGrowsGrass(GameTestHelper helper) {
        Layout layout = layout(helper, PAIR_GAP);
        Fixture fixture = null;
        try {
            fixture = fixture(helper, layout, Blocks.DIRT, Blocks.GRASS_BLOCK,
                    new ItemStack(Items.BONE_MEAL, 16), GameType.SURVIVAL);
            ServerLevel level = helper.getLevel();

            check(helper, level.getBlockState(layout.target().above()).isAir(),
                    "前提：草方块上方必须是空气，否则 isValidBonemealTarget 直接为 false（"
                            + describe(level, layout.target().above()) + "）");

            aimAtShapeCenter(helper, fixture, layout);
            assertAimPremise(helper, fixture, layout, Blocks.GRASS_BLOCK);

            for (int attempt = 0; attempt < GRASS_ATTEMPTS; attempt++) {
                CrossPortalInteractionService.handle(fixture.player(), interact(helper, fixture, layout));
            }

            List<BlockPos> grown = nonAirAround(level, layout);
            check(helper, !grown.isEmpty(),
                    "隔门骨粉没有在草方块上催生任何植被：目标格 " + layout.target() + " 周围 "
                            + GRASS_ATTEMPTS + " 次骨粉之后仍是全空气；手里剩 " + fixture.held().getCount()
                            + " 个骨粉（16 ⇒ 一个都没被消耗说明包全被拒了，不是随机没落）；"
                            + diagnose(helper, fixture, layout));
            helper.succeed();
        } finally {
            cleanup(helper, fixture, layout);
        }
    }

    /**
     * 数量语义：生存用一次必须少 1 个；创造用一次必须<b>一个都不少</b>。
     *
     * <p>创造那一半守的是 {@code CrossPortalInteractionService#useOnBlock} 的 try/finally：
     * {@code BoneMealItem} 用的是裸 {@code stack.shrink(1)}，原版靠
     * {@code ServerPlayerGameMode#useItemOn} 里"先记 count、finally 复原"兜住创造模式；
     * 我们绕过了那条方法，必须自己用 {@code hasInfiniteMaterials()} 复原。漏了它的实机表现是
     * "创造模式隔着门撒骨粉，骨粉一格格消失"。
     *
     * <p>两个方向都必须先自证"这一次骨粉真的生效了"（AGE 变大）：只看数量的话，
     * "包被拒、什么都没发生"与"创造模式正确复原"在读数上完全一样，那样创造那一半是空断言。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "bonemeal3")
    public static void boneMealConsumedInSurvivalKeptInCreative(GameTestHelper helper) {
        Layout layout = layout(helper, PAIR_GAP);
        Fixture fixture = null;
        try {
            fixture = fixture(helper, layout, Blocks.FARMLAND, Blocks.WHEAT,
                    new ItemStack(Items.BONE_MEAL, 16), GameType.SURVIVAL);
            ServerLevel level = helper.getLevel();

            // —— 生存：用一次必须少一个 ——
            check(helper, !fixture.player().hasInfiniteMaterials(),
                    "前提：生存玩家不许有无限材料（gameMode=" + fixture.player().gameMode.getGameModeForPlayer() + "）");
            aimAtShapeCenter(helper, fixture, layout);
            assertAimPremise(helper, fixture, layout, Blocks.WHEAT);
            CrossPortalInteractionService.handle(fixture.player(), interact(helper, fixture, layout));
            check(helper, age(level, layout.target()) > 0,
                    "前提：生存模式这一次骨粉必须真的生效（AGE 仍为 0 说明包被拒，后面的数量断言没有意义）；"
                            + diagnose(helper, fixture, layout));
            check(helper, fixture.held().getCount() == 15,
                    "生存模式隔门用一次骨粉必须消耗 1 个：期望剩 15 个，实际 "
                            + fixture.held().getCount() + "；" + diagnose(helper, fixture, layout));

            // —— 创造：同样的操作，数量必须不变 ——
            level.setBlockAndUpdate(layout.target(), Blocks.WHEAT.defaultBlockState());
            check(helper, age(level, layout.target()) == 0,
                    "前提：目标格没能重置成 AGE=0 的小麦（" + describe(level, layout.target()) + "）");
            fixture.player().gameMode.changeGameModeForPlayer(GameType.CREATIVE);
            check(helper, fixture.player().hasInfiniteMaterials(),
                    "前提：changeGameModeForPlayer(CREATIVE) 之后 hasInfiniteMaterials() 必须为真，否则"
                            + " useOnBlock 的 count 复原分支根本不会进（gameMode="
                            + fixture.player().gameMode.getGameModeForPlayer() + "）");
            aimAtShapeCenter(helper, fixture, layout);
            assertAimPremise(helper, fixture, layout, Blocks.WHEAT);
            CrossPortalInteractionService.handle(fixture.player(), interact(helper, fixture, layout));
            check(helper, age(level, layout.target()) > 0,
                    "前提：创造模式这一次骨粉也必须真的生效，否则「数量不变」是空断言；"
                            + diagnose(helper, fixture, layout));
            check(helper, fixture.held().getCount() == 15,
                    "创造模式隔门用骨粉不许消耗：期望仍是 15 个，实际 " + fixture.held().getCount()
                            + "（useOnBlock 的 finally 必须用 hasInfiniteMaterials() 把 count 复原；"
                            + "BoneMealItem 用的是裸 shrink(1)，没有原版 ServerPlayerGameMode 兜底）；"
                            + diagnose(helper, fixture, layout));
            helper.succeed();
        } finally {
            cleanup(helper, fixture, layout);
        }
    }

    /**
     * 1505 的源侧补发：骨粉生效时，玩家连接上必须出现 {@link CrossPortalSoundPayload}，
     * 且坐标已映射回源侧（不是目标格的原始坐标）。
     *
     * <p>这条守的是 {@code CrossPortalInteractionService#interact} 里"consumesAction 之后按
     * {@code levelEventFor(stack)} 补发 1505"的那一段：{@code BoneMealItem} 只调
     * {@code Level#levelEvent(1505, pos, 15)}，一个 {@code SoundEvent} 都没递给
     * {@code playSeededSound}，所以 {@code PlayLevelSoundEvent} 通道对它完全无效——不显式补发，
     * 源侧就是"骨粉用了、作物长了、但一声不响也没有绿色粒子"。
     *
     * <p>门对间距取 {@link #AUDIBLE_GAP}（理由见类注释）：标准 10 格时同维度的划分式守卫会把补发
     * 正确地吃掉，那样只能断言"没有包"，验不到任何东西。
     *
     * <p>只按 {@code BONE_MEAL_USE} 过滤再计数：并行 batch 里别的结构可能转发别的声音，
     * 但骨粉这一条只有本类会触发，所以"至少一条骨粉音"是干净读数。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "bonemeal4")
    public static void boneMealLevelEventForwarded(GameTestHelper helper) {
        Layout layout = layout(helper, AUDIBLE_GAP);
        Fixture fixture = null;
        try {
            fixture = fixture(helper, layout, Blocks.DIRT, Blocks.GRASS_BLOCK,
                    new ItemStack(Items.BONE_MEAL, 4), GameType.SURVIVAL);

            aimAtShapeCenter(helper, fixture, layout);
            assertAimPremise(helper, fixture, layout, Blocks.GRASS_BLOCK);

            CrossPortalInteractionService.handle(fixture.player(), interact(helper, fixture, layout));
            check(helper, fixture.held().getCount() == 3,
                    "前提：骨粉必须真的被用掉一个（applyBonemeal 返回 true 才会发 1505）：期望剩 3 个，实际 "
                            + fixture.held().getCount() + "；" + diagnose(helper, fixture, layout));

            List<CrossPortalSoundPayload> meals = fixture.boneMealPackets();
            check(helper, !meals.isEmpty(),
                    "骨粉的 1505 没有补发到源侧：连接上一条 BONE_MEAL_USE 的 CrossPortalSoundPayload 都没有。"
                            + "可能原因：①interact 里 consumesAction 之后的补发被删了；②levelEventFor 不再认"
                            + " BoneMealItem；③同维度划分式守卫把听众当成「原版已送达」（听众到声源 "
                            + "≈19.9 格必须大于可听半径 16，本用例的门对间距是 " + AUDIBLE_GAP + "）；"
                            + "包表：" + fixture.describePackets() + "；" + diagnose(helper, fixture, layout));

            CrossPortalSoundPayload payload = meals.get(0);
            check(helper, payload.sound().value() == SoundEvents.BONE_MEAL_USE,
                    "补发的声音事件不是 BONE_MEAL_USE：" + payload.sound().value().getLocation());
            check(helper, payload.source() == SoundSource.BLOCKS,
                    "补发的声音类别应为 BLOCKS（原版 LevelRenderer 的 case 1505），实际 " + payload.source());
            check(helper, payload.volume() == 1.0F && payload.pitch() == 1.0F,
                    "补发的音量/音高应为 1.0/1.0（原版 case 1505 的写死值），实际 "
                            + payload.volume() + "/" + payload.pitch());

            // 坐标必须已经过 PortalTransform 映射：目标格在 base.y+AUDIBLE_GAP+1，映射后应落在 A 门面附近。
            Vec3 eye = fixture.player().getEyePosition();
            check(helper, payload.y() < layout.base().getY() + 5.0,
                    "补发坐标没有映射回源侧：y=" + payload.y() + " 仍停在目标格附近（base.y+"
                            + (AUDIBLE_GAP + 1) + " = " + (layout.base().getY() + AUDIBLE_GAP + 1) + "）。"
                            + "客户端按这个坐标做距离衰减，源侧玩家会什么都听不见");
            double distance = distance(payload, eye);
            check(helper, distance < 8.0,
                    "补发坐标离玩家耳朵太远（" + distance + " 格，期望 < 8）：映射后的声源应贴在 A 门面后侧，"
                            + "实际 (" + payload.x() + ", " + payload.y() + ", " + payload.z() + ")，"
                            + "耳朵 " + eye);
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
     * <p>{@code base} 是"平台上表面上方一格"：{@link GameTestHelper#absolutePos} 的 y 比结构 NBT 的 y 大 1
     * （结构方块摆在西北角下方一格），所以 NBT 里 {@code (1,0,1)} 的平台方块对应 {@code absolutePos(1,1,1)}，
     * 其上方一格就是 {@code absolutePos(1,2,1)}——门就立在这里，底面与平台表面齐平。
     */
    private record Layout(BlockPos base, Vector3d aOrigin, Vector3d bOrigin, BlockPos target, BlockPos support,
                          int gap) {
    }

    private static Layout layout(GameTestHelper helper, int gap) {
        BlockPos base = helper.absolutePos(new BlockPos(1, 2, 1));
        Vector3d aOrigin = new Vector3d(base.getX(), base.getY(), base.getZ());
        // B 的原点 = A 的原点 + (2, gap, 2)：x 加 2 让 B 的矩形与 A 的矩形横向重合
        // （B 的宽度轴是 -X），z 加 2 把门面挪到结构内的另一侧，y 加 gap 是间距。
        Vector3d bOrigin = new Vector3d(base.getX() + 2.0, base.getY() + gap, base.getZ() + 2.0);
        BlockPos target = base.offset(TARGET_DX, gap + 1, 0);
        return new Layout(base, aOrigin, bOrigin, target, target.below(), gap);
    }

    /** 一套真实玩家 + 一对同维度门 + 出站包记录器。{@link #close()} 幂等。 */
    private static final class Fixture {

        private final PortalLinkManager links;
        private final PortalLinkManager.PortalPair pair;
        private final PortalLink link;
        private final ServerPlayer player;
        private final RecordingConnection connection;
        private final EmbeddedChannel channel;
        private final ItemStack held;
        private final PortalGeometry source;
        private final PortalGeometry destination;
        private boolean closed;

        private Fixture(PortalLinkManager links, PortalLinkManager.PortalPair pair, ServerPlayer player,
                        RecordingConnection connection, EmbeddedChannel channel, ItemStack held,
                        PortalGeometry source, PortalGeometry destination) {
            this.links = links;
            this.pair = pair;
            this.link = pair.forward();
            this.player = player;
            this.connection = connection;
            this.channel = channel;
            this.held = held;
            this.source = source;
            this.destination = destination;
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
         * <p>骨粉的 {@code shrink(1)} 与创造模式的 count 复原都发生在这个对象上，
         * 所以"剩几个"是独立于方块状态的第二票证据。
         */
        private ItemStack held() {
            return this.held;
        }

        /** 连接上所有跨门音效包：这是"转发器有没有发包"的直接观测点。 */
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

        /** 只挑骨粉那一条（BONE_MEAL_USE）：并行 batch 里别的结构可能转发别的声音。 */
        private List<CrossPortalSoundPayload> boneMealPackets() {
            List<CrossPortalSoundPayload> found = new ArrayList<>();
            for (CrossPortalSoundPayload payload : soundPackets()) {
                if (payload.sound() != null && payload.sound().value() == SoundEvents.BONE_MEAL_USE) {
                    found.add(payload);
                }
            }
            return found;
        }

        private String describePackets() {
            List<String> names = new ArrayList<>();
            for (Packet<?> packet : this.connection.packets) {
                names.add(packet instanceof ClientboundCustomPayloadPacket custom
                        ? "custom:" + custom.payload().type().id()
                        : packet.getClass().getSimpleName());
            }
            return names.toString();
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
     * 搭夹具：布置支撑格与目标格、清出出口走廊、挂一对门、造一个真实 {@code ServerPlayer} 并塞好骨粉。
     *
     * <p>失败时自己先把已经建好的东西收干净再抛（这个工厂在用例的 {@code try} 之外被调用，
     * 调用方拿不到半成品夹具）：方块清回空气、门记录删掉、玩家与网络通道关掉、静态表复位。
     */
    private static Fixture fixture(GameTestHelper helper, Layout layout, Block supportBlock, Block targetBlock,
                                   ItemStack held, GameType gameType) {
        ServerLevel level = helper.getLevel();
        MinecraftServer server = level.getServer();
        PortalLinkManager links = AeroPortals.links();
        check(helper, links != null, "portal link manager not initialised");

        // 前提：目标格必须落在已加载区块里。门对沿 Y 拉开、目标格留在结构 5x5 足迹内，
        // 就是为了让这句话恒成立（Y 不参与区块键，结构所在区块由 GameTest 强制加载）。
        check(helper, level.isLoaded(layout.target()),
                "前提：目标格所在区块未加载 " + layout.target() + "（夹具几何跑出结构足迹了）");

        // 出口射线经过的两格（x 不变、y 为目标行、z 由出口门面向目标方向）清成空气：
        // 这两格若留着东西，clip 会先打中它们，targetsPos 就会把包整条拒掉。
        level.setBlockAndUpdate(layout.base().offset(TARGET_DX, layout.gap() + 1, 2), Blocks.AIR.defaultBlockState());
        level.setBlockAndUpdate(layout.base().offset(TARGET_DX, layout.gap() + 1, 1), Blocks.AIR.defaultBlockState());
        level.setBlockAndUpdate(layout.support(), supportBlock.defaultBlockState());
        level.setBlockAndUpdate(layout.target(), targetBlock.defaultBlockState());
        check(helper, level.getBlockState(layout.support()).is(supportBlock),
                "前提：支撑格没能布置成 " + supportBlock + "（实际 " + describe(level, layout.support()) + "）");
        check(helper, level.getBlockState(layout.target()).is(targetBlock),
                "前提：目标格没能布置成 " + targetBlock + "（实际 " + describe(level, layout.target()) + "）");

        PortalLinkManager.PortalPair pair = links.createPair(
                PortalEndpoint.world(layout.aOrigin(), AXIS_W, AXIS_H, WIDTH, HEIGHT),
                PortalEndpoint.world(layout.bOrigin(), AXIS_W_FLIPPED, AXIS_H, WIDTH, HEIGHT),
                level.dimension(), level.dimension());

        GameProfile profile = new GameProfile(UUID.randomUUID(), "APBoneMeal");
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
            // yaw=180 ⇒ 视线 (0,0,-1)；pitch 由 aimAtShapeCenter 按目标格外形盒解出来。
            player.setYRot(180.0F);
            player.setXRot(0.0F);
            player.setNoGravity(true);
            player.setDeltaMovement(Vec3.ZERO);
            level.addNewPlayer(player);
            // 原版第一包会带一次隐式位置重置，先跑一次 tick 把这类无关流量吃掉。
            listener.tick();
            if (gameType == GameType.CREATIVE) {
                // 与 /gamemode 同一个方法：hasInfiniteMaterials() 读的就是 abilities.instabuild，
                // 而 GameType#updatePlayerAbilities 负责把它置上。
                player.gameMode.changeGameModeForPlayer(GameType.CREATIVE);
            }
            check(helper, gameType == GameType.CREATIVE
                            ? player.isCreative() && player.hasInfiniteMaterials()
                            : !player.gameMode.isCreative() && !player.isSpectator(),
                    "前提：玩家模式没切成 " + gameType + "，实际 "
                            + player.gameMode.getGameModeForPlayer() + "（hasInfiniteMaterials="
                            + player.hasInfiniteMaterials() + "）");
            connection.packets.clear();
            // 手里必须有骨粉：第 4 步 useOn 读的就是这一格，也是"消耗了几个"的读数载体。
            player.setItemInHand(InteractionHand.MAIN_HAND, held);

            PortalGeometry source = pair.forward().a().resolve(links.frameProvider());
            PortalGeometry destination = pair.forward().b().resolve(links.frameProvider());
            return new Fixture(links, pair, player, connection, channel, held, source, destination);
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
    // 瞄准 / 自证 / 诊断
    // ------------------------------------------------------------------

    /**
     * 解出让出口射线穿过目标格<b>外形盒竖直中点</b>的俯仰角并写回玩家姿态。
     *
     * <p>为什么不能水平直视：pitch=0 时射线在目标格内的高度偏移恒为 0.62 格，
     * 而 {@code minecraft:wheat} 的 {@code AGE=0} 外形盒只有 0.125 格高——水平射线从头顶飞过去，
     * {@code level.clip} 打空，服务端 {@code targetsPos} 随即静默丢弃整条交互（推导见类注释）。
     *
     * @return 实际写入的 pitch（度，正数为俯视）
     */
    private static double aimAtShapeCenter(GameTestHelper helper, Fixture fixture, Layout layout) {
        ServerLevel level = helper.getLevel();
        BlockState state = level.getBlockState(layout.target());
        VoxelShape shape = state.getShape(level, layout.target());
        check(helper, !shape.isEmpty(),
                "前提：目标格 " + layout.target() + " 的外形盒为空（" + state + "），出口射线无处可打");
        double center = (shape.min(Direction.Axis.Y) + shape.max(Direction.Axis.Y)) / 2.0;
        // 命中 y = base.y+gap+1.62-3t，目标格底面 = base.y+gap+1 ⇒ 盒内偏移 = 0.62-3t（t = tan(pitch)）。
        double tan = (EYE_HEIGHT - 1.0 - center) / 3.0;
        float pitch = (float) Math.toDegrees(Math.atan(tan));
        fixture.player().setXRot(pitch);
        return pitch;
    }

    /**
     * 前提自证：视线穿过 A 门洞、出口点满足映射不变式、两段距离在预算内、出口射线<b>正好命中目标格</b>
     * 且命中面是 +Z，最后再用<b>真实外形盒</b>复核一次"命中高度确实等于竖直中点"。
     *
     * <p>全部用与服务端<b>同一份数学</b>算（{@link CrossPortalRay} / {@link CrossPortalReach} /
     * 同一条 {@code level.clip}），所以它证明的是"夹具让服务端可能接受"，而不是"服务端接受了"——
     * 后者由各用例自己的方块/数量断言负责。一旦失败，日志能区分"夹具坏了"与"产品坏了"。
     */
    private static CrossPortalRay.Hit assertAimPremise(GameTestHelper helper, Fixture fixture, Layout layout,
                                                       Block expectedTarget) {
        ServerLevel level = helper.getLevel();
        BlockState state = level.getBlockState(layout.target());
        check(helper, state.is(expectedTarget),
                "前提：目标格 " + describe(level, layout.target()) + " 应为 " + expectedTarget);

        double reach = reach(fixture);
        Vector3d eye = toVector(fixture.player().getEyePosition());
        double pitch = fixture.player().getXRot();
        Optional<CrossPortalRay.Hit> maybe = CrossPortalRay.find(fixture.link(), true, fixture.source(),
                fixture.destination(), eye, toVector(fixture.player().getLookAngle()), reach);
        check(helper, maybe.isPresent(),
                "前提：视线没有穿过 A 门洞（eye=" + describe(eye) + " look="
                        + describe(toVector(fixture.player().getLookAngle())) + " pitch=" + pitch
                        + " maxReach=" + reach + "）");
        CrossPortalRay.Hit hit = maybe.get();

        // 进入距离按几何算：眼到 A 门面水平 2 格，俯视 pitch 时沿射线走 2/cos(pitch)。
        double entryExpected = PLAYER_STANDOFF / Math.cos(Math.toRadians(pitch));
        check(helper, near(hit.entryDistance(), entryExpected, 0.01),
                "前提：眼睛到 A 门面应为 " + entryExpected + " 格，实际 " + hit.entryDistance()
                        + "（pitch=" + pitch + "）");

        // 刚性映射的三个不变式（全部用"相对门原点"表述，不写死任何格数）：
        //   x 不变 —— yaw=180 时视线 x 分量为 0，且 (W-u) 与 -X 轴恰好抵消；
        //   v 不变 —— 映射 (u,v,d)->(W-u,v,-d) 保高度，注意它<b>不等于</b> eye.y+gap：
        //             俯视时进入点本身就比眼睛低 2*tan(pitch)，出口点继承的是"进入点的高度"；
        //   z 落在 B 门面上 —— 门面是零厚度薄片，有符号距离必须为 0。
        double entryV = hit.entryPoint().y - layout.aOrigin().y;
        double exitV = hit.exitPoint().y - layout.bOrigin().y;
        check(helper, near(hit.exitPoint().x, eye.x) && near(entryV, exitV)
                        && near(hit.exitPoint().z, layout.bOrigin().z),
                "前提：出口点应满足 x=" + eye.x + "、v=" + entryV + "（进入点高度）、z=" + layout.bOrigin().z
                        + "，实际 " + describe(hit.exitPoint()) + "（v=" + exitV
                        + "；映射或门对朝向变了？）");
        check(helper, near(fixture.destination().signedDistance(hit.exitPoint()), 0.0),
                "前提：出口点必须落在出口门平面上，实际有符号距离 "
                        + fixture.destination().signedDistance(hit.exitPoint()));

        CrossPortalReach.Budget budget = CrossPortalReach.evaluate(eye, hit.entryPoint(), hit.exitPoint(),
                toVector(Vec3.atCenterOf(layout.target())), reach);
        check(helper, budget.ok(), "前提：触及预算不成立 " + describe(budget)
                + "（两段都必须 <= 上限，且两段之和 <= 上限）");

        BlockHitResult clip = clipExit(level, fixture.player(), hit);
        check(helper, clip.getType() == HitResult.Type.BLOCK && clip.getBlockPos().equals(layout.target()),
                "前提：出口射线没有命中目标格 " + layout.target() + "，实际 " + clip.getType() + " @ "
                        + clip.getBlockPos() + "（打中了 " + describe(level, clip.getBlockPos())
                        + "；pitch=" + pitch + "，目标格外形盒 " + state.getShape(level, layout.target()) + "）");
        check(helper, clip.getDirection() == Direction.SOUTH,
                "前提：出口射线的命中面应为 SOUTH(+Z)，实际 " + clip.getDirection());

        // 瞄准算术的自证：命中高度必须等于外形盒竖直中点（外形盒矮于 0.62 时这一条尤其关键）。
        VoxelShape shape = state.getShape(level, layout.target());
        double center = (shape.min(Direction.Axis.Y) + shape.max(Direction.Axis.Y)) / 2.0;
        double hitOffset = clip.getLocation().y - layout.target().getY();
        check(helper, near(hitOffset, center, 0.02),
                "前提：出口射线穿过目标格的高度应是外形盒竖直中点 " + center + "，实际 " + hitOffset
                        + "（pitch=" + pitch + "，shape=" + shape + "）——瞄准算术与方块外形盒对不上");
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
     * 构造一次隔门右键 payload：{@code place=false}（"用物品"而不是"放方块"），命中面 SOUTH。
     *
     * <p>{@code hitY} 取目标格外形盒的竖直中点，与 {@link #aimAtShapeCenter} 同一口径；
     * 骨粉只读 {@code getClickedPos()}，命中点不参与判定，这里给真值是为了让包自洽。
     */
    private static CrossPortalInteractPayload interact(GameTestHelper helper, Fixture fixture, Layout layout) {
        ServerLevel level = helper.getLevel();
        VoxelShape shape = level.getBlockState(layout.target()).getShape(level, layout.target());
        float hitY = shape.isEmpty()
                ? 0.5F
                : (float) ((shape.min(Direction.Axis.Y) + shape.max(Direction.Axis.Y)) / 2.0);
        return new CrossPortalInteractPayload(fixture.link().id(), true, layout.target(), Direction.SOUTH,
                0.5F, hitY, 0.875F, false, false);
    }

    /**
     * 失败诊断串。
     *
     * <p>没有它时"骨粉没生效"与"压根没进到服务端校验"在日志里长得一样。这里把服务端校验的每一环
     * 都打出来：门还在不在、视线有没有穿过门洞、两段距离与预算、出口射线的命中格与命中面、
     * 玩家姿态与交互距离、手里还剩几个。
     */
    private static String diagnose(GameTestHelper helper, Fixture fixture, Layout layout) {
        ServerLevel level = helper.getLevel();
        StringBuilder message = new StringBuilder();
        message.append("link=").append(fixture.link().id())
                .append(" alive=").append(AeroPortals.links().get(fixture.link().id()).isPresent())
                .append("；target=").append(layout.target())
                .append(" state=").append(level.getBlockState(layout.target()))
                .append("；support=").append(level.getBlockState(layout.support()))
                .append("；held=").append(fixture.held().getItem()).append(" x").append(fixture.held().getCount())
                .append("；eye=").append(describe(toVector(fixture.player().getEyePosition())))
                .append(" look=").append(describe(toVector(fixture.player().getLookAngle())))
                .append(" pitch=").append(fixture.player().getXRot())
                .append(" reach=").append(reach(fixture))
                .append(" gameMode=").append(fixture.player().gameMode.getGameModeForPlayer())
                .append(" infiniteMaterials=").append(fixture.player().hasInfiniteMaterials());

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

    // ------------------------------------------------------------------
    // 清场 / 工具
    // ------------------------------------------------------------------

    /**
     * 带消息的断言，抛 {@link GameTestAssertException}（RuntimeException）。
     *
     * <p>不直接用 {@code helper.assertTrue}（重载不一致），也<b>绝不</b>用 {@code AssertionError}：
     * {@code Error} 会从 server tick 里逃出去直接杀掉 {@code GameTestServer}，
     * 一次失败变成整批消失。
     */
    private static void check(GameTestHelper helper, boolean condition, String message) {
        if (!condition) {
            throw new GameTestAssertException(message);
        }
    }

    /** 清掉两张按玩家存的静态表：任何一张留着都会污染并行 batch（门表由 {@link Fixture#close} 负责）。 */
    private static void resetServices() {
        CrossPortalDiggingService.reset();
        CrossPortalContainerSession.reset();
    }

    /**
     * 用例的统一出口：方块清回空气 → 会话表复位 → 关玩家/通道并解链。
     *
     * <p>顺序刻意是"先世界、后表、最后门"：任何一步抛异常，后面的步骤仍然会被执行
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

    /** 把夹具会写到的格子一起清回空气：目标格、支撑格、出口走廊两格，以及骨粉撒出来的植被盒。 */
    private static void clearBlocks(ServerLevel level, Layout layout) {
        for (BlockPos pos : touched(layout)) {
            level.setBlockAndUpdate(pos, Blocks.AIR.defaultBlockState());
        }
    }

    /**
     * 夹具会写到的格子。
     *
     * <p>植被盒的横向范围刻意夹在结构足迹内（{@code base.x-1 .. base.x+3}、{@code base.z-1 .. base.z+2}）：
     * 再往外就是 {@code encaseStructure} 的屏障环，清掉屏障会给并行 batch 留下漏口。
     */
    private static List<BlockPos> touched(Layout layout) {
        List<BlockPos> positions = new ArrayList<>();
        positions.add(layout.target());
        positions.add(layout.support());
        positions.add(layout.base().offset(TARGET_DX, layout.gap() + 1, 1));
        positions.add(layout.base().offset(TARGET_DX, layout.gap() + 1, 2));
        for (int dy = 1; dy <= 3; dy++) {
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    positions.add(layout.target().offset(dx, dy, dz));
                }
            }
        }
        return positions;
    }

    /**
     * 目标格周围的非空气格（骨粉撒出来的植被）。
     *
     * <p>扫描盒从目标格<b>自身那一层</b>开始：{@code GrassBlock#performBonemeal} 的随机偏移里 y 可以取 -1，
     * 于是矮草有可能落在目标格的侧面（而不是正上方），只扫上方会漏判。
     */
    private static List<BlockPos> nonAirAround(ServerLevel level, Layout layout) {
        List<BlockPos> grown = new ArrayList<>();
        for (int dy = 0; dy <= 3; dy++) {
            for (int dx = -2; dx <= 2; dx++) {
                for (int dz = -2; dz <= 2; dz++) {
                    BlockPos pos = layout.target().offset(dx, dy, dz);
                    if (pos.equals(layout.target()) || pos.equals(layout.support())) {
                        continue;
                    }
                    if (!level.getBlockState(pos).isAir()) {
                        grown.add(pos);
                    }
                }
            }
        }
        return grown;
    }

    /** 目标格的作物 AGE；不是小麦时返回 -1（用于"AGE 变大/归零"的读数）。 */
    private static int age(ServerLevel level, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        return state.hasProperty(CropBlock.AGE) ? state.getValue(CropBlock.AGE) : -1;
    }

    private static double distance(CrossPortalSoundPayload payload, Vec3 eye) {
        double dx = payload.x() - eye.x;
        double dy = payload.y() - eye.y;
        double dz = payload.z() - eye.z;
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    private static String describe(ServerLevel level, BlockPos pos) {
        return String.valueOf(level.getBlockState(pos));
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

    /** 带容差的近似比较：几何量按 EPS，涉及 float 姿态（pitch 是 float）的量放宽到 0.01。 */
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
     * 只记录出站包的连接：真实 {@link Connection} 子类，因此监听器、{@code gameMode} 与
     * {@code PacketDistributor} 的发送路径都照常工作。
     *
     * <p>覆盖三参 {@code send}——{@code send(Packet)} 与 {@code send(Packet, listener)} 最终都汇到它，
     * 所以 {@code PacketDistributor.sendToPlayer} 那条 {@code ClientboundCustomPayloadPacket}
     * 一定会落进 {@code packets}（1505 用例的断言依据）。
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
