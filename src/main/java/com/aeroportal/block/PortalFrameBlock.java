package com.aeroportal.block;

import com.aeroportal.AeroPortals;
import com.aeroportal.AeroPortalsNetwork;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.portal.PortalLinkManager;
import com.aeroportal.registry.ModItems;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.ItemInteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3d;

import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 传送门门框方块。
 *
 * <p>职责：配合「传送门连接器」采集角点、校验它们能围出一个竖直矩形，
 * 再把两扇门框翻译成两侧 {@link PortalEndpoint} 交给 {@link PortalLinkManager} 建门。
 *
 * <p>建门本身不在这里实现：{@code PortalLinkManager} 持有服务器实例和存档数据
 * （{@code PortalSavedData}），方块只负责把"玩家选中的几何"翻译成端点。
 *
 * <h2>为什么是"每个维度各一扇门框，再配对"，而不是"两个角点跨维度"</h2>
 *
 * <p>一个角点是<b>一个方块</b>，它单独无法定义矩形：宽、高、竖直平面的朝向都要靠第二个角点才确定。
 * 所以"主世界选 A、下界选 B"这种两角点跨维度的模型在几何上不成立——两点的差值在下界没有意义。
 * 能成立的模型只有一种：<b>每个维度各自选一对角点，得到一扇门框；再把两扇门框配对</b>。
 * 因此状态按玩家存，且每个玩家最多持有一扇"已记录待配对"的门（{@link Door}）和一扇"刚完成、等确认"的门。
 *
 * <h2>状态机（全部由「手持连接器 + 右键门框方块」驱动）</h2>
 *
 * <pre>
 * 每个维度内：右键 1 次 → 角点 A；右键对角位置 → 该维度的门框完成（几何在此刻算好并记住）
 * 第一扇完成 → awaiting（提示去另一个维度）
 * 第二扇完成（维度不同于 awaiting）→ fresh（提示潜行右键配对）
 * 同一维度重选 → 覆盖 awaiting 并作废 fresh（否则下次配对的会是新门 + 一张过期门）
 * 潜行右键 → awaiting + fresh 都在则建门；只有一半则提示缺什么（状态保留）
 * </pre>
 *
 * <p>已知取舍：同一维度里完成第二扇门会被当成"重选"覆盖掉前一扇，所以<b>两扇门必须分属两个不同维度</b>。
 * 同维度内无法用一个右键区分"重选"与"建第二扇门"，硬区分只会让误操作变得不可预测；
 * 将来若要支持同维度两地点相连，应当加显式的第三个槽位，而不是复用这两个槽位的语义。
 *
 * <p>潜行右键之所以承担"确认配对"而不是"取消选择"，是因为建门是一次不可撤销的副作用，
 * 值得多一次显式确认；取消的入口是"只有半截选点（A 已选、B 未选）时潜行右键"，
 * 那种状态下潜行没有任何别的含义。
 *
 * <p>失败一律保留已选状态：玩家重试的最小代价是"再点一次对角位置"或"再潜行一次"，
 * 而不是重选两个维度的四个角点。真正清空只发生在建门成功之后。
 *
 * <h2>状态的生命周期：谁负责清理（需要本类之外接一根线）</h2>
 *
 * <p>选择状态只存内存、按玩家 UUID 常驻，所以"玩家走了以后谁来回收"必须有人回答。
 * 清理入口是 {@link #onPlayerLoggedOut(UUID)}，但<b>事件注册刻意不放在本类</b>：
 * 注册要拿 mod 事件总线、还要挑注册时机，那是 {@code AeroPortals} 的职责。
 * 需要在 {@code AeroPortals} 里订阅 {@code PlayerEvent.PlayerLoggedOutEvent}，然后调用
 * {@code PortalFrameBlock.onPlayerLoggedOut(event.getEntity().getUUID())}。
 *
 * <p>即使那根线漏了，{@link #MAX_SELECTIONS} 的容量兜底也能保证这张表有界：
 * 超限时按插入顺序丢最旧的（见 {@link #trimToCapacity}），代价只是"最久没动手的玩家要重选一次"，
 * 而不会把服务端内存拖成随登出玩家数线性增长。
 */
public class PortalFrameBlock extends Block {

    /** 门宽按含两端方块计，1 宽对应只有一列门框方块的窄门。 */
    public static final int MIN_WIDTH = 1;
    public static final int MAX_WIDTH = 21;

    /** 门高按含两端方块计；1 高的"门"没有可站立的通道，所以下限是 2。 */
    public static final int MIN_HEIGHT = 2;
    public static final int MAX_HEIGHT = 21;

    /**
     * 选择状态的容量上限：超过它就按插入顺序丢掉最旧的。
     *
     * <p>为什么需要这层兜底，而不是只靠登出清理：登出事件是<b>本类之外</b>注册的
     * （见 {@link #onPlayerLoggedOut}）。一旦那根线没接上、或者将来有人改了注册路径，
     * 这张表就会退化成"只增不减"。上限把"忘接线"的后果从"内存随登出玩家数无限增长"
     * 降级为"最久没操作的那位玩家偶尔要重选一次"。
     *
     * <p>为什么是 256：这是<b>服务端全局</b>的一张表（不分维度、不分世界），
     * 同时有 256 个玩家处于"正在选点"状态已远超现实负载，正常运营永远碰不到；
     * 真被碰到时说明确实出了问题，而此刻被丢掉的恰好也是最可能是僵尸条目的那些。
     */
    public static final int MAX_SELECTIONS = 256;

    /**
     * 选择状态按<b>玩家 UUID</b> 存，而不是按维度存。
     *
     * <p>旧实现用 {@code Map<ResourceKey<Level>, BlockPos[]>}，导致"两个角点必须在同一维度"被写死进数据结构，
     * 跨维度门根本没有落点。按玩家存之后，同一个玩家可以在主世界完成一扇、去下界完成另一扇，
     * 两份几何各自带着自己的维度键，配对时直接各用各的维度即可。
     *
     * <p>仍然只存内存、不持久化：选择是一次性交互过程态，重启就消失是合理降级（玩家重选即可）；
     * 而持久化格式应当跟着 {@code PortalLink} 一起定，现在写死一份 NBT 布局，接线时几乎一定要返工。
     *
     * <p>容器用<b>插入有序</b>的 {@link LinkedHashMap} 而不是 {@code ConcurrentHashMap}：
     * 容量兜底要求"按插入顺序丢弃最旧的"（见 {@link #trimToCapacity}），而并发哈希表不保证任何顺序。
     * 另开一张顺序表记"谁先来"也能做到，但两张表迟早会不同步，代价远大于收益。
     * 并发安全改由 {@link Collections#synchronizedMap} 提供；凡是复合操作（取或建 + 裁剪、遍历裁剪）
     * 都显式 {@code synchronized (SELECTIONS)}——{@code computeIfAbsent} 的默认实现是 get-then-put，
     * 并不是原子的。
     */
    private static final Map<UUID, CornerSelection> SELECTIONS =
            Collections.synchronizedMap(new LinkedHashMap<>());

    /**
     * 一扇<b>已经完成</b>的门框：两个角点、所在维度、以及由此推导出的门面几何。
     *
     * <p>几何在"第二个角点被点下的那一刻"就算好并冻结，而不是等到建门时才算。
     * 原因有两条：法向符号取决于玩家当时站在哪一侧（不是纯坐标函数），那一刻才拿得到准确朝向；
     * 而且配对时玩家人在<b>另一个维度</b>，那个维度的玩家坐标已经不可得了。
     *
     * <p>{@code width}/{@code height} 是<b>内腔</b>尺寸（门框方块之间的空腔），不是门框外沿尺寸：
     * 见 {@link #deriveDoor} 里的说明。
     */
    private record Door(ResourceKey<Level> dimension, BlockPos a, BlockPos b,
                        Vector3d origin, Vector3d axisW, Vector3d axisH, Vector3d normal,
                        double width, double height) {

        Door {
            // 防御性拷贝：Vector3d 是可变对象，记录组件被外部改掉会让几何与角点悄悄脱钩
            origin = new Vector3d(origin);
            axisW = new Vector3d(axisW);
            axisH = new Vector3d(axisH);
            normal = new Vector3d(normal);
        }

        /**
         * 把这扇门框翻译成端点。
         *
         * <p>关键分支：门框可能建在**船（Sable 子层级）**上。Sable 把子层级的方块放在 plot 网格的
         * 极远坐标里，玩家点出来的 {@code origin} 其实是 plot 坐标。若照世界门记录，
         * 存下来的就是一个"几百万格之外的世界门"——传送和渲染都会当场崩。
         * 所以先问 Sable 这个位置属于哪个子层级；属于的话要换算成**局部坐标**再存。
         */
        PortalEndpoint endpoint(net.minecraft.server.level.ServerLevel level) {
            java.util.Optional<java.util.UUID> subLevel =
                    com.aeroportal.compat.SableCompat.subLevelAt(level, origin);
            if (subLevel.isPresent()) {
                java.util.Optional<Vector3d> local =
                        com.aeroportal.compat.SableCompat.toSubLevelLocal(subLevel.get(), origin);
                if (local.isPresent()) {
                    return PortalEndpoint.onSubLevel(subLevel.get(), local.get(), axisW, axisH, width, height);
                }
            }
            // 拿不到姿态就退回世界坐标：宁可按世界门建（位置是 plot 坐标，至少不会崩），
            // 也不要在建门这一步失败——玩家的两个角点已经选完了。
            return PortalEndpoint.world(origin, axisW, axisH, width, height);
        }
    }

    /**
     * 单个玩家的选择状态。
     *
     * <p>{@code dimension}/{@code a} 是"正在选的那一半"：{@code a == null} 表示当前维度还没选角点。
     * 一旦第二个角点通过校验，两点与几何一起搬进 {@link Door}——{@code Door} 就是"两点都齐的那一版"，
     * 所以这里不再重复存 {@code b}，避免出现三份互相矛盾的坐标。
     *
     * <p>字段本身不加锁：它们只在服务端主线程读写（{@code useItemOn} 一定跑在服务端线程）。
     * 外层 {@link #SELECTIONS} 只保证"UUID → 条目"这层映射的可见性与顺序，
     * 拿到的 {@code CornerSelection} 之后再被别的线程读，本类不作承诺。
     */
    private static final class CornerSelection {
        /** 当前正在选点的维度；换维度后角点作废，但已完成的 {@link Door} 跨维度保留。 */
        ResourceKey<Level> dimension;
        /** 当前维度已登记的角点 A；{@code null} 表示本维度尚未开始选点。 */
        BlockPos a;
        /** 较早完成、等待配对的那扇门。 */
        Door awaiting;
        /** 较晚完成、等待玩家潜行右键确认的那扇门。 */
        Door fresh;
    }

    public PortalFrameBlock(BlockBehaviour.Properties properties) {
        super(properties);
    }

    @Override
    protected ItemInteractionResult useItemOn(ItemStack stack, BlockState state, Level level, BlockPos pos,
                                              Player player, InteractionHand hand, BlockHitResult hit) {
        // 1.21.1 的方块交互拆成 useItemOn（带物品）与 useWithoutItem；这里只在手持连接器时接管
        if (!stack.is(ModItems.PORTAL_CONNECTOR.get())) {
            // 不是连接器就交回原版：玩家手里拿着门框方块时应当照常放置新方块
            return ItemInteractionResult.PASS_TO_DEFAULT_BLOCK_INTERACTION;
        }
        // 客户端只负责摆手反馈，全部判定留在服务端，否则两边各弹一条提示会重影
        if (level.isClientSide) {
            return ItemInteractionResult.SUCCESS;
        }
        if (!(player instanceof ServerPlayer serverPlayer)) {
            return ItemInteractionResult.PASS_TO_DEFAULT_BLOCK_INTERACTION;
        }

        CornerSelection selection = selectionFor(serverPlayer.getUUID());

        // 潜行右键 = 「确认配对建门」（或在只选了一半时放弃）。两种分支都在 confirmPair 里说明原因。
        // 注意：这里刻意不按维度区分——配对用的两扇门本来就分属两个维度，
        // 玩家站在哪一侧潜行右键都应当等效。
        if (serverPlayer.isShiftKeyDown()) {
            return confirmPair(level.getServer(), serverPlayer, selection);
        }
        return selectCorner(serverPlayer, level.dimension(), pos, selection);
    }

    /**
     * 非潜行右键：登记角点 / 完成本维度的那扇门。
     *
     * <p>失败分支一律保留已登记的内容：{@code a} 不清、已完成的 {@link Door} 不动，
     * 玩家换个对角点或换个维度就能继续，不用从零开始。
     */
    private static ItemInteractionResult selectCorner(ServerPlayer player, ResourceKey<Level> dimension,
                                                      BlockPos pos, CornerSelection selection) {
        // 换了维度：本维度的选点重新开始。已完成的 Door 故意保留——跨维度配对正是靠它。
        if (!dimension.equals(selection.dimension)) {
            selection.dimension = dimension;
            selection.a = null;
        }

        // 状态 1：当前维度还没有角点 → 这一下成为角点 A
        if (selection.a == null) {
            selection.a = pos.immutable();
            tell(player, ChatFormatting.YELLOW, "message.aeroportal.frame.first_corner",
                    pos.toShortString());
            return ItemInteractionResult.SUCCESS;
        }

        // 同一个方块点两次：两个角点重合，宽高都会算成 0 或负数，永远围不出矩形。
        // 单独给一条提示，比让它掉进"尺寸不合法"里更好懂（那里会打印 0 宽 0 高，玩家会以为是 bug）。
        if (pos.equals(selection.a)) {
            tell(player, ChatFormatting.RED, "message.aeroportal.frame.same_point");
            return ItemInteractionResult.SUCCESS;
        }

        Door door = deriveDoor(player, dimension, selection.a, pos);
        if (door == null) {
            // 校验失败：A 保留、门框不登记，玩家换个对角点再点一次即可
            return ItemInteractionResult.SUCCESS;
        }

        // 本维度选点完成：角点交接给 Door，清掉"选了一半"的状态，
        // 否则下一记右键会被当成同一扇门的第三个角点。
        selection.a = null;

        if (selection.awaiting == null || selection.awaiting.dimension().equals(dimension)) {
            // 没有更早的门，或新门与已记录的门在<b>同一维度</b> → 新门成为"待配对的那一扇"。
            // 同维度重选必须把另一维度那张待确认的门一起作废：留着它，下次潜行就会把
            // 刚建的新门和一张过期的旧门配到一起，玩家完全无从察觉。
            selection.awaiting = door;
            selection.fresh = null;
            tell(player, ChatFormatting.YELLOW, "message.aeroportal.frame.recorded",
                    dimensionName(dimension), (int) door.width(), (int) door.height());
            return ItemInteractionResult.SUCCESS;
        }

        // 新门在另一个维度 → 两扇门齐了，只差玩家潜行右键确认
        selection.fresh = door;
        tell(player, ChatFormatting.YELLOW, "message.aeroportal.frame.door_ready",
                dimensionName(dimension), (int) door.width(), (int) door.height(),
                dimensionName(selection.awaiting.dimension()));
        return ItemInteractionResult.SUCCESS;
    }

    /**
     * 潜行右键：确认配对建门。
     *
     * <p>只有 {@code awaiting} 与 {@code fresh} 都在时才真的建门——建门会写入存档，是唯一的不可撤销副作用，
     * 所以需要一次显式确认。缺一条腿时只提示缺什么并<b>保留</b>状态（规则：失败不清空）。
     *
     * <p>唯一会清空的情况是"只选了一个角点、还没凑成一扇门"：此时潜行没有第二种含义，
     * 当作放弃选择（{@code message.aeroportal.frame.cleared}）最不容易误伤已完成的门框。
     */
    private static ItemInteractionResult confirmPair(MinecraftServer server,
                                                     ServerPlayer player, CornerSelection selection) {
        Door first = selection.awaiting;
        Door second = selection.fresh;

        if (first != null && second != null) {
            // 传参顺序 = A/B 顺序：刚完成的那扇（second）做 A 侧，理由见 buildLink 的注释（渲染只认 dimA）
            return buildLink(server, player, second, first);
        }
        if (first != null) {
            // 只记录了一扇：告诉玩家还缺哪一步，状态原样保留
            tell(player, ChatFormatting.GRAY, "message.aeroportal.frame.pair_incomplete",
                    dimensionName(first.dimension()));
            return ItemInteractionResult.SUCCESS;
        }
        if (selection.a != null) {
            // 只有半截选点：显式放弃，避免玩家被一个误点的角点卡住
            selection.a = null;
            tell(player, ChatFormatting.GRAY, "message.aeroportal.frame.cleared");
            return ItemInteractionResult.SUCCESS;
        }
        tell(player, ChatFormatting.GRAY, "message.aeroportal.frame.nothing_selected");
        return ItemInteractionResult.SUCCESS;
    }

    /**
     * 把两扇已完成的门框配成一扇门。两侧各用<b>自己</b>的维度键与几何，不再有同维度偏移的临时行为。
     *
     * <p>参数顺序就是 A/B 顺序：{@code nearSide} 落 {@code endpoint a + dimA}，{@code farSide} 落
     * {@code endpoint b + dimB}。调用方刻意传"刚完成的那扇"做 A 侧，理由是渲染方向不对称：
     * {@code PortalRenderHook} 只画 {@code link.dimA() == 当前维度} 的门，B 侧仅仅作为"透过 A 看到的远端"存在。
     * 把玩家确认时所在的那一侧定为 A，他才有机会立刻看到门里有画面；反过来（旧门做 A）会让刚建好的门完全不渲染，
     * 玩家会以为"点了没反应"。传送本身是双向的（{@code PortalTeleportService} 两侧互为目的地），所以这只影响可见性。
     */
    private static ItemInteractionResult buildLink(MinecraftServer server, ServerPlayer player,
                                                   Door nearSide, Door farSide) {
        // 建门要服务器实例：PortalLinkManager 自己持有 server，但它的来源 AeroPortals.links()
        // 要等 ServerStartedEvent 之后才非空；这里两个都判空，缺任何一个都当作"暂时不能建门"，
        // 而不是抛 NPE 把整个交互打挂（方块方法在数据生成/测试环境里也可能被非 ServerLevel 的 Level 调到）。
        PortalLinkManager manager = AeroPortals.links();
        if (manager == null || server == null) {
            AeroPortals.LOGGER.warn("{} cannot create portal link: links={} server={}",
                    AeroPortals.MODID, manager, server);
            tell(player, ChatFormatting.RED, "message.aeroportal.frame.link_failed", "no server");
            return ItemInteractionResult.SUCCESS;
        }

        // 两侧维度都必须真的存在。PortalLink 只存 ResourceKey，维度缺失时这门永远进不去，
        // 与其建一扇"看得见但用不了"的门，不如当场拒绝并保留两扇门框，换掉数据包/维度后还能重试。
        if (server.getLevel(nearSide.dimension()) == null) {
            tell(player, ChatFormatting.RED, "message.aeroportal.frame.dimension_missing",
                    dimensionName(nearSide.dimension()));
            return ItemInteractionResult.SUCCESS;
        }
        if (server.getLevel(farSide.dimension()) == null) {
            tell(player, ChatFormatting.RED, "message.aeroportal.frame.dimension_missing",
                    dimensionName(farSide.dimension()));
            return ItemInteractionResult.SUCCESS;
        }

        PortalLink link;
        try {
            link = manager.create(nearSide.endpoint(server.getLevel(nearSide.dimension())),
                    farSide.endpoint(server.getLevel(farSide.dimension())),
                    nearSide.dimension(), farSide.dimension());
        } catch (RuntimeException failure) {
            // 只 catch RuntimeException：Error（OOM 等）不该被吞掉，让它照常冒到崩溃报告里。
            AeroPortals.LOGGER.error("{} failed to create portal link {}:{} -> {}:{} ({}x{} / {}x{})",
                    AeroPortals.MODID,
                    dimensionName(nearSide.dimension()), nearSide.a().toShortString(),
                    dimensionName(farSide.dimension()), farSide.a().toShortString(),
                    (int) nearSide.width(), (int) nearSide.height(),
                    (int) farSide.width(), (int) farSide.height(), failure);
            tell(player, ChatFormatting.RED, "message.aeroportal.frame.link_failed",
                    failure.getClass().getSimpleName());
            return ItemInteractionResult.SUCCESS;
        }

        // create 的契约是"返回刚建好的门"，返回 null 说明契约被破坏了。
        // 按失败处理而不是继续往下走：否则玩家会收到一条"建门成功 + id null"的假提示。
        if (link == null) {
            AeroPortals.LOGGER.error("{} PortalLinkManager#create returned null ({}x{} / {}x{})",
                    AeroPortals.MODID,
                    (int) nearSide.width(), (int) nearSide.height(),
                    (int) farSide.width(), (int) farSide.height());
            tell(player, ChatFormatting.RED, "message.aeroportal.frame.link_failed", "null link");
            return ItemInteractionResult.SUCCESS;
        }

        // 成功才清空该玩家的全部状态：否则下一次点击会接在这一对上，
        // 玩家会以为"新门没生效"，其实是旧的一对还在等他确认。
        clear(player.getUUID());

        // 客户端只认服务端下发的门列表（ClientPortalCache）；不推一次的话，
        // 这扇门要等玩家重登才会被渲染，看起来就像"点了没反应"。
        AeroPortalsNetwork.syncTo(player);

        String shortId = link.id().toString().substring(0, 8);
        AeroPortals.LOGGER.info(
                "{} created portal link {}: {}:{} -> {}:{}",
                AeroPortals.MODID, shortId,
                dimensionName(nearSide.dimension()), nearSide.a().toShortString(),
                dimensionName(farSide.dimension()), farSide.a().toShortString());
        tell(player, ChatFormatting.GREEN, "message.aeroportal.frame.linked",
                (int) nearSide.width(), (int) nearSide.height(), shortId);

        // 两侧内腔尺寸不一致时 PortalTransform 只做刚体映射、不做缩放：
        // 从较大一侧靠近边缘进入，出口会落在目标门面矩形之外（传送本身仍然发生）。
        // 不拒绝是因为"门大小不同"也可能是玩家有意为之（例如高门对宽门），但必须提示。
        if (Math.abs(nearSide.width() - farSide.width()) > 1.0E-6
                || Math.abs(nearSide.height() - farSide.height()) > 1.0E-6) {
            tell(player, ChatFormatting.YELLOW, "message.aeroportal.frame.size_mismatch",
                    (int) nearSide.width(), (int) nearSide.height(),
                    (int) farSide.width(), (int) farSide.height());
        }
        return ItemInteractionResult.SUCCESS;
    }

    /**
     * 由同一维度内的两个对角角点推导一扇门框的几何；校验失败返回 {@code null}（并已向玩家发提示）。
     *
     * <p>几何在<b>这里</b>一次性算完并冻结：法向符号要用"建门那一刻玩家站哪一侧"，
     * 而配对时玩家已经跑到另一个维度，那个信息就丢了。
     */
    private static Door deriveDoor(ServerPlayer player, ResourceKey<Level> dimension, BlockPos posA, BlockPos posB) {
        int dx = Math.abs(posB.getX() - posA.getX());
        int dy = Math.abs(posB.getY() - posA.getY());
        int dz = Math.abs(posB.getZ() - posA.getZ());

        // 门是竖直平面上的矩形：两个对角点若同时沿 X 和 Z 错开，矩形就没有唯一朝向，
        // 后续 PortalEndpoint 的 axisW/axisH 无法确定，所以这里直接拒绝。
        if (dx > 0 && dz > 0) {
            tell(player, ChatFormatting.RED, "message.aeroportal.frame.not_coplanar");
            return null;
        }

        int outerWidth = Math.max(dx, dz) + 1; // 差值 +1 才是含两端的方块数
        int outerHeight = dy + 1;

        // 门面取门框的**内腔**，不是门框本身。
        // 门框方块是实心的，如果门面矩形覆盖了门框，实体永远走不过那面墙，
        // PortalCrossingDetector 一次都不会触发——门建出来是"看得见但进不去"。
        int width = outerWidth - 2;
        int height = outerHeight - 2;

        if (outerWidth < MIN_WIDTH || outerWidth > MAX_WIDTH
                || outerHeight < MIN_HEIGHT || outerHeight > MAX_HEIGHT
                || width < 1 || height < 2) {
            tell(player, ChatFormatting.RED, "message.aeroportal.frame.size_out_of_range",
                    outerWidth, MIN_WIDTH, MAX_WIDTH, outerHeight, MIN_HEIGHT, MAX_HEIGHT);
            return null;
        }

        // 矩形最小角：BlockPos 指向方块最小角（方块中心是 +0.5），
        // 所以取 min x/y/z 就是矩形的最小角，不需要再补偏移。
        // 内腔的最小角 = 门框最小角向内缩一格（水平方向缩在"铺开的那一轴"，竖直方向缩在 Y）
        boolean spansXForInset = dx > 0 || (dx == 0 && dz == 0);
        int minX = Math.min(posA.getX(), posB.getX()) + (spansXForInset ? 1 : 0);
        int minY = Math.min(posA.getY(), posB.getY()) + 1;
        int minZ = Math.min(posA.getZ(), posB.getZ()) + (spansXForInset ? 0 : 1);

        // 矩形沿哪个水平轴铺开：dx>0 说明它沿 X 展开，所在竖直平面就垂直于 Z，法向沿 ±Z；
        // dz>0 时同理法向沿 ±X。
        // 两个都为 0（只有一列门框方块）时平面上没有任何信息，退化成"门面正对玩家"：
        // 那种情况已被上面的尺寸校验挡住，这里保留分支只是防止将来放宽下限时算出 NaN 法向。
        boolean spansX;
        if (dx > 0) {
            spansX = true;
        } else if (dz > 0) {
            spansX = false;
        } else {
            Vec3 look = player.getLookAngle();
            spansX = Math.abs(look.z) >= Math.abs(look.x);
        }

        Vector3d axisH = new Vector3d(0.0, 1.0, 0.0);
        // axisW 先取「从最小侧指向最大侧」的正方向：这样 origin 落在最小角，
        // origin + width*axisW 正好到另一端，矩形和方块覆盖范围一一对应。
        Vector3d axisW = spansX ? new Vector3d(1.0, 0.0, 0.0) : new Vector3d(0.0, 0.0, 1.0);
        // 法向必须和 PortalGeometry#normal() 用同一个叉积顺序（axisW × axisH），
        // 否则两端算出来的"进入侧"会互相矛盾。保持这个顺序还有一条代数性质：
        // axisH × normal == axisW，局部坐标 (u,v) 才能原样还原回世界坐标。
        Vector3d normal = new Vector3d(axisW).cross(axisH).normalize();

        // 法向符号：翻到"建门时玩家所站的那一侧"，让 normal 指向进入侧（PortalGeometry 的约定）。
        // 不按玩家翻转的话，符号只由坐标轴决定，与玩家从哪边来无关；
        // 而渲染端的虚拟相机与斜裁剪都靠 normal 选边，方向反了会把门内的景象裁掉。
        // 翻转必须同时反 axisW 并换锚点：矩形本身不动，只是改成从另一端开始量。
        Vector3d cornerMin = new Vector3d(minX, minY, minZ);
        Vector3d cornerMax = new Vector3d(cornerMin).fma(width, axisW).fma(height, axisH);
        Vector3d center = new Vector3d(cornerMin).add(cornerMax).mul(0.5);
        Vector3d playerPos = new Vector3d(player.getX(), player.getY(), player.getZ());
        boolean flip = normal.dot(new Vector3d(playerPos).sub(center)) < 0.0;
        if (flip) {
            axisW.negate();
            normal.negate();
        }

        // 端点 origin：最小角；翻转后矩形从另一端量起，水平锚点换成最大侧
        double originX = minX;
        double originZ = minZ;
        if (flip) {
            if (spansX) {
                originX = minX + width;
            } else {
                originZ = minZ + width;
            }
        }

        return new Door(dimension, posA.immutable(), posB.immutable(),
                new Vector3d(originX, minY, originZ), axisW, axisH, normal, width, height);
    }

    /**
     * 该玩家是否已经凑齐一对可以建门的门框：两个槽位（{@code awaiting} 与 {@code fresh}）都非空。
     *
     * <p>这是纯<b>读</b>操作，不会为未知玩家建条目：从没选过点、或已登出被清理过的玩家一律返回 {@code false}。
     *
     * <p>不必再比较两个槽位的维度：按 {@link #selectCorner} 的不变式，它们非空时必属<b>不同维度</b>——
     * 同维度的新门会覆盖 {@code awaiting} 并同时清掉 {@code fresh}，所以"两个都非空"已经蕴含"跨维度"。
     *
     * <p>当前仓库里没有调用方。保留它是因为"现在能不能建门"对任何只读观察点（HUD、调试命令、
     * 将来的提示条）都只需要这一个布尔值，不必让外部知道内部槽位布局；一旦外部开始读槽位字段，
     * 这套状态机就再也没法独立演进了。
     */
    public static boolean readyToPair(UUID playerId) {
        CornerSelection selection = SELECTIONS.get(playerId);
        return selection != null && selection.awaiting != null && selection.fresh != null;
    }

    /**
     * 清空某玩家的<b>全部</b>选择：正在选的角点 {@code a} 和两扇已完成的门一起丢，整条 UUID 条目从表里移除。
     *
     * <p>只动内存状态：已经<b>建成</b>的门不受影响（{@code PortalLink} 存在 {@code PortalSavedData} 里，
     * 与本表毫无关系），也不向玩家发任何提示——是否提示由调用方决定。
     * 幂等：玩家本来就没有条目时什么都不发生（{@code null} 键也安全）。
     *
     * <p>登出场景请优先用 {@link #onPlayerLoggedOut(UUID)}：那个方法把"为什么可以整条丢"的理由写在了一起，
     * 也是给事件接线用的稳定入口；本方法保留给命令、调试和测试直接调用。
     */
    public static void clear(UUID playerId) {
        SELECTIONS.remove(playerId);
    }

    /**
     * 玩家登出时丢弃他的全部选择状态；<b>需要由 {@code AeroPortals} 在
     * {@code PlayerEvent.PlayerLoggedOutEvent} 里调用</b>。
     *
     * <p>为什么可以整条丢：跨维度配对状态是<b>会话级</b>的——它描述的是"这个玩家此刻正在拼的两扇门框"，
     * 玩家一离开，这个会话就结束了。它本来就只存内存、不持久化（见 {@link #SELECTIONS} 的说明），
     * 留着不会产生任何后续价值：既不会再被读到，也没有任何代码路径会回收它，
     * 于是每个登出过的玩家都在服务端永久留下一条 UUID 记录——这是真泄漏，不是"以后也许有用"的缓存。
     *
     * <p>代价只是"断线重连后要从头选点"。这与"失败一律保留已选状态"不冲突：那条规则保证的是
     * <b>同一次会话内</b>的误操作不用重选，跨会话本来就不承诺保留（重启同样会清空）。
     *
     * <p><b>本类不注册事件</b>：注册需要 mod 事件总线、还要挑注册时机，那是 {@code AeroPortals} 的职责。
     * 把清理入口做成 public static 方法，本文件就不依赖事件总线的生命周期，
     * 命令、GameTest、单测也都能直接调。
     */
    public static void onPlayerLoggedOut(UUID playerId) {
        // 事件实体理论上不会为 null；但清理是"越早越好"的兜底动作，
        // 为一行 NPE 打断整条登出流程不值得（其它订阅者还在后面排队）
        if (playerId == null) {
            return;
        }
        clear(playerId);
    }

    /**
     * 取该玩家的选择状态，没有就新建，并顺手把表裁剪到 {@link #MAX_SELECTIONS} 以内。
     *
     * <p>裁剪只挂在"新建"这条路径上：只有新建才会让表变大，已有条目不会被再次创建，
     * 因此不需要在每次右键都跑一遍遍历。
     *
     * <p>裁剪保留的一定是<b>最新</b>的那条（插入顺序末尾），所以刚建好的这一条不可能被自己裁掉，
     * 调用方拿到的引用始终仍然挂在表上——这一点如果反过来（可能裁掉自己），
     * 后续对 {@code selection} 的写入就会写进一个游离对象，表现为"选了但服务端不认"。
     */
    private static CornerSelection selectionFor(UUID playerId) {
        synchronized (SELECTIONS) {
            CornerSelection selection = SELECTIONS.computeIfAbsent(playerId, id -> new CornerSelection());
            trimToCapacity(SELECTIONS, MAX_SELECTIONS);
            return selection;
        }
    }

    /**
     * 把选择状态表裁剪到 {@code capacity} 条以内，按<b>插入顺序</b>丢弃最旧的，返回实际删除的条数。
     *
     * <p>做成不依赖 {@link CornerSelection}、不依赖方块/世界状态的静态方法，是为了能在纯 JUnit 里直接测
     * （见 {@code PortalFrameSelectionTest}）：裁剪策略本身是纯数据结构操作，
     * 一旦把它写进 {@code useItemOn} 那种"要真玩家、真世界、真维度"的路径，就再也测不了了。
     *
     * <p>要求传入的表<b>迭代顺序等于插入顺序</b>（{@link LinkedHashMap} 默认即如此）。
     * 传 {@code HashMap} 进来不会报错，但"最旧"会退化成"任意"——顺序语义由调用方保证，这里不做检查
     * （检查要靠类型，而 {@code LinkedHashMap} 与 {@code HashMap} 的静态类型都是 {@code Map}）。
     *
     * <p>本方法<b>不加锁</b>：它按调用方给定的线程/锁运行，生产路径由 {@link #selectionFor}
     * 在 {@code synchronized (SELECTIONS)} 里调用（遍历时删除必须与其它写入互斥）。
     *
     * @param capacity 上限；{@code <= 0} 时整表清空（"一条都不留"就是它的自然含义，不做特殊拒绝）
     * @return 被删除的条目数；未超限时为 0
     */
    public static int trimToCapacity(Map<UUID, ?> selections, int capacity) {
        int excess = selections.size() - capacity;
        if (excess <= 0) {
            // 未超限：一条都不动（也包括"正好等于上限"）
            return 0;
        }
        int removed = 0;
        // keySet 的迭代顺序就是插入顺序，所以从头删就是"丢最旧"
        Iterator<UUID> oldestFirst = selections.keySet().iterator();
        while (removed < excess && oldestFirst.hasNext()) {
            oldestFirst.next();
            oldestFirst.remove();
            removed++;
        }
        return removed;
    }

    /** 维度键 → 聊天里给人看的短名（"minecraft:the_nether" 比 ResourceKey.toString() 干净）。 */
    private static String dimensionName(ResourceKey<Level> dimension) {
        return dimension.location().toString();
    }

    private static void tell(ServerPlayer player, ChatFormatting color, String key, Object... args) {
        player.displayClientMessage(Component.translatable(key, args).withStyle(color), false);
    }
}