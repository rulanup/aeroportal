package com.aeroportal.compat.create.bridge;

import com.aeroportal.AeroPortals;
import com.aeroportal.mixin.ServerGamePacketListenerAccessor;
import com.simibubi.create.content.contraptions.ControlledContraptionEntity;
import com.simibubi.create.content.contraptions.elevator.ElevatorContraption;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.registration.PayloadRegistrar;

/** A vanilla teleport acknowledgement can precede the spawn and first collision of the new cabin. */
public record LiftArrival(UUID transfer, UUID cabin, int entityId, Vec3 anchor, Vec3 feet, int seat)
        implements CustomPacketPayload {
    public static final Type<LiftArrival> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(AeroPortals.MODID, "lift_arrival"));
    public static final StreamCodec<FriendlyByteBuf, LiftArrival> CODEC = StreamCodec.of((b, a) -> {
        b.writeUUID(a.transfer);
        b.writeUUID(a.cabin);
        b.writeVarInt(a.entityId);
        b.writeVec3(a.anchor);
        b.writeVec3(a.feet);
        b.writeVarInt(a.seat);
    }, b -> new LiftArrival(b.readUUID(), b.readUUID(), b.readVarInt(), b.readVec3(), b.readVec3(), b.readVarInt()));

    @Override
    public Type<LiftArrival> type() {
        return TYPE;
    }

    public record Ready(UUID transfer, int entityId) implements CustomPacketPayload {
        public static final Type<Ready> TYPE = new Type<>(
                ResourceLocation.fromNamespaceAndPath(AeroPortals.MODID, "lift_ready"));
        public static final StreamCodec<FriendlyByteBuf, Ready> CODEC = StreamCodec.of((b, a) -> {
            b.writeUUID(a.transfer);
            b.writeVarInt(a.entityId);
        }, b -> new Ready(b.readUUID(), b.readVarInt()));

        @Override
        public Type<Ready> type() {
            return TYPE;
        }

        public void handle(ServerPlayer sender) {
            if (!(sender.serverLevel().getEntity(entityId) instanceof ControlledContraptionEntity car)
                    || !(car.getContraption() instanceof ElevatorContraption) || !LiftDrive.active(car)) return;
            var pulley = LiftDrive.controller(car, ((LiftAngles) car).aeroportal$controller());
            if (pulley != null) LiftHost.of(pulley).confirm(sender, transfer);
        }
    }

    static void register(PayloadRegistrar registrar) {
        registrar.playToClient(TYPE, CODEC, (packet, ctx) -> ctx.enqueueWork(() -> packet.check(ctx.player())));
        registrar.playToServer(Ready.TYPE, Ready.CODEC, (packet, ctx) -> ctx.enqueueWork(() -> {
            if (ctx.player() instanceof ServerPlayer player) packet.handle(player);
        }));
    }

    private void check(Player player) {
        var level = player.level();
        if (!(level.getEntity(entityId) instanceof ControlledContraptionEntity car)
                || !(car.getContraption() instanceof ElevatorContraption cab)
                || !car.getUUID().equals(cabin) || !car.isAlive() || car.tickCount < 2
                || !level.hasChunkAt(BlockPos.containing(anchor)) || car.distanceToSqr(anchor) > 1e-6) return;
        Vec3 deck = car.toGlobalVector(feet, 1);
        if (seat >= 0) {
            if (player.getVehicle() != car || seat >= cab.getSeats().size()
                    || !cab.getSeats().get(seat).equals(cab.getSeatOf(player.getUUID()))) return;
            car.positionRider(player);
            if (player.distanceToSqr(deck) > .04) return;
        } else {
            if (player.isPassenger() || !player.isAlive() || player.getAbilities().flying
                    || player.distanceToSqr(deck) > 16 || player.getDeltaMovement().y > .1) return;
            if (!player.onGround() || !car.collidingEntities.containsKey(player) || player.distanceToSqr(deck) > .04) {
                player.setPos(deck);
                player.setDeltaMovement(0, -.08, 0);
                player.fallDistance = 0;
                return; // wait for Create to acknowledge real contact, not just the assigned coordinates
            }
        }
        // Vanilla can keep waiting for a compiled section long after the car is
        // visible. Only dismiss its terrain screen after confirming this exact ride.
        Client.finishLoading(player);
        PacketDistributor.sendToServer(new Ready(transfer, entityId));
    }

    private static final class Client {
        static void finishLoading(Player player) {
            var mc = net.minecraft.client.Minecraft.getInstance();
            if (mc.player == player && mc.level == player.level() && mc.level.hasChunkAt(player.blockPosition())
                    && mc.screen instanceof net.minecraft.client.gui.screens.ReceivingLevelScreen screen) {
                screen.onClose();
            }
        }
    }

    static final class Pending {
        private final ServerPlayer player;
        private final LiftArrival request;
        private final boolean supportsReady;
        private int teleport;
        private int age;
        private boolean ready;

        Pending(ServerPlayer player, ControlledContraptionEntity car, Integer seat) {
            this.player = player;
            request = new LiftArrival(UUID.randomUUID(), car.getUUID(), car.getId(), car.position(),
                    car.toLocalVector(player.position(), 1), seat == null ? -1 : seat);
            supportsReady = player.connection.hasChannel(TYPE) && player.connection.hasChannel(Ready.TYPE);
            teleport = ((ServerGamePacketListenerAccessor) player.connection).aeroportal$getAwaitingTeleport();
        }

        boolean carrying(ServerPlayer candidate, ControlledContraptionEntity car) {
            return player == candidate && request.seat < 0 && player.getDeltaMovement().y <= .1
                    && player.distanceToSqr(car.toGlobalVector(request.feet, 1)) <= 16;
        }

        void confirm(ServerPlayer sender, UUID transfer) {
            if (player == sender && request.transfer.equals(transfer)) ready = true;
        }

        boolean done(ControlledContraptionEntity car) {
            if (++age > 200) {
                AeroPortals.LOGGER.warn("Timed out waiting for the client to load elevator {}", request.cabin);
                return true;
            }
            if (!player.isAlive() || player.level() != car.level()
                    || car.getId() != request.entityId || (request.seat >= 0 ? player.getVehicle() != car : player.isPassenger())) {
                return true;
            }
            var listener = (ServerGamePacketListenerAccessor) player.connection;
            Vec3 deck = car.toGlobalVector(request.feet, 1);
            Vec3 pending = listener.aeroportal$getAwaitingPositionFromClient();
            if (teleport != listener.aeroportal$getAwaitingTeleport()) {
                // Do not supersede a different teleport. Vanilla can retry our own after 20 ticks.
                if (pending == null || pending.distanceToSqr(deck) > 1e-4) return true;
                teleport = listener.aeroportal$getAwaitingTeleport();
            }
            if (pending == null && !player.isChangingDimension()) {
                if (!supportsReady || ready) return true;
                if (age % 3 == 0) PacketDistributor.sendToPlayer(player, request);
            }
            if (request.seat < 0) {
                if (player.distanceToSqr(deck) > 16 || player.getDeltaMovement().y > .1
                        || player.getAbilities().flying) return true;
                if (pending == null && player.distanceToSqr(deck) > 1) {
                    player.connection.teleport(deck.x, deck.y, deck.z, player.getYRot(), player.getXRot());
                    teleport = listener.aeroportal$getAwaitingTeleport();
                }
                player.setPos(deck);
                player.setDeltaMovement(Vec3.ZERO);
                player.fallDistance = 0;
                car.registerColliding(player);
            }
            return false;
        }
    }
}
