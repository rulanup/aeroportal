package com.aeroportal.compat.create.bridge;

import com.aeroportal.AeroPortals;
import com.aeroportal.AeroPortalsNetwork;
import com.aeroportal.compat.create.PortalLiftRoute;
import com.simibubi.create.content.contraptions.ControlledContraptionEntity;
import com.simibubi.create.content.contraptions.elevator.ElevatorContraption;
import com.simibubi.create.content.contraptions.elevator.ElevatorFloorListPacket;
import java.util.UUID;
import net.createmod.catnip.platform.CatnipServices;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.registration.PayloadRegistrar;

/** ControlledContraptionEntity ignores vanilla lerp packets when its controller is out of view. */
record LiftPose(int id, UUID uuid, Vec3 pos, float angle, int floor, int rise, boolean arrived)
        implements CustomPacketPayload {
    private static final Type<LiftPose> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath(AeroPortals.MODID, "lift_pose"));
    private static final StreamCodec<FriendlyByteBuf, LiftPose> CODEC = StreamCodec.of((b, p) -> {
        b.writeVarInt(p.id);
        b.writeUUID(p.uuid);
        b.writeVec3(p.pos);
        b.writeFloat(p.angle);
        b.writeInt(p.floor);
        b.writeInt(p.rise);
        b.writeBoolean(p.arrived);
    }, b -> new LiftPose(b.readVarInt(), b.readUUID(), b.readVec3(), b.readFloat(), b.readInt(), b.readInt(),
            b.readBoolean()));

    @Override
    public Type<LiftPose> type() {
        return TYPE;
    }

    static void register(PayloadRegistrar registrar) {
        registrar.playToClient(TYPE, CODEC, (pose, context) -> context.enqueueWork(() -> {
            var level = context.player().level();
            if (!(level.getEntity(pose.id) instanceof ControlledContraptionEntity car)
                    || !pose.uuid.equals(car.getUUID())
                    || !(car.getContraption() instanceof com.simibubi.create.content.contraptions.pulley.PulleyContraption)) return;
            boolean jump = car.distanceToSqr(pose.pos) > 4 || car.getAngle(1) != pose.angle;
            car.getPersistentData().putBoolean(LiftDrive.ACTIVE, true);
            car.getPersistentData().putInt(LiftDrive.ACTIVE + "Rise", pose.rise);
            boolean foreign = LiftDrive.foreign(car);
            if (car.getContraption() instanceof ElevatorContraption elevator && pose.floor != Integer.MIN_VALUE) {
                elevator.setClientYTarget(pose.floor);
                elevator.arrived = pose.arrived;
                // There is no local pulley to send Create's usual attach-time list request.
                var data = car.getPersistentData();
                if (foreign && elevator.namesList.isEmpty() && car.tickCount >= data.getInt("AeroPortalNextFloorRequest")) {
                    data.putInt("AeroPortalNextFloorRequest", car.tickCount + 20);
                    CatnipServices.NETWORK.sendToServer(new ElevatorFloorListPacket.RequestFloorList(car));
                }
            }
            if (car.getContraption() instanceof ElevatorContraption || foreign || jump || !level.hasChunkAt(((LiftAngles) car).aeroportal$controller())) {
                Vec3 delta = pose.pos.subtract(car.position());
                if (!jump && car.getContraption() instanceof ElevatorContraption) {
                    LiftRiders.followDeck(car, context.player(), delta);
                }
                LiftDrive.place(car, pose.pos, pose.angle, jump);
                if (!jump) car.setContraptionMotion(delta);
                if (car.getContraption() instanceof ElevatorContraption) LiftDrive.syncOffset(car, pose.rise);
            }
        }));
    }

    static void send(ControlledContraptionEntity car, PortalLiftRoute.Shaft shaft) {
        if (!(car.level() instanceof ServerLevel level)) return;
        var cab = car.getContraption() instanceof ElevatorContraption ec ? ec : null;
        Integer floor = cab == null ? null : cab.getCurrentTargetY(car.level());
        var pose = new LiftPose(car.getId(), car.getUUID(), car.position(), shaft.angle(),
                floor == null ? Integer.MIN_VALUE : floor, shaft.rise(), cab != null && cab.arrived);
        for (var viewer : level.getChunkSource().chunkMap.getPlayersWatching(car)) {
            if (AeroPortalsNetwork.accepts(viewer, TYPE)) PacketDistributor.sendToPlayer(viewer, pose);
        }
    }
}
