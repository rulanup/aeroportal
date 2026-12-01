package com.aeroportal.block;

import com.aeroportal.AeroPortals;
import com.aeroportal.registry.ModItems;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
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

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 传送门门框方块。
 *
 * <p>当前职责只有一个：配合「传送门连接器」采集两个对角角点并做尺寸校验。
 * 真正的 {@code PortalLink} 还没有接上——建门需要 {@code PortalLinkManager} 和维度信息，
 * 那些由后续接线负责，这里只把"选好了哪块区域"这个事实记录下来。
 */
public class PortalFrameBlock extends Block {

    /** 门宽按含两端方块计，1 宽对应只有一列门框方块的窄门。 */
    public static final int MIN_WIDTH = 1;
    public static final int MAX_WIDTH = 21;

    /** 门高按含两端方块计；1 高的"门"没有可站立的通道，所以下限是 2。 */
    public static final int MIN_HEIGHT = 2;
    public static final int MAX_HEIGHT = 21;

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

        // 状态 3：已经有一对完整角点 → 再点一下就是重新开始，旧的 B 角作废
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

        int width = Math.max(dx, dz) + 1; // 差值 +1 才是含两端的方块数
        int height = dy + 1;

        if (width < MIN_WIDTH || width > MAX_WIDTH || height < MIN_HEIGHT || height > MAX_HEIGHT) {
            // 超限不登记，但保留角点 A：玩家换个对角点再点一次即可，不用从头开始
            tell(serverPlayer, ChatFormatting.RED, "message.aeroportal.frame.size_out_of_range",
                    width, MIN_WIDTH, MAX_WIDTH, height, MIN_HEIGHT, MAX_HEIGHT);
            return ItemInteractionResult.SUCCESS;
        }

        corners[1] = pos.immutable();
        AeroPortals.LOGGER.info("{} portal frame corners ready in {}: A={} B={} ({}x{}), waiting for link wiring",
                AeroPortals.MODID, dimension.location(), cornerA.toShortString(), pos.toShortString(),
                width, height);
        tell(serverPlayer, ChatFormatting.GREEN, "message.aeroportal.frame.ready", width, height);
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