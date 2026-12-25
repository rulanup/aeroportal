package com.aeroportal.compat.create.bridge;

import com.aeroportal.AeroPortals;
import com.aeroportal.compat.create.PortalRailLayout.Mouth;
import com.aeroportal.mixin.ServerGamePacketListenerAccessor;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.teleport.PortalTeleportService;
import com.simibubi.create.content.trains.entity.Carriage;
import com.simibubi.create.content.trains.entity.CarriageContraptionEntity;
import com.simibubi.create.content.trains.entity.Train;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.phys.Vec3;

/** Create hands seated passengers over by seat index. Standing players have only a deck contact. */
final class StandingTrainRiders {
    private static final double FLOOR_TOLERANCE = 0.15;
    private final Map<UUID, Arrival> arrivals = new HashMap<>();
    private final Map<UUID, Contact> contacts = new HashMap<>();

    private record Contact(CarriageContraptionEntity carriage, Vec3 position, Vec3 local, int tick) {
    }

    boolean isArriving(UUID player) {
        return arrivals.containsKey(player);
    }

    void confirm(ServerPlayer player, UUID transfer) {
        Arrival arrival = arrivals.get(player.getUUID());
        if (arrival != null) {
            arrival.handoff.confirm(player, transfer);
        }
    }

    boolean waitingFor(Train train) {
        for (Arrival arrival : arrivals.values()) {
            if (arrival.carriage.getCarriage() != null && arrival.carriage.getCarriage().train == train
                    && !arrival.carriage.getContraption().isHiddenInPortal(floorAt(arrival.local))) {
                return true;
            }
        }
        return false;
    }

    void tick(MinecraftServer server) {
        contacts.values().removeIf(contact -> server.getTickCount() - contact.tick() > 1);
        arrivals.values().removeIf(arrival -> !arrival.follow());
        if (!CreateRailPortals.INSTANCE.hasCrossings()) {
            return;
        }
        for (ServerLevel level : server.getAllLevels()) {
            // A successful crossing removes the player from the source level's player list.
            for (ServerPlayer player : List.copyOf(level.players())) {
                if (!eligible(player) || player.isChangingDimension() || CreateRailPortals.INSTANCE.isArriving(player.getUUID())) {
                    continue;
                }
                // 区块粗筛：远离任何门轨 mouth 的玩家不可能站在跨门甲板上，免去每玩家一次实体盒查询。
                if (!CreateRailPortals.INSTANCE.hasStandingMouthNear(level, player.getX(), player.getZ())) {
                    continue;
                }
                for (var train : touchingCarriages(player)) {
                    if (cross(player, train)) {
                        break;
                    }
                }
            }
        }
    }

    private static List<CarriageContraptionEntity> touchingCarriages(Player player) {
        // Minecraft indexes a long carriage by its origin section. A rear cab may be in
        // the adjacent section. Keep the contact box unchanged when looking there.
        var contact = player.getBoundingBox().inflate(0.6);
        return player.level().getEntitiesOfClass(CarriageContraptionEntity.class, contact.inflate(16, 0, 16),
                car -> car.getBoundingBox().intersects(contact));
    }

    static boolean onSplitDeck(Player player) {
        if (!player.isAlive() || player.isPassenger() || player.isSpectator() || player.getAbilities().flying
                || player.isSleeping() || player.getDeltaMovement().y > 0.1) {
            return false;
        }
        for (var entity : touchingCarriages(player)) {
            if (entity.getCarriage() == null || entity.getContraption() == null
                    || !CarriageSlots.split(entity.getCarriage())) {
                continue;
            }
            Vec3 local = entity.toLocalVector(player.position(), 1);
            if (hasFloor(entity, local) && !entity.getContraption().isHiddenInPortal(floorAt(local))) {
                return true;
            }
        }
        return false;
    }

    private static boolean eligible(ServerPlayer player) {
        return player.isAlive() && !player.isPassenger() && !player.isSpectator() && !player.isSleeping()
                && !player.getAbilities().flying && player.connection != null;
    }

    private boolean cross(ServerPlayer player, CarriageContraptionEntity from) {
        Carriage carriage = from.getCarriage();
        if (carriage == null || from.getContraption() == null) {
            return false;
        }
        Contact previous = contacts.get(player.getUUID());
        Vec3 local = deckCoordinates(player, from, previous);
        if (!carriage.presentInMultipleDimensions()) {
            // Seed a contact before the first split tick. This records support only;
            // a normal moving carriage never claims the player's portal crossing.
            rememberFloor(player, from, local);
            return false;
        }
        ServerLevel source = player.serverLevel();
        var entry = CarriageSlots.forEntity(carriage, from);
        if (entry == null || entry.entity.get() != from || entry.pivot == null) {
            return false;
        }
        Vec3 pivot = entry.pivot.getLocation();
        CreateRailPortals portals = CreateRailPortals.INSTANCE;
        Mouth mouth = portals.boundMouth(source, pivot);
        if (mouth == null) {
            return false;
        }
        Vec3 inward = CurvePortals.INSTANCE.travelDirection(mouth);
        double advance = from.position().subtract(from.getPrevPositionVec()).dot(inward);
        double distance = pivot.subtract(player.position()).dot(inward);
        var crossing = portals.crossingAt(mouth.rail());
        Mouth other = crossing.other(mouth.rail());
        var destination = other.rail().dimension();
        var exit = CarriageSlots.opposite(carriage, entry, destination);
        if (exit == null) {
            return false;
        }
        // On a long rear deck the last wheel crosses before the driver's feet. Create then
        // clears the destination pivot and leaves the source entity stationary for a few ticks.
        boolean sameContact = previous != null && previous.carriage() == from
                && previous.position().distanceToSqr(player.position()) <= 0.25 * 0.25;
        boolean tail = exit.pivot == null && sameContact
                && carriage.getLeadingPoint().node1 != null && carriage.getTrailingPoint().node1 != null
                && carriage.getLeadingPoint().node1.getLocation().dimension.equals(destination)
                && carriage.getTrailingPoint().node1.getLocation().dimension.equals(destination);
        if (!tail && (advance < -1.0e-5 || distance < -advance - 0.5 || exit.pivot == null)) {
            return false;
        }

        if (!tail && advance <= 1.0e-5) {
            if (distance > 0) {
                rememberFloor(player, from, local);
            }
            return false;
        }

        if (sameContact && (tail || from.getContraption().isHiddenInPortal(floorAt(previous.local())))) {
            local = previous.local();
        } else if (!from.getContraption().isHiddenInPortal(floorAt(local))) {
            if (distance > 1.0e-4) {
                rememberFloor(player, from, local);
                return false;
            }
        } else {
            // A fast train can enter the portal and lose the collider within a single tick.
            local = from.toLocalVector(player.position(), 0, true);
        }
        if (!hasFloor(from, local) || player.getDeltaMovement().y > 0.1) {
            return false;
        }
        CarriageContraptionEntity to = exit.entity.get();
        Vec3 exitFace = tail ? CurvePortals.INSTANCE.pivot(other) : exit.pivot.getLocation();
        if (to == null || !to.isAlive() || !(to.level() instanceof ServerLevel target)
                || !TrainRiders.registered(target, to) || !TrainRiders.ownsSlot(to)
                || !other.equals(portals.boundMouth(target, exitFace))) {
            return false;
        }
        PortalLink link = portals.directedLink(mouth);
        var service = PortalTeleportService.instance();
        Vec3 landing = to.toGlobalVector(local, 1);
        if (link == null || service == null) {
            return false;
        }
        var entrance = link.a().resolve(AeroPortals.links().frameProvider());
        var point = entrance.toLocal(new org.joml.Vector3d(player.getX(), player.getY(), player.getZ()));
        TrainHandoff handoff = new TrainHandoff(player, from);
        if (!entrance.containsLocal(point.x, point.y) || !service.transferStandingRider(player, link, landing)) {
            return false;
        }

        UUID id = player.getUUID();
        handoff.takeOver(to);
        player.fallDistance = 0;
        player.setOnGround(false);
        contacts.remove(id);
        arrivals.put(id, new Arrival(player, to, local, handoff));
        return true;
    }

    // A movement packet can describe either the current or previous pose. Use the
    // earlier pose only when it explains the same supported contact more closely.
    private static Vec3 deckCoordinates(ServerPlayer player, CarriageContraptionEntity from, Contact previous) {
        Vec3 local = from.toLocalVector(player.position(), 1);
        if (previous != null && previous.carriage() == from) {
            Vec3 delayed = from.toLocalVector(player.position(), 0, true);
            if (delayed.distanceToSqr(previous.local()) < Math.min(0.25 * 0.25, local.distanceToSqr(previous.local()))
                    && hasFloor(from, delayed)) {
                local = delayed;
            }
        }
        return local;
    }

    private void rememberFloor(ServerPlayer player, CarriageContraptionEntity from, Vec3 local) {
        if (player.getDeltaMovement().y <= 0.1 && !from.getContraption().isHiddenInPortal(floorAt(local))
                && hasFloor(from, local)) {
            contacts.put(player.getUUID(), new Contact(from, player.position(), local,
                    player.serverLevel().getServer().getTickCount()));
        }
    }

    private static BlockPos floorAt(Vec3 feet) {
        return BlockPos.containing(feet.subtract(0, FLOOR_TOLERANCE, 0));
    }

    private static boolean hasFloor(CarriageContraptionEntity entity, Vec3 feet) {
        BlockPos floor = floorAt(feet);
        var block = entity.getContraption().getBlocks().get(floor);
        if (block == null) {
            return false;
        }
        for (var box : block.state().getCollisionShape(EmptyBlockGetter.INSTANCE, floor).toAabbs()) {
            if (feet.x >= floor.getX() + box.minX && feet.x <= floor.getX() + box.maxX
                    && feet.z >= floor.getZ() + box.minZ && feet.z <= floor.getZ() + box.maxZ
                    && Math.abs(feet.y - floor.getY() - box.maxY) <= FLOOR_TOLERANCE) {
                return true;
            }
        }
        return false;
    }

    /** Bridge the respawn/track-entity packet gap until Create reports ground contact again. */
    private static final class Arrival {
        private final ServerPlayer player;
        private final CarriageContraptionEntity carriage;
        private final Vec3 local;
        private final TrainHandoff handoff;
        private int remaining = CreateRailPortals.HANDOFF_TIMEOUT_TICKS;
        private int teleport;
        private Vec3 lastRequested;

        Arrival(ServerPlayer player, CarriageContraptionEntity carriage, Vec3 local, TrainHandoff handoff) {
            this.handoff = handoff;
            this.player = player;
            this.carriage = carriage;
            this.local = local;
            var listener = (ServerGamePacketListenerAccessor) player.connection;
            teleport = listener.aeroportal$getAwaitingTeleport();
            lastRequested = listener.aeroportal$getAwaitingPositionFromClient();
        }

        boolean follow() {
            if (--remaining < 0 || !eligible(player) || !TrainRiders.registered(player.serverLevel(), carriage)
                    || !TrainRiders.ownsSlot(carriage)
                    || player.getDeltaMovement().y > 0.1) {
                return false;
            }
            var listener = (ServerGamePacketListenerAccessor) player.connection;
            Vec3 requested = listener.aeroportal$getAwaitingPositionFromClient();
            if (teleport != listener.aeroportal$getAwaitingTeleport()) {
                // Vanilla reissues the same pending position with a fresh id after twenty ticks.
                if (requested == null || !requested.equals(lastRequested)) {
                    return false;
                }
                teleport = listener.aeroportal$getAwaitingTeleport();
            }
            TrainPortalChunks.warm(player.serverLevel(), carriage.blockPosition());
            Vec3 deck = carriage.toGlobalVector(local, 1);
            if (player.distanceToSqr(deck) > 16 || !player.serverLevel().noCollision(player,
                    player.getBoundingBox().move(deck.subtract(player.position())).deflate(1.0e-7))) {
                return false;
            }
            boolean pending = requested != null;
            if (!pending && !carriage.getContraption().isHiddenInPortal(floorAt(local))
                    && player.serverLevel().getChunkSource().chunkMap.getPlayersWatching(carriage).contains(player)) {
                handoff.send(carriage, local);
                if (handoff.ready() && player.onGround() && hasFloor(carriage, carriage.toLocalVector(player.position(), 1))) {
                    return false;
                }
            }
            player.fallDistance = 0;
            if (pending) {
                player.setPos(deck);
            } else if (player.distanceToSqr(deck) > 1.0e-6) {
                player.connection.teleport(deck.x, deck.y, deck.z, player.getYRot(), player.getXRot());
                teleport = listener.aeroportal$getAwaitingTeleport();
                lastRequested = listener.aeroportal$getAwaitingPositionFromClient();
            }
            return true;
        }
    }
}
