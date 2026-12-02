package com.aeroportal.event;

import com.aeroportal.AeroPortals;
import com.aeroportal.AeroPortalsNetwork;
import com.aeroportal.item.PortalConnectorItem;
import com.aeroportal.item.PortalConnectorState;
import com.aeroportal.net.PortalConnectorActionPayload;
import com.aeroportal.portal.PortalLinkBuilder;
import net.minecraft.ChatFormatting;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;

/**
 * 连接器的左键：撤销上一个选点；潜行左键：清空全部选点。
 *
 * <h2>为什么撤销放在左键</h2>
 * <p>右键已经被两个动作占满了：非潜行 = 放一个点，潜行 = 确认配对建门。
 * 选点过程中一定会点错（三点手势尤其如此），所以必须有一个"退一步"的入口，
 * 而左键是唯一还没被用的、玩家不用学新键位的手势（参考实现 Immersive Portals 的
 * portal_wand 也是左键撤销、潜行左键看设置）。
 *
 * <p>这也解释了为什么"右键空气 = 清空"这个旧入口被撤掉：右键空气现在是"在空中放一个点"，
 * 那是自由点建门唯一能在半空中起手的方式，不能被清除语义占用。
 *
 * <h2>为什么只在"手里有选点"时才拦下挖方块</h2>
 * <p>没有选点时这个物品就只是一把连接器，玩家拿着它挖方块是完全正常的操作；
 * 无条件取消会让"拿着连接器就挖不了方块"，那是把工具变成了障碍物。
 *
 * <h2>为什么客户端也要取消</h2>
 * <p>原版在客户端就会开始挖（{@code MultiPlayerGameMode#startDestroyBlock} 里
 * {@code event.getUseItem()} 为 FALSE 时直接返回、不进入挖掘状态），
 * 只在服务端取消的话，客户端会先画出挖掘裂纹、再由服务端回滚，观感是"方块闪了一下"。
 * 两侧都取消之后，客户端从第一帧起就不进入挖掘状态。
 *
 * <p>创造模式另有一条：{@code setUseBlock}/{@code setUseItem} 在创造模式无效，
 * 但原版那个分支里单独判了 {@code isCanceled()}，所以 {@link #onLeftClickBlock} 里的
 * {@code setCanceled(true)} 在创造模式下同样有效（否则会一键秒掉方块）。
 */
@EventBusSubscriber(modid = AeroPortals.MODID, bus = EventBusSubscriber.Bus.GAME)
public final class PortalConnectorUndoHandler {

    private PortalConnectorUndoHandler() {
    }

    @SubscribeEvent
    public static void onLeftClickBlock(PlayerInteractEvent.LeftClickBlock event) {
        Player player = event.getEntity();
        ItemStack stack = player.getItemInHand(event.getHand());
        // 用 instanceof 而不是比较注册实例：这里要知道的只是"它是不是连接器"（同 PortalFrameBlock 的理由）
        if (!(stack.getItem() instanceof PortalConnectorItem)) {
            return;
        }
        PortalConnectorState state = PortalConnectorItem.stateOf(stack);
        if (state.isEmpty()) {
            return;
        }

        // 有选点：这一下是"撤销"，不是"挖方块"。取消之后原版不会再调用 Block#attack / 开始挖掘。
        event.setCanceled(true);

        // 客户端就到此为止：状态在服务端的 stack 上，客户端改不了（改了也会被下一次组件同步覆盖），
        // 让它提前 return 还能避免两端各弹一条提示。
        if (player.level().isClientSide()) {
            return;
        }
        // 事件在 START/STOP/ABORT（以及客户端按下期间的每 tick）都会来；只在"按下"这一次推进状态，
        // 否则按住不放会把整条选点一路撤空。
        if (event.getAction() != PlayerInteractEvent.LeftClickBlock.Action.START) {
            return;
        }
        if (!(player instanceof ServerPlayer serverPlayer)) {
            return;
        }

        if (serverPlayer.isShiftKeyDown()) {
            PortalConnectorItem.setState(stack, PortalConnectorState.EMPTY);
            PortalLinkBuilder.tell(serverPlayer, ChatFormatting.GREEN,
                    "message.aeroportal.connector.cleared");
        } else {
            PortalConnectorItem.setState(stack, state.undo());
            PortalLinkBuilder.tell(serverPlayer, ChatFormatting.GRAY,
                    "message.aeroportal.connector.undo");
        }
    }

    @SubscribeEvent
    public static void onLeftClickEmpty(PlayerInteractEvent.LeftClickEmpty event) {
        Player player = event.getEntity();
        if (!player.level().isClientSide()) {
            return;
        }
        ItemStack stack = player.getItemInHand(event.getHand());
        if (!(stack.getItem() instanceof PortalConnectorItem)) {
            return;
        }
        PortalConnectorState state = PortalConnectorItem.stateOf(stack);
        if (state.isEmpty()) {
            return;
        }
        AeroPortalsNetwork.sendConnectorAction(PortalConnectorActionPayload.undo(
                event.getHand() == InteractionHand.OFF_HAND, player.isShiftKeyDown()));
    }
}
