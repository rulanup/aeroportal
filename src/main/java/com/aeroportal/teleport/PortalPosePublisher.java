package com.aeroportal.teleport;

import com.aeroportal.net.PortalPosePayload;
import com.aeroportal.net.PortalPredictSweepPayload;
import com.aeroportal.portal.FrameSpace;
import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalLink;
import java.util.Collection;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.UUID;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.network.PacketDistributor;
import org.joml.Vector3d;

/** One optional, bounded packet per nearby network player. No tickets, player retention or pose polling. */
final class PortalPosePublisher {
    private static final int RANGE = 48;
    private static final Comparator<Nearby> NEAREST = Comparator.comparingDouble(Nearby::distanceSquared)
            .thenComparing(Nearby::link);
    private record Nearby(UUID link, double distanceSquared, PortalPosePayload.Endpoints poses) {}

    private final PriorityQueue<Nearby> closest = new PriorityQueue<>(NEAREST.reversed());

    void offer(UUID link, double distanceSquared, PortalPosePayload.Endpoints poses) {
        if (!(distanceSquared <= RANGE * RANGE)) return;
        Nearby next = new Nearby(link, distanceSquared, poses);
        if (closest.size() == PortalPosePayload.MAX_LINKS) {
            if (NEAREST.compare(next, closest.element()) >= 0) return;
            closest.remove();
        }
        closest.add(next);
    }

    Map<UUID, PortalPosePayload.Endpoints> samples() {
        Map<UUID, PortalPosePayload.Endpoints> result = new LinkedHashMap<>();
        for (var item : closest) result.put(item.link(), item.poses());
        return result;
    }

    static double distanceSquared(PortalGeometry door, Vec3 player) {
        Vector3d local = door.toLocal(new Vector3d(player.x, player.y, player.z));
        double u = local.x - Math.clamp(local.x, 0, door.width());
        double v = local.y - Math.clamp(local.y, 0, door.height());
        return u * u + v * v + local.z * local.z;
    }

    static void publish(MinecraftServer server, Collection<PortalLink> links, PortalPoseHistory history) {
        if (!history.hasMovingFrames()) return;
        var recipients = new IdentityHashMap<ServerPlayer, PortalPosePublisher>();
        for (var link : links) {
            if (!link.dimA().equals(link.dimB()) || (link.a().space() instanceof FrameSpace.World
                    && link.b().space() instanceof FrameSpace.World)) continue;
            var level = server.getLevel(link.dimA());
            if (level == null || level.players().isEmpty()) continue;
            PortalGeometry a = null, b = null;
            PortalPosePayload.Endpoints pair = null;
            for (var player : level.players()) {
                if (player.isRemoved() || player.isSpectator() || player.connection == null
                        || player.connection.getConnection().isMemoryConnection()
                        || !player.connection.hasChannel(PortalPosePayload.TYPE)
                        || !player.connection.hasChannel(PortalPredictSweepPayload.TYPE)) continue;
                if (pair == null) {
                    long tick = level.getGameTime();
                    var sample = history.publishedForClient(link, true, tick);
                    if (sample.isEmpty() || sample.get().tick() != tick) break;
                    var frame = sample.get();
                    a = link.a().resolve(s -> Optional.of(frame.source()));
                    b = link.b().resolve(s -> Optional.of(frame.destination()));
                    pair = new PortalPosePayload.Endpoints(frame.source(), frame.destination());
                }
                double distance = Math.min(distanceSquared(a, player.position()), distanceSquared(b, player.position()));
                if (distance <= RANGE * RANGE) {
                    recipients.computeIfAbsent(player, ignored -> new PortalPosePublisher()).offer(link.id(), distance, pair);
                }
            }
        }
        recipients.forEach((player, selection) -> PacketDistributor.sendToPlayer(player, new PortalPosePayload(
                player.level().dimension().location(), player.serverLevel().getGameTime(), selection.samples())));
    }
}
