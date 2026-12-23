package com.aeroportal.compat.create.bridge;

import com.aeroportal.compat.create.PortalLiftRoute;
import com.aeroportal.teleport.PortalTeleportService;
import com.simibubi.create.content.contraptions.ControlledContraptionEntity;
import com.simibubi.create.content.contraptions.elevator.ElevatorContraption;
import com.simibubi.create.content.contraptions.pulley.PulleyContraption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import net.createmod.catnip.math.VecHelper;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.portal.DimensionTransition;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;

/** Standing riders have no vehicle relation. Only carry feet supported by a real local shape. */
final class LiftRiders {
    record Rider(Entity entity, Vec3 feet) {}

    private record Login(ServerLevel level, Vec3 feet) {}
    private static final Map<ServerPlayer, Login> LOGINS = new HashMap<>();
    private static final Consumer<PlayerEvent.PlayerLoggedInEvent> LOGIN = event -> {
        if (event.getEntity() instanceof ServerPlayer player && eligible(player) && !player.isPassenger()) {
            LOGINS.put(player, new Login(player.serverLevel(), player.position()));
        }
    };

    static void start() {
        NeoForge.EVENT_BUS.addListener(LOGIN);
    }

    static void stop() {
        NeoForge.EVENT_BUS.unregister(LOGIN);
        LOGINS.clear();
    }

    static void prune() {
        LOGINS.keySet().removeIf(player -> player.isRemoved() || player.tickCount > 40);
    }

    private final List<LiftArrival.Pending> arriving = new ArrayList<>();
    private final Map<UUID, Double> lastDeck = new HashMap<>();

    // Test support against the previous pose. An upward step can exceed the contact
    // tolerance before Create ticks, letting portal prediction send the rider back.
    static void followDeck(ControlledContraptionEntity car, Player player, Vec3 delta) {
        if (delta.y == 0 || delta.horizontalDistanceSqr() > 1e-8 || !eligible(player) || player.isPassenger()
                || !player.onGround() && !car.collidingEntities.containsKey(player)) return;
        Vec3 feet = supported(car, player, null);
        if (feet == null) return;
        player.setPos(player.getX(), car.getY() + feet.y + delta.y, player.getZ());
        player.setDeltaMovement(player.getDeltaMovement().multiply(1, 0, 1));
        player.fallDistance = 0;
    }

    static boolean handles(Entity entity) {
        if (entity instanceof ControlledContraptionEntity car) {
            return car.getContraption() instanceof PulleyContraption && car.getPersistentData().getBoolean(LiftDrive.ACTIVE);
        }
        return carrier(entity) != null;
    }

    /** Also used by the client camera. A nearby car alone is not evidence of contact. */
    static ControlledContraptionEntity carrier(Entity entity) {
        if (entity.getVehicle() instanceof ControlledContraptionEntity vehicle && handles(vehicle)) return vehicle;
        if (!(entity instanceof LivingEntity) || entity.isPassenger() || !eligible(entity)) return null;
        for (var car : entity.level().getEntitiesOfClass(ControlledContraptionEntity.class,
                entity.getBoundingBox().inflate(3, 12, 3))) {
            if (!handles(car)) continue;
            if (supported(car, entity, null) != null) return car;
            // A delayed move packet can put the player a few tenths below the floor
            // before the next pulley tick. Keep the normal portal sampler out of the
            // same handoff, even if both portals are in this level and have no cooldown.
            if (entity instanceof ServerPlayer player && car.collidingEntities.containsKey(player)
                    && LiftDrive.arriving(car, player)) return car;
        }
        return null;
    }

    private static boolean eligible(Entity e) {
        return e.isAlive() && !e.isSpectator() && (!(e instanceof LivingEntity living) || !living.isSleeping())
                && (!(e instanceof Player player) || !player.getAbilities().flying);
    }

    List<Rider> capture(ControlledContraptionEntity car) {
        List<Rider> riders = new ArrayList<>();
        if (!(car.level() instanceof ServerLevel level)) return riders;
        var search = car.getBoundingBox().inflate(.25, 1.5, .25);
        for (var person : level.getEntitiesOfClass(LivingEntity.class, search)) {
            if (person.isPassenger() || !eligible(person)) continue;
            Vec3 local = supported(car, person, lastDeck.get(person.getUUID()));
            if (local != null) riders.add(new Rider(person, local));
        }
        lastDeck.clear();
        for (var rider : riders) {
            if (rider.entity instanceof ServerPlayer) lastDeck.put(rider.entity.getUUID(), rider.feet.y);
        }
        return riders;
    }

    private static Vec3 supported(ControlledContraptionEntity car, Entity person, Double previousDeck) {
        Vec3 local = car.toLocalVector(person.position(), 1);
        double motion = car.getDeltaMovement().y;
        if (person.getDeltaMovement().y > Math.max(.1, motion + .1)) return null; // jumped
        // Serverbound player coordinates describe a slightly older cabin. Only a rider
        // already supported by this car gets latency tolerance. Create expires this
        // contact after three ticks, and the feet must still be over a local shape.
        boolean known = car.collidingEntities.containsKey(person);
        // A late movement packet can arrive during deceleration. Recheck the same
        // surface under the latest X/Z, never a lower block inside a thick floor.
        if (known && motion != 0 && previousDeck != null && Math.abs(local.y - previousDeck) < 1.25) {
            Vec3 prior = surfaceAt(car, new Vec3(local.x, previousDeck, local.z));
            if (prior != null) return prior;
        }
        if (!known && !person.onGround() && person.getDeltaMovement().y > .1) return null;
        return surfaceAt(car, local);
    }

    private static Vec3 surfaceAt(ControlledContraptionEntity car, Vec3 local) {
        BlockPos foot = BlockPos.containing(local.subtract(0, .03, 0));
        for (int step = -1; step <= 1; step++) {
            BlockPos pos = foot.above(step);
            var info = car.getContraption().getBlocks().get(pos);
            if (info == null) continue;
            for (var box : info.state().getCollisionShape(EmptyBlockGetter.INSTANCE, pos).toAabbs()) {
                double surface = pos.getY() + box.maxY;
                if (local.x >= pos.getX() + box.minX && local.x <= pos.getX() + box.maxX
                        && local.z >= pos.getZ() + box.minZ && local.z <= pos.getZ() + box.maxZ
                        && Math.abs(local.y - surface) <= .16) {
                    return new Vec3(local.x, surface, local.z);
                }
            }
        }
        return null;
    }

    boolean transfer(ControlledContraptionEntity car, List<Rider> riders, float yaw, boolean teleport) {
        if (!(car.level() instanceof ServerLevel level)) return true;
        List<Vec3> destinations = new ArrayList<>(riders.size());
        for (var rider : riders) {
            var entity = rider.entity();
            var pos = car.toGlobalVector(rider.feet(), 1);
            var targetBox = entity.getBoundingBox().move(pos.subtract(entity.position())).deflate(1e-6);
            if (level.getBlockCollisions(entity, targetBox).iterator().hasNext()) {
                return false;
            }
            destinations.add(pos);
        }
        for (int i = 0; i < riders.size(); i++) {
            var rider = riders.get(i);
            var entity = rider.entity();
            var pos = destinations.get(i);
            entity.setPos(pos);
            var movement = teleport ? Vec3.ZERO : entity.getDeltaMovement().multiply(1, 0, 1);
            entity.setDeltaMovement(movement);
            entity.setOnGround(true);
            car.registerColliding(entity);
            entity.fallDistance = 0;
            if (teleport) correct(car, entity, yaw, null);
        }
        for (var passenger : car.getPassengers()) {
            car.positionRider(passenger);
            if (teleport) correct(car, passenger, yaw, car.getContraption().getSeatMapping().get(passenger.getUUID()));
        }
        return true;
    }

    private void correct(ControlledContraptionEntity car, Entity entity, float yaw, Integer seat) {
        entity.fallDistance = 0;
        if (entity instanceof ServerPlayer player) {
            player.connection.teleport(player.getX(), player.getY(), player.getZ(), player.getYRot() + yaw, player.getXRot());
            if (car.getContraption() instanceof ElevatorContraption) arriving.add(new LiftArrival.Pending(player, car, seat));
        } else {
            entity.setYRot(entity.getYRot() + yaw);
        }
        entity.setOldPosAndRot();
    }

    // The parked car can start ticking before the controller's dimension loads.
    // Keep the login point supported until reconnect() can perform the normal handshake.
    static void supportLogin(ControlledContraptionEntity car) {
        if (LOGINS.isEmpty()) return;
        for (var entry : LOGINS.entrySet()) {
            var player = entry.getKey();
            var deck = loginDeck(car, player, entry.getValue());
            if (deck == null) continue;
            if (player.getY() < deck.y - .25) {
                player.connection.teleport(deck.x, deck.y, deck.z, player.getYRot(), player.getXRot());
            }
            player.setPos(deck);
            player.setDeltaMovement(Vec3.ZERO);
            player.fallDistance = 0;
            car.registerColliding(player);
        }
    }

    private static Vec3 loginDeck(ControlledContraptionEntity car, ServerPlayer player, Login login) {
        if (login.level != car.level() || player.level() != car.level() || player.tickCount > 40
                || !eligible(player) || player.isPassenger() || player.getDeltaMovement().y > .1
                || player.position().subtract(login.feet).horizontalDistanceSqr() > .0625
                || player.getY() > login.feet.y + .16) return null;
        // A slow entity load can allow more than four blocks of free fall. Only
        // recover a falling player directly under a verified original deck point.
        if (player.distanceToSqr(login.feet) > 16 && (player.onGround() || player.getDeltaMovement().y >= 0)) return null;
        Vec3 feet = surfaceAt(car, car.toLocalVector(login.feet, 1));
        return feet == null ? null : car.toGlobalVector(feet, 1);
    }

    // On login vanilla loads the player's coordinates before Create has sent the
    // moving floor. Only restore a saved point supported by this exact cabin.
    void reconnect(ControlledContraptionEntity car) {
        if (LOGINS.isEmpty()) return;
        var entries = LOGINS.entrySet().iterator();
        while (entries.hasNext()) {
            var entry = entries.next();
            var player = entry.getKey();
            var deck = loginDeck(car, player, entry.getValue());
            if (deck == null) continue;
            entries.remove();
            player.setPos(deck);
            player.setDeltaMovement(Vec3.ZERO);
            player.fallDistance = 0;
            car.registerColliding(player);
            correct(car, player, 0, null);
        }
    }

    boolean inTransit() {
        return !arriving.isEmpty();
    }

    void clear() {
        lastDeck.clear();
        arriving.clear();
    }

    boolean arriving(ControlledContraptionEntity car, ServerPlayer player) {
        return arriving.stream().anyMatch(pending -> pending.carrying(player, car));
    }

    void confirm(ServerPlayer sender, UUID transfer) {
        for (var pending : arriving) pending.confirm(sender, transfer);
    }

    boolean waiting(ControlledContraptionEntity car) {
        arriving.removeIf(pending -> pending.done(car));
        return !arriving.isEmpty();
    }

    private record Crossing(Entity entity, Vec3 from, Vec3 to, Integer seat, float yaw) {}

    ControlledContraptionEntity cross(ControlledContraptionEntity car, List<Rider> riders, ServerLevel destination,
                                      PortalLiftRoute route, float offset, int from, int to) {
        ServerLevel source = (ServerLevel) car.level();
        var path = route.hops().get(Math.min(from, to));
        boolean returning = to < from;
        Vec3 anchor = route.anchor(offset);
        float angle = route.shafts().get(to).angle();
        var plan = new ArrayList<Crossing>();
        for (var rider : riders) {
            plan.add(prepare(rider.entity(), rider.feet(), anchor, angle, null));
        }
        for (var entity : car.getPassengers()) {
            Integer seat = car.getContraption().getSeatMapping().get(entity.getUUID());
            if (seat == null) return null; // Never detach a nested contraption as a living rider.
            var local = car.toLocalVector(entity.position(), 1);
            plan.add(prepare(entity, local, anchor, angle, seat));
        }
        var service = PortalTeleportService.instance();
        for (var move : plan) {
            var entity = move.entity;
            var box = entity.getBoundingBox().move(move.to.subtract(move.from)).deflate(1e-6);
            if (!entity.isAlive() || !destination.hasChunkAt(BlockPos.containing(move.to))
                    || !destination.getWorldBorder().isWithinBounds(box)
                    || !destination.noCollision(entity, box)
                    || entity instanceof ServerPlayer player && (service == null || player.isChangingDimension())) {
                return null;
            }
        }
        var moved = new ArrayList<Entity>();
        var portal = path.directed(returning);
        float turn = returning ? path.angle() : -path.angle();
        for (var move : plan) {
            var entity = move.entity;
            if (move.seat != null) entity.stopRiding();
            Entity result;
            if (entity instanceof ServerPlayer player) {
                result = service.transferStandingRider(player, portal, move.to) ? player : null;
            } else {
                result = entity.changeDimension(new DimensionTransition(destination, move.to, Vec3.ZERO,
                        move.yaw + turn, entity.getXRot(), DimensionTransition.DO_NOTHING));
            }
            if (result == null) {
                if (move.seat != null && !entity.isPassenger()) mount(car, entity, move.seat);
                rollback(source, car, plan, moved);
                return null;
            }
            moved.add(result);
        }

        // changeDimension restores the complete Contraption NBT in the destination level,
        // including storage, actors and their world references. The entity id changes.
        var converted = car.changeDimension(new DimensionTransition(destination, anchor, Vec3.ZERO,
                car.getYRot(), car.getXRot(), DimensionTransition.DO_NOTHING));
        if (!(converted instanceof ControlledContraptionEntity next)) {
            rollback(source, car, plan, moved);
            return null;
        }
        LiftDrive.place(next, anchor, angle, true);
        for (int i = 0; i < moved.size(); i++) {
            Entity entity = moved.get(i);
            var move = plan.get(i);
            entity.setDeltaMovement(Vec3.ZERO);
            entity.fallDistance = 0;
            if (move.seat != null) mount(next, entity, move.seat);
            else {
                entity.setOnGround(true);
                next.registerColliding(entity);
            }
            entity.setOldPosAndRot();
            if (entity instanceof ServerPlayer player) arriving.add(new LiftArrival.Pending(player, next, move.seat));
        }
        return next;
    }

    private static Crossing prepare(Entity entity, Vec3 local, Vec3 anchor, float angle, Integer seat) {
        var center = Vec3.atCenterOf(BlockPos.ZERO);
        Vec3 target = VecHelper.rotate(local.subtract(center), angle, Direction.Axis.Y).add(center).add(anchor);
        return new Crossing(entity, entity.position(), target, seat, entity.getYRot());
    }

    private static void mount(ControlledContraptionEntity car, Entity entity, int seat) {
        car.addSittingPassenger(entity, seat);
        car.positionRider(entity);
    }

    private static void rollback(ServerLevel source, ControlledContraptionEntity car, List<Crossing> plan,
                                 List<Entity> moved) {
        for (int i = 0; i < moved.size(); i++) {
            var move = plan.get(i);
            var restored = moved.get(i).changeDimension(new DimensionTransition(source, move.from, Vec3.ZERO,
                    move.yaw, move.entity.getXRot(), DimensionTransition.DO_NOTHING));
            if (restored != null && move.seat != null) mount(car, restored, move.seat);
        }
    }
}
