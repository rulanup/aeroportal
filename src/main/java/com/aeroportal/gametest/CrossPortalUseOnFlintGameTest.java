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
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.state.BlockState;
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
 * 隔门用打火石：交互分支（{@code payload.place() == false}）的「物品作用在被点格本身」回归。
 *
 * <h2>它守的到底是哪一条</h2>
 * <p>{@code CrossPortalInteractionService#interact} 的第 ④ 步把「方块没接住」的交互交给
 * {@code stack.useOn(context)}，而这份 context 的 <b>{@code getClickedPos()} 语义决定一切</b>：
 * <ul>
 *   <li>plain {@code UseOnContext}（现在用的 {@code CrossPortalUseOnContext}）→
 *       {@code getClickedPos()} 是<b>被点的那一格</b>；</li>
 *   <li>{@code BlockPlaceContext}（旧实现一律用它）→ 点击的方块不可替换
 *       （{@code replaceClicked == false}）时 {@code getClickedPos()} 变成
 *       {@code pos.relative(face)}，即<b>相邻那一格</b>。</li>
 * </ul>
 * <p>打火石把 {@code getClickedPos()} 当"要点的目标"用：
 * {@code blockpos1 = getClickedPos().relative(getClickedFace())} 再
 * {@code BaseFireBlock.canBePlacedAt(level, blockpos1, ...)}。于是旧实现会稳定地多偏一格，
 * 落进一个没有支撑的空气格 → {@code canBePlacedAt} 为假 → {@code InteractionResult.FAIL}，
 * 表现为"隔着门用打火石完全点不着"。目标格换成<b>实心不可替换</b>的方块才会踩到这条
 * （可替换的矮草会让 {@code replaceClicked} 为真，两种上下文收敛到同一格，测不出差别）。
 *
 * <h2>为什么火落在「目标格的水平相邻格」而不是「上方那格」</h2>
 * <p>夹具的出口射线是<b>水平</b>的（玩家 pitch=0，门对沿 Y 拉开 10 格），因此
 * {@code level.clip} 命中目标格时给出的是 {@code SOUTH}（+Z）面，
 * {@code getClickedPos().relative(SOUTH)} 就是<b>水平相邻</b>的那一格。
 * 换成 {@code UP} 面需要一条从上方射下来的射线，那会把整套映射算术改掉，
 * 而本用例要验的是「作用在哪一格」，与命中面无关，所以断言直接写成
 * {@code target.relative(face)}（由夹具现算，不硬编码）。
 *
 * <h2>夹具与既有交互用例同构</h2>
 * <p>几何逐行照 {@code CrossPortalInteractionGameTest#fixture}：一对 180° 相对、沿 Y 拉开
 * {@value #PAIR_GAP} 格的门（Y 不参与区块键，两扇门与目标格都留在结构自己那一列区块里），
 * 真实 {@code ServerPlayer} + {@code EmbeddedChannel} + {@code NetworkRegistry.configureMockConnection}
 * + 真实 {@code ServerGamePacketListenerImpl}。目标格固定落在
 * {@code base + (1, PAIR_GAP + 1, 0)}，出口射线从 {@code base + (1, PAIR_GAP + 1, 2)} 起沿 -Z 前进，
 * 走 1 格命中目标格的 SOUTH 面。
 *
 * <h2>两条几何变体，各自都自证</h2>
 * <ul>
 *   <li><b>实心方块 / 耐久用例</b>：玩家脚位在平台上表面（{@code base.y}），眼睛 1.62，
 *       出口射线 y = {@code base.y + 11.62}，落在目标格（{@code base.y + 11}）内部
 *       —— 全高实心方块必中。</li>
 *   <li><b>营火用例</b>：营火的外形盒只有 {@code 7/16} 高（{@code CampfireBlock.SHAPE}），
 *       出口射线若停在 11.62 会从它<b>头顶飞过</b>，{@code targetsPos} 直接判否，
 *       用例会以"营火没被点着"这种无法归因的方式失败。所以营火用例把目标行抬到
 *       {@code base.y + 12}、把玩家脚位抬到 {@code base.y + 0.5}（悬空半格、不压平台），
 *       出口射线 y = {@code base.y + 12.12} 正好落在营火盒 {@code [12, 12.4375]} 里。
 *       两个数都由 {@link #CAMPFIRE_ROW} / {@link #CAMPFIRE_FEET} 显式给出，并在
 *       {@link #premise} 里用真实 clip 自证"确实命中营火"。</li>
 * </ul>
 *
 * <h2>为什么每条用例独占一个 batch</h2>
 * <p>{@code CrossPortalDiggingService} / {@code CrossPortalContainerSession} 是<b>进程级静态表</b>，
 * 门表 {@code AeroPortals.links()} 也是全局的；同一 batch 内的 GameTest 并行 tick，
 * 共用 batch 会让这些表互相污染，历史上就是这么稳定翻车的。所以五个用例各占一个 batch
 * （{@code flint1}..{@code flint5}），串行执行。
 *
 * <h2>为什么断言抛 {@link GameTestAssertException} 而不是 {@code AssertionError}</h2>
 * <p>{@code GameTestInfo#tickInternal} / {@code #startTest} 只 {@code catch (Exception)}；
 * {@code AssertionError} 是 {@code Error}，会穿出整个 server tick <b>直接杀掉 GameTestServer</b>，
 * 把其余用例的结果一并带走。{@link GameTestAssertException} 是 {@link RuntimeException}，
 * 会被记成"这一条用例失败"。断言条件本身没有任何放宽。
 *
 * <h2>模板</h2>
 * <p>{@code @GameTest(template = "portal_platform")} 由 NeoForge 按类名加前缀解析成
 * {@code aeroportal:crossportaluseonflintgametest.portal_platform}，资源目录里已有同名 nbt
 * （复制自 {@code crossportalinteractiongametest.portal_platform.nbt}）。少了它会直接
 * {@code IllegalStateException: Missing test structure} 崩掉整个 GameTestServer。
 */
@GameTestHolder("aeroportal")
public class CrossPortalUseOnFlintGameTest {

    /** A 侧宽度轴（+X）。 */
    private static final Vector3d AXIS_W = new Vector3d(1, 0, 0);

    /** 两侧共用的高度轴（+Y）。 */
    private static final Vector3d AXIS_H = new Vector3d(0, 1, 0);

    /** B 侧宽度轴（-X）：法向 = axisW x axisH = -Z，与 A 的 +Z 正面相对。 */
    private static final Vector3d AXIS_W_FLIPPED = new Vector3d(-1, 0, 0);

    private static final double WIDTH = 2.0;
    private static final double HEIGHT = 3.0;

    /** 门对间距（格），沿 Y。理由见类注释（Y 不参与区块键）。 */
    private static final int PAIR_GAP = 10;

    /** 玩家脚位到 A 门面的水平距离（格）。进入距离 2.0 + 出口段 ~1.5 仍在 4.5 内。 */
    private static final double PLAYER_STANDOFF = 2.0;

    /** 目标格相对锚点的横向偏移（格）。 */
    private static final int TARGET_DX = 1;

    /**
     * 实心方块 / 耐久用例的目标行：{@code PAIR_GAP + 1}。
     *
     * <p>脚位在 {@code base.y} 时眼睛 {@code base.y + 1.62}，出口射线 y = {@code base.y + 11.62}，
     * 落在这一行（{@code [11, 12]}）内部。
     */
    private static final int SOLID_ROW = PAIR_GAP + 1;

    /**
     * 营火用例的目标行：{@code PAIR_GAP + 2}。
     *
     * <p>配合 {@link #CAMPFIRE_FEET}（脚位抬 0.5 格）得到出口射线 y = {@code base.y + 12.12}，
     * 落进营火 7/16 高的外形盒（{@code [12, 12.4375]}）。
     */
    private static final int CAMPFIRE_ROW = PAIR_GAP + 2;

    /** 营火用例的脚位抬高（格）：悬空半格，不与平台方块相交（无物理 tick 也不制造碰撞歧义）。 */
    private static final double CAMPFIRE_FEET = 0.5;

    /** 实心方块用例的脚位抬高（格）：站在平台上表面。 */
    private static final double SOLID_FEET = 0.0;

    /** 几何量比较容差。 */
    private static final double EPS = 1.0e-6;

    // ------------------------------------------------------------------ 用例

    /**
     * 核心回归：目标格是<b>实心、不可替换</b>的下界岩，玩家持打火石隔门点它，
     * 火必须落在 {@code target.relative(SOUTH)} 那一格。
     *
     * <p>为什么这条在修复前必红：旧实现把 {@code BlockPlaceContext} 塞进 {@code useOn}，
     * 于是 {@code getClickedPos()} = 相邻格，打火石再 {@code relative(face)} 一次就偏到两格外，
     * {@code canBePlacedAt} 在那个没有支撑的空气格上恒为假，结果是<b>一格火都没有</b>。
     *
     * <p>三条断言缺一不可：
     * <ol>
     *   <li>火出现在 {@code target.relative(SOUTH)}（正确落点）；</li>
     *   <li>被点的目标格<b>保持原样</b>（火不许覆盖被点的方块）；</li>
     *   <li>再往外一格没有火（这是"多偏一格"这条旧缺陷的唯一形状）。</li>
     * </ol>
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "flint1")
    public static void flintIgnitesSolidBlockTopFace(GameTestHelper helper) {
        Fixture fixture = null;
        try {
            Layout layout = layout(helper, SOLID_ROW, SOLID_FEET);
            fixture = fixture(helper, layout, Blocks.NETHERRACK.defaultBlockState(), GameType.SURVIVAL);
            ServerLevel level = helper.getLevel();

            // 前提自证：目标格必须真的"实心且不可替换"，否则 replaceClicked 为真，
            // 新旧两种上下文会收敛到同一格，本用例就测不出差别（假绿）。
            BlockState targetState = level.getBlockState(layout.target());
            check(helper, targetState.is(Blocks.NETHERRACK),
                    "前提：目标格 " + layout.target() + " 应为下界岩，实际 " + targetState);
            check(helper, targetState.canOcclude(),
                    "前提：目标格必须能遮挡（canOcclude=true），实际 " + targetState
                            + "——不可遮挡的方块让 replaceClicked 为假这件事不成立");
            check(helper, !targetState.canBeReplaced(),
                    "前提：目标格必须不可替换（replaceClicked=false 正是修复前必失败的情形），实际 "
                            + targetState);
            check(helper, level.getBlockState(layout.fireCell()).isAir(),
                    "前提：落火那一格必须是空气，实际 " + level.getBlockState(layout.fireCell()));
            BlockHitResult clip = premise(helper, fixture, layout, Blocks.NETHERRACK);

            CrossPortalInteractionService.handle(fixture.player(), interact(fixture, layout, clip));

            BlockState after = level.getBlockState(layout.fireCell());
            check(helper, after.is(Blocks.FIRE),
                    "隔门用打火石没有点着：落火格 " + layout.fireCell() + "（= 目标格 "
                            + layout.target() + " 的 " + clip.getDirection() + " 面相邻格）实际是 " + after
                            + "，期望 minecraft:fire。修复前必红的原因：useOn 拿到的是放置上下文，"
                            + "getClickedPos() 变成相邻格，打火石再 relative(face) 一次就偏到两格外，"
                            + "那里没有支撑、canBePlacedAt 恒为假 → InteractionResult.FAIL，一格火都没有；"
                            + diagnose(helper, fixture, layout));
            check(helper, level.getBlockState(layout.target()).is(Blocks.NETHERRACK),
                    "被点的目标格不许被覆盖：实际 " + level.getBlockState(layout.target())
                            + "（期望仍是下界岩）；" + diagnose(helper, fixture, layout));
            check(helper, !level.getBlockState(layout.fireCell().relative(Direction.SOUTH)).is(Blocks.FIRE),
                    "多偏了一格：落火格再往外一格 " + layout.fireCell().relative(Direction.SOUTH)
                            + " 也出现了火，说明上下文语义仍然错位；" + diagnose(helper, fixture, layout));
            helper.succeed();
        } finally {
            cleanup(fixture);
        }
    }

    /**
     * 营火（{@code LIT=false}）隔门被点着：作用在<b>被点格本身</b>，不是相邻格。
     *
     * <p>这条走的是 {@code BlockState#getToolModifiedState(ctx, FIRESTARTER_LIGHT, false)}
     * 分支（NeoForge 在 {@code IBlockExtension#getToolModifiedState} 里统一实现：
     * {@code CampfireBlock.canLight(state)} 为真时返回 {@code LIT=true} 的状态），
     * 打火石随后 {@code level.setBlock(getClickedPos(), ...)} —— 所以它对
     * {@code getClickedPos()} 的依赖是<b>直接</b>的：旧实现（放置上下文）会把这句写到
     * 相邻的空气格上，营火原地不动、而且空气格里也不会出现营火（{@code setBlock} 不看 canSurvive）。
     *
     * <p>两条断言：营火必须变 {@code LIT=true}，且<b>相邻格不许出现营火</b>
     * （后者是"写到了别处"的唯一可观测形状）。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "flint2")
    public static void flintLightsCampfire(GameTestHelper helper) {
        Fixture fixture = null;
        try {
            Layout layout = layout(helper, CAMPFIRE_ROW, CAMPFIRE_FEET);
            fixture = fixture(helper, layout, Blocks.CAMPFIRE.defaultBlockState()
                    .setValue(CampfireBlock.LIT, Boolean.FALSE), GameType.SURVIVAL);
            ServerLevel level = helper.getLevel();

            BlockState before = level.getBlockState(layout.target());
            check(helper, before.is(Blocks.CAMPFIRE),
                    "前提：目标格 " + layout.target() + " 应为营火，实际 " + before);
            check(helper, !before.getValue(CampfireBlock.LIT),
                    "前提：营火必须是未点燃状态（LIT=false），实际 " + before
                            + "——已点燃时 canLight 为假，本条用例会走不到被验证的分支");
            BlockHitResult clip = premise(helper, fixture, layout, Blocks.CAMPFIRE);

            CrossPortalInteractionService.handle(fixture.player(), interact(fixture, layout, clip));

            BlockState after = level.getBlockState(layout.target());
            check(helper, after.is(Blocks.CAMPFIRE) && after.getValue(CampfireBlock.LIT),
                    "隔门用打火石没有点着营火：目标格 " + layout.target() + " 实际 " + after
                            + "，期望 minecraft:campfire[lit=true]。这条走的是 "
                            + "BlockState#getToolModifiedState(FIRESTARTER_LIGHT)，它作用在 "
                            + "getClickedPos() 本身——拿到放置上下文时 getClickedPos() 会变成相邻格，"
                            + "营火原地不动；" + diagnose(helper, fixture, layout));
            check(helper, !level.getBlockState(layout.fireCell()).is(Blocks.CAMPFIRE),
                    "营火被写到了相邻格 " + layout.fireCell() + "：实际 "
                            + level.getBlockState(layout.fireCell())
                            + "（说明 useOn 的 getClickedPos() 仍然指向相邻格）；"
                            + diagnose(helper, fixture, layout));
            helper.succeed();
        } finally {
            cleanup(fixture);
        }
    }

    /**
     * 音效：隔门点着之后必须<b>恰好</b>收到一条 {@code SoundEvents.FLINTANDSTEEL_USE}。
     *
     * <p>为什么必须挂监听器：打火石两次 {@code level.playSound(player, pos, FLINTANDSTEEL_USE, ...)}
     * 都落在服务端 {@code playSeededSound} 上，而原版 {@code PlayerList#broadcast} 只发给
     * <b>声音所在维度</b>的玩家、并把传入的 player 当 except 排除。跨门链路又取消了客户端预测，
     * 所以"这条声音到底有没有被播"必须由服务端事件本身回答——即
     * {@link PlayLevelSoundEvent.AtPosition}（{@code CrossPortalSoundForwarder} 挂的也是它）。
     *
     * <p>断言"恰好 1 条"而不是">= 1"：多一条意味着两条分支（{@code getToolModifiedState} 与
     * 放置火方块）都被走到，或转发器/方块实现重复播报，两种都是缺陷。
     *
     * <p>额外断言事件里的坐标落在<b>落火格</b>上（{@code playSound(player, blockpos1, ...)} 播的是
     * 被点着的那个方块），把"声音从哪一格发出来"也钉住。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "flint3")
    public static void flintSoundForwarded(GameTestHelper helper) {
        FlintSoundProbe probe = new FlintSoundProbe();
        Fixture fixture = null;
        try {
            Layout layout = layout(helper, SOLID_ROW, SOLID_FEET);
            fixture = fixture(helper, layout, Blocks.NETHERRACK.defaultBlockState(), GameType.SURVIVAL);
            ServerLevel level = helper.getLevel();

            BlockHitResult clip = premise(helper, fixture, layout, Blocks.NETHERRACK);

            // 探针必须在被测动作之前挂上，并清掉夹具搭建期间可能产生的历史事件。
            probe.open();
            probe.clear();

            CrossPortalInteractionService.handle(fixture.player(), interact(fixture, layout, clip));

            // 先自证动作本身成立：火没点着时"没有声音"无从归因。
            check(helper, level.getBlockState(layout.fireCell()).is(Blocks.FIRE),
                    "前置：打火石必须真的点着火，否则音效断言没有意义；落火格 " + layout.fireCell()
                            + " 实际 " + level.getBlockState(layout.fireCell())
                            + "；" + diagnose(helper, fixture, layout));

            List<PlayLevelSoundEvent.AtPosition> events = probe.snapshot();
            check(helper, events.size() == 1,
                    "隔门点一次打火石应恰好产生 1 条 FLINTANDSTEEL_USE 事件，实际 " + events.size()
                            + " 条" + describeSoundEvents(events)
                            + "。0 条 ⇒ 声音根本没进服务端播放链路（玩家实机静音）；"
                            + "≥2 条 ⇒ 两条分支或转发器重复播报；" + diagnose(helper, fixture, layout));

            PlayLevelSoundEvent.AtPosition only = events.get(0);
            check(helper, only.getSound() != null && only.getSound().value() == SoundEvents.FLINTANDSTEEL_USE,
                    "事件的 SoundEvent 不是 FLINTANDSTEEL_USE：" + describeSoundEvent(only));
            check(helper, only.getLevel() == level,
                    "事件应发生在目标维度（本条门对两端同维度 " + level.dimension().location()
                            + "），实际 " + (only.getLevel() == null ? "null"
                            : only.getLevel().dimension().location()));
            check(helper, only.getPosition() != null
                            && BlockPos.containing(only.getPosition()).equals(layout.fireCell()),
                    "音效位置应落在被点着的落火格 " + layout.fireCell() + "，实际 "
                            + only.getPosition() + "（打火石播的是 blockpos1 = getClickedPos().relative(face)）；"
                            + diagnose(helper, fixture, layout));
            helper.succeed();
        } finally {
            cleanup(fixture);
            probe.close();
        }
    }

    /**
     * 生存模式：用一次打火石必须消耗 1 点耐久（{@code damageValue == 1}）。
     *
     * <p>这条守的是"隔门链路不许在耐久上做手脚"：{@code CrossPortalInteractionService#useOnBlock}
     * 的 finally 只复原<b>数量</b>（{@code hasInfiniteMaterials()} 时），刻意不动耐久；
     * 一旦有人"顺手"也把耐久复原，生存玩家就能隔门白嫖打火石。
     *
     * <p>前提三条：玩家确实非创造（{@code hasInfiniteMaterials() == false}）、
     * 手里是完好的打火石（damage 0）、火真的被点着（{@code hurtAndBreak} 只在成功分支里跑）。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "flint4")
    public static void flintSurvivalConsumesDurability(GameTestHelper helper) {
        Fixture fixture = null;
        try {
            Layout layout = layout(helper, SOLID_ROW, SOLID_FEET);
            fixture = fixture(helper, layout, Blocks.NETHERRACK.defaultBlockState(), GameType.SURVIVAL);
            ServerLevel level = helper.getLevel();

            ServerPlayer player = fixture.player();
            check(helper, !player.isCreative() && !player.hasInfiniteMaterials(),
                    "前提：本条用例必须是原版生存语义，实际 gameMode="
                            + player.gameMode.getGameModeForPlayer()
                            + " hasInfiniteMaterials=" + player.hasInfiniteMaterials());
            check(helper, player.getMainHandItem().getDamageValue() == 0,
                    "前提：手里的打火石必须是完好的（damage 0），实际 "
                            + player.getMainHandItem().getDamageValue());
            BlockHitResult clip = premise(helper, fixture, layout, Blocks.NETHERRACK);

            CrossPortalInteractionService.handle(fixture.player(), interact(fixture, layout, clip));

            check(helper, level.getBlockState(layout.fireCell()).is(Blocks.FIRE),
                    "前置：打火石必须真的点着火（hurtAndBreak 只在成功分支里跑），落火格 "
                            + layout.fireCell() + " 实际 " + level.getBlockState(layout.fireCell())
                            + "；" + diagnose(helper, fixture, layout));
            int damage = player.getMainHandItem().getDamageValue();
            check(helper, damage == 1,
                    "生存模式隔门用一次打火石必须消耗 1 点耐久，实际 damageValue=" + damage
                            + "（0 ⇒ 耐久被隔门链路错误复原，玩家可以隔门白嫖打火石；"
                            + ">1 ⇒ 同一次交互被结算了多次）；" + diagnose(helper, fixture, layout));
            helper.succeed();
        } finally {
            cleanup(fixture);
        }
    }

    /**
     * 创造模式：用一次打火石<b>不许</b>掉耐久（{@code damageValue == 0}）。
     *
     * <p>原版 {@code ItemStack#hurtAndBreak} 里 {@code hasInfiniteMaterials()} 直接跳过累加，
     * 所以这条是"隔门链路没有绕开原版耐久语义"的对照面：与上一条合起来，
     * 任意"无条件复原"或"无条件扣耐久"的实现都会有一条变红。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "flint5")
    public static void flintCreativeKeepsDurability(GameTestHelper helper) {
        Fixture fixture = null;
        try {
            Layout layout = layout(helper, SOLID_ROW, SOLID_FEET);
            fixture = fixture(helper, layout, Blocks.NETHERRACK.defaultBlockState(), GameType.CREATIVE);
            ServerLevel level = helper.getLevel();

            ServerPlayer player = fixture.player();
            check(helper, player.isCreative() && player.hasInfiniteMaterials(),
                    "前提：本条用例必须是创造模式（hasInfiniteMaterials=true），实际 gameMode="
                            + player.gameMode.getGameModeForPlayer()
                            + " hasInfiniteMaterials=" + player.hasInfiniteMaterials());
            BlockHitResult clip = premise(helper, fixture, layout, Blocks.NETHERRACK);

            CrossPortalInteractionService.handle(fixture.player(), interact(fixture, layout, clip));

            check(helper, level.getBlockState(layout.fireCell()).is(Blocks.FIRE),
                    "前置：创造模式同样必须点着火，落火格 " + layout.fireCell() + " 实际 "
                            + level.getBlockState(layout.fireCell()) + "；"
                            + diagnose(helper, fixture, layout));
            int damage = player.getMainHandItem().getDamageValue();
            check(helper, damage == 0,
                    "创造模式隔门用打火石不许掉耐久（ItemStack#hurtAndBreak 对 "
                            + "hasInfiniteMaterials 直接跳过累加），实际 damageValue=" + damage
                            + "；" + diagnose(helper, fixture, layout));
            helper.succeed();
        } finally {
            cleanup(fixture);
        }
    }

    // ------------------------------------------------------------------ 夹具

    /**
     * 结构内的固定几何。
     *
     * <p>{@code base} 是"平台上表面上方一格"：{@code GameTestHelper#absolutePos} 的 y 比结构 NBT
     * 的 y 大 1（结构方块摆在西北角下方一格），所以 NBT 里 {@code (1,0,1)} 的平台方块对应
     * {@code absolutePos(1,1,1)}，其上方一格就是 {@code absolutePos(1,2,1)}。
     *
     * @param target   被点的方块（出口射线命中的那一格）
     * @param support  目标格的支撑方块（植物/营火这类需要下方 sturdy 面）
     * @param fireCell 落火格 = {@code target.relative(SOUTH)}：出口射线经过的那一格，
     *                 同时是打火石 {@code getClickedPos().relative(face)} 的落点
     * @param feetY    玩家脚位的绝对 y
     */
    private record Layout(BlockPos base, Vector3d aOrigin, Vector3d bOrigin, BlockPos target,
                          BlockPos support, BlockPos fireCell, double feetY) {
    }

    private static Layout layout(GameTestHelper helper, int targetRow, double feetLift) {
        BlockPos base = helper.absolutePos(new BlockPos(1, 2, 1));
        Vector3d aOrigin = new Vector3d(base.getX(), base.getY(), base.getZ());
        // B 的原点 = A 的原点 + (2, PAIR_GAP, 2)：x 加 2 让 B 的矩形与 A 的横向重合
        // （B 的宽度轴是 -X），z 加 2 把门面挪到结构内的另一侧，y 加 PAIR_GAP 是间距。
        Vector3d bOrigin = new Vector3d(base.getX() + 2.0, base.getY() + PAIR_GAP, base.getZ() + 2.0);
        BlockPos target = base.offset(TARGET_DX, targetRow, 0);
        return new Layout(base, aOrigin, bOrigin, target, target.below(),
                base.offset(TARGET_DX, targetRow, 1), base.getY() + feetLift);
    }

    /** 一套真实玩家 + 一对同维度门 + 已布置好的目标格。{@link #close()} 幂等。 */
    private static final class Fixture {

        private final ServerLevel level;
        private final PortalLinkManager links;
        private final PortalLinkManager.PortalPair pair;
        private final PortalLink link;
        private final ServerPlayer player;
        private final EmbeddedChannel channel;
        private final PortalGeometry source;
        private final PortalGeometry destination;
        private final Layout layout;
        private boolean closed;

        private Fixture(ServerLevel level, PortalLinkManager links, PortalLinkManager.PortalPair pair,
                        ServerPlayer player, EmbeddedChannel channel, PortalGeometry source,
                        PortalGeometry destination, Layout layout) {
            this.level = level;
            this.links = links;
            this.pair = pair;
            this.link = pair.forward();
            this.player = player;
            this.channel = channel;
            this.source = source;
            this.destination = destination;
            this.layout = layout;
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

        /** 把本次用例碰过的方块全部清回空气，并释放假玩家与门记录。幂等。 */
        private void close() {
            if (this.closed) {
                return;
            }
            this.closed = true;
            try {
                restoreBlocks(this.level, this.layout);
            } finally {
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
    }

    /**
     * 搭夹具：布置目标格与落火格的支撑、挂一对门、造一个真实 {@code ServerPlayer}。
     *
     * <p>失败时自己先把已经建好的东西收干净再抛：这个工厂在用例的 try 之外被调用，
     * 调用方拿不到半成品夹具。
     */
    private static Fixture fixture(GameTestHelper helper, Layout layout, BlockState target, GameType gameType) {
        ServerLevel level = helper.getLevel();
        MinecraftServer server = level.getServer();
        PortalLinkManager links = AeroPortals.links();
        check(helper, links != null, "portal link manager not initialised");

        // 前提：目标格必须落在已加载区块里。门对沿 Y 拉开、目标格留在结构足迹内，
        // 就是为了让这句话恒成立（Y 不参与区块键，结构所在区块由 GameTest 强制加载）。
        check(helper, level.isLoaded(layout.target()),
                "前提：目标格所在区块未加载 " + layout.target() + "（夹具几何跑出结构足迹了）");

        // 清出出口射线经过的两格（落火格与其外侧一格），再布置支撑与目标格。
        // 落火格必须是空气：射线起点正落在它的边界上，若那里是实心方块，
        // 原版 clip 会以距离 0 命中它，服务端"必须正好命中上报坐标"就过不去。
        level.setBlockAndUpdate(layout.fireCell().relative(Direction.SOUTH), Blocks.AIR.defaultBlockState());
        level.setBlockAndUpdate(layout.fireCell(), Blocks.AIR.defaultBlockState());
        // 落火格的支撑：火方块 canSurvive 要求下方是 sturdy 面（FireBlock#canSurvive），
        // 否则 BaseFireBlock#canBePlacedAt 恒为假，打火石会直接返回 FAIL——
        // 那样"没点着"就成了夹具缺陷而不是产品缺陷。这一格在射线高度之下，不遮挡射线。
        level.setBlockAndUpdate(layout.fireCell().below(), Blocks.DIRT.defaultBlockState());
        // 目标格的支撑：营火/植物都要求下方 sturdy。
        level.setBlockAndUpdate(layout.support(), Blocks.DIRT.defaultBlockState());
        level.setBlockAndUpdate(layout.target(), target);

        PortalLinkManager.PortalPair pair = links.createPair(
                PortalEndpoint.world(layout.aOrigin(), AXIS_W, AXIS_H, WIDTH, HEIGHT),
                PortalEndpoint.world(layout.bOrigin(), AXIS_W_FLIPPED, AXIS_H, WIDTH, HEIGHT),
                level.dimension(), level.dimension());

        GameProfile profile = new GameProfile(UUID.randomUUID(), "APFlint");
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
            player.setPos(layout.base().getX() + 1.5, layout.feetY(), layout.base().getZ() + PLAYER_STANDOFF);
            // yaw=180 ⇒ 视线 (0,0,-1)；pitch=0 ⇒ 水平。这正是"站在门前正对着门洞"。
            player.setYRot(180.0F);
            player.setXRot(0.0F);
            player.setNoGravity(true);
            player.setDeltaMovement(Vec3.ZERO);
            level.addNewPlayer(player);
            // 原版第一包会带一次隐式位置重置，先跑一次 tick 把这类无关流量吃掉。
            listener.tick();
            if (gameType == GameType.CREATIVE) {
                // 与 /gamemode 同一个方法：GameType#updatePlayerAbilities 会把 abilities.instabuild
                // 置真，ServerPlayer#hasInfiniteMaterials() 读的就是它。
                player.gameMode.changeGameModeForPlayer(GameType.CREATIVE);
            }
            check(helper, player.gameMode.getGameModeForPlayer() == gameType,
                    "前提：夹具玩家的游戏模式必须是 " + gameType + "，实际 "
                            + player.gameMode.getGameModeForPlayer());
            // 手里必须是打火石：第 ④ 步 useOn 读的就是这一格。
            player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.FLINT_AND_STEEL));

            PortalGeometry source = pair.forward().a().resolve(links.frameProvider());
            PortalGeometry destination = pair.forward().b().resolve(links.frameProvider());
            Fixture fixture = new Fixture(level, links, pair, player, channel, source, destination, layout);
            // 夹具自证：几何成立才允许往下走，否则所有"没点着"都无法归因。
            premise(helper, fixture, layout, target.getBlock());
            return fixture;
        } catch (RuntimeException | Error failure) {
            try {
                restoreBlocks(level, layout);
            } finally {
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
            }
            throw failure;
        }
    }

    /** 本次用例碰过的方块一律清回空气（火会蔓延，留着会污染同一服务端的后续用例）。幂等。 */
    private static void restoreBlocks(ServerLevel level, Layout layout) {
        level.setBlockAndUpdate(layout.fireCell().relative(Direction.SOUTH), Blocks.AIR.defaultBlockState());
        level.setBlockAndUpdate(layout.fireCell(), Blocks.AIR.defaultBlockState());
        level.setBlockAndUpdate(layout.fireCell().below(), Blocks.AIR.defaultBlockState());
        level.setBlockAndUpdate(layout.target(), Blocks.AIR.defaultBlockState());
        level.setBlockAndUpdate(layout.support(), Blocks.AIR.defaultBlockState());
    }

    // ------------------------------------------------------------------ 断言 / 自证 / 诊断

    /**
     * 带消息的断言。
     *
     * <p>不直接用 {@code helper.assertTrue}：它的重载在不同版本间不一致（第二个参数有时是
     * "失败前等待的 tick 数"而不是消息）。自己抛异常既能带消息，又不依赖具体重载。
     *
     * <p>抛 {@link GameTestAssertException}（{@link RuntimeException}）而不是 {@code AssertionError}：
     * 后者是 {@code Error}，会穿出整个 server tick 崩掉 GameTestServer。
     */
    private static void check(GameTestHelper helper, boolean condition, String message) {
        if (!condition) {
            throw new GameTestAssertException(message);
        }
    }

    /**
     * 前提自证：目标格状态正确、视线穿过 A 门洞、出口点符合夹具算术、两段距离在预算内、
     * 出口射线正好命中目标格且命中面是 SOUTH。
     *
     * <p>全部用与服务端同一份数学（{@link CrossPortalRay} / {@link CrossPortalReach} / 同一条
     * {@code level.clip}）算出来，所以它证明的是"夹具让服务端可能接受"，
     * 而不是"服务端接受了"——后者由各用例自己的方块断言负责。
     *
     * @return 出口侧的原版方块射线结果（用例用它构造 payload 的命中面与命中点）
     */
    private static BlockHitResult premise(GameTestHelper helper, Fixture fixture, Layout layout,
                                          net.minecraft.world.level.block.Block expectedTarget) {
        ServerLevel level = helper.getLevel();
        check(helper, level.getBlockState(layout.target()).is(expectedTarget),
                "前提：目标格 " + layout.target() + " 应为 " + expectedTarget
                        + "，实际 " + level.getBlockState(layout.target()));

        double reach = reach(fixture);
        Vector3d eye = toVector(fixture.player().getEyePosition());
        CrossPortalRay.Hit hit = premiseAim(helper, fixture, reach);
        check(helper, near(hit.entryDistance(), PLAYER_STANDOFF),
                "前提：眼睛到 A 门面应为 " + PLAYER_STANDOFF + " 格，实际 " + hit.entryDistance());
        // 出口点必须满足刚体映射的三个不变式（用"眼睛坐标"表述，不写死任何格数）。
        check(helper, near(hit.exitPoint().x, eye.x)
                        && near(hit.exitPoint().y, eye.y + PAIR_GAP)
                        && near(hit.exitPoint().z, layout.bOrigin().z),
                "前提：出口点应为 (" + eye.x + ", " + (eye.y + PAIR_GAP) + ", " + layout.bOrigin().z
                        + ")，实际 " + hit.exitPoint() + "（映射或门对朝向变了？）");

        CrossPortalReach.Budget budget = CrossPortalReach.evaluate(eye, hit.entryPoint(), hit.exitPoint(),
                toVector(Vec3.atCenterOf(layout.target())), reach);
        check(helper, budget.ok(), "前提：触及预算不成立 " + describe(budget)
                + "（两段都必须 <= 上限，且两段之和 <= 上限）");

        BlockHitResult clip = clipExit(level, fixture.player(), hit);
        check(helper, clip.getType() == HitResult.Type.BLOCK && clip.getBlockPos().equals(layout.target()),
                "前提：出口射线没有命中目标格 " + layout.target() + "，实际 " + clip.getType()
                        + " @ " + clip.getBlockPos() + "（出口点 " + hit.exitPoint()
                        + " 方向 " + hit.exitDirection() + " 剩余 " + hit.remainingReach() + "）");
        check(helper, clip.getDirection() == Direction.SOUTH,
                "前提：出口射线的命中面应为 SOUTH(+Z)，实际 " + clip.getDirection()
                        + "——落火格是按 target.relative(face) 推的，面变了断言就没有意义");
        return clip;
    }

    /** 用与服务端相同的 maxReach 求一次穿门命中，拿不到就直接失败（说明夹具的瞄准不成立）。 */
    private static CrossPortalRay.Hit premiseAim(GameTestHelper helper, Fixture fixture, double maxReach) {
        Vector3d eye = toVector(fixture.player().getEyePosition());
        Vector3d look = toVector(fixture.player().getLookAngle());
        Optional<CrossPortalRay.Hit> maybe = CrossPortalRay.find(fixture.link(), true,
                fixture.source(), fixture.destination(), eye, look, maxReach);
        check(helper, maybe.isPresent(),
                "前提：视线没有穿过 A 门洞（eye=" + describe(eye) + " look=" + describe(look)
                        + " maxReach=" + maxReach + "）");
        return maybe.get();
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
     * <p>{@code place=false} 是关键：服务端因此走<b>交互</b>分支（{@code interact}），
     * 也就是打火石真正被执行的 {@code useOn} 那一条；{@code true} 会走放置分支，
     * 打火石不是 {@code BlockItem}，整条用例就变成空断言。
     *
     * <p>命中面与命中点都取自前提自证里那次真实 clip，不硬编码：命中面决定
     * {@code getClickedFace()}（也就是落火格的方向），命中点决定朝向敏感方块的细节。
     */
    private static CrossPortalInteractPayload interact(Fixture fixture, Layout layout, BlockHitResult clip) {
        BlockPos pos = layout.target();
        Vec3 location = clip.getLocation();
        return new CrossPortalInteractPayload(fixture.link().id(), true, pos, clip.getDirection(),
                (float) (location.x - pos.getX()), (float) (location.y - pos.getY()),
                (float) (location.z - pos.getZ()), false, false);
    }

    /** 清场：两张按玩家存的静态表 + 门表（门由 {@link Fixture#close()} 负责）。幂等。 */
    private static void cleanup(Fixture fixture) {
        try {
            CrossPortalDiggingService.reset();
            CrossPortalContainerSession.reset();
        } finally {
            if (fixture != null) {
                fixture.close();
            }
        }
    }

    /**
     * 失败诊断串。
     *
     * <p>没有它时"没点着"与"压根没进到服务端校验"在日志里长得一样。这里把服务端校验的每一环
     * 都打出来：门还在不在、目标格与落火格的状态、视线有没有穿过门洞、两段距离与预算、
     * 出口射线的命中格与命中面、玩家姿态与交互距离。
     */
    private static String diagnose(GameTestHelper helper, Fixture fixture, Layout layout) {
        StringBuilder message = new StringBuilder();
        ServerLevel level = helper.getLevel();
        message.append("link=").append(fixture.link().id())
                .append(" alive=").append(AeroPortals.links().get(fixture.link().id()).isPresent())
                .append("；target=").append(layout.target())
                .append(" state=").append(level.getBlockState(layout.target()))
                .append("；fireCell=").append(layout.fireCell())
                .append(" state=").append(level.getBlockState(layout.fireCell()))
                .append("；fireSupport=").append(level.getBlockState(layout.fireCell().below()))
                .append("；eye=").append(describe(toVector(fixture.player().getEyePosition())))
                .append(" look=").append(describe(toVector(fixture.player().getLookAngle())))
                .append(" reach=").append(reach(fixture))
                .append(" gameMode=").append(fixture.player().gameMode.getGameModeForPlayer())
                .append(" hand=").append(fixture.player().getMainHandItem().getItem())
                .append(" damage=").append(fixture.player().getMainHandItem().getDamageValue());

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

    private static String describe(Vector3d vector) {
        return String.format("(%.3f,%.3f,%.3f)", vector.x, vector.y, vector.z);
    }

    private static String describeSoundEvent(PlayLevelSoundEvent.AtPosition event) {
        if (event == null) {
            return "null";
        }
        SoundEvent sound = event.getSound() == null ? null : event.getSound().value();
        return "[" + (sound == null ? "null" : sound.getLocation().toString())
                + " pos=" + event.getPosition() + "]";
    }

    private static String describeSoundEvents(List<PlayLevelSoundEvent.AtPosition> events) {
        List<String> parts = new ArrayList<>();
        for (PlayLevelSoundEvent.AtPosition event : events) {
            parts.add(describeSoundEvent(event));
        }
        return parts.toString();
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

    // ------------------------------------------------------------------ 音效探针

    /**
     * 只统计 {@link SoundEvents#FLINTANDSTEEL_USE} 的 {@link PlayLevelSoundEvent.AtPosition} 探针。
     *
     * <p>为什么要一个类实例而不是 {@code addListener(Class, Consumer)}：NeoForge 的
     * {@code IEventBus#addListener} 返回 {@code void}，lambda 一旦注册就<b>摘不下来</b>；
     * 而 {@code register(Object)} / {@code unregister(Object)} 成对使用才能保证探针不跨用例残留。
     *
     * <p>只读事件的字段，不改任何字段、也不取消事件——它必须对被测链路完全透明
     * （{@code CrossPortalSoundForwarder} 排在 {@code EventPriority.LOWEST}，本探针不参与那条链）。
     */
    public static final class FlintSoundProbe {

        private final List<PlayLevelSoundEvent.AtPosition> events = new ArrayList<>();
        private boolean registered;

        private void open() {
            NeoForge.EVENT_BUS.register(this);
            this.registered = true;
        }

        @SubscribeEvent
        public void onAtPosition(PlayLevelSoundEvent.AtPosition event) {
            if (event == null || event.getSound() == null) {
                return;
            }
            if (event.getSound().value() == SoundEvents.FLINTANDSTEEL_USE) {
                this.events.add(event);
            }
        }

        private void clear() {
            this.events.clear();
        }

        private List<PlayLevelSoundEvent.AtPosition> snapshot() {
            return List.copyOf(this.events);
        }

        /** 幂等：异常路径与 finally 都会调用它。 */
        private void close() {
            if (!this.registered) {
                return;
            }
            this.registered = false;
            try {
                NeoForge.EVENT_BUS.unregister(this);
            } catch (RuntimeException ignored) {
                // 已摘掉/总线正在关停：探针残留只影响本进程内的后续断言，绝不值得把用例带崩
            }
        }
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
