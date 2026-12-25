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

    /** 同一服务端 tick 内单艘船的只读采集结果：所有订阅玩家共享同一份 sections/samples/motion，不再逐玩家重复全船扫描。 */
    private record ShipTickSnapshot(Motion motion, Map<SectionPos, SablePlots.Source> sections,
                                    Map<BlockPos, PlotDrive.Sample> samples) {
        static ShipTickSnapshot collect(MinecraftServer server, SubLevelAccess ship) {
            var pose = ship.logicalPose();
            var motion = new Motion(server.getTickCount(), new Vector3d(pose.position()),
                    new Quaterniond(pose.orientation()), new Vector3d(pose.rotationPoint()));
            var sections = new LinkedHashMap<SectionPos, SablePlots.Source>();
            var samples = new HashMap<BlockPos, PlotDrive.Sample>();
            SablePlots.visit(ship, sections::put, be -> {
                if (be.isRemoved() || !(be instanceof PlotDrive.Source source)) return;
                var sample = source.aeroportal$sample();
                if (sample == null) return;
                samples.put(be.getBlockPos(), sample);
                // 原条件含 level != player.serverLevel()，而 level.players().isEmpty() 已蕴含玩家不在该 level，
                // 与具体订阅玩家无关，因此每船每 tick 执行一次即可，效果与逐玩家执行完全等价。
                if (sample.speed() != 0 && be.getLevel() instanceof ServerLevel level
                        && level.players().isEmpty() && server.isRunning()) {
                    level.resetEmptyTime();
                }
            });
            return new ShipTickSnapshot(motion, sections, samples);
        }
    }
    private static final Map<ServerPlayer, Map<Key, Sent>> SENT = new IdentityHashMap<>();

    static void reset() { SENT.clear(); }
    static void forget(ServerPlayer player) { SENT.remove(player); }

    interface Nested { void subscribe(ServerPlayer player, PortalLink link, ServerLevel level, Vector3d center); }

    static void tick(MinecraftServer server, Collection<PortalLink> links, PortalFrameProvider frames, Nested nested) {
        if (!SablePlots.available()) return;
        var players = server.getPlayerList().getPlayers();
        var shipSnapshots = new HashMap<Key, ShipTickSnapshot>();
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
                double radiusSq = radius * radius;
                for (var link : links) {
                    if (seen.size() >= 64 || seen.contains(link.id()) || link.pairId().equals(from.pair)
                            || !link.dimA().equals(from.level.dimension())) continue;
                    var entry = link.a().resolveOrEmpty(frames).orElse(null);
                    if (entry == null || entry.origin().distanceSquared(from.center) > radiusSq) continue;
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
                // 每艘船每 tick 最多采集一次（key 含 dimension + ship UUID，唯一对应一艘船）；
                // ShipTickSnapshot 内部 sections 只读共享，玩家状态各自记录已发送版本。
                var snap = shipSnapshots.computeIfAbsent(key, k -> ShipTickSnapshot.collect(server, ship));
                var motion = snap.motion();
                boolean changed = state.last == null || !state.last.position().equals(motion.position())
                        || !state.last.rotation().equals(motion.rotation()) || !state.last.pivot().equals(motion.pivot());
                // The first identical sample closes the interpolation interval when a body sleeps.
                if (changed || state.moving || motion.tick() - state.last.tick() >= 20) {
                    send(player, key, motion);
                    state.last = motion;
                }
                state.moving = changed;
                var sections = snap.sections();
                Map<BlockPos, PlotDrive.Sample> updates = animate ? snap.samples() : Map.of();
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
