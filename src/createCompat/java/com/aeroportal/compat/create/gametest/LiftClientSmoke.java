package com.aeroportal.compat.create.gametest;

import com.aeroportal.AeroPortals;
import com.simibubi.create.content.contraptions.ControlledContraptionEntity;
import com.simibubi.create.content.contraptions.actors.contraptionControls.ContraptionControlsBlockEntity;
import com.simibubi.create.content.contraptions.actors.contraptionControls.ContraptionControlsMovement.ElevatorFloorSelection;
import com.simibubi.create.content.contraptions.elevator.ElevatorContactBlock;
import com.simibubi.create.content.contraptions.elevator.ElevatorContactBlockEntity;
import com.simibubi.create.content.contraptions.elevator.ElevatorContraption;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.UUID;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.screens.AccessibilityOnboardingScreen;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.ClientHooks;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import org.lwjgl.glfw.GLFW;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Development classes only, excluded from the mod jar. Run only in a disposable Quick Play world. */
@EventBusSubscriber(modid = AeroPortals.MODID, value = Dist.CLIENT)
public final class LiftClientSmoke {
    private static final Logger LOG = LoggerFactory.getLogger("aeroportal-lift-smoke");
    private static final String WORLD = System.getProperty("aeroportal.liftSmoke", "");
    private static final boolean ENABLED = WORLD.matches("ride-[0-9a-f-]{36}")
            && Path.of("").toAbsolutePath().normalize().endsWith(Path.of("build", "xd-lift", "client"));
    private static final BlockPos MOTOR = new BlockPos(8, 110, 8);
    private static final boolean SAME = Boolean.getBoolean("aeroportal.liftSmokeSame");
    private static final BlockPos EXIT = SAME ? new BlockPos(40, 180, 40) : new BlockPos(680, 180, 680);
    private static final BlockPos PAD = MOTOR.south(3).below(2);
    private static final String CAPTURE = "lift-" + System.currentTimeMillis() + "-";
    private static final int[] ROUTE = {2, 1, 0, 2, 1, 2};
    private static final String[] NAMES = {"B", "1", "2"};
    private static final int[] HEIGHTS = {MOTOR.getY() - 17, MOTOR.getY() - 13, MOTOR.getY() - 3};

    // The client never edits the server's column, target, cabin position or movement.
    private record State(int id, UUID uuid, ResourceKey<Level> level, int target, int floor,
                         Vec3 pos, Vec3 feet, boolean arrived, boolean seated) {}
    private static volatile State state;
    private static volatile String failure;
    private static LiftTestRig rig;
    private static boolean placed;
    private static boolean named;
    private static boolean boarded;
    private static boolean reopened;
    private static UUID cabinId;
    private static Vec3 seatedFeet;
    private static int seatClicks;
    private static int serverTicks;
    private static int ticks;
    private static int step;
    private static int steady;
    private static boolean selecting;
    private static boolean assembled;
    private static boolean checkedAscent;
    private static int coveredTicks;
    private static boolean done;

    @SubscribeEvent
    public static void server(ServerTickEvent.Post event) {
        if (!ENABLED || event.getServer().isDedicatedServer() || failure != null) return;
        var server = event.getServer();
        if (server.getPlayerList().getPlayers().size() != 1) return;
        var root = server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
        if (!root.getParent().equals(Path.of("saves").toAbsolutePath().normalize())
                || !root.getFileName().toString().equals(WORLD)) {
            failure = "refusing to use an unrelated world";
            return;
        }
        try {
            var player = server.getPlayerList().getPlayers().getFirst();
            var source = server.overworld();
            if (++serverTicks < 30) return;
            if (rig == null && reopened) {
                if (!source.hasChunkAt(MOTOR)) return;
                rig = new LiftTestRig(source, MOTOR, SAME ? source : server.getLevel(Level.NETHER), EXIT, true);
                LOG.info("[lift-smoke] observing restored pulley running={} offset={} player={} cabin={}",
                        rig.pulley.running, rig.pulley.offset, player.position(), cabinId);
            }
            if (rig == null) {
                source.setBlockAndUpdate(PAD, Blocks.STONE.defaultBlockState());
                player.setGameMode(GameType.SURVIVAL);
                player.teleportTo(source, PAD.getX() + .5, PAD.getY() + 1, PAD.getZ() + .5, 180, 0);
                rig = new LiftTestRig(source, MOTOR, SAME ? source : server.getLevel(Level.NETHER), EXIT,
                        EXIT == null ? LiftTestRig.Floors.NAMED : LiftTestRig.Floors.UPPER_ONLY);
                var motor = (com.simibubi.create.content.kinetics.motor.CreativeMotorBlockEntity)
                        source.getBlockEntity(MOTOR.east());
                motor.generatedSpeed.setValue(256);
                LOG.info("[lift-smoke] prepared powered elevator to {}", rig.target.dimension().location());
                return;
            }
            var car = rig.car();
            if (car == null) {
                if (reopened && serverTicks > 240) failure = "saved remote cabin not recovered";
                return;
            }
            var cab = (ElevatorContraption) car.getContraption();
            if (!boarded) {
                if (rig.path != null && !named) {
                    if (car.tickCount < 3 || !rig.target.isPositionEntityTicking(rig.lower)) return;
                    if (!placed) {
                        for (var pos : java.util.List.of(rig.lower, rig.bottom)) {
                            if (!rig.placeThroughPortal(player, pos).consumesAction()
                                    || !(rig.target.getBlockEntity(pos) instanceof ElevatorContactBlockEntity)) {
                                throw new IllegalStateException("contact did not convert at " + pos);
                            }
                        }
                        placed = true;
                        LOG.info("[lift-smoke] converted two ordinary redstone contacts in the empty exit shaft");
                        return;
                    }
                    var first = (ElevatorContactBlockEntity) rig.target.getBlockEntity(rig.lower);
                    var basement = (ElevatorContactBlockEntity) rig.target.getBlockEntity(rig.bottom);
                    if (first.columnCoords == null || basement.columnCoords == null) return;
                    first.updateName("1", "Floor 1");
                    basement.updateName("B", "Floor B");
                    named = true;
                    return;
                }
                if (cab.namesList.size() != 3 || !cab.namesList.getFirst().getSecond().getFirst().equals("B")) return;
                var feet = car.toGlobalVector(LiftTestRig.FEET, 1);
                player.teleportTo(source, feet.x, feet.y, feet.z, 180, 20);
                player.setOnGround(true);
                player.fallDistance = 0;
                boarded = true;
                cabinId = car.getUUID();
                LOG.info("[lift-smoke] boarded {} floors={}", car.getUUID(), cab.namesList);
            }
            var target = cab.getCurrentTargetY(source);
            int floor = -1;
            for (int i = 0; i < HEIGHTS.length; i++) {
                var pos = i == 2 ? rig.upper : i == 1 ? rig.lower : rig.bottom;
                if (car.level() == (i == 2 ? rig.source : rig.target)
                        && car.distanceToSqr(Vec3.atLowerCornerOf(rig.landing(pos))) < 1e-6
                        && car.level().getBlockState(pos).getValue(ElevatorContactBlock.POWERING)) floor = i;
            }
            var local = car.toLocalVector(player.position(), 1);
            boolean seated = player.getVehicle() == car && LiftTestRig.SEAT.equals(cab.getSeatOf(player.getUUID()));
            state = new State(car.getId(), car.getUUID(), car.level().dimension(), target == null ? -999 : target,
                    floor, car.position(), local, cab.arrived, seated);
            if (seated && seatedFeet == null) {
                seatedFeet = local;
                LOG.info("[lift-smoke] mounted Create seat at {}", local);
            }
            if (!car.getUUID().equals(cabinId) || player.level() != car.level() || player.fallDistance > 1
                    || (seatedFeet == null ? local.distanceTo(LiftTestRig.FEET) > .85
                            : !seated || local.distanceTo(seatedFeet) > .125)) {
                failure = "player lost the cabin or seat on the server " + state + " at " + player.position();
            }
        } catch (Throwable t) {
            LOG.error("[lift-smoke] server setup or verification failed", t);
            failure = t.toString();
        }
    }

    @SubscribeEvent
    public static void client(ClientTickEvent.Post event) {
        if (!ENABLED || done) return;
        Minecraft mc = Minecraft.getInstance();
        try {
            if (++ticks == 1) {
                mc.options.pauseOnLostFocus = false;
                mc.options.renderDistance().set(4);
                mc.options.simulationDistance().set(5);
                GLFW.glfwHideWindow(mc.getWindow().getWindow());
            }
            // An unfocused Windows desktop can report a 1x1 framebuffer. Size the
            // hidden test's render target in memory without touching desktop input.
            if (mc.getMainRenderTarget().width < 640 || mc.getMainRenderTarget().height < 360) {
                mc.getWindow().setWidth(854);
                mc.getWindow().setHeight(480);
                mc.resizeDisplay();
            }
            if (mc.screen instanceof AccessibilityOnboardingScreen screen) screen.onClose();
            if (failure != null) throw new IllegalStateException(failure);
            // A dimension handoff is not complete if the local player is still looking
            // at the loading screen after the cabin has reached the requested floor.
            var view = state;
            if (!SAME && step > 0 && view != null && view.arrived && view.floor == ROUTE[step]
                    && mc.level != null && view.level == mc.level.dimension()
                    && mc.screen instanceof net.minecraft.client.gui.screens.ReceivingLevelScreen) {
                if (++coveredTicks > 60) throw new IllegalStateException("arrival hidden by receiving level screen");
            } else coveredTicks = 0;
            if (ticks > 3600) throw new IllegalStateException("timeout at step " + step + " " + state);
            if (ticks % 100 == 0) LOG.info("[lift-smoke] tick={} step={} screen={} state={} client={}", ticks, step,
                    mc.screen == null ? "-" : mc.screen.getClass().getSimpleName(), state,
                    mc.player == null ? "-" : mc.player.position());
            if (mc.player == null || mc.level == null || mc.screen != null || mc.getOverlay() != null) return;
            driveClient(mc);
        } catch (Throwable t) {
            done = true;
            LOG.error("[lift-smoke] FAILED step=" + step + " state=" + state, t);
            mc.stop();
        }
    }

    private static void driveClient(Minecraft mc) throws IOException {
        var player = mc.player;
        State view = state;
        if (view == null) {
            if (!assembled && player.distanceToSqr(Vec3.atCenterOf(PAD)) < 3 && mc.level.hasChunkAt(MOTOR)) {
                aim(mc, Vec3.atCenterOf(MOTOR));
                if (++steady > 15 && mc.hitResult instanceof BlockHitResult hit && hit.getBlockPos().equals(MOTOR)) {
                    LOG.info("[lift-smoke] using empty hand on the powered pulley");
                    KeyMapping.click(mc.options.keyUse.getKey());
                    assembled = true;
                    steady = 0;
                }
            }
            return;
        }
        if (view.level != mc.level.dimension() || !(mc.level.getEntity(view.id) instanceof ControlledContraptionEntity car)
                || !car.getUUID().equals(view.uuid) || !(car.getContraption() instanceof ElevatorContraption cab)) {
            steady = 0;
            return;
        }
        // Check while rising: a rider can fall a tick behind the deck and be sent
        // through the ordinary portal before an arrival-only check sees the error.
        if (SAME && EXIT != null && step == 3 && seatClicks == 0 && !view.seated
                && car.getDeltaMovement().y > .2) {
            var relative = car.toLocalVector(player.position(), 1);
            if (relative.distanceTo(LiftTestRig.FEET) > .16) {
                throw new IllegalStateException("standing rider lagged behind the ascending deck " + relative);
            }
            checkedAscent = true;
        }
        int wanted = ROUTE[step];
        if (ticks % 40 == 0) LOG.info("[lift-smoke] client car={} angle={} target={} floors={} feet={} arrived={}",
                car.position(), car.getAngle(1), cab.clientYTarget, cab.namesList,
                car.toLocalVector(player.position(), 1), cab.arrived);
        if (view.floor != wanted || view.target != HEIGHTS[wanted] || !view.arrived
                || !cab.arrived || cab.clientYTarget != view.target || cab.namesList.size() != 3
                || car.distanceToSqr(view.pos) > .001 || !view.seated && !player.onGround() && seatClicks == 0) {
            steady = 0;
            return;
        }
        var local = car.toLocalVector(player.position(), 1);
        if (step == 3 && (!view.seated || player.getVehicle() != car)) {
            aim(mc, car.toGlobalVector(Vec3.atLowerCornerOf(LiftTestRig.SEAT).add(.5, .3, .5), 1));
            if (++seatClicks == 12) {
                LOG.info("[lift-smoke] using the in-cabin seat");
                KeyMapping.click(mc.options.keyUse.getKey());
                steady = 0;
            }
            if (seatClicks > 80) throw new IllegalStateException("seat interaction did not mount the player");
            return;
        }
        if (step >= 3 && (player.getVehicle() != car || !view.seated
                || !LiftTestRig.SEAT.equals(cab.getSeatOf(player.getUUID())))) {
            throw new IllegalStateException("lost seat at floor " + wanted);
        }
        if (local.distanceTo(view.feet) > .12 || !view.seated && view.feet.distanceTo(LiftTestRig.FEET) > .12) {
            throw new IllegalStateException("wrong local feet at floor " + wanted + " " + local);
        }
        var pos = LiftTestRig.CONTROLS;
        var actor = cab.getActorAt(pos);
        if (actor == null || !(actor.right.temporaryData instanceof ElevatorFloorSelection selection)) return;
        var offset = new ContraptionControlsBlockEntity.ControlsSlot().getLocalOffset(mc.level, pos, actor.left.state());
        aim(mc, car.toGlobalVector(Vec3.atLowerCornerOf(pos).add(offset), 1));
        if (++steady < 18) return;
        if (!selecting) {
            if (!selection.targetYEqualsSelection || !NAMES[wanted].equals(selection.currentShortName)) {
                throw new IllegalStateException("panel shows " + selection.currentShortName + " instead of " + NAMES[wanted]);
            }
            LOG.info("[lift-smoke] arrived step={} name={} dimension={} car={} feet={} serverFeet={} uuid={}",
                    step, selection.currentShortName, view.level.location(), car.position(), local, view.feet, view.uuid);
            boolean reopen = step == 1 && !reopened;
            Screenshot.grab(mc.gameDirectory, CAPTURE + step + (reopen ? "-before-save" : "") + ".png",
                    mc.getMainRenderTarget(), msg -> {});
            if (reopen) {
                LOG.info("[lift-smoke] saving and reopening the remote landing without reassembly");
                reopened = true;
                mc.level.disconnect();
                mc.disconnect(); // waits for the integrated server to finish saving
                rig = null;
                state = null;
                serverTicks = 0;
                steady = 0;
                mc.createWorldOpenFlows().openWorld(WORLD, () -> failure = "could not reopen the disposable world");
                return;
            }
            if (step == ROUTE.length - 1) {
                if (SAME && EXIT != null && !checkedAscent) {
                    throw new IllegalStateException("no fast standing ascent sampled");
                }
                Files.writeString(Path.of("saves", WORLD, "lift-passed.txt"),
                        "Cabin " + view.uuid + " completed 2 > 1 > B > 2 > 1 > 2 with save/reload\n" + CAPTURE,
                        StandardOpenOption.CREATE_NEW);
                done = true;
                LOG.info("[lift-smoke] PASS standing and seated round trips, remote save/reload, selection, aligned client and server");
                mc.stop();
                return;
            }
            selecting = true;
        }
        int next = ROUTE[step + 1];
        if (selection.currentIndex != next) {
            int scroll = Integer.signum(next - selection.currentIndex);
            if (!ClientHooks.onMouseScroll(mc.mouseHandler, 0, scroll)) {
                throw new IllegalStateException("Create did not handle scroll at the control panel");
            }
            LOG.info("[lift-smoke] scrolled {} selected={}", scroll, selection.currentShortName);
            return;
        }
        if (selection.currentTargetY != HEIGHTS[next]) throw new IllegalStateException("wrong scroll target");
        KeyMapping.click(mc.options.keyUse.getKey());
        LOG.info("[lift-smoke] use selected={} logicalY={}", selection.currentShortName, selection.currentTargetY);
        step++;
        steady = 0;
        selecting = false;
    }

    private static void aim(Minecraft mc, Vec3 point) {
        Vec3 look = point.subtract(mc.player.getEyePosition());
        mc.player.setYRot((float) Math.toDegrees(Math.atan2(-look.x, look.z)));
        mc.player.setXRot((float) -Math.toDegrees(Math.atan2(look.y, look.horizontalDistance())));
    }
}
