package com.aeroportal.event;

import com.aeroportal.AeroPortals;
import com.aeroportal.item.PortalConnectorItem;
import com.aeroportal.block.PortalFrameBlock;
import com.aeroportal.portal.PortalTargeting;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Player;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;

/** Stops accidental breaking and attacking, including while the first point is still only a preview. */
@EventBusSubscriber(modid = AeroPortals.MODID)
public final class PortalConnectorUndoHandler {
    private PortalConnectorUndoHandler() {}

    public static InteractionHand editingHand(Player player) {
        if (player == null || player.isSpectator()) return null;
        if (player.getMainHandItem().getItem() instanceof PortalConnectorItem) return InteractionHand.MAIN_HAND;
        if (player.getMainHandItem().isEmpty() && player.getOffhandItem().getItem() instanceof PortalConnectorItem) {
            return InteractionHand.OFF_HAND;
        }
        return null;
    }

    @SubscribeEvent
    public static void block(PlayerInteractEvent.LeftClickBlock event) {
        if (editingHand(event.getEntity()) != null) event.setCanceled(true);
    }

    @SubscribeEvent
    public static void attack(net.neoforged.neoforge.event.entity.player.AttackEntityEvent event) {
        if (editingHand(event.getEntity()) != null) event.setCanceled(true);
    }

    /** Frame destruction can remove a whole pair. Enforce the same ownership as the tool. */
    @SubscribeEvent
    public static void protectFrame(BlockEvent.BreakEvent event) {
        if (!(event.getState().getBlock() instanceof PortalFrameBlock)
                || !(event.getPlayer() instanceof ServerPlayer player) || player.hasPermissions(2)) return;
        var links = AeroPortals.links();
        if (links == null) return;
        for (var gate : PortalTargeting.gates(links.all(), links.frameProvider())) {
            if (gate.dimension().equals(player.level().dimension())
                    && PortalTargeting.touchesBlock(gate, event.getPos(), PortalTargeting.BLOCK_MARGIN)
                    && !links.data().editable(gate.linkId(), player.getUUID(), false)) {
                event.setCanceled(true);
                return;
            }
        }
    }
}
