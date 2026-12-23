package com.aeroportal.compat.create.gametest;

import com.aeroportal.AeroPortals;
import com.aeroportal.compat.create.CreateCompat;
import com.aeroportal.compat.create.bridge.LiftArrival;
import com.aeroportal.mixin.ServerGamePacketListenerAccessor;
import com.aeroportal.portal.PortalEndpoint;
import com.mojang.authlib.GameProfile;
import com.simibubi.create.AllBlocks;
import com.simibubi.create.content.contraptions.ControlledContraptionEntity;
import com.simibubi.create.content.contraptions.actors.contraptionControls.ContraptionControlsBlock;
import com.simibubi.create.content.contraptions.elevator.ElevatorColumn;
import com.simibubi.create.content.contraptions.elevator.ElevatorContactBlock;
import com.simibubi.create.content.contraptions.elevator.ElevatorContactBlockEntity;
import com.simibubi.create.content.contraptions.elevator.ElevatorContraption;
import com.simibubi.create.content.contraptions.elevator.ElevatorPulleyBlock;
import com.simibubi.create.content.contraptions.elevator.ElevatorPulleyBlockEntity;
import com.simibubi.create.content.contraptions.elevator.ElevatorTargetFloorPacket;
import com.simibubi.create.content.contraptions.glue.SuperGlueEntity;
import com.simibubi.create.content.contraptions.pulley.PulleyBlockEntity;
import com.simibubi.create.content.kinetics.motor.CreativeMotorBlock;
import com.simibubi.create.content.kinetics.motor.CreativeMotorBlockEntity;
import com.simibubi.create.content.redstone.contact.RedstoneContactBlock;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.Connection;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.PacketSendListener;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.game.ServerboundAcceptTeleportationPacket;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.network.registration.NetworkRegistry;
import org.joml.Vector3d;

@GameTestHolder("aeroportal")
public final class CreateLiftGameTest {
    @GameTest(template = "portal_platform", batch = "ap_lift_rope", timeoutTicks = 400)
    public static void ropeCarriesPlatformOutAndBack(GameTestHelper helper) {
        var level = helper.getLevel();
        var motor = helper.absolutePos(new BlockPos(2, 100, 2));
        var out = motor.offset(8, 30, 8);
        var manager = AeroPortals.links();
        var pair = manager.createPair(LiftTestRig.opening(motor.below(6), false), LiftTestRig.opening(out, true),
                level.dimension(), level.dimension());
        try {
            com.aeroportal.anchor.DeletionGameTest.disconnect(helper, pair.pairId()).run();
            level.setBlockAndUpdate(motor, AllBlocks.ROPE_PULLEY.getDefaultState());
            level.setBlockAndUpdate(motor.below(), Blocks.OAK_PLANKS.defaultBlockState());
            var pulley = (PulleyBlockEntity) level.getBlockEntity(motor);
            start(helper, pulley);
            var platform = pulley.movedContraption;
            level.setBlockAndUpdate(out.below(), Blocks.STONE.defaultBlockState());
            for (int i = 0; i < 36; i++) drive(pulley, 128);
            helper.assertTrue(pulley.offset == 5 && platform.blockPosition().equals(motor.below(6)),
                    "blocked exit must hold the load at the source, offset=" + pulley.offset);
            level.setBlockAndUpdate(out.below(), Blocks.AIR.defaultBlockState());
            try (var rider = new Passenger(level)) {
                var player = rider.player;
                var feet = new Vec3(.7, 1, .4);
                player.setPos(platform.toGlobalVector(feet, 1));
                player.setOnGround(true);
                helper.assertTrue(CreateCompat.isLiftOrPassenger(player), "the standing passenger is handled by the lift");
                drive(pulley, 128);
                helper.assertTrue(platform.toLocalVector(player.position(), 1).distanceTo(feet) < .001
                                && platform.distanceToSqr(Vec3.atCenterOf(out)) < 4 && player.fallDistance == 0,
                        "standing feet must retain the same local position when the deck crosses");
                var localFeet = platform.toLocalVector(player.position(), 1);
                for (int i = 0; i < 8; i++) drive(pulley, 128);
                helper.assertTrue(platform.toLocalVector(player.position(), 1).distanceTo(localFeet) < .01
                                && player.onGround(),
                        "standing riders must remain supported while the remote deck keeps moving");
            }
            for (int n = 0; n < 100 && pulley.offset < 10; n++) drive(pulley, 128);
            var landing = Vec3.atLowerCornerOf(out).add(0, 5 - pulley.offset, 0);
            helper.assertTrue(pulley.offset >= 10 && platform.distanceToSqr(landing) < 1e-6,
                    "rope platform must be below the exit: " + platform.position() + " expected " + landing
                            + " loaded=" + level.hasChunkAt(out) + " speed=" + pulley.getSpeed());
            helper.assertTrue(CreateCompat.isLiftOrPassenger(platform), "generic sweep must skip the controlled platform");
            helper.assertTrue(pulley.movedContraption == platform && platform.isAlive(), "preserve one attached platform");
            float parked = pulley.offset;
            pulley.setSpeed(0);
            pulley.onSpeedChanged(128);
            pulley.tick();
            helper.assertTrue(pulley.running && pulley.movedContraption == platform && platform.isAlive()
                            && level.getBlockState(motor.below((int) parked)).isAir(),
                    "stopping across a gate must not place a phantom rope below the originating shaft");
            pulley.setSpeed(-128);
            pulley.onSpeedChanged(0);
            for (int n = 0; n < 120 && pulley.running; n++) drive(pulley, -128);
            helper.assertTrue(level.getBlockState(motor.below()).is(Blocks.OAK_PLANKS) && !platform.isAlive(),
                    "retract and disassemble only at the upper landing");
            helper.succeed();
        } finally {
            level.setBlockAndUpdate(motor, Blocks.AIR.defaultBlockState());
            manager.removePair(pair.pairId());
            level.setBlockAndUpdate(motor.below(), Blocks.AIR.defaultBlockState());
        }
    }

    @GameTest(template = "portal_platform", batch = "ap_lift_native", timeoutTicks = 2000)
    public static void nativeElevatorKeepsItsOwnColumnAndPassengers(GameTestHelper helper) {
        var rig = new LiftTestRig(helper.getLevel(), helper.absolutePos(new BlockPos(2, 100, 2)));
        new Ride(helper, rig).tick();
    }

    @GameTest(template = "portal_platform", batch = "ap_lift_elevator", timeoutTicks = 2000)
    public static void elevatorContactsShareFloorSelection(GameTestHelper helper) {
        ride(helper, helper.getLevel());
    }

    @GameTest(template = "portal_platform", batch = "ap_lift_cross_dimension", timeoutTicks = 2000)
    public static void poweredCabinAndPassengersMakeARoundTrip(GameTestHelper helper) {
        ride(helper, helper.getLevel().getServer().getLevel(Level.NETHER));
    }

    @GameTest(template = "portal_platform", batch = "ap_lift_place", timeoutTicks = 2000)
    public static void firstContactAtEmptyPortalExitBecomesFloor(GameTestHelper helper) {
        var level = helper.getLevel();
        var motor = helper.absolutePos(new BlockPos(2, 100, 2));
        var rig = new LiftTestRig(level, motor, level, motor.offset(10, 30, 10), LiftTestRig.Floors.EMPTY);
        testPlacement(helper, rig, false, new Passenger(level), 0);
    }

    @GameTest(template = "portal_platform", batch = "ap_lift_place_cross_dimension", timeoutTicks = 2000)
    public static void crossDimensionContactsBeforeAndAfterAssembly(GameTestHelper helper) {
        var level = helper.getLevel();
        var motor = helper.absolutePos(new BlockPos(2, 100, 2));
        var target = level.getServer().getLevel(Level.NETHER);
        var rig = new LiftTestRig(level, motor, target, new BlockPos(696, 180, 696), LiftTestRig.Floors.EMPTY);
        testPlacement(helper, rig, true, new Passenger(level), 0);
    }

    private static void testPlacement(GameTestHelper helper, LiftTestRig rig, boolean preplace,
                                      Passenger operator, int step) {
        try {
            // A cold Nether chunk may already accept blocks without ticking their block entities.
            // Wait for the actual lift ticket, without forcing chunks or initializing contacts by hand.
            if (step == 24 && !rig.target.isPositionEntityTicking(rig.lower)) {
                helper.assertTrue(helper.getTick() < 1900, "lift never activated the exit chunk at " + rig.lower
                        + " motor running=" + rig.pulley.running + " car=" + rig.car());
                helper.runAfterDelay(1, () -> testPlacement(helper, rig, preplace, operator, step));
                return;
            }
            switch (step) {
                case 0 -> {
                    operator.player.setPos(Vec3.atCenterOf(rig.home.south(4)));
                    if (preplace) {
                        placeContact(helper, rig, rig.lower, Direction.NORTH);
                        helper.assertTrue(AllBlocks.REDSTONE_CONTACT.has(rig.target.getBlockState(rig.lower)),
                                "the unassembled shaft must start with an ordinary redstone contact");
                    }
                }
                case 8 -> rig.pulley.clicked();
                case 24 -> {
                    helper.assertTrue(rig.pulley.running && rig.car() != null, "the elevator must be assembled");
                    if (!preplace) {
                        placeContact(helper, rig, rig.bottom, Direction.WEST);
                        helper.assertTrue(AllBlocks.REDSTONE_CONTACT.has(rig.target.getBlockState(rig.bottom)),
                                "the wrong facing must not join the rotated shaft");
                        rig.target.setBlockAndUpdate(rig.bottom, Blocks.AIR.defaultBlockState());
                        placeContact(helper, rig, rig.lower, Direction.NORTH);
                    }
                    helper.assertTrue(AllBlocks.ELEVATOR_CONTACT.has(rig.target.getBlockState(rig.lower)),
                            "ordinary placement must convert into a floor, preplaced=" + preplace);
                    var result = rig.placeThroughPortal(operator.player, rig.bottom);
                    var state = rig.target.getBlockState(rig.bottom);
                    helper.assertTrue(result.consumesAction() && state.hasProperty(RedstoneContactBlock.FACING)
                                    && state.getValue(RedstoneContactBlock.FACING) == Direction.NORTH,
                            "expected a north-facing contact through the portal, got " + result + " " + state);
                    helper.assertTrue(AllBlocks.ELEVATOR_CONTACT.has(rig.target.getBlockState(rig.bottom)),
                            "placing through the portal must convert into a floor");
                }
                case 30 -> {
                    // Replacing an initialized floor must invalidate the old BE and register the new one.
                    rig.target.setBlockAndUpdate(rig.lower, Blocks.AIR.defaultBlockState());
                    placeContact(helper, rig, rig.lower, Direction.NORTH);
                    helper.assertTrue(AllBlocks.ELEVATOR_CONTACT.has(rig.target.getBlockState(rig.lower)),
                            "a replaced contact must rejoin the same column");
                }
                // Allow Create to initialize the two block entities and publish its ten-tick floor list.
                case 48 -> {
                    checkPlacedFloors(helper, rig);
                    operator.close();
                    rig.close();
                    helper.succeed();
                    return;
                }
            }
            helper.runAfterDelay(1, () -> testPlacement(helper, rig, preplace, operator, step + 1));
        } catch (RuntimeException | AssertionError error) {
            operator.close();
            rig.close();
            throw error;
        }
    }

    private static void placeContact(GameTestHelper helper, LiftTestRig rig, BlockPos pos,
                                     Direction facing) {
        placeContact(helper, rig.target, pos, facing);
    }

    private static void placeContact(GameTestHelper helper, ServerLevel world, BlockPos pos, Direction facing) {
        var support = pos.below();
        world.setBlockAndUpdate(support, Blocks.STONE.defaultBlockState());
        try (var user = new Passenger(world)) {
            var player = user.player;
            var hand = InteractionHand.MAIN_HAND;
            var stack = AllBlocks.REDSTONE_CONTACT.asStack();
            player.setItemInHand(hand, stack);
            var hit = new BlockHitResult(Vec3.atBottomCenterOf(pos), Direction.UP, support, false);
            var eye = pos.relative(facing, 3);
            player.setPos(Vec3.atCenterOf(eye).subtract(0, player.getEyeHeight(), 0));
            player.setYRot(facing.getOpposite().toYRot());
            // LivingEntity.getViewYRot(1) reads the head immediately, before the next tick.
            player.setYHeadRot(player.getYRot());
            player.setXRot(10);
            var result = player.gameMode.useItemOn(player, world, stack, hand, hit);
            var state = world.getBlockState(pos);
            helper.assertTrue(result.consumesAction() && state.hasProperty(RedstoneContactBlock.FACING)
                            && state.getValue(RedstoneContactBlock.FACING) == facing,
                    "expected " + facing + " on top of stone, got " + result + " " + state);
        } finally {
            world.setBlockAndUpdate(support, Blocks.AIR.defaultBlockState());
        }
    }

    private static void checkPlacedFloors(GameTestHelper helper, LiftTestRig rig) {
        var column = ElevatorColumn.get(rig.target, ElevatorContactBlock.getColumnCoords(rig.target, rig.lower));
        helper.assertTrue(column != null && column.isActive() && column.getContacts().equals(List.of(rig.bottom, rig.lower)),
                "both contacts must be registered in the rotated exit column: "
                        + (column == null ? "missing" : column.getContacts()) + " at " + helper.getTick());
        var ec = (ElevatorContraption) rig.car().getContraption();
        var controller = ElevatorColumn.get(rig.source, ec.getGlobalColumn());
        helper.assertTrue(controller != null && ec.namesList.equals(controller.compileNamesList())
                        && ec.namesList.stream().map(f -> f.getFirst()).toList().equals(List.of(rig.logical(rig.bottom), rig.logical(rig.lower)))
                        && ec.namesList.stream().noneMatch(f -> f.getSecond().getFirst().isBlank()),
                "cab must list both new floors: cab=" + ec.namesList
                        + " controller=" + (controller == null ? null : controller.compileNamesList())
                        + " version=" + (controller == null ? null : controller.namesListVersion)
                        + " exit=" + column.compileNamesList() + " active=" + column.isActive()
                        + " range=" + ec.minContactY + ".." + ec.maxContactY
                        + " car ticks=" + rig.car().tickCount + " tick=" + helper.getTick());
        for (var floor : List.of(rig.lower, rig.bottom)) {
            rig.target.setBlockAndUpdate(floor.south(), Blocks.REDSTONE_BLOCK.defaultBlockState());
            try {
                helper.assertTrue(rig.target.getBlockState(floor).getValue(ElevatorContactBlock.CALLING)
                                && Integer.valueOf(rig.logical(floor)).equals(ec.getCurrentTargetY(rig.source)),
                        "a redstone call must select the newly placed floor at " + floor);
            } finally {
                rig.target.setBlockAndUpdate(floor.south(), Blocks.AIR.defaultBlockState());
            }
        }
    }

    @GameTest(template = "portal_platform", batch = "ap_lift_cold_call", timeoutTicks = 3200)
    public static void overworldCallWakesUnloadedNetherElevator(GameTestHelper helper) {
        new ColdCall(helper).tick();
    }

    // Nobody is in the Nether when the pulse arrives. Neither test code nor a nearby
    // player must keep the motor alive between the initial assembly and the call.
    private static final class ColdCall {
        private static final TicketType<ChunkPos> START = TicketType.create("ap_cold_elevator",
                java.util.Comparator.comparingLong(ChunkPos::toLong), 3000);
        private final GameTestHelper helper;
        private final ServerLevel source;
        private final ServerLevel target;
        private final BlockPos motor = new BlockPos(1528, 190, 1528);
        private final ChunkPos chunk = new ChunkPos(motor);
        private final BlockPos exit;
        private LiftTestRig rig;
        private UUID cabin;
        private int phase;
        private long since;

        ColdCall(GameTestHelper helper) {
            this.helper = helper;
            source = helper.getLevel().getServer().getLevel(Level.NETHER);
            target = helper.getLevel();
            exit = helper.absolutePos(new BlockPos(2, 110, 2));
            source.getChunkSource().addRegionTicket(START, chunk, 3, chunk);
            // Prime the generation neighbourhood before measuring cold reactivation.
            // The GameTest server can run thousands of empty ticks during Nether generation.
            for (int dx = -2; dx <= 2; dx++) {
                for (int dz = -2; dz <= 2; dz++) source.getChunk(chunk.x + dx, chunk.z + dz);
            }
            var landing = new ChunkPos(exit);
            target.getChunkSource().addRegionTicket(START, landing, 3, landing);
        }

        void tick() {
            try {
                if (advance()) {
                    close();
                    helper.succeed();
                } else helper.runAfterDelay(1, this::tick);
            } catch (RuntimeException | AssertionError error) {
                close();
                throw error;
            }
        }

        private boolean advance() {
            long now = helper.getTick();
            helper.assertTrue(now < 3100, "cold call timeout in phase " + phase
                    + " active source=" + source.isPositionEntityTicking(motor)
                    + " target=" + target.isPositionEntityTicking(exit));
            if (phase < 2) source.resetEmptyTime();
            switch (phase) {
                case 0 -> {
                    if (!source.isPositionEntityTicking(motor) || !target.isPositionEntityTicking(exit)) return false;
                    rig = new LiftTestRig(source, motor, target, exit);
                }
                case 1 -> {
                    if (now - since < 10 || rig.pulley.getSpeed() == 0) return false;
                    rig.pulley.clicked();
                }
                case 2 -> {
                    source.resetEmptyTime();
                    if (rig.car() == null || ((ElevatorContraption) rig.car().getContraption()).namesList.size() != 3)
                        return false;
                    cabin = rig.car().getUUID();
                    source.getChunkSource().removeRegionTicket(START, chunk, 3, chunk);
                }
                case 3 -> {
                    if (source.hasChunkAt(motor)) return false;
                }
                case 4 -> {
                    if (now - since < 45) return false;
                    helper.assertTrue(!source.hasChunkAt(motor), "Nether motor must actually unload before the call");
                    target.setBlockAndUpdate(rig.lower.south(), Blocks.REDSTONE_BLOCK.defaultBlockState());
                    helper.assertTrue(target.getBlockState(rig.lower).getValue(ElevatorContactBlock.CALLING),
                            "remote floor must accept a redstone pulse");
                    target.setBlockAndUpdate(rig.lower.south(), Blocks.AIR.defaultBlockState());
                }
                case 5 -> {
                    helper.assertTrue(now - since < 600, "unattended call did not bring the Nether cabin to the overworld"
                            + " motor loaded=" + source.hasChunkAt(motor) + " cab=" + target.getEntity(cabin));
                    if (!(target.getEntity(cabin) instanceof ControlledContraptionEntity car)
                            || car.distanceToSqr(Vec3.atLowerCornerOf(rig.landing(rig.lower))) > 1e-6
                            || !target.getBlockState(rig.lower).getValue(ElevatorContactBlock.POWERING)) return false;
                    helper.assertTrue(source.getEntity(cabin) == null, "duplicate elevator after cold call");
                }
                case 6 -> {
                    if (now - since >= 500) {
                        var car = target.getEntity(cabin);
                        helper.fail("parked lift kept the empty motor dimension loaded: "
                                + source.getChunkSource().getChunkDebugData(chunk).replace('\n', ' ')
                                + " players=" + target.players().size() + "/" + source.players().size()
                                + " nearby=" + target.hasNearbyAlivePlayer(exit.getX(), exit.getY(), exit.getZ(), 96)
                                + " car=" + car + " motion=" + (car == null ? null : car.getDeltaMovement()));
                    }
                    if (source.hasChunkAt(motor)) return false;
                }
                case 7 -> {
                    if (now - since < 45) return false;
                    helper.assertTrue(!source.hasChunkAt(motor) && target.getEntity(cabin) != null,
                            "the car must remain at the remote landing while the motor sleeps");
                    target.setBlockAndUpdate(rig.bottom.south(), Blocks.REDSTONE_BLOCK.defaultBlockState());
                    target.setBlockAndUpdate(rig.bottom.south(), Blocks.AIR.defaultBlockState());
                }
                case 8 -> {
                    helper.assertTrue(now - since < 600, "parked remote car ignored the second call"
                            + " motor loaded=" + source.hasChunkAt(motor) + " cab=" + target.getEntity(cabin));
                    if (!(target.getEntity(cabin) instanceof ControlledContraptionEntity car)
                            || car.distanceToSqr(Vec3.atLowerCornerOf(rig.landing(rig.bottom))) > 1e-6
                            || !target.getBlockState(rig.bottom).getValue(ElevatorContactBlock.POWERING)) return false;
                    helper.assertTrue(!target.getBlockState(rig.lower).getValue(ElevatorContactBlock.POWERING),
                            "the previous landing must drop its arrival signal");
                    return true;
                }
            }
            phase++;
            since = now;
            return false;
        }

        private void close() {
            source.getChunkSource().removeRegionTicket(START, chunk, 3, chunk);
            var landing = new ChunkPos(exit);
            target.getChunkSource().removeRegionTicket(START, landing, 3, landing);
            if (rig != null) rig.close();
        }
    }

    @GameTest(template = "portal_platform", batch = "ap_lift_grass_landing", timeoutTicks = 1200)
    public static void elevatorLeavesGrassBackedPortalAndReturns(GameTestHelper helper) {
        new GrassLanding(helper).tick();
    }

    // The car's contact is one block above the deck. The portal cuts the deck in half at rest.
    private static final class GrassLanding {
        // This fixture extends past the test template. Keep both ends ticking even when
        // the randomized test origin straddles a chunk boundary.
        private static final TicketType<ChunkPos> TICKET = TicketType.create("ap_grass_landing",
                java.util.Comparator.comparingLong(ChunkPos::toLong), 1250);
        private final GameTestHelper helper;
        private final ServerLevel level;
        private final BlockPos motor, home, upper, lower, obstruction;
        private final Passenger operator;
        private final Map<BlockPos, BlockState> original = new HashMap<>();
        private UUID pairId;
        private ElevatorPulleyBlockEntity pulley;
        private int step;
        private int settled;

        GrassLanding(GameTestHelper helper) {
            this.helper = helper;
            level = helper.getLevel();
            motor = helper.absolutePos(new BlockPos(3, 0, -16)).atY(-30);
            home = motor.below(29);
            upper = home.north();
            lower = upper.offset(18, 1, 1);
            obstruction = home.offset(20, 8, 1); // Y=-51 under the front right corner at the exit
            operator = new Passenger(level);
            operator.player.setPos(Vec3.atCenterOf(home.west(4)));
            var center = new ChunkPos(home.east(9));
            level.getChunkSource().addRegionTicket(TICKET, center, 4, center);
        }

        private void openGate() {
            var from = PortalEndpoint.world(new Vector3d(home.getX() - 2, -59.5, home.getZ() + 5),
                    new Vector3d(1, 0, 0), new Vector3d(0, 0, -1), 5, 5);
            var to = PortalEndpoint.world(new Vector3d(home.getX() + 21, -49.5, home.getZ() + 6),
                    new Vector3d(-1, 0, 0), new Vector3d(0, 0, -1), 5, 5);
            pairId = AeroPortals.links().createPair(from, to, level.dimension(), level.dimension()).pairId();
        }

        private void set(BlockPos pos, BlockState state) {
            original.putIfAbsent(pos.immutable(), level.getBlockState(pos));
            level.setBlockAndUpdate(pos, state);
        }

        private void build() {
            for (var pos : BlockPos.betweenClosed(home.above(), motor.below())) set(pos, Blocks.AIR.defaultBlockState());
            for (var pos : BlockPos.betweenClosed(home.offset(16, -1, 1), home.offset(20, 10, 5))) {
                set(pos, Blocks.AIR.defaultBlockState());
            }
            var contact = AllBlocks.REDSTONE_CONTACT.getDefaultState();
            for (var floor : List.of(upper, lower)) {
                set(floor.north(), Blocks.AIR.defaultBlockState());
                set(floor, contact.setValue(RedstoneContactBlock.FACING, Direction.SOUTH));
            }
            set(motor, AllBlocks.ELEVATOR_PULLEY.getDefaultState()
                    .setValue(ElevatorPulleyBlock.HORIZONTAL_FACING, Direction.NORTH));
            set(motor.east(), AllBlocks.CREATIVE_MOTOR.getDefaultState().setValue(CreativeMotorBlock.FACING, Direction.WEST));
            ((CreativeMotorBlockEntity) level.getBlockEntity(motor.east())).generatedSpeed.setValue(256);
            pulley = (ElevatorPulleyBlockEntity) level.getBlockEntity(motor);
        }

        private void assemble() {
            for (var pos : BlockPos.betweenClosed(home.west(2), home.east(2).south(4))) {
                set(pos.below(2), Blocks.GRASS_BLOCK.defaultBlockState());
                set(pos.below(), Blocks.OAK_PLANKS.defaultBlockState());
                set(pos, Blocks.AIR.defaultBlockState());
            }
            set(home, AllBlocks.REDSTONE_CONTACT.getDefaultState().setValue(RedstoneContactBlock.FACING, Direction.NORTH));
            set(home.south(), AllBlocks.CONTRAPTION_CONTROLS.getDefaultState()
                    .setValue(ContraptionControlsBlock.FACING, Direction.SOUTH));
            var glue = new SuperGlueEntity(level, SuperGlueEntity.span(home.west(2).below(), home.east(2).south(4)));
            helper.assertTrue(level.addFreshEntity(glue), "super glue must spawn");
            helper.assertTrue(SuperGlueEntity.isGlued(level, home, Direction.DOWN, new java.util.HashSet<>()),
                    "the deck must be glued to the moving contact " + glue.getBoundingBox());
            pulley.clicked();
        }

        private void tick() {
            try {
                if (advance()) {
                    close();
                    helper.succeed();
                } else {
                    helper.runAfterDelay(1, this::tick);
                }
            } catch (RuntimeException | AssertionError error) {
                close();
                throw error;
            }
        }

        private boolean advance() {
            helper.assertTrue(helper.getTick() < 1150, "landing setup timed out at step " + step
                    + " ticking=" + level.isPositionEntityTicking(motor)
                    + " motor=" + (pulley == null ? "missing" : pulley.getSpeed()));
            if (step == 0) {
                if (!level.isPositionEntityTicking(motor) || !level.isPositionEntityTicking(lower)) return false;
                build();
            }
            if (step == 8) {
                if (pulley.getSpeed() == 0) return false;
                helper.assertTrue(Math.abs(pulley.getSpeed()) == 256, "expected a powered 256 RPM winding motor");
                assemble();
            }
            // Establish the link after assembly so the temporary glue entity is never a portal traveller.
            if (step == 14) openGate();
            if (step < 24) {
                step++;
                return false;
            }
            var car = pulley.movedContraption;
            helper.assertTrue(pulley.running && car != null && car.isAlive(),
                    "the glued platform must stay assembled " + pulley.getLastAssemblyException());
            var cab = (ElevatorContraption) car.getContraption();
            if (step == 24 && (!level.isPositionEntityTicking(lower) || cab.namesList.size() != 2)) {
                helper.assertTrue(helper.getTick() < 800, "expected two active floors, got " + cab.namesList
                        + " at " + car.position() + " exit ticking=" + level.isPositionEntityTicking(lower));
                return false;
            }
            for (var pos : BlockPos.betweenClosed(home.west(2).below(2), home.east(2).south(4).below(2))) {
                helper.assertTrue(level.getBlockState(pos).is(Blocks.GRASS_BLOCK), "lost grass under the portal at " + pos);
            }
            if (step == 24) {
                helper.assertTrue(cab.getBlocks().size() == 27 && pulley.offset == 28
                                && car.position().equals(Vec3.atLowerCornerOf(home)),
                        "expected 25 planks, controls and the anchor contact at -59, got " + car.position()
                                + " offset=" + pulley.offset + " home=" + home + " blocks="
                                + cab.getBlocks().size() + " " + cab.getBlocks().keySet());
                set(obstruction, Blocks.STONE.defaultBlockState());
                call(lower, -68, cab);
            }
            if (step <= 44) {
                helper.assertTrue(pulley.offset <= 28.001 && level.getBlockState(obstruction).is(Blocks.STONE),
                        "a solid exit block must stop the leading deck corner, offset=" + pulley.offset);
                if (step++ == 44) set(obstruction, Blocks.AIR.defaultBlockState());
                return false;
            }
            boolean returning = step == 46;
            var floor = returning ? upper : lower;
            int offset = returning ? 28 : 37;
            helper.assertTrue(helper.getTick() < 1000, "stuck going to " + floor + " at " + car.position()
                    + " offset=" + pulley.offset + " target=" + cab.getCurrentTargetY(level) + " speed=" + pulley.getSpeed());
            if (!cab.arrived || Math.abs(pulley.offset - offset) > .001
                    || car.distanceToSqr(Vec3.atLowerCornerOf(floor.south())) > 1e-6) {
                settled = 0;
                return false;
            }
            if (++settled < 8) return false;
            helper.assertTrue(level.getBlockState(floor).getValue(ElevatorContactBlock.POWERING),
                    "the actual landing must signal arrival at " + floor);
            if (returning) return true;
            call(upper, -59, cab);
            settled = 0;
            step++;
            return false;
        }

        private void call(BlockPos floor, int logicalY, ElevatorContraption cab) {
            set(floor.north(), Blocks.REDSTONE_BLOCK.defaultBlockState());
            helper.assertTrue(level.getBlockState(floor).getValue(ElevatorContactBlock.CALLING)
                            && Integer.valueOf(logicalY).equals(cab.getCurrentTargetY(level)),
                    "the redstone call at " + floor + " must select logical Y=" + logicalY);
            set(floor.north(), Blocks.AIR.defaultBlockState());
        }

        private void close() {
            operator.close();
            if (pulley != null) level.setBlockAndUpdate(motor, Blocks.AIR.defaultBlockState());
            if (pairId != null) AeroPortals.links().removePair(pairId);
            for (var anchor : List.of(home, lower.south())) {
                var bounds = SuperGlueEntity.span(anchor.west(2).below(), anchor.east(2).south(4).above(10));
                for (var glue : level.getEntitiesOfClass(SuperGlueEntity.class, bounds)) glue.discard();
            }
            original.forEach(level::setBlockAndUpdate);
            var center = new ChunkPos(home.east(9));
            level.getChunkSource().removeRegionTicket(TICKET, center, 4, center);
        }
    }

    @GameTest(template = "portal_platform", batch = "ap_lift_chained_landing", timeoutTicks = 1200)
    public static void elevatorServesNetherBeyondSameLevelPortal(GameTestHelper helper) {
        new ChainedLanding(helper).tick();
    }

    private static final class ChainedLanding {
        private final GrassLanding rig;
        private final ServerLevel nether;
        private final BlockPos bottom = new BlockPos(1032, 175, 1032);
        private final ChunkPos chunk = new ChunkPos(bottom);
        private UUID pairId, cabin;
        private long opened;
        private int leg = -1;
        private boolean replaced;
        private int settled;

        ChainedLanding(GameTestHelper helper) {
            rig = new GrassLanding(helper);
            nether = rig.level.getServer().getLevel(Level.NETHER);
            nether.getChunkSource().addRegionTicket(GrassLanding.TICKET, chunk, 3, chunk);
            for (int dx = -2; dx <= 2; dx++) {
                for (int dz = -2; dz <= 2; dz++) nether.getChunk(chunk.x + dx, chunk.z + dz);
            }
        }

        private void tick() {
            try {
                if (!advance()) {
                    rig.helper.runAfterDelay(1, this::tick);
                    return;
                }
                close();
                rig.helper.succeed();
            } catch (RuntimeException | AssertionError error) {
                close();
                throw error;
            }
        }

        private void openSecondGate() {
            nether.setBlockAndUpdate(bottom, AllBlocks.REDSTONE_CONTACT.getDefaultState()
                    .setValue(RedstoneContactBlock.FACING, Direction.SOUTH));
            rig.helper.assertTrue(AllBlocks.REDSTONE_CONTACT.has(nether.getBlockState(bottom)),
                    "the preplaced Nether contact must start as an ordinary contact");
            // The second entrance is directly beneath the first exit. Both transforms preserve yaw.
            var from = PortalEndpoint.world(new Vector3d(rig.lower.getX() - 2, -59.5, rig.lower.getZ() + 6),
                    new Vector3d(1, 0, 0), new Vector3d(0, 0, -1), 5, 5);
            var to = PortalEndpoint.world(new Vector3d(bottom.getX() + 3, 180.5, bottom.getZ() + 6),
                    new Vector3d(-1, 0, 0), new Vector3d(0, 0, -1), 5, 5);
            pairId = AeroPortals.links().createPair(from, to, rig.level.dimension(), nether.dimension()).pairId();
            opened = rig.helper.getTick();
        }

        private boolean advance() {
            var helper = rig.helper;
            // Reuse the powered grass fixture up to the point before its first redstone call.
            if (pairId == null) nether.resetEmptyTime();
            if (rig.step < 24) return rig.advance();
            var car = rig.pulley.movedContraption;
            helper.assertTrue(rig.pulley.running && car != null && car.isAlive(), "lost the original elevator");
            var cab = (ElevatorContraption) car.getContraption();
            helper.assertTrue(helper.getTick() < 1150, "chained elevator stalled on leg " + leg
                    + " at " + car.level().dimension() + " " + car.position() + " offset=" + rig.pulley.offset
                    + " floors=" + cab.namesList + " target=" + cab.getCurrentTargetY(rig.level));
            if (pairId == null) {
                if (cab.namesList.size() != 2 || !nether.isPositionEntityTicking(bottom)) return false;
                cabin = car.getUUID();
                openSecondGate();
                return false;
            }
            var current = car.level() == nether ? nether : rig.level;
            helper.assertTrue(cabin.equals(car.getUUID()) && current.getEntity(cabin) == car
                            && (car.level() == nether ? rig.level : nether).getEntity(cabin) == null,
                    "the same elevator must be tracked in exactly one dimension");
            if (leg < 0) {
                var state = nether.getBlockState(bottom);
                if (!AllBlocks.ELEVATOR_CONTACT.has(state) || cab.namesList.size() != 3) {
                    helper.assertTrue(helper.getTick() - opened < 120,
                            "the second gate must register the Nether floor: " + state + " floors=" + cab.namesList);
                    return false;
                }
                var controller = ElevatorColumn.get(rig.level, cab.getGlobalColumn());
                helper.assertTrue(state.getValue(RedstoneContactBlock.FACING) == Direction.SOUTH
                                && rig.level.getBlockState(rig.lower).getValue(RedstoneContactBlock.FACING) == Direction.SOUTH
                                && cab.namesList.stream().map(f -> f.getFirst()).toList().equals(List.of(-75, -68, -59))
                                && controller != null && controller.compileNamesList().equals(cab.namesList),
                        "both gates must preserve the contact column and its three logical heights " + cab.namesList);
                if (!replaced) {
                    nether.setBlockAndUpdate(bottom, Blocks.AIR.defaultBlockState());
                    placeContact(helper, nether, bottom, Direction.SOUTH);
                    helper.assertTrue(AllBlocks.ELEVATOR_CONTACT.has(nether.getBlockState(bottom)),
                            "ordinary placement after opening both gates must also create a floor");
                    replaced = true;
                    opened = helper.getTick();
                    return false;
                }
                if (helper.getTick() - opened < 12) return false;
                nether.setBlockAndUpdate(bottom.north(), Blocks.REDSTONE_BLOCK.defaultBlockState());
                helper.assertTrue(nether.getBlockState(bottom).getValue(ElevatorContactBlock.CALLING)
                                && Integer.valueOf(-75).equals(cab.getCurrentTargetY(rig.level)),
                        "the Nether call must include both portal height changes");
                nether.setBlockAndUpdate(bottom.north(), Blocks.AIR.defaultBlockState());
                leg++;
                return false;
            }
            var floor = leg == 0 ? bottom : leg == 1 ? rig.lower : rig.upper;
            var world = leg == 0 ? nether : rig.level;
            int offset = leg == 0 ? 44 : leg == 1 ? 37 : 28;
            if (car.level() != world || !cab.arrived || Math.abs(rig.pulley.offset - offset) > .001
                    || car.distanceToSqr(Vec3.atLowerCornerOf(floor.south())) > 1e-6) {
                settled = 0;
                return false;
            }
            if (++settled < 8) return false;
            helper.assertTrue(world.getBlockState(floor).getValue(ElevatorContactBlock.POWERING),
                    "missing arrival signal at " + floor);
            if (++leg == 3) return true;
            settled = 0;
            if (leg == 1) rig.call(rig.lower, -68, cab);
            else rig.call(rig.upper, -59, cab);
            return false;
        }

        private void close() {
            rig.close();
            if (pairId != null) {
                AeroPortals.links().removePair(pairId);
                nether.setBlockAndUpdate(bottom.north(), Blocks.AIR.defaultBlockState());
                nether.setBlockAndUpdate(bottom, Blocks.AIR.defaultBlockState());
            }
            nether.getChunkSource().removeRegionTicket(GrassLanding.TICKET, chunk, 3, chunk);
        }
    }

    private static void ride(GameTestHelper helper, ServerLevel target) {
        var source = helper.getLevel();
        var motor = helper.absolutePos(new BlockPos(2, 100, 2));
        var exit = source == target ? motor.offset(10, 30, 10) : new BlockPos(680, 180, 680);
        var rig = new LiftTestRig(source, motor, target, exit);
        new Ride(helper, rig).tick();
    }

    // Real level ticks drive a Create motor and its pulley. Only the network endpoints are simulated.
    private static final class Ride {
        private final GameTestHelper helper;
        private final LiftTestRig rig;
        private final Passenger standing;
        private final Passenger seated;
        private final Passenger bystander;
        private final Vec3 aside;
        private final List<BlockPos> stops;
        private int age;
        private int stop = -2;
        private int pending;
        private int settled;
        private int changes;
        private int crossings;
        private boolean remote;
        private int blockedTicks;
        private BlockPos obstruction;
        private Vec3 awaitingAck;
        private boolean delayedMove;
        private Vec3 seatFeet;
        private UUID cabId;
        private ControlledContraptionEntity last;

        Ride(GameTestHelper helper, LiftTestRig rig) {
            this.helper = helper;
            this.rig = rig;
            standing = new Passenger(rig.source);
            seated = new Passenger(rig.source);
            bystander = new Passenger(rig.source);
            aside = Vec3.atCenterOf(rig.home.above(10));
            bystander.player.setPos(aside);
            standing.player.setPos(Vec3.atCenterOf(rig.home.south(4)));
            seated.player.setPos(Vec3.atCenterOf(rig.home.south(5)));
            stops = List.of(rig.lower, rig.bottom, rig.upper, rig.lower, rig.upper);
        }

        void tick() {
            try {
                if (advance()) {
                    close();
                    helper.succeed();
                    return;
                }
                helper.runAfterDelay(1, this::tick);
            } catch (RuntimeException | AssertionError error) {
                close();
                throw error;
            }
        }

        private boolean advance() {
            var pulley = rig.pulley;
            helper.assertTrue(++age < 1900, "elevator timed out " + status());
            if (stop == -2) {
                if (age < 8) return false;
                helper.assertTrue(pulley.getSpeed() != 0, "creative motor must power the pulley");
                pulley.clicked();
                stop++;
                return false;
            }
            var car = rig.car();
            helper.assertTrue(pulley.running && car != null && car.isAlive(),
                    "Create must keep one assembled elevator " + status() + " " + pulley.getLastAssemblyException());
            var ec = (ElevatorContraption) car.getContraption();
            if (stop == -1) {
                if (age < 24) return false;
                last = car;
                cabId = car.getUUID();
                checkFloors(ec);
                helper.assertTrue(ec.getActorAt(LiftTestRig.CONTROLS) != null && ec.getSeats().contains(LiftTestRig.SEAT),
                        "fixture needs a usable control panel and seat");
                standing.player.setPos(car.toGlobalVector(LiftTestRig.FEET, 1));
                standing.player.setOnGround(true);
                seated.player.setPos(car.toGlobalVector(Vec3.atCenterOf(LiftTestRig.SEAT), 1));
                car.addSittingPassenger(seated.player, ec.getSeats().indexOf(LiftTestRig.SEAT));
                car.positionRider(seated.player);
                seatFeet = car.toLocalVector(seated.player.position(), 1);
                helper.assertTrue(CreateCompat.isLiftOrPassenger(standing.player) == (rig.path != null),
                        "only a portal lift should claim a standing passenger");
                if (rig.source != rig.target) {
                    var unused = rig.upper.below(10);
                    rig.source.setBlockAndUpdate(unused.south(), Blocks.REDSTONE_BLOCK.defaultBlockState());
                    helper.assertTrue(!rig.source.getBlockState(unused).getValue(ElevatorContactBlock.CALLING)
                                    && Integer.valueOf(rig.upper.getY()).equals(ec.getCurrentTargetY(rig.source)),
                            "a call below the entrance in the wrong level must be ignored");
                    rig.source.setBlockAndUpdate(unused.south(), Blocks.AIR.defaultBlockState());
                    // Outside every moving block but inside the rider's head on the first crossing.
                    obstruction = rig.exit.offset(rig.path.rotateLocal(BlockPos.containing(LiftTestRig.FEET))).above();
                    rig.target.setBlockAndUpdate(obstruction, Blocks.STONE.defaultBlockState());
                }
                // Call through a real redstone neighbour update, then use the in-cab packet for subsequent legs.
                rig.target.setBlockAndUpdate(rig.lower.south(), Blocks.REDSTONE_BLOCK.defaultBlockState());
                helper.assertTrue(rig.target.getBlockState(rig.lower).getValue(ElevatorContactBlock.CALLING),
                        "redstone must call the remote contact");
                stop++;
                return false;
            }
            if (age == 26) rig.target.setBlockAndUpdate(rig.lower.south(), Blocks.AIR.defaultBlockState());
            var level = (ServerLevel) car.level();
            if (rig.path != null) {
                float renderOffset = pulley.getInterpolatedOffset(1);
                helper.assertTrue(pulley.getInterpolatedOffset(1) == renderOffset,
                        "sampling the belt twice must not change acceleration " + status());
            }
            if (obstruction != null && pulley.offset >= rig.path.ropeCut() - .625) {
                helper.assertTrue(level == rig.source && !rig.path.remote(pulley.offset)
                                && standing.player.level() == level && seated.player.getVehicle() == car,
                        "blocked headroom must hold the cabin and both passengers in the source " + status());
                if (++blockedTicks == 10) {
                    rig.target.setBlockAndUpdate(obstruction, Blocks.AIR.defaultBlockState());
                    obstruction = null;
                }
            }
            if (last != car) {
                helper.assertTrue(level.isPositionEntityTicking(car.blockPosition()),
                        "the lift must warm its own destination before crossing " + status());
                helper.assertTrue(rig.source != rig.target && !last.isAlive()
                                && ((ServerLevel) last.level()).getEntity(cabId) == null,
                        "the old physical cabin must leave the previous level " + status());
                changes++;
                last = car;
            }
            if (rig.path != null && rig.path.remote(pulley.offset) != remote) {
                crossings++;
                remote = !remote;
                pending = 17;
                awaitingAck = car.position();
            }
            helper.assertTrue(cabId.equals(car.getUUID()) && level.getEntity(cabId) == car
                            && level.getEntity(car.getId()) == car && CreateCompat.isLiftOrPassenger(car) == (rig.path != null),
                    "the unique cabin must be tracked in its actual level " + status());
            helper.assertTrue(bystander.player.level() == rig.source && bystander.player.position().equals(aside),
                    "a player ten blocks above the same shaft must not be taken");
            var player = standing.player;
            // Vanilla Create moves an unmounted player on the client. The server test has no such client.
            helper.assertTrue(rig.path == null || player.level() == level && player.getVehicle() == null
                            && car.toLocalVector(player.position(), 1).distanceTo(LiftTestRig.FEET) < .025
                            && player.fallDistance == 0, "standing player lost the deck " + status());
            helper.assertTrue(seated.player.level() == level && seated.player.getVehicle() == car
                            && LiftTestRig.SEAT.equals(ec.getSeatOf(seated.player.getUUID()))
                            && car.toLocalVector(seated.player.position(), 1).distanceTo(seatFeet)
                                    < (rig.path == null ? .125 : .025),
                    "seat and rider must transfer together " + status());
            if (pending > 0) {
                helper.assertTrue(car.position().equals(awaitingAck),
                        "the car must wait for both players to see the cabin " + status());
                if (--pending == 11) {
                    standing.acknowledge();
                    seated.acknowledge();
                } else if (pending == 6) {
                    // A stale fall packet during level loading and replies from the wrong sender.
                    standing.player.setPos(standing.player.position().subtract(0, .45, 0));
                    helper.assertTrue(CreateCompat.isLiftOrPassenger(standing.player),
                            "a stale packet during the handoff must not trigger ordinary portal re-entry");
                    standing.ready(helper, car, false).handle(seated.player);
                    seated.ready(helper, car, true).handle(standing.player);
                } else if (pending == 4) {
                    standing.ready(helper, car, false).handle(standing.player);
                } else if (pending == 0) {
                    seated.ready(helper, car, true).handle(seated.player);
                }
            } else if (rig.source == rig.target) {
                standing.acknowledge();
                seated.acknowledge();
            }
            if (!delayedMove && rig.path != null && stop == 0 && pulley.offset > 2.9f) {
                // A delayed position from departure arrives after the car has travelled almost a block.
                standing.player.setPos(Vec3.atLowerCornerOf(rig.home).add(LiftTestRig.FEET));
                delayedMove = true;
            }
            BlockPos floor = stops.get(stop);
            int logical = rig.logical(floor);
            helper.assertTrue(Integer.valueOf(logical).equals(ec.getCurrentTargetY(rig.source))
                            && Integer.valueOf(logical).equals(ec.getCurrentTargetY(level)),
                    "both sides must resolve the selected floor " + status());
            if (level != (floor.equals(rig.upper) ? rig.source : rig.target)
                    || car.distanceToSqr(Vec3.atLowerCornerOf(rig.landing(floor))) > 1e-6
                    || !ec.arrived || Math.abs(pulley.offset - (ec.maxContactY - logical)) > .001) {
                settled = 0;
                return false;
            }
            if (++settled < 12) return false;
            checkFloors(ec);
            helper.assertTrue(car.toLocalVector(seated.player.position(), 1).distanceTo(seatFeet) < .025,
                    "seat must settle on the exact landing " + status());
            helper.assertTrue((rig.path == null || player.onGround()) && !player.isChangingDimension() && !seated.player.isChangingDimension(),
                    "arrival must leave both passengers ready for another trip " + status());
            helper.assertTrue(level.getBlockState(floor).getValue(ElevatorContactBlock.POWERING),
                    "the actual floor must have an arrival signal " + status());
            var name = ((ElevatorContactBlockEntity) level.getBlockEntity(floor)).shortName;
            for (var p : List.of(rig.upper, rig.lower, rig.bottom)) {
                var world = p.equals(rig.upper) ? rig.source : rig.target;
                var contact = (ElevatorContactBlockEntity) world.getBlockEntity(p);
                helper.assertTrue(contact != null && name.equals(contact.lastReportedCurrentFloor)
                                && (p.equals(floor) || !world.getBlockState(p).getValue(ElevatorContactBlock.POWERING)),
                        "floor indicators must agree on both sides at " + p + " " + status());
            }
            select(car, logical + 1);
            helper.assertTrue(Integer.valueOf(logical).equals(ec.getCurrentTargetY(level)),
                    "an unlisted selection must not replace the current target");
            if (++stop == stops.size()) {
                helper.assertTrue(rig.source == rig.target || delayedMove && blockedTicks == 10, "headroom interlock was not exercised");
                helper.assertTrue(rig.path == null || delayedMove && crossings == 4, "expected four handoffs " + crossings);
                helper.assertTrue(changes == (rig.source == rig.target ? 0 : 4), "unexpected cabin replacements " + changes);
                return true;
            }
            settled = 0;
            select(car, rig.logical(stops.get(stop)));
            return false;
        }

        private void checkFloors(ElevatorContraption ec) {
            var column = ElevatorColumn.get(rig.source, ec.getGlobalColumn());
            var names = column.compileNamesList();
            helper.assertTrue(names.stream().map(f -> f.getFirst()).toList().equals(
                            List.of(rig.logical(rig.bottom), rig.logical(rig.lower), rig.logical(rig.upper)))
                            && names.stream().map(f -> f.getSecond().getFirst()).toList().equals(List.of("B", "1", "2"))
                            && ec.namesList.equals(names),
                    "cab and controller must expose all three logical floors " + names + " / " + ec.namesList);
        }

        private void select(ControlledContraptionEntity car, int target) {
            var buf = Unpooled.buffer();
            try {
                var codec = ElevatorTargetFloorPacket.STREAM_CODEC;
                codec.encode(buf, new ElevatorTargetFloorPacket(car, target));
                codec.decode(buf).handle(rig.path == null ? seated.player : standing.player);
            } finally {
                buf.release();
            }
        }

        private String status() {
            var car = rig.car();
            return "tick=" + age + " leg=" + stop + " speed=" + rig.pulley.getSpeed()
                    + " offset=" + rig.pulley.offset + " car=" + (car == null ? "missing" : car.position()
                    + " " + car.level().dimension().location() + " feet=" + car.toLocalVector(standing.player.position(), 1));
        }

        private void close() {
            standing.close();
            seated.close();
            bystander.close();
            if (obstruction != null) rig.target.setBlockAndUpdate(obstruction, Blocks.AIR.defaultBlockState());
            rig.close();
        }
    }

    // A vanilla GameTest mock does not negotiate the optional Create/NeoForge payloads.
    private static final class Passenger implements AutoCloseable {
        final ServerPlayer player;
        final EmbeddedChannel channel;
        LiftArrival arrival;

        Passenger(ServerLevel level) {
            var profile = new GameProfile(java.util.UUID.randomUUID(), "LiftRider");
            player = new ServerPlayer(level.getServer(), level, profile, ClientInformation.createDefault());
            var connection = new Connection(PacketFlow.SERVERBOUND) {
                @Override
                public void send(Packet<?> packet, PacketSendListener listener, boolean flush) {
                    if (packet instanceof ClientboundCustomPayloadPacket wrapper
                            && wrapper.payload() instanceof LiftArrival request) arrival = request;
                }
            };
            channel = new EmbeddedChannel(connection);
            NetworkRegistry.configureMockConnection(connection);
            new ServerGamePacketListenerImpl(level.getServer(), connection, player,
                    CommonListenerCookie.createInitial(profile, false));
            level.addNewPlayer(player);
        }

        LiftArrival.Ready ready(GameTestHelper helper, ControlledContraptionEntity car, boolean seated) {
            helper.assertTrue(arrival != null && arrival.entityId() == car.getId()
                            && arrival.cabin().equals(car.getUUID()) && arrival.anchor().equals(car.position())
                            && (arrival.seat() >= 0) == seated,
                    "expected a handoff for this passenger and the current cabin " + arrival);
            var buf = new FriendlyByteBuf(Unpooled.buffer());
            try {
                LiftArrival.CODEC.encode(buf, arrival);
                helper.assertTrue(arrival.equals(LiftArrival.CODEC.decode(buf)), "arrival payload changed in transit");
                var reply = new LiftArrival.Ready(arrival.transfer(), arrival.entityId());
                LiftArrival.Ready.CODEC.encode(buf, reply);
                return LiftArrival.Ready.CODEC.decode(buf);
            } finally {
                buf.release();
            }
        }

        void acknowledge() {
            var listener = (ServerGamePacketListenerAccessor) player.connection;
            if (listener.aeroportal$getAwaitingPositionFromClient() != null) {
                player.connection.handleAcceptTeleportPacket(new ServerboundAcceptTeleportationPacket(
                        listener.aeroportal$getAwaitingTeleport()));
            }
        }

        @Override
        public void close() {
            player.stopRiding();
            player.discard();
            player.getTextFilter().leave();
            channel.finishAndReleaseAll();
        }
    }

    private static void drive(PulleyBlockEntity pulley, int speed) {
        pulley.setSpeed(speed);
        pulley.tick();
    }

    private static void start(GameTestHelper helper, PulleyBlockEntity pulley) {
        pulley.tick(); // Finish the native first-tick kinetic validation before supplying test speed.
        pulley.setSpeed(128);
        pulley.assembleNextTick = true;
        pulley.tick();
        helper.assertTrue(pulley.running && pulley.movedContraption instanceof ControlledContraptionEntity,
                "Create must assemble the pulley fixture: " + pulley.getLastAssemblyException());
    }
}
