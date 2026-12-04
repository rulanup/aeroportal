package com.aeroportal.gametest;

import com.aeroportal.AeroPortals;
import com.aeroportal.net.CrossPortalDigPayload;
import com.aeroportal.net.DigPhase;
import com.aeroportal.portal.CrossPortalRay;
import com.aeroportal.portal.CrossPortalReach;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalLinkManager;
import com.aeroportal.server.CrossPortalContainerSession;
import com.aeroportal.server.CrossPortalDiggingService;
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
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.network.registration.NetworkRegistry;
import org.joml.Vector3d;

/**
 * 生存模式「隔着门挖对面方块」的<b>掉落物结算</b>：挖穿之后该不该掉东西、掉的是不是那块方块的战利品、
 * 以及工具耐久有没有被真的消耗。
 *
 * <h2>为什么这三条必须是 GameTest 而不是纯 JUnit</h2>
 * <p>{@code CrossPortalDiggingService#finish} 的破坏分支不是自己算掉落的：它把
 * {@code gameMode} 的 level 临时切到目标维度，然后调 {@code ServerPlayerGameMode#destroyBlock}，
 * 由原版一手包办「按工具结算掉落 / 扣耐久 / 统计 / 音效」。这条语义<b>只能</b>用真实
 * {@link ServerLevel} + 真实 {@link ServerPlayer} 才能验证——纯 JUnit 里既没有
 * {@code ServerPlayerGameMode}，也没有会被 {@code Block#popResource} 落进实体表的
 * {@link ItemEntity}。任何一个「改成 {@code level.destroyBlock(pos, false)} 更省事」的重构都会
 * 让方块照碎、掉落照丢，只有本类能抓住。
 *
 * <h2>三条用例各自证什么（缺一条就会变成假绿）</h2>
 * <ol>
 *   <li>{@link #survivalBreakDropsItem}：<b>正向</b>。生存玩家持钻石镐（{@code canHarvestBlock} 为真）
 *       挖穿石头后，目标格附近必须出现 {@link ItemEntity}，且掉的是石头该掉的东西（{@code minecraft:cobblestone}）。
 *       少了它，「没有掉落物」这条断言在任何实现下都能过。</li>
 *   <li>{@link #emptyHandBreakProducesNoDrop}：<b>对照</b>。同一个夹具、同一格石头、同一套包，
 *       只把手里的镐换成空手（{@code canHarvestBlock} 为假）。方块必须照样变空气，但<b>一件东西都不掉</b>。
 *       两条一起看才证明「按工具结算」真的生效，而不是无条件掉/无条件不掉：
 *       无条件掉 → 本条红；无条件不掉 → 第 1 条红。</li>
 *   <li>{@link #toolDurabilityConsumed}：钻石镐挖完一块石头后主手 {@code getDamageValue() > 0}。
 *       这条盯的是「{@code destroyBlock} 而不是 {@code level.destroyBlock}」——后者用空工具结算，
 *       方块会碎、会掉东西（若实现自己补掉落），但<b>耐久一分不扣</b>，玩家可以无限隔门挖。</li>
 * </ol>
 *
 * <h2>时间闸：为什么空手那条要等上百 tick</h2>
 * <p>{@code CrossPortalDiggingService#finish} 的时间闸是
 * {@code elapsed + TIME_GATE_TOLERANCE_TICKS(5) < breakTicks} 就<b>拒绝但保留会话</b>，
 * 而 {@code breakTicks} 由 {@code estimateBreakTicks} 用原版 {@code getDestroyProgress} 反推：
 * 夹具里的假玩家是 {@code noGravity}、没有落地，{@code Player#getDestroySpeed} 里那条
 * {@code !onGround() ⇒ /5} 的惩罚对它恒生效，于是空手挖石头（硬度 1.5、无正确工具 ⇒ 除数 100）
 * 的估算被夹到上限 {@link #MAX_BREAK_TICKS}(200)，钻石镐则是 30 上下。
 * <p>所以「空手」那条不能像钻石镐那样 60 tick 就发 FINISH——那一发只会被闸挡回去（会话还在），
 * 断言就会以「方块还是石头」红掉，而这是夹具的时序问题，不是产品的 bug。
 * 这里<b>照抄真实客户端的收敛方式</b>：过了 {@code breakTicks} 之后每 4 tick 重发一次 FINISH，
 * 直到目标变空或超出窗口。重发序列的第一发由 {@link #expectedBreakTicks} 现算，不写死数字。
 *
 * <h2>为什么每个用例都带独立的 {@code batch}</h2>
 * <p>{@code CrossPortalDiggingService.SESSIONS} 与 {@code CrossPortalContainerSession} 都是
 * <b>进程级静态表</b>，而同一 batch 内的 GameTest 是并行 tick 的。共享 batch 会让两条用例互相
 * 覆盖会话（按玩家 UUID 索引，但 {@code activeSessions()} 是全局计数），断言全部失去意义。
 * 每个用例一个 batch ⇒ 串行执行 ⇒ 计数与掉落物可复现。
 *
 * <h2>模板</h2>
 * <p>{@code @GameTest(template = "portal_platform")} 由 NeoForge 按类名加前缀解析成
 * {@code aeroportal:crossportaldigdropsgametest.portal_platform}，资源目录里已有同名 nbt
 * （5x5x5 的石台）。少了它会直接 {@code IllegalStateException: Missing test structure} 崩掉整个
 * GameTestServer。
 *
 * <h2>清场纪律</h2>
 * <p>每个用例的所有退出路径（含延时回调里的断言失败）都走 {@link #teardown}：
 * {@code CrossPortalDiggingService.reset()} + {@code CrossPortalContainerSession.reset()} +
 * {@code links.removePair} + 把改过的方块清回空气 + 清掉落物。
 * 断言失败是从 {@code runAfterDelay} 回调里冒到 server tick 的，会直接崩服，
 * 所以清场必须挂在<b>最后一个</b>回调的 finally 上（{@link #guarded} 再兜一层）。
 */
@GameTestHolder("aeroportal")
public class CrossPortalDigDropsGameTest {

    private static final Vector3d AXIS_W = new Vector3d(1, 0, 0);
    private static final Vector3d AXIS_H = new Vector3d(0, 1, 0);

    /** 门矩形尺寸：局部 u∈[0,WIDTH]、v∈[0,HEIGHT]，法向 = axisW x axisH = +Z。 */
    private static final double WIDTH = 2.0;
    private static final double HEIGHT = 3.0;

    /** 出口门沿 +X 平移的格数：把目标格送出结构足迹，避开屏障环与平台本身。 */
    private static final int PAIR_OFFSET_X = 16;

    /** 眼睛到入口门面的距离（格）。与出口段 1.5 相加 = 3.0，仍在 {@code MAX_BLOCK_REACH}=4.5 内。 */
    private static final double ENTRY_DISTANCE = 1.5;

    /** 眼睛在门矩形里的纵向位置：1.5 落在 [0,3] 中段，避开上下边界。 */
    private static final double EYE_V = 1.5;

    /** 眼睛在门矩形里的横向位置：出口 {@code u'=0.5} ⇒ 目标列 = B.x，落在方块中心线上。 */
    private static final double EYE_U = 1.5;

    /**
     * 服务端 {@code Session#accepts} 用「>= 登记值」语义，所以重发包的序号只增不减。
     * 登记值取 1，后续每一发包 +1，与真实客户端一致。
     */
    private static final int START_SEQUENCE = 1;

    /**
     * 测试自建的区块票据类型。
     *
     * <p>出口格在结构 16 格开外，冷世界里未必在 {@code GameTestServer#forceLoadChunks} 的足迹内，
     * {@code validate()} 的 {@code target.isLoaded(pos)} 为假就会静默丢包。两参
     * {@code TicketType.create(name, comparator)} 的 timeout 是 0（永不过期），比
     * {@code TicketType.PORTAL} 的 300 tick 超时更可控；比较器与 {@code PLAYER}/{@code FORCED} 一致。
     */
    private static final TicketType<ChunkPos> DROPS_TICKET =
            TicketType.create("aeroportal_gametest_dig_drops", Comparator.comparingLong(ChunkPos::toLong));

    /**
     * {@code estimateBreakTicks} 的上下限镜像（{@code CrossPortalDiggingService} 里的私有常量）。
     *
     * <p>只用于<b>排布延时</b>：把 FINISH 排到时间闸一定放行的 tick 上，不参与任何断言判定。
     */
    private static final int MIN_BREAK_TICKS = 1;
    private static final int MAX_BREAK_TICKS = 200;

    /** 掉落物的搜索半径（格）：与清场用同一个量级，目标格正下方就是落点。 */
    private static final double DROP_SEARCH_RADIUS = 2.0;

    // ------------------------------------------------------------------ 用例

    /**
     * 正向：生存玩家持钻石镐隔门挖穿石头，必须掉出石头该掉的东西。
     *
     * <p>三个断言缺一不可：
     * <ul>
     *   <li>会话确实登记上了 —— 否则说明夹具的射线/预算前提不成立，后面两条断言都在验证一个
     *       根本没进过服务端的场景；</li>
     *   <li>目标格变空气 —— 证明破坏真的发生了（否则「没有掉落物」无从谈起）；</li>
     *   <li>目标格附近至少一个 {@link ItemEntity}，且是 {@code minecraft:cobblestone}
     *       —— 这才是「按工具结算」的证据。石头的战利品表就是掉圆石，
     *       掉别的东西意味着结算走的不是原版 {@code playerDestroy}。</li>
     * </ul>
     */
    @GameTest(template = "portal_platform", timeoutTicks = 160, batch = "digdrops1")
    public static void survivalBreakDropsItem(GameTestHelper helper) {
        Fixture f = fixture(helper, new ItemStack(Items.DIAMOND_PICKAXE));
        try {
            f.send(DigPhase.START, START_SEQUENCE);
            check(helper, CrossPortalDiggingService.activeSessions() == 1,
                    "START 之后必须有且只有一条会话，实际 " + CrossPortalDiggingService.activeSessions()
                            + "（为 0 说明 validate 丢了包，夹具前提不成立，本用例的掉落断言全部无意义）");
            check(helper, f.targetState().is(Blocks.STONE),
                    "START 只登记会话，不许动方块，实际 " + f.targetState());

            // 60 tick 是「最坏情况也一定过闸」的保守值：钻石镐挖石头在夹具里（假玩家悬空，
            // getDestroySpeed 吃 /5 惩罚）估算约 30 tick，60 之后必然满足 elapsed + 5 >= breakTicks。
            helper.runAfterDelay(60, guarded(f, () -> f.send(DigPhase.FINISH, START_SEQUENCE + 1)));
            helper.runAfterDelay(70, guarded(f, () -> {
                try {
                    check(helper, CrossPortalDiggingService.activeSessions() == 0,
                            "FINISH 之后会话必须出表，实际还剩 " + CrossPortalDiggingService.activeSessions());
                    check(helper, f.targetState().isAir(),
                            "生存模式隔门挖穿石头必须让目标格变空气，实际 " + f.targetState()
                                    + "（方块还在 ⇒ FINISH 被时间闸/重校验丢掉了，掉落断言无从谈起）");

                    List<ItemEntity> drops = f.drops();
                    check(helper, !drops.isEmpty(),
                            "生存模式持钻石镐挖石头必须掉落物品，实际目标格 " + f.target
                                    + " 附近 " + DROP_SEARCH_RADIUS + " 格内一件都没有"
                                    + "（走 level.destroyBlock(pos,false) 或用空工具结算就会出现这种「方块碎了但不掉东西」）");
                    check(helper, anyDropIsCobblestone(drops),
                            "掉落物不是石头该掉的东西：实际 " + describeDrops(drops)
                                    + "（石头的战利品表是 minecraft:cobblestone；掉别的说明结算没走原版 playerDestroy）");
                    helper.succeed();
                } finally {
                    teardown(f);
                }
            }));
        } catch (RuntimeException | Error failure) {
            teardown(f);
            throw failure;
        }
    }

    /**
     * 对照：同一个夹具、同一格石头、同一套包，只把钻石镐换成空手。
     *
     * <p>空手挖石头 {@code canHarvestBlock} 为假，原版 {@code ServerPlayerGameMode#destroyBlock}
     * 走 {@code removeBlock(pos, false)} ⇒ 方块消失但<b>不调用</b> {@code playerDestroy}，
     * 于是「方块变空气 + 零掉落」这一对必须同时成立。这条用例的判别力全在
     * {@link #survivalBreakDropsItem} 上：两条一起看，才排除「无条件掉」与「无条件不掉」两种实现。
     *
     * <p><b>为什么要重发 FINISH：</b>见类注释「时间闸」一节。空手挖石头的估算被夹到 200 tick，
     * 单独一发 FINISH 无论排多晚都只能赌；这里按真实客户端的做法，过闸后每 4 tick 重发一次，
     * 第一发的时间由 {@link #expectedBreakTicks} 现算（与服务端同一公式、同一把尺子）。
     *
     * <p><b>为什么这条不会假绿：</b>先断言「方块变空气」再断言「没有掉落物」。夹具一旦失效
     * （射线没穿过门洞、出口格没加载），方块就不会碎，第一条断言立刻红——不会出现
     * 「什么都没发生，所以没有掉落物，所以通过」。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 320, batch = "digdrops2")
    public static void emptyHandBreakProducesNoDrop(GameTestHelper helper) {
        Fixture f = fixture(helper, ItemStack.EMPTY);
        try {
            f.send(DigPhase.START, START_SEQUENCE);
            check(helper, CrossPortalDiggingService.activeSessions() == 1,
                    "START 之后必须有会话，实际 " + CrossPortalDiggingService.activeSessions()
                            + "（为 0 说明夹具前提不成立，本用例退化成空断言）");
            check(helper, f.player.getMainHandItem().isEmpty(),
                    "前提：本用例必须空手，实际主手是 " + f.player.getMainHandItem());

            // 与服务端 estimateBreakTicks 同一公式：用于把第一发 FINISH 排在闸一定放行的 tick 上。
            int breakTicks = expectedBreakTicks(f);
            int firstFinish = breakTicks + 8;
            int lastFinish = breakTicks + 48;
            for (int delay = firstFinish; delay <= lastFinish; delay += 4) {
                final int at = delay;
                final int sequence = START_SEQUENCE + 1 + (at - firstFinish) / 4;
                helper.runAfterDelay(at, guarded(f, () -> f.send(DigPhase.FINISH, sequence)));
            }
            helper.runAfterDelay(lastFinish + 10, guarded(f, () -> {
                try {
                    check(helper, f.targetState().isAir(),
                            "空手也必须能把石头挖穿（原版 destroyBlock 的 removeBlock 不看 canHarvestBlock），实际 "
                                    + f.targetState() + "；估算 breakTicks=" + breakTicks
                                    + "，FINISH 重发窗口 [" + firstFinish + "," + lastFinish + "]"
                                    + "，会话=" + CrossPortalDiggingService.activeSessions());
                    List<ItemEntity> drops = f.drops();
                    check(helper, drops.isEmpty(),
                            "空手挖石头不能掉任何东西（canHarvestBlock 为假 ⇒ 原版不调 playerDestroy），实际掉了 "
                                    + describeDrops(drops)
                                    + "；这说明掉落是无条件补的，而不是按工具结算的");
                    helper.succeed();
                } finally {
                    teardown(f);
                }
            }));
        } catch (RuntimeException | Error failure) {
            teardown(f);
            throw failure;
        }
    }

    /**
     * 工具耐久：钻石镐隔门挖完一块石头后，主手物品的 {@code getDamageValue()} 必须大于 0。
     *
     * <p>这条盯的是破坏入口选对了没有：{@code ServerPlayerGameMode#destroyBlock} 的生存分支里有
     * {@code itemstack.mineBlock(level, state, pos, player)}，1.21 的实现落在
     * {@code Item#mineBlock}：读 {@code DataComponents.TOOL} 的 {@code damagePerBlock()}（钻石级为 1），
     * 再 {@code ItemStack#hurtAndBreak(amount, entity, EquipmentSlot.MAINHAND)}。
     * 换成 {@code level.destroyBlock(pos, false)} 就没有这一步——方块照碎、掉落可以自己补，
     * 但玩家可以无限隔门挖，工具永远不坏。
     *
     * <p><b>关于「镐没有耐久」的降级说明：</b>不需要降级。夹具是原版生存玩家
     * （{@code gameMode} 不是创造），{@code Items.DIAMOND_PICKAXE} 是有耐久物品（1561），
     * {@code setItemInHand} 给的是全新栈（damage 必须为 0），于是「挖完 damage > 0」有唯一解。
     * 若把夹具改成创造玩家，{@code destroyBlock} 会走 {@code isCreative()} 分支
     * （只 {@code removeBlock}，不调 {@code mineBlock}），damage 保持 0 ⇒ 本用例会红而不是静默变绿。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 160, batch = "digdrops3")
    public static void toolDurabilityConsumed(GameTestHelper helper) {
        Fixture f = fixture(helper, new ItemStack(Items.DIAMOND_PICKAXE));
        try {
            ItemStack tool = f.player.getMainHandItem();
            check(helper, tool.is(Items.DIAMOND_PICKAXE), "前提：主手必须是钻石镐，实际 " + tool);
            check(helper, tool.getDamageValue() == 0,
                    "前提：新造的钻石镐 damage 必须为 0，实际 " + tool.getDamageValue());
            check(helper, tool.isDamageableItem(),
                    "前提：钻石镐必须是有耐久物品（否则本用例无法验证耐久消耗）");

            f.send(DigPhase.START, START_SEQUENCE);
            check(helper, CrossPortalDiggingService.activeSessions() == 1,
                    "START 之后必须有会话，实际 " + CrossPortalDiggingService.activeSessions());

            helper.runAfterDelay(60, guarded(f, () -> f.send(DigPhase.FINISH, START_SEQUENCE + 1)));
            helper.runAfterDelay(70, guarded(f, () -> {
                try {
                    check(helper, f.targetState().isAir(),
                            "前置：方块必须真的被挖掉（否则谈不上扣耐久），实际 " + f.targetState());
                    int damage = f.player.getMainHandItem().getDamageValue();
                    check(helper, damage > 0,
                            "隔门挖穿一块石头后钻石镐必须掉耐久，实际 damage=" + damage
                                    + "（走 level.destroyBlock(pos,false) 或用空工具结算就不会扣耐久，"
                                    + "玩家可以无限隔门挖）");
                    helper.succeed();
                } finally {
                    teardown(f);
                }
            }));
        } catch (RuntimeException | Error failure) {
            teardown(f);
            throw failure;
        }
    }

    // ------------------------------------------------------------------ 夹具

    /** 带消息的断言；不直接用 {@code helper.assertTrue}（它的重载在不同版本间不一致）。 */
    private static void check(GameTestHelper helper, boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static Vector3d center(BlockPos pos) {
        return new Vector3d(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
    }

    /**
     * 建一对同维度门 + 一个真实 {@link ServerPlayer} + 一个合法的挖掘目标，并把目标格下方垫实。
     *
     * <p>逐行照 {@code CrossPortalDiggingGameTest#fixture} 搭：真实 {@code ServerPlayer} +
     * {@code EmbeddedChannel} + {@code NetworkRegistry.configureMockConnection} + 真实
     * {@code ServerGamePacketListenerImpl} + {@code addNewPlayer} + 一次 {@code listener.tick()} 吃掉
     * 首包的隐式位置重置。不伪造玩家身份，只替换网络传输。
     *
     * <p><b>与挖掘夹具的唯一差别：目标格下方垫一块石头。</b>目标格在结构 16 格开外，
     * 那里没有平台，掉落物会一直往下掉；垫一层实心方块后 {@link ItemEntity} 落在目标格正下方一格，
     * 无论断言排在 FINISH 之后几个 tick，都稳稳落在 {@link #DROP_SEARCH_RADIUS} 的搜索盒里。
     * 这块垫底方块在 {@link #teardown} 里清回空气。
     *
     * <p>构造过程中任何一步失败（含前提断言）都会先把自己造出来的东西拆干净再抛出，
     * 否则一次失败的构造会把门记录、假玩家和掉落物留在同一个服务端里污染后面的用例。
     */
    private static Fixture fixture(GameTestHelper helper, ItemStack hand) {
        ServerLevel level = helper.getLevel();
        MinecraftServer server = level.getServer();
        PortalLinkManager links = AeroPortals.links();
        check(helper, links != null, "portal link manager not initialised");

        BlockPos base = helper.absolutePos(new BlockPos(1, 1, 1));
        int ax = base.getX();
        int ay = base.getY();
        int az = base.getZ();
        int bx = ax + PAIR_OFFSET_X;

        PortalLinkManager.PortalPair pair = links.createPair(
                PortalEndpoint.world(new Vector3d(ax, ay, az), AXIS_W, AXIS_H, WIDTH, HEIGHT),
                PortalEndpoint.world(new Vector3d(bx, ay, az), AXIS_W, AXIS_H, WIDTH, HEIGHT),
                level.dimension(), level.dimension());

        BlockPos target = targetFor(bx, ay, az);
        ChunkPos targetChunk = new ChunkPos(target.getX() >> 4, target.getZ() >> 4);

        ServerPlayer player = null;
        EmbeddedChannel channel = null;
        try {
            // 出口格可能落在结构之外的相邻区块：显式加载 + 自建票据，再放一个"探针方块"自证前提
            level.getChunk(targetChunk.x, targetChunk.z);
            level.getChunkSource().addRegionTicket(DROPS_TICKET, targetChunk, 2, targetChunk);
            // 出口点到目标方块之间的那一格必须空气：射线起点正落在它的最小边界上，
            // 若那格是实心方块，原版 clip 会以距离 0 命中它，"必须正好命中上报坐标"就过不去
            level.setBlockAndUpdate(target.offset(0, 0, -1), Blocks.AIR.defaultBlockState());
            level.setBlockAndUpdate(target.below(), Blocks.STONE.defaultBlockState());
            level.setBlockAndUpdate(target, Blocks.STONE.defaultBlockState());
            check(helper, level.isLoaded(target) && level.getBlockState(target).is(Blocks.STONE),
                    "前提：目标方块必须落在已加载区块里，否则 validate 的 isLoaded 会静默丢包，实际 "
                            + level.getBlockState(target) + " loaded=" + level.isLoaded(target));

            GameProfile profile = new GameProfile(UUID.randomUUID(), "APDigDrops");
            player = new ServerPlayer(server, level, profile, ClientInformation.createDefault());
            RecordingConnection connection = new RecordingConnection();
            channel = new EmbeddedChannel(connection);
            // 模拟一个完成协商的 modded 客户端，避免真实追踪包在 checkPacket 处失败
            NetworkRegistry.configureMockConnection(connection);
            ServerGamePacketListenerImpl listener = new ServerGamePacketListenerImpl(server, connection, player,
                    CommonListenerCookie.createInitial(profile, false));
            level.addNewPlayer(player);
            listener.tick();
            connection.packets.clear();

            // 先定眼位、再反推脚位：getEyeHeight() 是运行时字段，硬编码 1.62 会让前提随版本漂移
            double eyeY = ay + EYE_V;
            player.setPos(ax + EYE_U, eyeY - player.getEyeHeight(), az + ENTRY_DISTANCE);
            player.setYRot(180.0F);   // yaw 180 = 朝 -Z，正对门面法向 +Z 的背面
            player.setXRot(0.0F);     // 水平视线，v 才等于 EYE_V
            player.setNoGravity(true);
            player.setDeltaMovement(0.0, 0.0, 0.0);
            player.setItemInHand(InteractionHand.MAIN_HAND, hand);

            // 掉落物只在生存模式的 destroyBlock 生存分支里结算：夹具必须是原版生存玩家。
            check(helper, !player.gameMode.isCreative() && !player.isSpectator(),
                    "前提：本测试要求原版生存破坏语义，实际 gameMode="
                            + player.gameMode.getGameModeForPlayer() + " spectator=" + player.isSpectator());

            Fixture fixture = new Fixture(level, links, pair, player, channel, target, targetChunk);
            assertAimPremise(helper, fixture);
            return fixture;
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
                        level.getChunkSource().removeRegionTicket(DROPS_TICKET, targetChunk, 2, targetChunk);
                        level.setBlockAndUpdate(target, Blocks.AIR.defaultBlockState());
                        level.setBlockAndUpdate(target.below(), Blocks.AIR.defaultBlockState());
                        level.setBlockAndUpdate(target.offset(0, 0, -1), Blocks.AIR.defaultBlockState());
                        discardDrops(level, target);
                    }
                }
            }
            throw failure;
        }
    }

    /**
     * 目标方块：入口 {@code u=1.5} 经 {@code (u,v,d) -> (width-u, v, -d)} 映射成出口 {@code u'=0.5}，
     * 落在 {@code B.x} 那一列的中心线上；出口 v=1.5 落在 {@code B.y+1} 那一行；沿 +Z 前进 1 格。
     */
    private static BlockPos targetFor(int bx, int by, int bz) {
        double exitU = WIDTH - EYE_U;
        int column = bx + (int) Math.floor(exitU);
        return new BlockPos(column, by + 1, bz + 1);
    }

    /**
     * 自证几何前提：视线真的穿过门洞、出口点落在出口门面上、出口射线正好命中目标格、两段预算都成立。
     *
     * <p>这几条正是 {@code validate()} 里最容易「静默丢包」的地方。少了这段自证，一次前提回归会
     * 表现成「三条用例都说方块没变 / 没有掉落物」，而不是一条能直接读出原因的失败。
     */
    private static void assertAimPremise(GameTestHelper helper, Fixture f) {
        Vec3 eye = f.player.getEyePosition();
        Vec3 look = f.player.getLookAngle();
        PortalGeometry src = f.pair.forward().a().resolve(f.links.frameProvider());
        PortalGeometry dst = f.pair.forward().b().resolve(f.links.frameProvider());
        Optional<CrossPortalRay.Hit> found = CrossPortalRay.find(f.pair.forward(), true, src, dst,
                new Vector3d(eye.x, eye.y, eye.z), new Vector3d(look.x, look.y, look.z),
                CrossPortalReach.MAX_BLOCK_REACH);
        check(helper, found.isPresent(),
                "前提：视线没有穿过门洞（eye=" + eye + " look=" + look + "），任何包都会被 validate 静默丢弃");
        CrossPortalRay.Hit hit = found.get();
        check(helper, Math.abs(hit.entryDistance() - ENTRY_DISTANCE) < 1e-6,
                "前提：眼睛到门面的距离应为 " + ENTRY_DISTANCE + "，实际 " + hit.entryDistance());
        check(helper, Math.abs(dst.signedDistance(hit.exitPoint())) < 1e-6,
                "前提：出口点必须落在出口门平面上，实际有符号距离 " + dst.signedDistance(hit.exitPoint()));
        Vector3d exitLocal = dst.toLocal(hit.exitPoint());
        check(helper, dst.containsLocal(exitLocal.x, exitLocal.y),
                "前提：出口点必须落在出口门矩形内，实际局部坐标 " + exitLocal);
        Vec3 rayFrom = new Vec3(hit.exitPoint().x, hit.exitPoint().y, hit.exitPoint().z);
        Vec3 rayTo = rayFrom.add(hit.exitDirection().x * hit.remainingReach(),
                hit.exitDirection().y * hit.remainingReach(), hit.exitDirection().z * hit.remainingReach());
        net.minecraft.world.phys.BlockHitResult exitHit = f.level.clip(
                new net.minecraft.world.level.ClipContext(rayFrom, rayTo,
                        net.minecraft.world.level.ClipContext.Block.OUTLINE,
                        net.minecraft.world.level.ClipContext.Fluid.NONE, f.player));
        check(helper, exitHit.getType() == net.minecraft.world.phys.HitResult.Type.BLOCK
                        && exitHit.getBlockPos().equals(f.target),
                "前提：出口侧射线必须正好命中目标格 " + f.target + "，实际 " + exitHit.getBlockPos()
                        + " type=" + exitHit.getType() + "；出口点 " + hit.exitPoint()
                        + " 方向 " + hit.exitDirection() + " 剩余 " + hit.remainingReach());
        CrossPortalReach.Budget budget = CrossPortalReach.evaluate(
                new Vector3d(eye.x, eye.y, eye.z), hit.entryPoint(), hit.exitPoint(), center(f.target),
                CrossPortalReach.MAX_BLOCK_REACH);
        check(helper, budget.ok(), "前提：触及预算不成立 entry=" + budget.entryDistance()
                + " exit=" + budget.exitDistance() + " limit=" + budget.limit());
    }

    /**
     * 与服务端 {@code estimateBreakTicks} 完全同一公式（{@code getDestroyProgress} 的倒数 + 夹取）。
     *
     * <p>只在测试里用来<b>排布延时</b>，不参与任何断言：服务端在 START 时用同一份输入
     * （同一个 {@code ServerLevel}、同一个 {@code ServerPlayer}、同一格方块）算出同一个值，
     * 于是「第一发 FINISH 排在闸放行之后」这件事是可推导的，而不是靠猜。
     * 公式若在服务端漂移，这条会退化成「FINISH 全被闸挡回 ⇒ 方块还是石头」这种可读的失败，
     * 而不是随机的绿/红。
     */
    private static int expectedBreakTicks(Fixture f) {
        BlockState state = f.level.getBlockState(f.target);
        float progress = state.getDestroyProgress(f.player, f.level, f.target);
        int ticks;
        if (!(progress > 0.0F)) {
            ticks = MAX_BREAK_TICKS;
        } else if (progress >= 1.0F) {
            ticks = MIN_BREAK_TICKS;
        } else {
            ticks = (int) Math.ceil(1.0 / Math.max(1e-4, progress));
        }
        return Math.min(MAX_BREAK_TICKS, Math.max(MIN_BREAK_TICKS, ticks));
    }

    private static boolean anyDropIsCobblestone(List<ItemEntity> drops) {
        for (ItemEntity drop : drops) {
            if (drop.getItem().is(Items.COBBLESTONE)) {
                return true;
            }
        }
        return false;
    }

    private static String describeDrops(List<ItemEntity> drops) {
        if (drops.isEmpty()) {
            return "[]";
        }
        StringBuilder text = new StringBuilder("[");
        for (int i = 0; i < drops.size(); i++) {
            if (i > 0) {
                text.append(", ");
            }
            ItemStack stack = drops.get(i).getItem();
            text.append(stack.isEmpty() ? "<empty>" : stack.getItem().toString() + "x" + stack.getCount())
                    .append('@').append(drops.get(i).blockPosition());
        }
        return text.append(']').toString();
    }

    private static void discardDrops(ServerLevel level, BlockPos around) {
        for (ItemEntity drop : level.getEntitiesOfClass(ItemEntity.class,
                new AABB(around).inflate(DROP_SEARCH_RADIUS * 2.0))) {
            drop.discard();
        }
    }

    /**
     * 全量清场：两张按玩家存的静态表 + 门记录 + 改过的方块 + 掉落物 + 假玩家 + 网络通道。
     *
     * <p>幂等：延时回调里的 finally 与 {@link #guarded} 的失败路径可能各调一次，
     * {@code removePair} 第二次返回 0、{@code discard} 第二次是空操作、{@code close} 有 closed 标志。
     *
     * <p>清掉落物用比断言更宽的盒子（{@link #DROP_SEARCH_RADIUS} 的两倍）：
     * 断言只关心目标格附近有没有东西，清场则要求这一片干净，别把 ItemEntity 留给后续用例。
     */
    private static void teardown(Fixture f) {
        try {
            CrossPortalDiggingService.reset();
        } finally {
            try {
                CrossPortalContainerSession.reset();
            } finally {
                if (f != null) {
                    try {
                        f.links.removePair(f.pair.pairId());
                    } finally {
                        try {
                            f.clearWorld();
                        } finally {
                            f.close();
                        }
                    }
                }
            }
        }
    }

    /**
     * 延时回调的「失败也清场」包装。
     *
     * <p>GameTest 的延时序列在某一步抛异常后不会继续，挂在最后一步的清场回调就永远不执行；
     * 这里把清场提前到异常路径上，保证失败用例不会把门、会话、方块或掉落物留给下一个用例。
     */
    private static Runnable guarded(Fixture f, Runnable body) {
        return () -> {
            try {
                body.run();
            } catch (RuntimeException | Error failure) {
                try {
                    teardown(f);
                } catch (RuntimeException | Error cleanupFailure) {
                    failure.addSuppressed(cleanupFailure);
                }
                throw failure;
            }
        };
    }

    /** 一次挖掘夹具的全部句柄；{@code clearWorld()} 收方块与掉落物，{@code close()} 只收玩家与网络通道。 */
    private static final class Fixture {

        private final ServerLevel level;
        private final PortalLinkManager links;
        private final PortalLinkManager.PortalPair pair;
        private final ServerPlayer player;
        private final EmbeddedChannel channel;
        private final BlockPos target;
        private final ChunkPos targetChunk;
        private boolean closed;

        private Fixture(ServerLevel level, PortalLinkManager links, PortalLinkManager.PortalPair pair,
                        ServerPlayer player, EmbeddedChannel channel, BlockPos target, ChunkPos targetChunk) {
            this.level = level;
            this.links = links;
            this.pair = pair;
            this.player = player;
            this.channel = channel;
            this.target = target;
            this.targetChunk = targetChunk;
        }

        /** 走网络层最终调用的那个方法，而不是另造一条客户端路径。 */
        private void send(DigPhase phase, int sequence) {
            CrossPortalDiggingService.handle(player, new CrossPortalDigPayload(pair.forward().id(), true,
                    target, Direction.NORTH, phase, sequence));
        }

        private BlockState targetState() {
            return level.getBlockState(target);
        }

        /** 目标格附近的掉落物：与服务端 {@code Block#popResource} 的落点同在一个区块里。 */
        private List<ItemEntity> drops() {
            return level.getEntitiesOfClass(ItemEntity.class, new AABB(target).inflate(DROP_SEARCH_RADIUS));
        }

        /** 目标方块、垫底方块、射线起点那一格、掉落物一起清掉，并释放自建票据。 */
        private void clearWorld() {
            level.getChunkSource().removeRegionTicket(DROPS_TICKET, targetChunk, 2, targetChunk);
            level.setBlockAndUpdate(target, Blocks.AIR.defaultBlockState());
            level.setBlockAndUpdate(target.below(), Blocks.AIR.defaultBlockState());
            level.setBlockAndUpdate(target.offset(0, 0, -1), Blocks.AIR.defaultBlockState());
            discardDrops(level, target);
        }

        private void close() {
            if (closed) {
                return;
            }
            closed = true;
            try {
                player.discard();
                player.getTextFilter().leave();
            } finally {
                channel.finishAndReleaseAll();
            }
        }
    }

    /**
     * 只记录出站包的连接：真实 {@link Connection} 子类，因此监听器与 {@code gameMode} 的发送路径
     * （位置包、方块更新包、耐久变化的装备包）都照常工作，只是被吞掉。
     */
    private static final class RecordingConnection extends Connection {

        private final List<Packet<?>> packets = new ArrayList<>();

        private RecordingConnection() {
            super(PacketFlow.SERVERBOUND);
        }

        @Override
        public void send(Packet<?> packet, PacketSendListener listener, boolean flush) {
            packets.add(packet);
        }
    }
}
