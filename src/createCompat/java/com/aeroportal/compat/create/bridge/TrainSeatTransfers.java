package com.aeroportal.compat.create.bridge;

import com.aeroportal.compat.create.PortalRailLayout.Mouth;
import com.aeroportal.mixin.ServerGamePacketListenerAccessor;
import com.simibubi.create.content.contraptions.sync.ContraptionSeatMappingPacket;
import com.simibubi.create.content.trains.entity.Carriage;
import com.simibubi.create.content.trains.entity.CarriageContraptionEntity;
import com.simibubi.create.content.trains.entity.Train;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import net.createmod.catnip.platform.CatnipServices;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.game.ClientboundSetPassengersPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;

/** Complete Create's seat handoff even if the first native loadout ran before the rider arrived. */
final class TrainSeatTransfers {
    private final Map<UUID, Transfer> pending = new HashMap<>();

    boolean begin(ServerLevel level, ServerPlayer player, CarriageContraptionEntity source, int index) {
        Carriage carriage = source.getCarriage();
        if (carriage == null || index < 0 || index >= source.getContraption().getSeats().size()) {
            return false;
        }
        var side = CarriageSlots.forEntity(carriage, source);
        if (side == null || side.pivot == null || side.entity.get() != source) {
            return false;
        }
        var portals = CreateRailPortals.INSTANCE;
        Mouth entry = portals.boundMouth(level, side.pivot.getLocation());
        if (entry == null) {
            return false;
        }
        var crossing = portals.crossingAt(entry.rail());
        Mouth exit = crossing.other(entry.rail());
        BlockPos seat = source.getContraption().getSeats().get(index);
        var destination = CarriageSlots.opposite(carriage, side, exit.rail().dimension());
        boolean sameLevel = level.dimension().equals(exit.rail().dimension());
        if (sameLevel && destination == null) {
            return false;
        }
        Transfer transfer = new Transfer(player, source, carriage, destination, exit, crossing.pairId(), seat, index);
        pending.put(player.getUUID(), transfer);
        if (!sameLevel) {
            return false; // Let Create do the native cross-level dismount and transfer.
        }

        // Create skips teleportation between two real keys that compare equal. Transfer the
        // player by seat exactly once, without leaving a second serialized copy on the train.
        var link = portals.directedLink(entry);
        float yaw = player.getYRot();
        if (link != null) {
            var provider = com.aeroportal.AeroPortals.links().frameProvider();
            yaw = com.aeroportal.portal.PortalTransform.mapViewAcross(link.a().resolve(provider),
                    link.b().resolve(provider), yaw, player.getXRot(), yaw).yaw();
        }
        player.stopRiding();
        player.getPersistentData().remove("ContraptionDismountLocation");
        // AlignEntity runs after the cutoff callbacks. Wait for that pose and send the
        // actual seat position instead of teleporting the passenger to the track surface.
        transfer.departure = player.position();
        transfer.yaw = yaw;
        return true;
    }

    boolean isArriving(UUID player) {
        return pending.containsKey(player);
    }

    void confirm(ServerPlayer player, UUID transfer) {
        Transfer arrival = pending.get(player.getUUID());
        if (arrival != null) {
            arrival.handoff.confirm(player, transfer);
        }
    }

    boolean waitingFor(Train train) {
        for (Transfer transfer : pending.values()) {
            if (transfer.carriage.train == train && (transfer.mounted || (transfer.departure != null
                    && transfer.destination != null && transfer.destination.entity.get() == null))) {
                return true;
            }
        }
        return false;
    }

    void rejected(ServerLevel level, Carriage carriage, Carriage.DimensionalCarriageEntity side) {
        pending.values().removeIf(t -> t.carriage == carriage
                && level.dimension().equals(t.exit.rail().dimension())
                && (t.destination == null || t.destination == side));
    }

    void tick() {
        pending.values().removeIf(transfer -> {
            if (transfer.update()) return false;
            // The native cross-level handoff serializes the seat before calling teleportTo.
            // Expired/cancelled arrivals must not remount a player on a later chunk reload.
            var seats = ((com.aeroportal.compat.create.bridge.mixin.CarriagePassengersAccessor)
                    transfer.carriage).aeroportal$pendingSeats();
            var data = seats.get(transfer.index);
            if (data != null && data.hasUUID("PlayerPassenger")
                    && transfer.player.getUUID().equals(data.getUUID("PlayerPassenger"))) {
                seats.remove(transfer.index, data);
            }
            return true;
        });
    }

    private static final class Transfer {
        private final ServerPlayer player;
        private final TrainHandoff handoff;
        private final Carriage carriage;
        private final Carriage.DimensionalCarriageEntity destination;
        private final Mouth exit;
        private final UUID pair;
        private final BlockPos seat;
        private final int index;
        private Vec3 departure;
        private float yaw;
        private boolean mounted;
        private boolean sent;
        private int remaining = CreateRailPortals.HANDOFF_TIMEOUT_TICKS;

        Transfer(ServerPlayer player, CarriageContraptionEntity source, Carriage carriage,
                 Carriage.DimensionalCarriageEntity destination, Mouth exit,
                 UUID pair, BlockPos seat, int index) {
            this.player = player;
            this.handoff = new TrainHandoff(player, source);
            this.carriage = carriage;
            this.destination = destination;
            this.exit = exit;
            this.pair = pair;
            this.seat = seat;
            this.index = index;
        }

        boolean update() {
            var route = CreateRailPortals.INSTANCE.crossingAt(exit.rail());
            if (--remaining < 0 || !player.isAlive() || player.isSpectator() || player.isShiftKeyDown()
                    || !player.level().dimension().equals(exit.rail().dimension())
                    || route == null || !route.pairId().equals(pair)) {
                return false;
            }
            ServerLevel level = player.serverLevel();
            var side = destination != null ? destination : carriage.getDimensionalIfPresent(level.dimension());
            if (side == null) {
                return false;
            }
            var target = side.entity.get();
            if ((player.isPassenger() && player.getVehicle() != target) || (mounted && !player.isPassenger())) {
                return false;
            }
            TrainPortalChunks.warm(level, side.positionAnchor == null ? exit.rail().pos()
                    : BlockPos.containing(side.positionAnchor));
            if (target == null || !TrainRiders.registered(level, target)
                    || target.getCarriage() != carriage || !TrainRiders.ownsSlot(target)) {
                return !mounted;
            }
            var body = target.getContraption();
            if (body == null || index >= body.getSeats().size() || !seat.equals(body.getSeats().get(index))) {
                return false;
            }
            if (!target.isLocalCoordWithin(seat, side.minAllowedLocalCoord(), side.maxAllowedLocalCoord())) {
                return !mounted;
            }
            if (!mounted) {
                if (!player.isPassenger()) {
                    side.updatePassengerLoadout();
                }
                if (!player.isPassenger()) {
                    boolean nearby = departure == null ? player.distanceToSqr(target) <= 64 * 64
                            : target.level() == level && player.distanceToSqr(departure) <= 4;
                    if (body.getSeatMapping().containsValue(index) || !nearby) {
                        return false;
                    }
                    target.addSittingPassenger(player, index);
                }
                if (player.getVehicle() != target || !target.hasPassenger(player)
                        || !seat.equals(body.getSeatOf(player.getUUID()))) {
                    return false;
                }
                handoff.takeOver(target);
                target.positionRider(player);
                if (departure != null) {
                    player.connection.teleport(player.getX(), player.getY(), player.getZ(), yaw, player.getXRot());
                    player.setPortalCooldown();
                }
                player.fallDistance = 0;
                mounted = true;
            }

            // Re-send only to this rider after the spawn packet. The confirmation for the
            // following position packet also confirms processing of the preceding seat packets.
            var connection = (ServerGamePacketListenerAccessor) player.connection;
            if (connection.aeroportal$getAwaitingPositionFromClient() != null) {
                return true;
            }
            if (sent) {
                return !handoff.ready();
            }
            if (level.getChunkSource().chunkMap.getPlayersWatching(target).contains(player)) {
                CatnipServices.NETWORK.sendToClient(player,
                        new ContraptionSeatMappingPacket(target.getId(), Map.copyOf(body.getSeatMapping())));
                player.connection.send(new ClientboundSetPassengersPacket(target));
                target.positionRider(player);
                player.connection.teleport(player.getX(), player.getY(), player.getZ(), player.getYRot(), player.getXRot());
                handoff.send(target, null);
                sent = true;
            }
            return true;
        }
    }
}
