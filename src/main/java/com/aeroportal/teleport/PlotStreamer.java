package com.aeroportal.teleport;

import com.aeroportal.compat.SablePlots;
import com.aeroportal.net.PlotPayload;
import com.aeroportal.net.PlotDrive;
import net.minecraft.core.BlockPos;
import com.aeroportal.net.PlotPayload.Motion;
import com.aeroportal.net.PlotPayload.Section;
import com.aeroportal.portal.PortalFrameProvider;
import com.aeroportal.portal.PortalLink;
import dev.ryanhcode.sable.companion.SubLevelAccess;
import java.util.*;
import net.minecraft.core.SectionPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.network.PacketDistributor;
import org.joml.Quaterniond;
import org.joml.Vector3d;

/** Only active, loaded plots are observed. No plot coordinates enter the world chunk streamer. */
final class PlotStreamer {
    private record Key(ResourceLocation dimension, UUID ship) {}
    private record View(ServerLevel level, Vector3d center, int depth, UUID pair) {}
    private static final class Sent {
        final Map<SectionPos, SablePlots.Source> sections = new HashMap<>();
        final Map<BlockPos, PlotDrive.Sample> drives = new HashMap<>();
        Motion last;
        boolean moving;
    }
    private static final Map<ServerPlayer, Map<Key, Sent>> SENT = new IdentityHashMap<>();

    static void reset() { SENT.clear(); }
    static void forget(ServerPlayer player) { SENT.remove(player); }

    interface Nested { void subscribe(ServerPlayer player, PortalLink link, ServerLevel level, Vector3d center); }

    static void tick(MinecraftServer server, Collection<PortalLink> links, PortalFrameProvider frames, Nested nested) {
        if (!SablePlots.available()) return;
        var players = server.getPlayerList().getPlayers();
        SENT.keySet().removeIf(p -> p.isRemoved() || !players.contains(p));
        for (var player : players) {
            if (player.connection == null || !player.connection.getConnection().isConnected()
                    || !player.connection.hasChannel(PlotPayload.TYPE)) continue;
            var sent = SENT.computeIfAbsent(player, k -> new HashMap<>());
            if (links.isEmpty() && sent.isEmpty()) continue;
            Map<Key, SubLevelAccess> visible = new LinkedHashMap<>();
            var queue = new ArrayDeque<View>();
            var seen = new HashSet<UUID>();
            queue.add(new View(player.serverLevel(), new Vector3d(player.getX(), player.getEyeY(), player.getZ()), 0, null));
            while (!queue.isEmpty() && seen.size() < 64) {
                var from = queue.removeFirst();
                double radius = from.depth == 0 ? PortalViewStreamer.ACTIVATION_RANGE : 64;
                for (var link : links) {
                    if (seen.size() >= 64 || seen.contains(link.id()) || link.pairId().equals(from.pair)
                            || !link.dimA().equals(from.level.dimension())) continue;
                    var entry = link.a().resolveOrEmpty(frames).orElse(null);
                    if (entry == null || entry.origin().distanceSquared(from.center) > radius * radius) continue;
                    var exit = link.b().resolveOrEmpty(frames).orElse(null);
                    ServerLevel target = server.getLevel(link.dimB());
                    if (exit == null || target == null) continue;
                    seen.add(link.id());
                    var center = new Vector3d(exit.origin()).fma(exit.width() * .5, exit.axisW())
                            .fma(exit.height() * .5, exit.axisH());
                    if (from.depth + 1 < 5) queue.addLast(new View(target, center, from.depth + 1, link.pairId()));
                    if (from.depth > 0) nested.subscribe(player, link, target, center);
                    boolean remote = target != player.serverLevel() || PortalViewStreamer.needsRemoteStreaming(
                            player.getX(), player.getZ(), player.requestedViewDistance(),
                            (int)Math.floor(center.x) >> 4, (int)Math.floor(center.z) >> 4);
                    for (var ship : SablePlots.near(target, center, 80)) {
                        // Tracking distance is a Sable decision and need not match terrain distance.
                        if (!remote && SablePlots.tracked(ship, player.getUUID())) continue;
                        visible.putIfAbsent(new Key(target.dimension().location(), ship.getUniqueId()), ship);
                    }
                }
            }
            sent.keySet().removeIf(key -> {
                if (visible.containsKey(key)) return false;
                send(player, key, new PlotPayload.Remove());
                return true;
            });
            boolean animate = player.connection.hasChannel(PlotDrive.TYPE);
            int budget = 12;
            for (var entry : visible.entrySet()) {
                var key = entry.getKey();
                var ship = entry.getValue();
                var state = sent.computeIfAbsent(key, k -> new Sent());
                var pose = ship.logicalPose();
                var motion = new Motion(server.getTickCount(), new Vector3d(pose.position()),
                        new Quaterniond(pose.orientation()), new Vector3d(pose.rotationPoint()));
                boolean changed = state.last == null || !state.last.position().equals(motion.position())
                        || !state.last.rotation().equals(motion.rotation()) || !state.last.pivot().equals(motion.pivot());
                // The first identical sample closes the interpolation interval when a body sleeps.
                if (changed || state.moving || motion.tick() - state.last.tick() >= 20) {
                    send(player, key, motion);
                    state.last = motion;
                }
                state.moving = changed;
                var sections = new LinkedHashMap<SectionPos, SablePlots.Source>();
                Map<BlockPos, PlotDrive.Sample> updates = new HashMap<>();
                SablePlots.visit(ship, sections::put, !animate ? null : be -> {
                    if (!be.isRemoved() && be instanceof PlotDrive.Source source) {
                        var sample = source.aeroportal$sample();
                        if (sample != null) {
                            updates.put(be.getBlockPos(), sample);
                            // A loaded plot can outlive an empty dimension's BE ticking window.
                            // Only active remote machinery has an observer here. Do not force chunks
                            // or tick block entities ourselves. Stop on loss of the view or shutdown.
                            if (sample.speed() != 0 && be.getLevel() instanceof ServerLevel level
                                    && level != player.serverLevel() && level.players().isEmpty() && server.isRunning()) {
                                level.resetEmptyTime();
                            }
                        }
                    }
                });
                state.sections.keySet().removeIf(pos -> {
                    if (sections.containsKey(pos)) return false;
                    send(player, key, new Section(pos, new int[0]));
                    return true;
                });
                for (var part : sections.entrySet()) {
                    if (budget == 0) break;
                    if (part.getValue().equals(state.sections.get(part.getKey()))) continue;
                    send(player, key, new Section(part.getKey(), part.getValue().snapshot()));
                    state.sections.put(part.getKey(), part.getValue());
                    budget--;
                }
                if (animate) {
                    state.drives.keySet().removeIf(pos -> {
                        if (updates.containsKey(pos)) return false;
                        PacketDistributor.sendToPlayer(player, new PlotDrive(key.dimension, key.ship, pos, null));
                        return true;
                    });
                    updates.forEach((pos, sample) -> {
                        var section = SectionPos.of(pos);
                        if (!sections.containsKey(section) || !sections.get(section).equals(state.sections.get(section))) return;
                        if (!sample.equals(state.drives.put(pos, sample)))
                            PacketDistributor.sendToPlayer(player, new PlotDrive(key.dimension, key.ship, pos, sample));
                    });
                }
            }
        }
    }

    private static void send(ServerPlayer player, Key key, PlotPayload.Update update) {
        PacketDistributor.sendToPlayer(player, new PlotPayload(key.dimension, key.ship, update));
    }
}
