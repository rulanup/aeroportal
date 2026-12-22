package com.aeroportal.item;

import com.aeroportal.anchor.AnchorPlan;
import com.aeroportal.portal.PortalDoorGeometry;
import com.aeroportal.portal.PortalLinkBuilder;
import com.aeroportal.portal.PortalPlaneMath;
import com.aeroportal.registry.ModDataComponents;
import java.util.List;
import net.minecraft.ChatFormatting;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.InteractionResultHolder;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.Level;
import org.joml.Vector3d;

/** The local press is claimed before block/entity interaction. Only AnchorServer mutates a draft. */
public class PortalConnectorItem extends Item {
    public PortalConnectorItem(Properties properties) {
        super(properties.stacksTo(1));
    }

    @Override
    public boolean shouldCauseReequipAnimation(ItemStack oldStack, ItemStack newStack, boolean slotChanged) {
        return slotChanged || !newStack.is(this);
    }

    @Override
    public void inventoryTick(ItemStack stack, Level level, net.minecraft.world.entity.Entity entity,
                              int slot, boolean selected) {
        if (!level.isClientSide && entity instanceof Player player
                && (selected || player.getOffhandItem() == stack)
                && !stack.has(ModDataComponents.ANCHOR_PLAN.get())) {
            stack.set(ModDataComponents.ANCHOR_PLAN.get(), AnchorPlan.of(stack).committed());
            stack.remove(ModDataComponents.CONNECTOR_STATE.get());
        }
    }

    @Override
    public InteractionResultHolder<ItemStack> use(Level level, Player player, InteractionHand hand) {
        return InteractionResultHolder.sidedSuccess(player.getItemInHand(hand), level.isClientSide());
    }

    @Override
    public InteractionResult useOn(UseOnContext context) {
        return InteractionResult.sidedSuccess(context.getLevel().isClientSide());
    }

    @Override
    public void appendHoverText(ItemStack stack, TooltipContext context,
                                List<Component> tooltipComponents, TooltipFlag tooltipFlag) {
        AnchorPlan plan = AnchorPlan.of(stack);
        tooltipComponents.add(Component.translatable(plan.mode().key()).withStyle(ChatFormatting.LIGHT_PURPLE));
        tooltipComponents.add(Component.translatable("anchor.aeroportal.controls").withStyle(ChatFormatting.GRAY));
        tooltipComponents.add(Component.translatable("anchor.aeroportal.shift").withStyle(ChatFormatting.GOLD));
        if (plan.first() != null) {
            tooltipComponents.add(Component.translatable("anchor.aeroportal.stored",
                    plan.first().dimension().location().toString(),
                    PortalPlaneMath.format(plan.first().width().length()),
                    PortalPlaneMath.format(plan.first().height().length())).withStyle(ChatFormatting.AQUA));
        }
    }

    /** Compatibility helper for pre-V3 component data. */
    public static void appendTooltip(PortalConnectorState state, List<Component> tooltipComponents) {
        PortalConnectorState current = state == null ? PortalConnectorState.EMPTY : state;

        if (current.isEmpty()) {
            tooltipComponents.add(Component.translatable("tooltip.aeroportal.connector.status.empty")
                    .withStyle(ChatFormatting.GRAY));
        } else if (current.readyToPair()) {
            PortalDoorGeometry a = current.awaiting();
            PortalDoorGeometry b = current.fresh();
            tooltipComponents.add(Component.translatable("tooltip.aeroportal.connector.status.ready",
                            dimensionLabel(a.dimension()), PortalPlaneMath.format(a.width()),
                            PortalPlaneMath.format(a.height()),
                            dimensionLabel(b.dimension()), PortalPlaneMath.format(b.width()),
                            PortalPlaneMath.format(b.height()))
                    .withStyle(ChatFormatting.GREEN));
        } else {
            if (current.awaiting() != null) {
                PortalDoorGeometry a = current.awaiting();
                tooltipComponents.add(Component.translatable("tooltip.aeroportal.connector.status.awaiting",
                                dimensionLabel(a.dimension()), PortalPlaneMath.format(a.width()),
                                PortalPlaneMath.format(a.height()))
                        .withStyle(ChatFormatting.YELLOW));
                if (current.allowSameDimension()) {
                    tooltipComponents.add(Component.translatable("tooltip.aeroportal.connector.mode.same_dim_pair")
                            .withStyle(ChatFormatting.AQUA));
                } else {
                    tooltipComponents.add(Component.translatable("tooltip.aeroportal.connector.mode.same_dim_overwrite")
                            .withStyle(ChatFormatting.GRAY));
                }
            }
            appendInProgressStatus(current, tooltipComponents);
        }

        tooltipComponents.add(Component.translatable("tooltip.aeroportal.connector.hint.right_click")
                .withStyle(ChatFormatting.DARK_GRAY));
        tooltipComponents.add(Component.translatable("tooltip.aeroportal.connector.hint.sneak_right_click")
                .withStyle(ChatFormatting.DARK_GRAY));
        tooltipComponents.add(Component.translatable("tooltip.aeroportal.connector.hint.remove")
                .withStyle(ChatFormatting.DARK_GRAY));
        tooltipComponents.add(Component.translatable("tooltip.aeroportal.connector.hint.left_click")
                .withStyle(ChatFormatting.DARK_GRAY));
        tooltipComponents.add(Component.translatable("tooltip.aeroportal.connector.hint.sneak_left_click")
                .withStyle(ChatFormatting.DARK_GRAY));
        tooltipComponents.add(Component.translatable("tooltip.aeroportal.connector.hint.frame_block")
                .withStyle(ChatFormatting.DARK_GRAY));
    }

    private static void appendInProgressStatus(PortalConnectorState state, List<Component> tooltipComponents) {
        PortalConnectorState.PendingSide pending = state.pending();
        if (pending != null) {
            String dim = dimensionLabel(pending.dimension());
            if (pending.plane() != null) {
                tooltipComponents.add(Component.translatable("tooltip.aeroportal.connector.status.point_two",
                                PortalPlaneMath.format(pending.plane().width()), dim)
                        .withStyle(ChatFormatting.YELLOW));
            } else if (pending.firstPoint() != null) {
                tooltipComponents.add(Component.translatable("tooltip.aeroportal.connector.status.point_one",
                                formatPoint(pending.firstPoint()), dim)
                        .withStyle(ChatFormatting.YELLOW));
            }
            return;
        }
        if (state.cornerA() != null) {
            tooltipComponents.add(Component.translatable("tooltip.aeroportal.connector.status.corner_a",
                            state.cornerA().toShortString(), dimensionLabel(state.cornerDimension()))
                    .withStyle(ChatFormatting.YELLOW));
        }
    }

    private static String dimensionLabel(ResourceKey<Level> dimension) {
        return dimension == null ? "?" : PortalLinkBuilder.dimensionName(dimension);
    }

    private static String formatPoint(Vector3d point) {
        return "(" + PortalPlaneMath.format(point.x) + ", "
                + PortalPlaneMath.format(point.y) + ", "
                + PortalPlaneMath.format(point.z) + ")";
    }

    /** 读取这件物品上的选点状态；从未写过时返回 {@link PortalConnectorState#EMPTY}（组件缺失，不是错误）。 */
    public static PortalConnectorState stateOf(ItemStack stack) {
        return read(stack, ModDataComponents.CONNECTOR_STATE.get());
    }

    /** 把状态写回这件物品；空状态写回时删掉组件，不留一份「写着空」的无用 NBT。 */
    public static void setState(ItemStack stack, PortalConnectorState state) {
        write(stack, ModDataComponents.CONNECTOR_STATE.get(), state);
    }

    /**
     * 按给定的组件类型读状态。
     *
     * <p>为什么要多一个「显式传类型」的重载：单元测试里拿不到注册过的 {@code DataComponentType}
     * （mod 的注册事件在纯 JUnit 里不会跑），只能自建一个同类型的组件。
     * 把读/写逻辑放在这个重载里，测试就能覆盖真正的读写语义，而不是另写一份仿制品。
     */
    public static PortalConnectorState read(ItemStack stack, DataComponentType<PortalConnectorState> type) {
        PortalConnectorState state = stack.get(type);
        return state == null ? PortalConnectorState.EMPTY : state;
    }

    /** 按给定的组件类型写状态；测试也走这个入口（为什么需要显式类型，见 {@link #read}）。 */
    public static void write(ItemStack stack, DataComponentType<PortalConnectorState> type,
                             PortalConnectorState state) {
        if (state == null || state.isEmpty()) {
            // 「清空」= 删掉组件。若改成 set 一份空状态，物品 NBT 里会永远挂着一个空复合标签：
            // 存档/网络包白白多一截，而且 isSameItemSameComponents 会把"用过的空连接器"和全新的判成不同。
            stack.remove(type);
        } else {
            stack.set(type, state);
        }
    }
}
