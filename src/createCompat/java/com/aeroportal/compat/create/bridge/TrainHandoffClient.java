package com.aeroportal.compat.create.bridge;

import com.simibubi.create.CreateClient;
import com.simibubi.create.content.contraptions.actors.trainControls.ControlsHandler;
import com.simibubi.create.content.trains.entity.CarriageContraptionEntity;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.network.PacketDistributor;
import org.jetbrains.annotations.Nullable;

/** Runs from the client controls tick, after the new level has begun receiving entities. */
public final class TrainHandoffClient {
    @Nullable private static TrainHandoff.Restore pending;
    @Nullable private static Level pendingLevel;
    private static int remaining;

    private TrainHandoffClient() {
    }

    static void begin(TrainHandoff.Restore restore) {
        pending = restore;
        pendingLevel = Minecraft.getInstance().level;
        remaining = CreateRailPortals.HANDOFF_TIMEOUT_TICKS;
    }

    public static void unload(LevelAccessor level) {
        if (pendingLevel == level) {
            reset();
        }
        if (level instanceof Level departing && departing.isClientSide() && CreateClient.RAILWAYS.trains != null) {
            for (var train : CreateClient.RAILWAYS.trains.values()) {
                for (var carriage : train.carriages) {
                    CarriageSlots.unloadClientLevel(carriage, departing);
                }
            }
        }
    }

    private static void reset() {
        pending = null;
        pendingLevel = null;
    }

    public static void tick() {
        TrainHandoff.Restore transfer = pending;
        if (transfer == null) {
            return;
        }
        Minecraft client = Minecraft.getInstance();
        LocalPlayer player = client.player;
        if (--remaining < 0) {
            com.aeroportal.AeroPortals.LOGGER.warn("Timed out waiting for train {} carriage {} at {} (entity {})",
                    transfer.train(), transfer.carriageIndex(), transfer.anchor(), transfer.entityId());
            reset();
            return;
        }
        if (player == null || client.level == null || client.level != pendingLevel || !player.isAlive()) {
            reset();
            return;
        }
        if (!(client.level.getEntity(transfer.entityId()) instanceof CarriageContraptionEntity target)
                || !transfer.train().equals(target.trainId) || target.carriageIndex != transfer.carriageIndex()
                || !target.isAlive() || target.getContraption() == null
                || !client.level.hasChunkAt(BlockPos.containing(transfer.anchor()))) {
            return;
        }
        if (!transfer.aligned(target) || !target.validForRender) {
            // Create will send a new wheel snapshot while the server holds this train.
            // Initialise from it rather than interpolating from a different level's pose.
            if (remaining % 10 == 0 && target.getCarriage() != null) {
                var side = CarriageSlots.forEntity(target.getCarriage(), target);
                if (side.entity.get() == target) {
                    side.pointsInitialised = false;
                }
            }
            return;
        }
        if (transfer.feet() == null) {
            if (player.getVehicle() == target && transfer.seat() != null
                    && transfer.seat().equals(target.getContraption().getSeatOf(player.getUUID()))) {
                target.positionRider(player);
            }
            if (!transfer.matchesSeat(player, target)) {
                return;
            }
        } else if (!onDeck(player, target, transfer.feet())) {
            return;
        }

        BlockPos controls = transfer.controls();
        if (controls != null && !client.options.keyShift.isDown()) {
            if (target.getControllingPlayer().filter(player.getUUID()::equals).isEmpty()
                    || !target.getContraption().getBlocks().containsKey(controls)) {
                return;
            }
            var previous = ControlsHandler.getContraption();
            if (previous != target && previous instanceof CarriageContraptionEntity source
                    && transfer.train().equals(source.trainId) && target.carriageIndex == source.carriageIndex
                    && controls.equals(ControlsHandler.getControlsPos())) {
                // Same world: no levelUnloaded callback will release the old controls.
                ControlsHandler.currentlyPressed.clear();
                ControlsHandler.startControlling(target, controls);
            } else if (previous == null) {
                ControlsHandler.startControlling(target, controls);
            }
            if (ControlsHandler.getContraption() != target || !controls.equals(ControlsHandler.getControlsPos())) {
                return;
            }
        }
        PacketDistributor.sendToServer(new TrainHandoff.Ready(transfer.transfer()));
        reset();
    }

    private static boolean onDeck(LocalPlayer player, CarriageContraptionEntity target, Vec3 feet) {
        if (player.isPassenger() || target.getContraption().isHiddenInPortal(BlockPos.containing(feet.subtract(0, 0.15, 0)))) {
            return false;
        }
        Vec3 deck = target.toGlobalVector(feet, 1);
        if (player.distanceToSqr(deck) > 16) {
            return false;
        }
        if (target.collidingEntities.containsKey(player) && player.onGround() && player.distanceToSqr(deck) < 0.25) {
            return true;
        }
        // The player can fall while the destination chunk and contraption are still being decoded.
        // Keep the feet on this exact carriage until Create reports its first real floor collision.
        player.setPos(deck);
        player.setDeltaMovement(0, -0.08, 0);
        player.fallDistance = 0;
        return false;
    }
}
