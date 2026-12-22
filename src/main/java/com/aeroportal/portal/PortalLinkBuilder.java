package com.aeroportal.portal;

import com.aeroportal.AeroPortals;
import com.aeroportal.AeroPortalsNetwork;
import com.aeroportal.item.PortalConnectorItem;
import com.aeroportal.item.PortalConnectorState;
import com.aeroportal.net.AnchorPulsePayload;
import com.aeroportal.net.AnchorPulsePayload.Pulse;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;

/**
 * 「一扇门完成 → 配对 → 建 {@link PortalLink}」这条链路的唯一实现。
 *
 * <h2>为什么要单独一个类</h2>
 * <p>这条链路原本是 {@code PortalFrameBlock} 的私有方法，因为那时唯一的建门入口是"右键门框方块"。
 * 现在自由点（不依赖方块）也能建门，两条入口必须走<b>同一份</b>配对/校验/提示逻辑：
 * 复制一份出来，第一次"尺寸不一致的提示文案改了但只改了一边"就会让两条入口的行为悄悄分叉。
 *
 * <p>本类不碰方块、不碰物品交互结果，只认「玩家 + 手里那把连接器 + 已完成的门」，
 * 所以入口方（方块 useItemOn / 物品 useOn / 网络包）谁调都一样。
 */
public final class PortalLinkBuilder {

    private PortalLinkBuilder() {
    }

    /**
     * 记下一扇刚完成的门，并把结果告诉玩家；返回新状态（已写回 {@code stack}）。
     *
     * <p>两条面板文案由"这是第一扇还是第二扇门"决定，判定规则在
     * {@link PortalConnectorState#withCompletedDoor}，这里只负责说给人听。
     */
    public static PortalConnectorState recordDoor(ServerPlayer player, ItemStack stack,
                                                  PortalConnectorState selection, PortalDoorGeometry door) {
        // 本维度选点完成：角点/自由点交接给门，"选了一半"的状态随之清掉，
        // 否则下一记右键会被当成同一扇门的下一步。
        PortalConnectorState next = selection.withCompletedDoor(door);
        PortalConnectorItem.setState(stack, next);

        ResourceKey<Level> dimension = door.dimension();
        if (next.fresh() == null) {
            // 新门成为待配对的那一扇（没有更早的门，或同维默认覆盖）——此时 fresh 一定是空的
            tell(player, ChatFormatting.YELLOW, "message.aeroportal.frame.recorded",
                    dimensionName(dimension), (int) door.width(), (int) door.height());
        } else {
            // 两扇门齐了（异维度，或同维度且已开启 allowSameDimension）→ 只差玩家潜行右键确认
            tell(player, ChatFormatting.YELLOW, "message.aeroportal.frame.door_ready",
                    dimensionName(dimension), (int) door.width(), (int) door.height(),
                    dimensionName(next.awaiting().dimension()));
        }
        return next;
    }

    /**
     * 闭合黑曜石门框一键激活：第 1 次右键锁定门 A，第 2 次右键另一扇闭合黑曜石门框直接自动双向绑定（含同维）。
     */
    public static void activateObsidianFrame(MinecraftServer server, ServerPlayer player,
                                             ItemStack stack, PortalDoorGeometry door) {
        recordOrPairDoor(server, player, stack, PortalConnectorItem.stateOf(stack), door, false,
                "message.aeroportal.obsidian.first_locked",
                "message.aeroportal.obsidian.actionbar_first",
                "message.aeroportal.obsidian.same_frame");
    }

    /**
     * 无黑曜石边框的纯二维自由门激活：在任意空气或方块区域选出两扇零厚度平面即可直接配对
     * （允许同维度与跨维度，无需实体门框方块）。第 1 扇锁定为门 A，第 2 扇立即建门并清空状态。
     */
    public static PortalConnectorState recordFramelessDoor(MinecraftServer server, ServerPlayer player,
                                                           ItemStack stack, PortalConnectorState selection,
                                                           PortalDoorGeometry door) {
        if (server == null) {
            PortalConnectorState enabled = selection.allowSameDimension()
                    ? selection
                    : selection.withToggledSameDimension();
            return recordDoor(player, stack, enabled, door);
        }
        boolean thirdPoint = selection.pending() != null && selection.pending().plane() != null;
        recordOrPairDoor(server, player, stack, selection, door, thirdPoint,
                "message.aeroportal.frameless.first_locked",
                "message.aeroportal.frameless.actionbar_first",
                "message.aeroportal.obsidian.same_frame");
        return PortalConnectorItem.stateOf(stack);
    }

    /** 纯状态机判定结果：用于无框纯二维门与闭合黑曜石门框自动配对。 */
    public record AutoPairDecision(boolean lockFirst, boolean sameDoor, PortalConnectorState nextState) {
    }

    /**
     * 计算无框纯二维门或闭合黑曜石门框的自动配对决策：
     * 尚未锁定门 A（或已处于双门就绪状态）时锁定门 A 并开启同维配对；已有门 A 且中心不重叠时立即触发双向建门。
     */
    public static AutoPairDecision evaluateAutoPair(PortalConnectorState state, PortalDoorGeometry door) {
        PortalDoorGeometry awaiting = state == null ? null : state.awaiting();
        if (awaiting == null || state.fresh() != null) {
            return new AutoPairDecision(true, false, new PortalConnectorState(null, null, door, null, null, true));
        }
        if (isSameDoorCenter(awaiting, door)) {
            return new AutoPairDecision(false, true, state);
        }
        return new AutoPairDecision(false, false, PortalConnectorState.EMPTY);
    }

    private static void recordOrPairDoor(MinecraftServer server, ServerPlayer player, ItemStack stack,
                                         PortalConnectorState state, PortalDoorGeometry door, boolean thirdPoint,
                                         String firstLockedKey, String actionBarKey, String sameDoorKey) {
        AutoPairDecision decision = evaluateAutoPair(state, door);
        if (decision.lockFirst()) {
            PortalConnectorItem.setState(stack, decision.nextState());
            if (thirdPoint) AnchorPulsePayload.send(player, stack, Pulse.THIRD);
            tell(player, ChatFormatting.YELLOW, firstLockedKey,
                    dimensionName(door.dimension()), (int) door.width(), (int) door.height());
            tellActionBar(player, ChatFormatting.AQUA, actionBarKey,
                    (int) door.width(), (int) door.height());
            return;
        }
        if (decision.sameDoor()) {
            AnchorPulsePayload.reject(player, stack);
            tellActionBar(player, ChatFormatting.RED, sameDoorKey);
            return;
        }
        build(server, player, stack, door, state.awaiting(), thirdPoint);
    }

    private static boolean isSameDoorCenter(PortalDoorGeometry a, PortalDoorGeometry b) {
        if (!a.dimension().equals(b.dimension())) {
            return false;
        }
        org.joml.Vector3d ca = new org.joml.Vector3d(a.origin())
                .fma(a.width() * 0.5, a.axisW()).fma(a.height() * 0.5, a.axisH());
        org.joml.Vector3d cb = new org.joml.Vector3d(b.origin())
                .fma(b.width() * 0.5, b.axisW()).fma(b.height() * 0.5, b.axisH());
        return ca.distanceSquared(cb) < 0.25;
    }

    /**
     * 潜行右键：确认配对建门，或在「已锁定第一扇门」时切换同维配对模式。
     *
     * <ul>
     *   <li>{@code awaiting != null && fresh != null}：两扇门都已就绪，建门（会写入存档）并清空连接器；</li>
     *   <li>{@code awaiting != null && fresh == null}：切换 {@code allowSameDimension}，并通过 ActionBar
     *       提示当前处于「同维配对模式」还是「同维重选覆盖模式」；</li>
     *   <li>{@code awaiting == null} 且有半成品选点：当作放弃当前选点（{@code message.aeroportal.frame.cleared}）。</li>
     * </ul>
     */
    public static void confirm(MinecraftServer server, ServerPlayer player, ItemStack stack,
                               PortalConnectorState selection) {
        // IP 让位：这是「一扇门完成 → 配对 → 建 Link」的唯一闭合点，也是唯一需要拦的地方。
        // 托管期间不创建任何 aeroportal 门记录——门实体、朝向、跨门交互与破坏自毁全交给 IP，
        // 我们连几何都不翻译（2026-12-07 之前的中心/轴向换算桥已整体删除）。
        if (com.aeroportal.compat.IpCompat.pipelineDelegated()) {
            AnchorPulsePayload.reject(player, stack);
            tell(player, ChatFormatting.YELLOW, "message.aeroportal.delegated_to_ip");
            return;
        }
        PortalDoorGeometry first = selection.awaiting();
        PortalDoorGeometry second = selection.fresh();

        if (first != null && second != null) {
            // 传参顺序 = A/B 顺序：刚完成的那扇（second）做 A 侧，理由见 build 的注释（渲染只认 dimA）
            build(server, player, stack, second, first, false);
            return;
        }
        if (first != null) {
            PortalConnectorState next = selection.withToggledSameDimension();
            PortalConnectorItem.setState(stack, next);
            if (next.allowSameDimension()) {
                tellActionBar(player, ChatFormatting.GREEN,
                        "message.aeroportal.connector.mode_same_dim_pair",
                        dimensionName(first.dimension()));
            } else {
                tellActionBar(player, ChatFormatting.YELLOW,
                        "message.aeroportal.connector.mode_same_dim_overwrite",
                        dimensionName(first.dimension()));
            }
            return;
        }
        if (selection.cornerA() != null || selection.pending() != null) {
            // 只有半截选点：显式放弃，避免玩家被一个误点的角点/点卡住。
            // 这里清的是"所有半成品"（角点 + 自由点），而不是 undo() 退一步——
            // 潜行右键的语义是"我放弃这次选择"，退一步之后状态还在，玩家会以为没生效。
            PortalConnectorItem.setState(stack, selection.withoutPending().withoutCorner());
            tell(player, ChatFormatting.GRAY, "message.aeroportal.frame.cleared");
            return;
        }
        tell(player, ChatFormatting.GRAY, "message.aeroportal.frame.nothing_selected");
    }

    /**
     * 把两扇已完成的门配成一扇门。两侧各用<b>自己</b>的维度键与几何，不再有同维度偏移的临时行为。
     *
     * <p>参数顺序就是 A/B 顺序：{@code nearSide} 落 {@code endpoint a + dimA}，{@code farSide} 落
     * {@code endpoint b + dimB}。调用方刻意传"刚完成的那扇"做 A 侧，理由是渲染方向不对称：
     * {@code PortalRenderHook} 只画 {@code link.dimA() == 当前维度} 的门，B 侧仅仅作为"透过 A 看到的远端"存在。
     * 把玩家确认时所在的那一侧定为 A，他才有机会立刻看到门里有画面；反过来（旧门做 A）会让刚建好的门完全不渲染，
     * 玩家会以为"点了没反应"。传送本身是双向的（{@code PortalTeleportService} 两侧互为目的地），所以这只影响可见性。
     */
    private static void build(MinecraftServer server, ServerPlayer player, ItemStack stack,
                              PortalDoorGeometry nearSide, PortalDoorGeometry farSide, boolean thirdPoint) {
        // 建门要服务器实例：PortalLinkManager 自己持有 server，但它的来源 AeroPortals.links()
        // 要等 ServerStartedEvent 之后才非空；这里两个都判空，缺任何一个都当作"暂时不能建门"，
        // 而不是抛 NPE 把整个交互打挂（交互也可能在测试/数据生成环境里被非 ServerLevel 的 Level 调到）。
        PortalLinkManager manager = AeroPortals.links();
        if (manager == null || server == null) {
            AnchorPulsePayload.reject(player, stack);
            AeroPortals.LOGGER.warn("{} cannot create portal link: links={} server={}",
                    AeroPortals.MODID, manager, server);
            tell(player, ChatFormatting.RED, "message.aeroportal.frame.link_failed", "no server");
            return;
        }

        // 两侧维度都必须真的存在。PortalLink 只存 ResourceKey，维度缺失时这门永远进不去，
        // 与其建一扇"看得见但用不了"的门，不如当场拒绝并保留两扇门，换掉数据包/维度后还能重试。
        if (server.getLevel(nearSide.dimension()) == null) {
            AnchorPulsePayload.reject(player, stack);
            tell(player, ChatFormatting.RED, "message.aeroportal.frame.dimension_missing",
                    dimensionName(nearSide.dimension()));
            return;
        }
        if (server.getLevel(farSide.dimension()) == null) {
            AnchorPulsePayload.reject(player, stack);
            tell(player, ChatFormatting.RED, "message.aeroportal.frame.dimension_missing",
                    dimensionName(farSide.dimension()));
            return;
        }

        PortalLinkManager.PortalPair pair;
        try {
            pair = manager.createPair(nearSide.endpoint(server.getLevel(nearSide.dimension())),
                    farSide.endpoint(server.getLevel(farSide.dimension())),
                    nearSide.dimension(), farSide.dimension());
        } catch (RuntimeException failure) {
            AnchorPulsePayload.reject(player, stack);
            // 只 catch RuntimeException：Error（OOM 等）不该被吞掉，让它照常冒到崩溃报告里。
            AeroPortals.LOGGER.error("{} failed to create portal link {}:{} -> {}:{} ({}x{} / {}x{})",
                    AeroPortals.MODID,
                    dimensionName(nearSide.dimension()), nearSide.a().toShortString(),
                    dimensionName(farSide.dimension()), farSide.a().toShortString(),
                    (int) nearSide.width(), (int) nearSide.height(),
                    (int) farSide.width(), (int) farSide.height(), failure);
            tell(player, ChatFormatting.RED, "message.aeroportal.frame.link_failed",
                    failure.getClass().getSimpleName());
            return;
        }

        // createPair 的契约是"返回刚建好的正反向门对"，返回 null 或缺少任一侧都按失败处理。
        if (pair == null || pair.forward() == null || pair.reverse() == null) {
            AnchorPulsePayload.reject(player, stack);
            AeroPortals.LOGGER.error("{} PortalLinkManager#createPair returned null ({}x{} / {}x{})",
                    AeroPortals.MODID,
                    (int) nearSide.width(), (int) nearSide.height(),
                    (int) farSide.width(), (int) farSide.height());
            tell(player, ChatFormatting.RED, "message.aeroportal.frame.link_failed", "null link");
            return;
        }

        // 成功才清空手里这把连接器的全部状态：否则下一次点击会接在这一对上，
        // 玩家会以为"新门没生效"，其实是旧的一对还在等他确认。
        PortalConnectorItem.setState(stack, PortalConnectorState.EMPTY);
        manager.data().setOwner(pair.forward().id(), player.getUUID());
        manager.data().setOwner(pair.reverse().id(), player.getUUID());

        // createPair 内部已向在线玩家广播，这里兜底再同步一次，确保当前玩家立刻拿到正反向两条记录。
        AeroPortalsNetwork.syncTo(player);
        AnchorPulsePayload.send(player, stack, thirdPoint ? Pulse.THIRD_LINK : Pulse.LINK);

        String shortId = pair.pairId().toString().substring(0, 8);
        AeroPortals.LOGGER.info(
                "{} created bidirectional portal pair {} (fwd={} rev={}): {}:{} <-> {}:{}",
                AeroPortals.MODID, shortId,
                pair.forward().id().toString().substring(0, 8),
                pair.reverse().id().toString().substring(0, 8),
                dimensionName(nearSide.dimension()), nearSide.a().toShortString(),
                dimensionName(farSide.dimension()), farSide.a().toShortString());
        tell(player, ChatFormatting.GREEN, "message.aeroportal.frame.linked",
                (int) nearSide.width(), (int) nearSide.height(), shortId);

        // 两侧门面尺寸不一致时 PortalTransform 只做刚体映射、不做缩放：
        // 从较大一侧靠近边缘进入，出口会落在目标门面矩形之外（传送本身仍然发生）。
        // 不拒绝是因为"门大小不同"也可能是玩家有意为之（例如高门对宽门），但必须提示。
        if (Math.abs(nearSide.width() - farSide.width()) > 1.0E-6
                || Math.abs(nearSide.height() - farSide.height()) > 1.0E-6) {
            tell(player, ChatFormatting.YELLOW, "message.aeroportal.frame.size_mismatch",
                    (int) nearSide.width(), (int) nearSide.height(),
                    (int) farSide.width(), (int) farSide.height());
        }
    }

    /** 维度键 → 聊天里给人看的短名（"minecraft:the_nether" 比 ResourceKey.toString() 干净）。 */
    public static String dimensionName(ResourceKey<Level> dimension) {
        return dimension.location().toString();
    }

    public static void tell(ServerPlayer player, ChatFormatting color, String key, Object... args) {
        player.displayClientMessage(Component.translatable(key, args).withStyle(color), false);
    }

    public static void tellActionBar(ServerPlayer player, ChatFormatting color, String key, Object... args) {
        player.displayClientMessage(Component.translatable(key, args).withStyle(color), true);
    }
}
