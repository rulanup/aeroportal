package com.aeroportal.anchor;

import com.aeroportal.AeroPortals;
import com.aeroportal.anchor.IgnitionFrame.Error;
import com.aeroportal.block.PortalFrameBlock;
import com.aeroportal.compat.IpCompat;
import com.aeroportal.net.FrameGlow;
import com.aeroportal.net.FrameGlow.Phase;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.common.util.TriState;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import net.neoforged.neoforge.network.PacketDistributor;

/** Server thread only. Reservations are per player, independent of which flint was used first. */
@EventBusSubscriber(modid = AeroPortals.MODID)
public final class FrameIgnition {
    static final int TIMEOUT = 5 * 60 * 20;
    private record Draft(IgnitionFrame first, long deadline, Opening opening) {}
    private record Opening(IgnitionFrame second, ServerPlayer player, InteractionHand hand, ItemStack tool) {}
    private static final Map<UUID, Draft> drafts = new HashMap<>();

    private FrameIgnition() {}

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public static void click(PlayerInteractEvent.RightClickBlock event) {
        if (!event.getItemStack().is(Items.FLINT_AND_STEEL)
                || !(event.getLevel().getBlockState(event.getPos()).getBlock() instanceof PortalFrameBlock)) return;
        boolean denied = event.getUseItem() == TriState.FALSE || event.getUseBlock() == TriState.FALSE;
        event.setCanceled(true);
        event.setCancellationResult(InteractionResult.sidedSuccess(event.getLevel().isClientSide()));
        if (!(event.getEntity() instanceof ServerPlayer player)) return;
        if (denied || event.getLevel() != player.serverLevel()) {
            message(player, "denied");
            return;
        }
        use(player, event.getHand(), event.getPos(), event.getHitVec().getDirection());
    }

    static void use(ServerPlayer player, InteractionHand hand, BlockPos hit, Direction face) {
        UUID id = player.getUUID();
        var server = player.server;
        long now = server.overworld().getGameTime();
        Draft draft = drafts.get(id);
        if (draft != null && draft.opening != null) {
            message(player, "busy");
            return;
        }
        if (draft != null && (player.isShiftKeyDown() || now >= draft.deadline)) {
            clear(server, id);
            message(player, player.isShiftKeyDown() ? "cancel" : "timeout");
            return;
        }
        if (AeroPortals.links() == null || IpCompat.pipelineDelegated()) {
            message(player, "unavailable");
            return;
        }
        var tool = player.getItemInHand(hand);
        if (!tool.is(Items.FLINT_AND_STEEL) || !player.mayBuild() || player.isSpectator()
                || !player.mayUseItemAt(hit.relative(face), face, tool)) {
            message(player, "denied");
            return;
        }
        var scan = IgnitionFrame.scan(player, hit, face);
        if (scan.error() != null) {
            failure(player, scan.error());
            return;
        }
        var frame = scan.frame();
        if (reserved(frame, null)) {
            message(player, "overlap");
            return;
        }
        if (draft == null) {
            drafts.put(id, new Draft(frame, now + TIMEOUT, null));
            glow(server, id, frame, Phase.WAITING);
            damage(player, hand, tool);
            message(player, "waiting", (int) frame.side().width().length(), (int) frame.side().height().length());
        } else {
            var a = draft.first.side();
            var b = frame.side();
            if (a.width().lengthSqr() != b.width().lengthSqr() || a.height().lengthSqr() != b.height().lengthSqr()) {
                message(player, "size");
                return;
            }
            Error error = draft.first.validate(player, true);
            if (error == null && reserved(draft.first, id)) error = Error.OVERLAP;
            if (error != null) {
                failure(player, error);
                return;
            }
            drafts.put(id, new Draft(draft.first, now + FrameGlow.TRACE + FrameGlow.OPEN,
                    new Opening(frame, player, hand, tool)));
            glow(server, id, draft.first, Phase.OPENING);
            glow(server, id, frame, Phase.OPENING);
            message(player, "opening");
        }
        effects(server, frame, false);
    }

    static boolean reserved(AnchorPlan.Side side) {
        for (var draft : drafts.values()) {
            if (draft.first.conflicts(side) || (draft.opening != null && draft.opening.second.conflicts(side))) return true;
        }
        return false;
    }

    private static boolean reserved(IgnitionFrame frame, UUID except) {
        if (frame.occupied(AeroPortals.links())) return true;
        for (var entry : drafts.entrySet()) {
            if (entry.getKey().equals(except)) continue;
            var d = entry.getValue();
            if (frame.conflicts(d.first.side()) || d.first.conflicts(frame.side())) return true;
            if (d.opening != null && (frame.conflicts(d.opening.second.side())
                    || d.opening.second.conflicts(frame.side()))) return true;
        }
        return false;
    }

    @SubscribeEvent
    public static void tick(ServerTickEvent.Post event) {
        MinecraftServer server = event.getServer();
        if (drafts.isEmpty()) return;
        long now = server.overworld().getGameTime();
        // Finish outside the iterator. Chunk loading and Create callbacks can invalidate a draft.
        java.util.List<UUID> due = null;
        for (var entry : drafts.entrySet()) {
            var draft = entry.getValue();
            if (now >= draft.deadline) {
                if (due == null) due = new java.util.ArrayList<>();
                due.add(entry.getKey());
            } else if (draft.opening == null && (draft.deadline - now) % FrameGlow.REFRESH == 0) {
                glow(server, entry.getKey(), draft.first, Phase.WAITING);
            }
        }
        if (due != null) for (UUID id : due) expire(server, id, now);
    }

    static void expire(MinecraftServer server, UUID id, long now) {
        Draft draft = drafts.get(id);
        if (draft == null || now < draft.deadline) return;
        clear(server, id);
        if (draft.opening == null) message(server.getPlayerList().getPlayer(id), "timeout");
        else finish(id, draft);
    }

    private static void finish(UUID id, Draft draft) {
        Opening o = draft.opening;
        var player = o.player;
        var links = AeroPortals.links();
        if (links == null || IpCompat.pipelineDelegated() || !o.tool.is(Items.FLINT_AND_STEEL)
                || (player.getOffhandItem() != o.tool && player.getInventory().items.stream().noneMatch(s -> s == o.tool))) {
            message(player, "cancel");
            return;
        }
        Error error = draft.first.validate(player, true);
        if (error == null) error = o.second.validate(player, true);
        if (error == null && (reserved(draft.first, id) || reserved(o.second, id)
                || draft.first.conflicts(o.second.side()) || o.second.conflicts(draft.first.side()))) error = Error.OVERLAP;
        if (error != null) {
            failure(player, error);
            return;
        }
        AnchorServer.createOwnedPair(links, id, draft.first.side(), o.second.side());
        damage(player, o.hand, o.tool);
        effects(player.server, draft.first, true);
        effects(player.server, o.second, true);
        message(player, "success");
    }

    private static void damage(ServerPlayer player, InteractionHand hand, ItemStack tool) {
        if (!player.getAbilities().instabuild) tool.hurtAndBreak(1, player, LivingEntity.getSlotForHand(hand));
    }

    public static void broken(ServerLevel level, BlockPos pos) {
        if (drafts.isEmpty()) return;
        var server = level.getServer();
        drafts.entrySet().removeIf(entry -> {
            var d = entry.getValue();
            if (!d.first.touches(level, pos) && (d.opening == null || !d.opening.second.touches(level, pos))) return false;
            stopGlow(server, entry.getKey(), d);
            message(server.getPlayerList().getPlayer(entry.getKey()), "broken");
            return true;
        });
    }

    private static void clear(MinecraftServer server, UUID id) {
        var draft = drafts.remove(id);
        if (draft != null) stopGlow(server, id, draft);
    }

    private static void stopGlow(MinecraftServer server, UUID id, Draft draft) {
        glow(server, id, draft.first, Phase.CLEAR);
        if (draft.opening != null) glow(server, id, draft.opening.second, Phase.CLEAR);
    }

    @SubscribeEvent
    public static void logout(PlayerEvent.PlayerLoggedOutEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) clear(player.server, player.getUUID());
    }

    @SubscribeEvent
    public static void stopping(ServerStoppingEvent event) { drafts.clear(); }

    private static void glow(MinecraftServer server, UUID id, IgnitionFrame frame, Phase phase) {
        var side = frame.side();
        var support = AnchorFrame.resolve(side.frame());
        if (support == null && phase != Phase.CLEAR) return;
        Vec3 center = support == null ? null : support.world(side.center());
        var packet = new FrameGlow(id, side.dimension().location(), side.endpoint(), phase);
        for (var viewer : server.getPlayerList().getPlayers()) {
            if (viewer.level().dimension().equals(side.dimension()) && viewer.connection.hasChannel(FrameGlow.TYPE)
                    && (phase == Phase.CLEAR || viewer.position().distanceToSqr(center) < 160 * 160))
                PacketDistributor.sendToPlayer(viewer, packet);
        }
    }

    private static void effects(MinecraftServer server, IgnitionFrame frame, boolean success) {
        var side = frame.side();
        var level = server.getLevel(side.dimension());
        var support = AnchorFrame.resolve(side.frame());
        if (level == null || support == null) return;
        Vec3 p = support.world(side.center());
        level.playSound(null, p.x, p.y, p.z, success ? SoundEvents.AMETHYST_BLOCK_CHIME : SoundEvents.FLINTANDSTEEL_USE,
                SoundSource.BLOCKS, .85f, success ? .8f : 1f);
        level.sendParticles(ParticleTypes.PORTAL, p.x, p.y, p.z, success ? 22 : 9, .45, .65, .45, .22);
    }

    private static void failure(ServerPlayer player, Error error) {
        message(player, error.name().toLowerCase(Locale.ROOT));
    }

    private static void message(ServerPlayer player, String key, Object... args) {
        if (player != null && player.connection != null)
            player.displayClientMessage(Component.translatable("ignition.aeroportal." + key, args), true);
    }
}
