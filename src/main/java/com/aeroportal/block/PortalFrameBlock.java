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

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 传送门门框方块。
 *
 * <p>职责：配合「传送门连接器」采集两个对角角点、校验它们能围出一个竖直矩形，
 * 再把这对角点翻译成两侧 {@link PortalEndpoint} 交给 {@link PortalLinkManager} 建门。
 *
 * <p>建门本身不在这里实现：{@code PortalLinkManager} 持有服务器实例和存档数据
 * （{@code PortalSavedData}），方块只负责把"玩家选中的几何"翻译成端点。
 * 这样方块不需要知道自己处在哪个存档、也不需要关心持久化格式。
 */
public class PortalFrameBlock extends Block {

    /** 门宽按含两端方块计，1 宽对应只有一列门框方块的窄门。 */
    public static final int MIN_WIDTH = 1;
    public static final int MAX_WIDTH = 21;

    /** 门高按含两端方块计；1 高的"门"没有可站立的通道，所以下限是 2。 */
    public static final int MIN_HEIGHT = 2;
    public static final int MAX_HEIGHT = 21;

    /**
     * 临时实现：门 B 沿 A 的法向偏移这么多格。
     *
     * <p>真正的目标（另一扇门，或玩家指定的坐标/维度）还没有输入通道，
     * 所以先在同维度偏移一段，让"角点 → 端点 → PortalLink"整条链路能跑通。
     * 取法向而不是随便取一个轴，是为了让两侧门面完全平行：
     * 这样 {@code PortalTransform} 退化成一次纯平移，传送结果可预期，
     * 排查问题时也不会把"方向算错"和"目标位置是假的"混在一起。
     */
    private static final double TEMP_TARGET_OFFSET = 8.0;

    /**
     * 临时实现：角点只存在内存里，维度卸载或重启即丢。
     * 之所以先不持久化，是因为持久化格式应当跟着 PortalLink 一起定，
     * 现在写死一份 NBT 布局，接线时几乎一定要返工。
     * 槽位语义：{@code [0]} = 角点 A，{@code [1]} = 角点 B，{@code null} 表示该槽位尚未登记。
     */
    private static final Map<ResourceKey<Level>, BlockPos[]> CORNERS = new ConcurrentHashMap<>();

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

        ResourceKey<Level> dimension = level.dimension();

        // 潜行右键 = 放弃当前选择。临时实现里没有 GUI，也没有别的取消入口，
        // 否则一旦点错第一角，玩家就只能靠重启或去另一个维度才能重来。
        if (serverPlayer.isShiftKeyDown()) {
            CORNERS.remove(dimension);
            tell(serverPlayer, ChatFormatting.GRAY, "message.aeroportal.frame.cleared");
            return ItemInteractionResult.SUCCESS;
        }

        BlockPos[] corners = CORNERS.computeIfAbsent(dimension, key -> new BlockPos[2]);

        // 状态 1：还没有任何角点 → 这一下成为角点 A
        if (corners[0] == null) {
            corners[0] = pos.immutable();
            tell(serverPlayer, ChatFormatting.YELLOW, "message.aeroportal.frame.first_corner",
                    pos.toShortString());
            return ItemInteractionResult.SUCCESS;
        }

        // 状态 3：B 槽位已经有值 → 这一下就是重新开始，旧的一对作废。
        // 正常流程里建门成功会立刻 clear、失败会立刻把 B 退回 null，
        // 所以这里只兜住"B 残留"的情况，避免一次误点被当成新的一对去建门。
        if (corners[1] != null) {
            corners[0] = pos.immutable();
            corners[1] = null;
            tell(serverPlayer, ChatFormatting.YELLOW, "message.aeroportal.frame.restarted",
                    pos.toShortString());
            return ItemInteractionResult.SUCCESS;
        }

        // 状态 2：已有角点 A，这一下是候选的角点 B —— 校验通过才登记
        BlockPos cornerA = corners[0];
        int dx = Math.abs(pos.getX() - cornerA.getX());
        int dy = Math.abs(pos.getY() - cornerA.getY());
        int dz = Math.abs(pos.getZ() - cornerA.getZ());

        // 门是竖直平面上的矩形：两个对角点若同时沿 X 和 Z 错开，矩形就没有唯一朝向，
        // 后续 PortalEndpoint 的 axisW/axisH 无法确定，所以这里直接拒绝。
        if (dx > 0 && dz > 0) {
            tell(serverPlayer, ChatFormatting.RED, "message.aeroportal.frame.not_coplanar");
            return ItemInteractionResult.SUCCESS;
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
            // 超限不登记，但保留角点 A：玩家换个对角点再点一次即可，不用从头开始
            tell(serverPlayer, ChatFormatting.RED, "message.aeroportal.frame.size_out_of_range",
                    outerWidth, MIN_WIDTH, MAX_WIDTH, outerHeight, MIN_HEIGHT, MAX_HEIGHT);
            return ItemInteractionResult.SUCCESS;
        }

        // 先登记 B，让状态机在"这一对已经成立"的状态下走建门；
        // 建门失败时再退回去（见下面的失败分支），玩家重试就不用重选两个角点。
        corners[1] = pos.immutable();

        // 建门要服务器实例：PortalLinkManager 自己持有 server，但它的来源 AeroPortals.links()
        // 要等 ServerStartedEvent 之后才非空；这里两个都判空，缺任何一个都当作"暂时不能建门"，
        // 而不是抛 NPE 把整个交互打挂（方块方法在数据生成/测试环境里也可能被非 ServerLevel 的 Level 调到）。
        PortalLinkManager manager = AeroPortals.links();
        MinecraftServer server = level.getServer();
        if (manager == null || server == null) {
            corners[1] = null;
            AeroPortals.LOGGER.warn("{} cannot create portal link in {}: links={} server={}",
                    AeroPortals.MODID, dimension.location(), manager, server);
            tell(serverPlayer, ChatFormatting.RED, "message.aeroportal.frame.link_failed", "no server");
            return ItemInteractionResult.SUCCESS;
        }

        // ---- 由两个角点推导门面几何 ----
        // 矩形最小角：BlockPos 指向方块最小角（方块中心是 +0.5），
        // 所以取 min x/y/z 就是矩形的最小角，不需要再补偏移。
        // 内腔的最小角 = 门框最小角向内缩一格（水平方向缩在"铺开的那一轴"，竖直方向缩在 Y）
        boolean spansXForInset = dx > 0 || (dx == 0 && dz == 0);
        int minX = Math.min(cornerA.getX(), pos.getX()) + (spansXForInset ? 1 : 0);
        int minY = Math.min(cornerA.getY(), pos.getY()) + 1;
        int minZ = Math.min(cornerA.getZ(), pos.getZ()) + (spansXForInset ? 0 : 1);

        // 矩形沿哪个水平轴铺开：dx>0 说明它沿 X 展开，所在竖直平面就垂直于 Z，法向沿 ±Z；
        // dz>0 时同理法向沿 ±X。
        // 两个都为 0（只有一列门框方块）时平面上没有任何信息，退化成"门面正对玩家"：
        // 玩家主要沿 X 方向看过去，门面就该垂直于 X，也就是矩形沿 Z 铺开。
        boolean spansX;
        if (dx > 0) {
            spansX = true;
        } else if (dz > 0) {
            spansX = false;
        } else {
            Vec3 look = serverPlayer.getLookAngle();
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
        Vector3d playerPos = new Vector3d(serverPlayer.getX(), serverPlayer.getY(), serverPlayer.getZ());
        boolean flip = normal.dot(new Vector3d(playerPos).sub(center)) < 0.0;
        if (flip) {
            axisW.negate();
            normal.negate();
        }

        // 端点 A 的 origin：最小角；翻转后矩形从另一端量起，水平锚点换成最大侧
        double originX = minX;
        double originZ = minZ;
        if (flip) {
            if (spansX) {
                originX = minX + width;
            } else {
                originZ = minZ + width;
            }
        }
        Vector3d originA = new Vector3d(originX, minY, originZ);

        // 端点 B：临时行为，沿法向同维度偏移 TEMP_TARGET_OFFSET 格。
        // 真正的跨维度目标应当由玩家显式指定，见下面的 TODO。
        Vector3d originB = new Vector3d(originA).fma(TEMP_TARGET_OFFSET, normal);

        PortalLink link;
        try {
            link = manager.create(
                    PortalEndpoint.world(originA, axisW, axisH, width, height),
                    PortalEndpoint.world(originB, axisW, axisH, width, height),
                    dimension,
                    // TODO 跨维度：两侧都用当前维度是临时行为。PortalLink 本身已经能存
                    //  两个不同的维度键，等玩家指定目标维度后把第二个参数换掉即可。
                    dimension);
        } catch (RuntimeException failure) {
            // 失败就把 B 退回 null：状态回到"只差 B"，玩家再点一次对角位置就能用同一套参数重试。
            // 保留 A 而不清空，是因为重选两个角点纯属额外劳动，而失败原因通常是环境性的
            // （存档写不进去、端点不合法），换个时刻重试即可。
            // 这里只 catch RuntimeException：Error（OOM 等）不该被吞掉，让它照常冒到崩溃报告里。
            corners[1] = null;
            AeroPortals.LOGGER.error("{} failed to create portal link in {} from {} to {} ({}x{})",
                    AeroPortals.MODID, dimension.location(), cornerA.toShortString(), pos.toShortString(),
                    width, height, failure);
            tell(serverPlayer, ChatFormatting.RED, "message.aeroportal.frame.link_failed",
                    failure.getClass().getSimpleName());
            return ItemInteractionResult.SUCCESS;
        }

        // create 的契约是"返回刚建好的门"，返回 null 说明契约被破坏了。
        // 按失败处理而不是继续往下走：否则玩家会收到一条"建门成功 + id null"的假提示。
        if (link == null) {
            corners[1] = null;
            AeroPortals.LOGGER.error("{} PortalLinkManager#create returned null in {} ({}x{})",
                    AeroPortals.MODID, dimension.location(), width, height);
            tell(serverPlayer, ChatFormatting.RED, "message.aeroportal.frame.link_failed", "null link");
            return ItemInteractionResult.SUCCESS;
        }

        // 建门成功后清空该维度的选择：否则下一次点击会接在这一对上，
        // 玩家会以为"新门没生效"，其实是旧的一对还在等他选第三点。
        clear(dimension);

        // 客户端只认服务端下发的门列表（ClientPortalCache）；不推一次的话，
        // 这扇门要等玩家重登才会被渲染，看起来就像"点了没反应"。
        AeroPortalsNetwork.syncTo(serverPlayer);

        String shortId = link.id().toString().substring(0, 8);
        AeroPortals.LOGGER.info(
                "{} created portal link {} in {}: {}x{}, origin={}, axisW={}, axisH={}, normal={}, temp target={}",
                AeroPortals.MODID, shortId, dimension.location(), width, height,
                originA, axisW, axisH, normal, originB);
        tell(serverPlayer, ChatFormatting.GREEN, "message.aeroportal.frame.linked", width, height, shortId);
        return ItemInteractionResult.SUCCESS;
    }

    /**
     * 供后续接线读取某维度已登记的角点（副本，改它不会影响内部状态）。
     *
     * @return 两个槽位的数组，未选满的槽位为 {@code null}；该维度从未登记过时返回 {@code null}
     */
    public static BlockPos[] corners(ResourceKey<Level> dimension) {
        BlockPos[] stored = CORNERS.get(dimension);
        return stored == null ? null : stored.clone();
    }

    /** 清掉某维度的角点选择；接线成功后也应当调用它，避免下一次点击接在上一次残留上。 */
    public static void clear(ResourceKey<Level> dimension) {
        CORNERS.remove(dimension);
    }

    private static void tell(ServerPlayer player, ChatFormatting color, String key, Object... args) {
        player.displayClientMessage(Component.translatable(key, args).withStyle(color), false);
    }
}