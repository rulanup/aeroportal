package com.aeroportal.compat.create.bridge;

import com.aeroportal.AeroPortals;
import com.simibubi.create.content.trains.entity.CarriageContraptionEntity;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import net.minecraft.network.protocol.game.ClientboundSetPassengersPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

/** Server side only. A rejected carriage can still be alive and hold a reciprocal passenger. */
public final class TrainRiders {
    private record Suspect(CarriageContraptionEntity car, int since) {}
    private static final Map<UUID, Suspect> suspects = new HashMap<>();

    private TrainRiders() {}

    public static boolean registered(ServerLevel level, CarriageContraptionEntity car) {
        return car.level() == level && car.isAlive() && level.getEntity(car.getId()) == car
                && level.getEntity(car.getUUID()) == car;
    }

    /** Physical dimension and the logical rear slot can both be live in one world. */
    public static boolean ownsSlot(CarriageContraptionEntity car) {
        var carriage = car.getCarriage();
        if (carriage == null) return false;
        var main = carriage.getDimensionalIfPresent(car.level().dimension());
        if (main != null && main.entity.get() == car) return true;
        var rear = carriage.getDimensionalIfPresent(CarriageSlots.REAR);
        return rear != null && rear.entity.get() == car && CarriageSlots.split(carriage);
    }

    private static boolean valid(ServerPlayer player, CarriageContraptionEntity car) {
        if (!registered(player.serverLevel(), car) || !car.hasPassenger(player)) return false;
        if (!ownsSlot(car) || car.getContraption() == null) return false;
        Integer seat = car.getContraption().getSeatMapping().get(player.getUUID());
        return seat != null && seat >= 0 && seat < car.getContraption().getSeats().size();
    }

    static void clear() {
        suspects.clear();
    }

    static void check(MinecraftServer server) {
        var players = server.getPlayerList();
        suspects.keySet().removeIf(id -> players.getPlayer(id) == null);
        int now = server.getTickCount();
        for (ServerPlayer player : players.getPlayers()) {
            UUID id = player.getUUID();
            if (!(player.getVehicle() instanceof CarriageContraptionEntity car)
                    || !player.isAlive() || valid(player, car)) {
                suspects.remove(id);
                continue;
            }
            Suspect previous = suspects.get(id);
            if (previous == null || previous.car != car) {
                suspects.put(id, new Suspect(car, now));
                continue;
            }
            // Allow Create to finish the handoff and the client to acknowledge its dimension change.
            boolean handingOff = registered(player.serverLevel(), car) && ownsSlot(car)
                    && CreateRailPortals.INSTANCE.isArriving(id);
            if (now - previous.since < (handingOff ? CreateRailPortals.HANDOFF_TIMEOUT_TICKS
                    : player.isChangingDimension() ? 60 : 15)) continue;
            suspects.remove(id);
            var level = player.serverLevel();
            var feet = player.position();
            boolean tracked = registered(level, car);
            player.stopRiding();
            if (player.isPassenger()) continue;
            player.getPersistentData().remove("ContraptionDismountLocation");
            player.getPersistentData().remove("ContraptionMountLocation");
            if (tracked) {
                level.getChunkSource().broadcast(car, new ClientboundSetPassengersPacket(car));
            } else {
                // Never send a passenger packet with a rejected entity ID, or use its dismount coordinates.
                player.connection.teleport(feet.x, feet.y, feet.z, player.getYRot(), player.getXRot());
            }
            AeroPortals.LOGGER.warn("[train] released stale rider={} carriage={}/{} level={} registered={}",
                    id, car.getUUID(), car.getId(), level.dimension().location(), tracked);
        }
    }
}
