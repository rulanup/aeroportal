package com.aeroportal.client.anchor;

import com.aeroportal.AeroPortals;
import com.aeroportal.item.PortalConnectorItem;
import com.aeroportal.anchor.AnchorPlan;
import com.aeroportal.net.AnchorPulsePayload;
import java.util.IdentityHashMap;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;

/** Only held stacks are tracked. A remote player's hotbar index is not synchronized. */
@EventBusSubscriber(modid = AeroPortals.MODID, value = Dist.CLIENT)
public final class AnchorAnimations {
    private static final Map<Player, Hands> PLAYERS = new IdentityHashMap<>();
    private static final Map<ItemStack, AnchorMotion> EQUIPPED = new IdentityHashMap<>();
    private static ClientLevel world;
    private static long generation;

    private AnchorAnimations() {}

    static AnchorMotion lookup(ItemStack stack) {
        return EQUIPPED.get(stack);
    }

    public static void accept(AnchorPulsePayload event) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || !(mc.level.getEntity(event.entityId()) instanceof Player player)) return;
        enter(mc.level);
        boolean off = event.slot() == Inventory.SLOT_OFFHAND;
        if (!off && player == mc.player && event.slot() != player.getInventory().selected) return;
        ItemStack stack = off ? player.getOffhandItem() : player.getMainHandItem();
        if (!(stack.getItem() instanceof PortalConnectorItem)) return;
        Hands hands = PLAYERS.computeIfAbsent(player, ignored -> new Hands());
        hands.followSwap(player);
        Binding binding = hands.bind(player, off, stack);
        // Selection + rejection can be processed within one server tick. The packet may
        // precede the vanilla slot/equipment update. Keep only the most recent outcome.
        binding.pending = event;
        binding.deadline = generation + 6;
    }

    @SubscribeEvent
    public static void tick(ClientTickEvent.Post event) {
        Minecraft mc = Minecraft.getInstance();
        enter(mc.level);
        if (world == null || mc.isPaused() || !world.tickRateManager().runsNormally()) return;
        generation++;
        EQUIPPED.clear();
        for (Player player : world.players()) {
            ItemStack main = player.getMainHandItem();
            ItemStack off = player.getOffhandItem();
            if (!(main.getItem() instanceof PortalConnectorItem) && !(off.getItem() instanceof PortalConnectorItem)) continue;
            Hands hands = PLAYERS.computeIfAbsent(player, ignored -> new Hands());
            hands.seen = generation;
            hands.followSwap(player);
            hands.advance(player, false, main);
            hands.advance(player, true, off);
        }
        PLAYERS.values().removeIf(h -> h.seen != generation);
    }

    @SubscribeEvent
    public static void leave(ClientPlayerNetworkEvent.LoggingOut event) {
        enter(null);
    }

    private static void enter(ClientLevel level) {
        if (world == level) return;
        world = level;
        EQUIPPED.clear();
        PLAYERS.clear();
    }

    private static final class Hands {
        private final Binding[] hands = new Binding[2];
        private long seen;

        // Remote equipment swaps may retain references, local inventory sync often sends
        // two copies. Match both sides before updating either binding. An in-flight flash
        // then follows the actual instrument rather than fading out on the opposite stack.
        void followSwap(Player owner) {
            Binding main = hands[0], off = hands[1];
            if (main == null || off == null || main.slot != owner.getInventory().selected) return;
            ItemStack newMain = owner.getMainHandItem(), newOff = owner.getOffhandItem();
            if (main.stack == newMain || off.stack == newOff) return;
            boolean swapped = main.stack == newOff && off.stack == newMain;
            if (!swapped && !(newMain.getItem() instanceof PortalConnectorItem
                    && newOff.getItem() instanceof PortalConnectorItem
                    && !main.state.equals(off.state)
                    && main.state.equals(AnchorPlan.of(newOff))
                    && off.state.equals(AnchorPlan.of(newMain)))) return;
            hands[0] = off.moveTo(newMain, owner.getInventory().selected);
            hands[1] = main.moveTo(newOff, Inventory.SLOT_OFFHAND);
        }

        Binding bind(Player owner, boolean off, ItemStack stack) {
            int index = off ? 1 : 0;
            int slot = off ? Inventory.SLOT_OFFHAND : owner.getInventory().selected;
            AnchorPlan state = AnchorPlan.of(stack);
            Binding b = hands[index];
            if (b == null || slot != b.slot || (b.stack != stack && b.state.equals(state))) {
                // The same components on a different physical stack indicate a replacement, not progress.
                b = hands[index] = new Binding(slot, AnchorMotion.Mode.from(state, world.dimension()));
            } else if (!state.equals(b.state)) {
                // A normal component sync replaces the whole client ItemStack. Keep the oscillator,
                // but an undo, clear or new selection must preempt any stale feedback.
                b.motion.play(null);
            }
            b.stack = stack;
            b.state = state;
            return b;
        }

        void advance(Player owner, boolean off, ItemStack stack) {
            if (!(stack.getItem() instanceof PortalConnectorItem)) {
                hands[off ? 1 : 0] = null;
                return;
            }
            Binding b = bind(owner, off, stack);
            if (b.pending != null) {
                if (generation > b.deadline) {
                    b.pending = null;
                } else if (b.pending.selection() == AnchorPulsePayload.selectionKey(b.state)) {
                    AnchorInput.confirmed(stack, b.pending.pulse(), b.state.mode());
                    b.motion.play(b.pending.pulse());
                    b.pending = null;
                }
            }
            b.motion.tick(AnchorMotion.Mode.from(b.state, world.dimension()), AnchorInput.aiming(stack));
            EQUIPPED.put(stack, b.motion);
        }
    }

    private static final class Binding {
        int slot;
        final AnchorMotion motion;
        ItemStack stack;
        AnchorPlan state;
        AnchorPulsePayload pending;
        long deadline;

        Binding(int slot, AnchorMotion.Mode initial) {
            this.slot = slot;
            this.motion = new AnchorMotion(initial);
        }

        Binding moveTo(ItemStack stack, int slot) {
            this.stack = stack;
            this.slot = slot;
            pending = null;
            return this;
        }
    }
}
