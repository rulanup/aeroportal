package com.aeroportal.item;

import com.aeroportal.AeroPortalsNetwork;
import com.aeroportal.net.PortalConnectorActionPayload;
import com.aeroportal.portal.ObsidianFrameScanner;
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
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3d;

/**
 * 传送门连接器：选点、配对、建门的入口物品。
 *
 * <h2>两条选点路径</h2>
 * <ul>
 *   <li><b>门框路径</b>：对着门框方块右键登记两个对角角点，取门框内腔当门面。
 *       这条路径由 {@code PortalFrameBlock#useItemOn} 接住（非潜行右键方块），几何对齐方块、必然竖直。</li>
 *   <li><b>自由点路径</b>：对着任意位置（方块或空气）右键，三点定一扇任意平面的门。
 *       命中点只有客户端知道，因此由本类把点算好后发 {@code PortalSelectPointPayload} 给服务端，
 *       服务端状态机在 {@link PortalPointSelection}。</li>
 * </ul>
 * <p>两条路径完成一扇门之后完全合流（同一份状态、同一个 {@code PortalLinkBuilder}）。
 *
 * <h2>手势</h2>
 * <pre>
 * 右键（方块或空气）    → 放一个点
 * 潜行 + 右键           → 确认配对建门（缺一半则提示缺什么）
 * 潜行 + 右键（空手）   → 拆掉准星指向或脚下最近的那扇门（见 PortalRemovalService）
 * 左键                  → 撤销上一个点（不挖方块）
 * 潜行 + 左键           → 清空全部选点
 * </pre>
 * <p>为什么"右键空气 = 清除"这个旧手势被撤掉：右键空气现在是自由点路径在空中放点的唯一方式。
 * 清除入口搬到左键（{@code PortalConnectorUndoHandler}），与参考实现一致。
 *
 * <h2>为什么选点状态存在物品上，而不是服务端静态表</h2>
 * <p>旧实现把「玩家 UUID → 选点」放进 {@code PortalFrameBlock} 的静态 {@code Map}，
 * 于是状态属于<b>玩家</b>而不属于<b>物品</b>：同一个人手里的两把连接器共用同一份选点，
 * 玩家之间互相递连接器时状态也跟着人走而不是跟着物品走。这两种行为都说不通。
 * 存进 {@code ItemStack} 的数据组件之后，键是物品实例本身，这些问题一次性消失，
 * 还顺带省掉了「玩家登出后谁来回收这条 UUID 记录」的整个问题（物品栏由存档负责）。
 *
 * <h2>为什么用 DataComponentType 而不是自己往 CompoundTag 里塞键</h2>
 * <p>1.21.1 的 {@code ItemStack} 已经没有「随便挂一个 CompoundTag」这条路了：数据一律走组件。
 * 组件还自带三件免费的东西：{@code Codec} 负责存档、{@code StreamCodec} 负责同步、
 * 而且组件参与 {@code isSameItemSameComponents}，带不同选点的两把连接器不会被当成可合并的一摞。
 *
 * <h2>为什么强制不可堆叠</h2>
 * <p>若允许 64 个一摞，这 64 个就是<b>同一个</b> {@code ItemStack}，共享同一份组件——
 * 又绕回「所有连接器共用一个状态」的老问题，只是范围小了点。见构造器里的 {@code stacksTo(1)}。
 */
public class PortalConnectorItem extends Item {

    public PortalConnectorItem(Properties properties) {
        // 不可堆叠的理由见类注释：选点状态是「每个物品实例一份」，堆叠会让实例概念消失
        super(properties.stacksTo(1));
    }

    /**
     * 右键空气：把准星指向的世界点交给服务端，作为自由点路径的一次选点（潜行时改为"确认配对"）。
     *
     * <p>为什么要发包：1.21.1 的 {@code Item#use} 拿不到命中点——原版只发
     * {@code ServerboundUseItemPacket}（带朝向，不带射线结果），服务端因此不知道玩家到底点了哪儿。
     * 既然命中点只有客户端知道，就在客户端算好发过去（详见 {@code PortalSelectPointPayload}）。
     *
     * <p>为什么清除不再在这里：右键空气现在是"放点"，这个手势已经被占用了。
     * 清空入口搬到了左键（{@code PortalConnectorUndoHandler}：左键撤销一步、潜行左键清空），
     * 和参考实现一致——它也用左键撤销选点。
     */
    @Override
    public InteractionResultHolder<ItemStack> use(Level level, Player player, InteractionHand hand) {
        ItemStack stack = player.getItemInHand(hand);
        if (level.isClientSide) {
            if (player.isShiftKeyDown()) {
                // 潜行右键的语义按"手里有没有选点"分流：有选点是确认配对，空手是拆门。
                // 不新增手势的理由：右键/左键/潜行组合已经被选点、撤销、清空占满，
                // 而"空手时潜行右键"原本只弹一句"还没选点"，是唯一没有实际作用的一格。
                if (stateOf(stack).isEmpty()) {
                    AeroPortalsNetwork.sendConnectorAction(PortalConnectorActionPayload.removeTarget(
                            hand == InteractionHand.OFF_HAND));
                } else {
                    AeroPortalsNetwork.sendSelection(player, hand, new Vector3d(), true);
                }
            } else {
                sendDragClick(player, hand, stack);
            }
            return InteractionResultHolder.sidedSuccess(stack, true);
        }
        return InteractionResultHolder.sidedSuccess(stack, false);
    }

    /**
     * 右键方块（不含门框方块——那种情况被 {@code PortalFrameBlock#useItemOn} 先接住了）：
     * 支持闭合黑曜石门框一键激活与网格吸附+平面锁定两点拉框。
     */
    @Override
    public InteractionResult useOn(UseOnContext context) {
        Player player = context.getPlayer();
        if (player == null) {
            return InteractionResult.PASS;
        }
        if (context.getLevel().isClientSide) {
            InteractionHand hand = context.getHand();
            ItemStack stack = context.getItemInHand();
            if (player.isShiftKeyDown()) {
                // 与 use() 同一套分流：空手潜行右键 = 拆准星/脚下那扇门
                if (stateOf(stack).isEmpty()) {
                    AeroPortalsNetwork.sendConnectorAction(PortalConnectorActionPayload.removeTarget(
                            hand == InteractionHand.OFF_HAND));
                } else {
                    AeroPortalsNetwork.sendSelection(player, hand, new Vector3d(), true);
                }
            } else {
                PortalConnectorState state = stateOf(stack);
                PortalConnectorState.PendingSide pending = state.pending();
                boolean sameDimPending = pending != null && player.level().dimension().equals(pending.dimension());
                if (sameDimPending && pending.hasLockedDrag()) {
                    Vector3d end = PortalSelectionCursor.resolveDragEnd(
                            player, pending.firstPoint(), pending.normal());
                    AeroPortalsNetwork.sendConnectorAction(PortalConnectorActionPayload.commitDrag(
                            hand == InteractionHand.OFF_HAND, end.x, end.y, end.z));
                } else if (!sameDimPending && ObsidianFrameScanner.scan(
                        context.getLevel(), context.getLevel().dimension(),
                        context.getClickedPos(), context.getClickedFace(),
                        new Vector3d(player.getEyePosition().x, player.getEyePosition().y, player.getEyePosition().z),
                        new Vector3d(player.getLookAngle().x, player.getLookAngle().y, player.getLookAngle().z))
                        .isPresent()) {
                    AeroPortalsNetwork.sendConnectorAction(PortalConnectorActionPayload.activateObsidian(
                            hand == InteractionHand.OFF_HAND, context.getClickedPos(), context.getClickedFace()));
                } else {
                    sendDragClick(player, hand, stack);
                }
            }
        }
        return InteractionResult.SUCCESS;
    }

    private static void sendDragClick(Player player, InteractionHand hand, ItemStack stack) {
        PortalConnectorState state = stateOf(stack);
        PortalConnectorState.PendingSide pending = state.pending();
        boolean sameDimPending = pending != null && player.level().dimension().equals(pending.dimension());
        boolean offhand = hand == InteractionHand.OFF_HAND;
        if (sameDimPending && pending.hasLockedDrag()) {
            Vector3d end = PortalSelectionCursor.resolveDragEnd(
                    player, pending.firstPoint(), pending.normal());
            AeroPortalsNetwork.sendConnectorAction(PortalConnectorActionPayload.commitDrag(
                    offhand, end.x, end.y, end.z));
            return;
        }
        if (sameDimPending && pending.firstPoint() != null) {
            // 兼容旧 3 点半成品状态
            AeroPortalsNetwork.sendSelection(player, hand, aimPoint(player), false);
            return;
        }
        PortalSelectionCursor.CursorTarget target = PortalSelectionCursor.resolveIdleCursor(player);
        if (target.obsidianMatch() != null) {
            HitResult hit = player.pick(player.blockInteractionRange(), 1.0F, false);
            if (hit instanceof net.minecraft.world.phys.BlockHitResult blockHit) {
                AeroPortalsNetwork.sendConnectorAction(PortalConnectorActionPayload.activateObsidian(
                        offhand, blockHit.getBlockPos(), blockHit.getDirection()));
                return;
            }
        }
        AeroPortalsNetwork.sendConnectorAction(PortalConnectorActionPayload.startDrag(
                offhand,
                target.point().x, target.point().y, target.point().z,
                target.normal().x, target.normal().y, target.normal().z));
    }

    /**
     * 准星指向的世界点：命中方块就用命中点，否则取视线尽头的那个点。
     *
     * <p>为什么用 {@code pick} 而不是直接读 {@code Minecraft.hitResult}：右键空气时
     * {@code hitResult} 是 MISS（没有方块），而这里需要一个具体的空气点作为门角。
     * "射线尽头"是玩家对"准星指向哪儿"最自然的理解。
     *
     * <p>为什么对齐到半格：不加这一层，玩家永远得不到整/半格尺寸的门（每次都是 2.734 宽），
     * 也没法和门框路径的整数尺寸对上观感。
     */
    private static Vector3d aimPoint(Player player) {
        double reach = player.blockInteractionRange();
        HitResult hit = player.pick(reach, 1.0F, false);
        if (hit.getType() == HitResult.Type.BLOCK) {
            Vec3 location = hit.getLocation();
            return PortalPlaneMath.align(new Vector3d(location.x, location.y, location.z));
        }
        Vec3 eye = player.getEyePosition();
        Vec3 look = player.getLookAngle();
        return PortalPlaneMath.align(new Vector3d(
                eye.x + look.x * reach, eye.y + look.y * reach, eye.z + look.z * reach));
    }

    /**
     * 按物品当前 {@link PortalConnectorState} 展示动态状态行与 5 种手势说明。
     */
    @Override
    public void appendHoverText(ItemStack stack, TooltipContext context,
                                List<Component> tooltipComponents, TooltipFlag tooltipFlag) {
        appendTooltip(stateOf(stack), tooltipComponents);
    }

    /**
     * 生成连接器 Tooltip 行；抽成纯方法以便在无注册表的 JUnit 测试中直接验证。
     */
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
