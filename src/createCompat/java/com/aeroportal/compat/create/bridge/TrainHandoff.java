package com.aeroportal.compat.create.bridge;

import com.aeroportal.AeroPortals;
import com.aeroportal.compat.create.bridge.mixin.TrainControlsContextAccessor;
import com.simibubi.create.content.contraptions.actors.trainControls.ControlsServerHandler;
import com.simibubi.create.content.trains.entity.CarriageContraptionEntity;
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
import org.jetbrains.annotations.Nullable;

/** One dimension change, addressed to a specific player and the new physical carriage entity. */
public final class TrainHandoff {
    public record Restore(UUID transfer, int entityId, UUID train, int carriageIndex,
                          Vec3 anchor, @Nullable BlockPos seat, @Nullable Vec3 feet,
                          @Nullable BlockPos controls) implements CustomPacketPayload {
        public static final Type<Restore> TYPE = new Type<>(
                ResourceLocation.fromNamespaceAndPath(AeroPortals.MODID, "train_arrival_v2"));
        public static final StreamCodec<FriendlyByteBuf, Restore> CODEC = StreamCodec.of((buf, value) -> {
            buf.writeUUID(value.transfer);
            buf.writeVarInt(value.entityId);
            buf.writeUUID(value.train);
            buf.writeVarInt(value.carriageIndex);
            buf.writeVec3(value.anchor);
            buf.writeNullable(value.seat, (output, pos) -> output.writeBlockPos(pos));
            buf.writeNullable(value.feet, FriendlyByteBuf::writeVec3);
            buf.writeNullable(value.controls, (output, pos) -> output.writeBlockPos(pos));
        }, buf -> new Restore(buf.readUUID(), buf.readVarInt(), buf.readUUID(), buf.readVarInt(),
                buf.readVec3(), buf.readNullable(input -> input.readBlockPos()),
                buf.readNullable(FriendlyByteBuf::readVec3), buf.readNullable(input -> input.readBlockPos())));

        public boolean aligned(CarriageContraptionEntity target) {
            return target.getId() == entityId && train.equals(target.trainId) && carriageIndex == target.carriageIndex
                    && target.distanceToSqr(anchor) <= 0.25;
        }

        public boolean matchesSeat(Player player, CarriageContraptionEntity target) {
            if (player.getVehicle() != target || player.level() != target.level() || !aligned(target)
                    || seat == null || !seat.equals(target.getContraption().getSeatOf(player.getUUID()))) {
                return false;
            }
            Vec3 riding = target.getPassengerPosition(player, 1);
            return riding != null && player.distanceToSqr(riding) < 0.25;
        }

        @Override
        public Type<Restore> type() {
            return TYPE;
        }
    }

    public record Ready(UUID transfer) implements CustomPacketPayload {
        public static final Type<Ready> TYPE = new Type<>(
                ResourceLocation.fromNamespaceAndPath(AeroPortals.MODID, "train_arrival_ready"));
        public static final StreamCodec<FriendlyByteBuf, Ready> CODEC = StreamCodec.of(
                (buf, value) -> buf.writeUUID(value.transfer), buf -> new Ready(buf.readUUID()));

        @Override
        public Type<Ready> type() {
            return TYPE;
        }
    }

    static void register(PayloadRegistrar registrar) {
        registrar.playToClient(Restore.TYPE, Restore.CODEC, (payload, context) ->
                context.enqueueWork(() -> TrainHandoffClient.begin(payload)));
        registrar.playToServer(Ready.TYPE, Ready.CODEC, (payload, context) -> context.enqueueWork(() -> {
            if (context.player() instanceof ServerPlayer player) {
                CreateRailPortals.INSTANCE.confirmArrival(player, payload.transfer());
            }
        }));
    }

    private final ServerPlayer player;
    private final CarriageContraptionEntity source;
    private final boolean driving;
    @Nullable private final BlockPos controls;
    @Nullable private Restore request;
    private boolean ready;

    TrainHandoff(ServerPlayer player, CarriageContraptionEntity source) {
        this.player = player;
        this.source = source;
        UUID id = player.getUUID();
        driving = source.getControllingPlayer().filter(id::equals).isPresent();
        Object input = ControlsServerHandler.receivedInputs.get(source.level()).get(id);
        controls = driving && input instanceof TrainControlsContextAccessor context
                && context.aeroportal$entity() == source ? context.aeroportal$controlsLocalPos().immutable() : null;
    }

    void takeOver(CarriageContraptionEntity target) {
        if (!driving) {
            return;
        }
        UUID id = player.getUUID();
        Object input = ControlsServerHandler.receivedInputs.get(source.level()).get(id);
        if (input instanceof TrainControlsContextAccessor context && context.aeroportal$entity() == source) {
            ControlsServerHandler.receivedInputs.get(source.level()).remove(id);
        }
        if (source.getControllingPlayer().filter(id::equals).isPresent()) {
            source.setControllingPlayer(null);
        }
        if (target.getControllingPlayer().isEmpty()) {
            target.setControllingPlayer(id);
        }
    }

    void send(CarriageContraptionEntity target, @Nullable Vec3 localFeet) {
        if (request != null || ready) {
            return;
        }
        if (!player.connection.hasChannel(Restore.TYPE) || !player.connection.hasChannel(Ready.TYPE)) {
            ready = true;
            return;
        }
        boolean owner = target.getControllingPlayer().filter(player.getUUID()::equals).isPresent();
        BlockPos seat = localFeet == null ? target.getContraption().getSeatOf(player.getUUID()) : null;
        request = new Restore(UUID.randomUUID(), target.getId(), target.trainId, target.carriageIndex,
                target.position(), seat, localFeet, owner ? controls : null);
        PacketDistributor.sendToPlayer(player, request);
    }

    void confirm(ServerPlayer sender, UUID transfer) {
        if (sender == player && request != null && request.transfer().equals(transfer)) {
            ready = true;
        }
    }

    boolean ready() {
        return ready;
    }
}
