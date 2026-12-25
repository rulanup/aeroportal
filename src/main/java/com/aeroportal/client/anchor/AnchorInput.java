package com.aeroportal.client.anchor;

import com.aeroportal.AeroPortals;
import com.aeroportal.anchor.AnchorMath.Issue;
import com.aeroportal.anchor.AnchorPlan;
import com.aeroportal.anchor.AnchorPlan.Mode;
import com.aeroportal.client.PortalRenderHook;
import com.aeroportal.event.PortalConnectorUndoHandler;
import com.aeroportal.net.AnchorRequest;
import com.aeroportal.net.AnchorRequest.Action;
import com.aeroportal.net.AnchorRequest.Aim;
import com.aeroportal.net.AnchorPulsePayload.Pulse;
import java.util.ArrayDeque;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RenderFrameEvent;
import net.neoforged.neoforge.network.PacketDistributor;

/** Send one operation per key edge. Only the confirmed ItemStack advances the editor. */
@EventBusSubscriber(modid = AeroPortals.MODID, value = Dist.CLIENT)
public final class AnchorInput {
    private static final ArrayDeque<Action> deferred = new ArrayDeque<>();
    private static ClientLevel level;
    private static int slot = -1, sequence, inFlight, deadline, tick, messageUntil;
    private static UUID expected;
    private static AnchorCursor cursor;
    private static Issue issue = Issue.OK;
    private static String notice;
    private static int noticeUntil;
    private static boolean wantDrag, dragging;
    private static int dragStart;
    private static String lastHint;

    public static com.aeroportal.portal.PortalLink partner(UUID selected) {
        var links = com.aeroportal.client.ClientPortalCache.links();
        for (var link : links) {
            if (!link.id().equals(selected)) continue;
            for (var other : links)
                if (!other.id().equals(selected) && link.pairId().equals(other.pairId())) return other;
            break;
        }
        return null;
    }

    private static void deletionHint(Minecraft mc, AnchorPlan plan) {
        if (plan.mode() != Mode.REMOVE) { lastHint = null; return; }
        if (waiting() || notice() != null || warning() != Issue.OK) return;
        String key = "air";
        if (cursor.aim() != null) {
            boolean paired = partner(cursor.aim().target()) != null;
            key = (plan.pick() == null ? "select_" : "confirm_") + (!paired ? "last" : single() ? "one" : "both");
        }
        if (!key.equals(lastHint)) {
            mc.player.displayClientMessage(net.minecraft.network.chat.Component.translatable("anchor.aeroportal.delete." + key), true);
            lastHint = key;
        }
    }

    private AnchorInput() {}

    public static InteractionHand hand() {
        return PortalConnectorUndoHandler.editingHand(Minecraft.getInstance().player);
    }

    public static boolean active() {
        Minecraft mc = Minecraft.getInstance();
        return mc.level != null && mc.screen == null && hand() != null;
    }

    public static boolean aiming(ItemStack stack) {
        Minecraft mc = Minecraft.getInstance();
        return cursor != null && cursor.trial().ok() && active() && mc.player.getItemInHand(hand()) == stack;
    }

    public static AnchorCursor cursor() { return cursor; }
    public static Issue warning() { return tick < messageUntil ? issue : Issue.OK; }
    public static String notice() { return tick < noticeUntil ? notice : null; }

    static void confirmed(ItemStack stack, Pulse pulse, Mode mode) {
        if (pulse == Pulse.REJECT || !active() || Minecraft.getInstance().player.getItemInHand(hand()) != stack) return;
        notice = switch (pulse) {
            case RELEASE -> "removed";
            case THIRD -> "locked";
            default -> mode == Mode.REMOVE ? "restored" : mode == Mode.COPY ? "copied" : mode == Mode.MOVE ? "moved" : "linked";
        };
        noticeUntil = tick + (pulse == Pulse.THIRD ? 13 : 28);
    }
    public static boolean waiting() { return inFlight != 0; }
    public static void invalidate() { cursor = null; }

    public static boolean attack() {
        if (!active()) return false;
        Minecraft mc = Minecraft.getInstance();
        if (mc.options.keyShift.isDown() || mc.player.isShiftKeyDown()) {
            wantDrag = dragging = false;
            mc.setScreen(new AnchorSettingsScreen());
        } else {
            submit(Action.UNDO);
        }
        return true;
    }

    public static void use() {
        if (!active()) return;
        Minecraft mc = Minecraft.getInstance();
        boolean shift = single();
        var plan = AnchorPlan.of(mc.player.getItemInHand(hand()));
        if (plan.mode() == Mode.REMOVE) {
            refresh(mc, 1, true);
            if (shift && plan.pick() != null && cursor.aim() == null &&
                    AnchorCursor.sample(mc.player, plan.select(null), 1, null).aim() != null) {
                warn(Issue.TARGET);
                return;
            }
            if (shift && cursor.aim() != null) submit(Action.REMOVE_ONE);
            else if (shift && mc.hitResult != null && mc.hitResult.getType() == net.minecraft.world.phys.HitResult.Type.MISS)
                submit(Action.RESTORE);
            else submit(shift ? Action.CYCLE : Action.CONFIRM);
        } else submit(shift ? Action.CYCLE : Action.CONFIRM);
    }

    public static boolean single() {
        var mc = Minecraft.getInstance();
        return mc.options.keyShift.isDown() || mc.player.isShiftKeyDown();
    }

    public static void submit(Action action) {
        Minecraft mc = Minecraft.getInstance();
        if (hand() == null || mc.level == null || mc.getConnection() == null) return;
        selectSlot(mc);
        if (!mc.getConnection().hasChannel(AnchorRequest.TYPE) || !mc.getConnection().hasChannel(AnchorRequest.Reply.TYPE)) {
            warn(Issue.UNSUPPORTED);
            return;
        }
        if (action != Action.CONFIRM) wantDrag = dragging = false;
        if (waiting()) {
            // A queued confirm would be interpreted against a different constraint. Never
            // replay it with the current pointer. Undo and mode changes are safe to queue.
            if (!action.aimed() && action != Action.RESTORE && deferred.size() < 12) deferred.addLast(action);
            else warn(Issue.BUSY);
            return;
        }
        var plan = AnchorPlan.of(mc.player.getItemInHand(hand()));
        Aim aim = Aim.EMPTY;
        if (action.aimed()) {
            if (cursor == null || !cursor.plan().revision().equals(plan.revision())) refresh(mc, 1, true);
            if (cursor == null || cursor.aim() == null) {
                warn(cursor == null ? Issue.UNAVAILABLE : cursor.trial().issue());
                // This local refusal sends no request and can never signal a server success.
                var motion = AnchorAnimations.lookup(mc.player.getItemInHand(hand()));
                if (motion != null) motion.play(Pulse.REJECT);
                return;
            }
            aim = cursor.aim();
            if (plan.mode() == Mode.MOVE && plan.pick() == null) {
                wantDrag = true;
                dragStart = tick;
            } else wantDrag = dragging = false;
        }
        inFlight = ++sequence;
        expected = null;
        deadline = tick + 80;
        messageUntil = noticeUntil = 0;
        PacketDistributor.sendToServer(new AnchorRequest(inFlight, slot, plan.revision(),
                mc.level.dimension(), action, aim));
        mc.player.swing(hand());
    }

    public static void reply(AnchorRequest.Reply reply) {
        if (inFlight == 0 || reply.sequence() != inFlight) return;
        if (reply.issue() != Issue.OK) {
            warn(reply.issue());
            wantDrag = dragging = false;
            if (reply.issue() == Issue.STALE) deferred.clear();
            inFlight = 0;
        } else expected = reply.revision();
    }

    private static void warn(Issue problem) {
        issue = problem;
        messageUntil = tick + 30;
    }

    private static void reset() {
        lastHint = null;
        level = null;
        slot = -1;
        cursor = null;
        inFlight = messageUntil = noticeUntil = 0;
        expected = null;
        wantDrag = dragging = false;
        deferred.clear();
    }

    private static void selectSlot(Minecraft mc) {
        int current = hand() == InteractionHand.OFF_HAND ? Inventory.SLOT_OFFHAND : mc.player.getInventory().selected;
        if (level != mc.level || current != slot) {
            reset();
            level = mc.level;
            slot = current;
        }
    }

    @SubscribeEvent
    public static void leave(ClientPlayerNetworkEvent.LoggingOut event) { reset(); }

    @SubscribeEvent
    public static void tick(ClientTickEvent.Post event) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || hand() == null) {
            if (level != null) reset();
            return;
        }
        selectSlot(mc);
        if (mc.isPaused()) return;
        tick++;
        var plan = AnchorPlan.of(mc.player.getItemInHand(hand()));
        if (waiting() && plan.revision().equals(expected)) {
            inFlight = 0;
            expected = null;
            cursor = null;
        }
        if (waiting() && tick >= deadline) {
            reset();
            warn(Issue.STALE);
            return;
        }
        if (mc.screen != null || mc.getOverlay() != null) {
            cursor = null;
            wantDrag = dragging = false;
            return;
        }
        if (!waiting() && !deferred.isEmpty()) {
            submit(deferred.removeFirst());
            return;
        }
        if (wantDrag && plan.mode() == Mode.MOVE && plan.pick() != null && !waiting()) {
            if (mc.options.keyUse.isDown() && tick - dragStart >= 4) dragging = true;
            if (!mc.options.keyUse.isDown()) {
                wantDrag = false;
                if (dragging && cursor != null && cursor.trial().ok()) submit(Action.CONFIRM);
                dragging = false;
            }
        }
        refresh(mc, 1, true);
        deletionHint(mc, plan);
    }

    @SubscribeEvent
    public static void frame(RenderFrameEvent.Pre event) {
        Minecraft mc = Minecraft.getInstance();
        if (active() && mc.level == level && mc.getOverlay() == null && !mc.isPaused()
                && !PortalRenderHook.isRenderingPortalView()) {
            refresh(mc, event.getPartialTick().getGameTimeDeltaPartialTick(false), false);
        }
    }

    private static void refresh(Minecraft mc, float partial, boolean forced) {
        var player = mc.player;
        var plan = AnchorPlan.of(player.getItemInHand(hand()));
        if (!forced && cursor != null && cursor.plan() == plan) {
            if (plan.mode() == Mode.FRAME || (!plan.mode().constructs() && plan.pick() == null)) return;
            if (cursor.eye().distanceToSqr(player.getEyePosition(partial)) < 1e-10 &&
                    cursor.ray().distanceToSqr(player.getViewVector(partial)) < 1e-10) return;
        }
        cursor = AnchorCursor.sample(player, plan, partial, cursor);
    }
}
