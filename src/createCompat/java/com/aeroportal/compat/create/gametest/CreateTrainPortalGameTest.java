package com.aeroportal.compat.create.gametest;

import com.aeroportal.AeroPortals;
import com.aeroportal.compat.create.CreateCompat;
import com.aeroportal.compat.create.bridge.CarriageSlots;
import com.aeroportal.compat.create.bridge.CreateRailPortals;
import com.aeroportal.compat.create.bridge.TrainHandoff;
import com.aeroportal.mixin.ServerGamePacketListenerAccessor;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalLinkManager;
import com.aeroportal.registry.ModBlocks;
import com.mojang.authlib.GameProfile;
import com.simibubi.create.AllBlocks;
import com.simibubi.create.AllEntityTypes;
import com.simibubi.create.Create;
import com.simibubi.create.api.contraption.train.PortalTrackProvider;
import com.simibubi.create.content.contraptions.actors.trainControls.ControlsServerHandler;
import com.simibubi.create.content.trains.entity.Carriage;
import com.simibubi.create.content.trains.entity.CarriageBogey;
import com.simibubi.create.content.trains.entity.CarriageContraption;
import com.simibubi.create.content.trains.entity.CarriageContraptionEntity;
import com.simibubi.create.content.trains.entity.CarriageEntityHandler;
import com.simibubi.create.content.trains.entity.Train;
import com.simibubi.create.content.trains.entity.TravellingPoint;
import com.simibubi.create.content.trains.graph.DimensionPalette;
import com.simibubi.create.content.trains.graph.TrackEdge;
import com.simibubi.create.content.trains.graph.TrackGraph;
import com.simibubi.create.content.trains.graph.TrackNodeLocation.DiscoveredLocation;
import com.simibubi.create.content.trains.graph.TrackNodeLocation;
import com.simibubi.create.content.trains.track.BezierConnection;
import com.simibubi.create.content.trains.track.TrackMaterial;
import net.createmod.catnip.data.Couple;
import com.simibubi.create.content.trains.track.TrackBlock;
import com.simibubi.create.content.trains.track.TrackBlockEntity;
import com.simibubi.create.content.trains.track.TrackShape;
import io.netty.channel.embedded.EmbeddedChannel;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import net.createmod.catnip.math.BlockFace;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.Connection;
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
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate.StructureBlockInfo;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.network.registration.NetworkRegistry;
import org.joml.Vector3d;

@GameTestHolder("aeroportal")
public class CreateTrainPortalGameTest {
    private static final Direction ENTRY_OUT = Direction.SOUTH;
    private static final int APPROACH_LENGTH = 14;
    private static final TicketType<BlockPos> CARRIAGE_TICKING =
            TicketType.create("aeroportal_train_gametest", Comparator.comparingLong(BlockPos::asLong));

    private record Rails(ServerLevel source, BlockPos entry, ServerLevel target, BlockPos exit, Direction exitOut) {
    }

    private record GraphHop(TrackGraph graph, TrackEdge portal) {
    }

    @GameTest(template = "portal_platform", batch = "create_train_portal_straight", timeoutTicks = 180)
    public static void linksTwoExistingStraightTracksAndRestoresThemOnRemoval(GameTestHelper helper) {
        withRails(helper, Direction.SOUTH, 72, false, rails -> {
            GraphHop forward = requirePortalEdge(helper, rails.source(), rails.entry(), rails.target(), rails.exit());
            GraphHop reverse = requirePortalEdge(helper, rails.target(), rails.exit(), rails.source(), rails.entry());
            helper.assertTrue(forward.graph() == reverse.graph(), "both directions must use the same Create railway graph");
            assertTravels(helper, forward);
            assertTravels(helper, reverse);
        });
    }

    @GameTest(template = "portal_platform", batch = "create_train_portal_redundant_rail", timeoutTicks = 180)
    public static void anOrdinaryRailInsideEachMouthCannotDivertTheTrain(GameTestHelper helper) {
        withRails(helper, Direction.EAST, 200, false, true, rails -> {
            GraphHop forward = requirePortalEdge(helper, rails.source(), rails.entry(), rails.target(), rails.exit());
            GraphHop reverse = requirePortalEdge(helper, rails.target(), rails.exit(), rails.source(), rails.entry());
            helper.assertTrue(forward.graph().getConnectionsFrom(forward.portal().node1).size() == 2
                            && reverse.graph().getConnectionsFrom(reverse.portal().node1).size() == 2,
                    "each active mouth needs just the approach and portal edges, with no straight dead end");
            assertTravels(helper, forward);
            assertTravels(helper, reverse);
            helper.assertTrue(shape(rails.source(), rails.entry().relative(ENTRY_OUT.getOpposite())) == TrackShape.ZO
                            && shape(rails.target(), rails.exit().relative(rails.exitOut().getOpposite())) == TrackShape.XO,
                    "the extra rail blocks must stay in the world");
        });
    }

    @GameTest(template = "portal_platform", batch = "create_mixed_reentry", timeoutTicks = 400)
    public static void mixedRouteReentryIgnoresAnUntrackedCarriage(GameTestHelper helper) {
        withRails(helper, Direction.EAST, 2460, false, rails -> {
            var source = rails.source();
            var hop = requirePortalEdge(helper, source, rails.entry(), rails.target(), rails.exit());
            var car = approachingCarriage(hop, 4);
            var oldWorld = car.getDimensional(source);
            var old = CarriageContraptionEntity.create(source, carriageBody(4));
            var returned = CarriageContraptionEntity.create(source, carriageBody(4));
            oldWorld.entity = new java.lang.ref.WeakReference<>(old);
            oldWorld.pointsInitialised = true;
            oldWorld.positionAnchor = Vec3.atCenterOf(rails.entry()).add(80, 0, 0);
            returned.setPos(Vec3.atCenterOf(rails.entry()));
            try {
                helper.assertTrue(old.isAlive() && source.getEntity(old.getId()) == null,
                        "the old Java object can outlive the previous level's tracking entry");
                var current = CarriageSlots.clientSlot(car, returned);
                helper.assertTrue(current == oldWorld && !current.pointsInitialised,
                        "returning to the overworld must accept fresh wheel data in the primary slot");
                current.entity = new java.lang.ref.WeakReference<>(returned);
                var data = new com.simibubi.create.content.trains.entity.CarriageSyncData();
                data.update(returned, car);
                data.apply(returned, car);
                car.updateContraptionAnchors();
                current.alignEntity(returned);
                helper.assertTrue(current.pointsInitialised && returned.distanceToSqr(Vec3.atCenterOf(rails.entry())) < 16,
                        "first wheel update must move the returned body to the current track");
                var nether = car.getDimensional(rails.target());
                var other = CarriageContraptionEntity.create(rails.target(), carriageBody(4));
                try {
                    nether.entity = new java.lang.ref.WeakReference<>(other);
                    nether.pointsInitialised = true;
                    CarriageSlots.unloadClientLevel(car, rails.target());
                    helper.assertTrue(nether.entity.get() == null && !nether.pointsInitialised
                                    && current.entity.get() == returned && current.pointsInitialised,
                            "a late Nether unload must not unbind the new overworld entity");
                    CarriageSlots.unloadClientLevel(car, source);
                    helper.assertTrue(current.entity.get() == null && !current.pointsInitialised
                                    && current.positionAnchor == null && current.cutoff == 0,
                            "old level unload must release its anchor, cutoff and interpolation state");
                } finally {
                    other.discard();
                }
            } finally {
                returned.discard();
                old.discard();
            }
        });
    }

    @GameTest(template = "portal_platform", batch = "create_mixed_retired", timeoutTicks = 400)
    public static void retiredHalfCannotClaimTheNextEntity(GameTestHelper helper) {
        withRails(helper, Direction.NORTH, 2510, false, rails -> {
            var level = rails.source();
            var hop = requirePortalEdge(helper, level, rails.entry(), rails.target(), rails.exit());
            var car = approachingCarriage(hop, 4);
            var front = car.getDimensional(level);
            var rear = car.getDimensional(CarriageSlots.REAR);
            var entity = CarriageContraptionEntity.create(level, carriageBody(4));
            entity.setPos(Vec3.atCenterOf(rails.entry()));
            front.positionAnchor = entity.position().add(32, 0, 0);
            rear.positionAnchor = entity.position();
            rear.cutoff = -1;
            try {
                helper.assertTrue(CarriageSlots.clientSlot(car, entity) == front,
                        "a clipped, retired half must not absorb a newly tracked train outside the split");
            } finally {
                entity.discard();
            }
        });
    }

    @GameTest(template = "portal_platform", batch = "create_train_two_sided", timeoutTicks = 400)
    public static void addingSecondMouthSkipsIsolatedInteriorRail(GameTestHelper helper) {
        doubleSidedMouth(helper, false);
    }

    @GameTest(template = "portal_platform", batch = "create_train_interrupted", timeoutTicks = 400)
    public static void interruptedSecondMouthRecoversOnLoad(GameTestHelper helper) {
        doubleSidedMouth(helper, true);
    }

    private static void doubleSidedMouth(GameTestHelper helper, boolean interrupted) {
        var level = helper.getLevel();
        var a = new BlockPos(2054, 100, interrupted ? 284 : 84);
        var b = a.offset(14, -1, 57);
        for (var cell : List.of(a, b)) {
            ticketApproach(level, cell, Direction.SOUTH, true);
            placeRail(level, cell, Direction.SOUTH);
            placeApproach(level, cell.south(2), Direction.SOUTH);
        }
        placeApproach(level, b.north(), Direction.NORTH);
        helper.runAfterDelay(8, () -> {
            var links = AeroPortals.links();
            var pair = links.createPair(door(a.north(), Direction.NORTH), door(b.north(), Direction.NORTH),
                    level.dimension(), level.dimension());
            helper.startSequence().thenWaitUntil(() -> {
                assertBound(helper, level, a.north(), level, b.north());
                assertBound(helper, level, b.north(), level, a.north());
            }).thenExecute(() -> {
                BlockPos rail = a.south();
                if (interrupted) {
                    // Saved after the shape change but before TrackBlockEntity.bind().
                    level.setBlockAndUpdate(rail, AllBlocks.TRACK.getDefaultState()
                            .setValue(TrackBlock.SHAPE, TrackShape.TN).setValue(TrackBlock.HAS_BE, true));
                    var bridge = CreateRailPortals.INSTANCE;
                    bridge.stop(level.getServer());
                    bridge.start(level.getServer());
                    bridge.tick(level.getServer());
                } else {
                    placeRail(level, rail, Direction.NORTH);
                    level.getBlockState(rail).tick(level, rail, level.random);
                }
            }).thenIdle(12).thenExecute(() -> {
                try {
                    for (var cell : List.of(a, b)) {
                        helper.assertTrue(shape(level, cell) == TrackShape.ZO, "keep the aperture rail in place");
                        var peer = cell.equals(a) ? b : a;
                        assertBound(helper, level, cell.north(), level, peer.north());
                        assertBound(helper, level, cell.south(), level, peer.south());
                        var graph = com.simibubi.create.content.trains.track.TrackPropagator.onRailAdded(
                                level, cell, level.getBlockState(cell));
                        helper.assertTrue(graph == null, "fully isolated rail must not start a graph rebuild");
                    }
                    for (var out : List.of(Direction.NORTH, Direction.SOUTH)) {
                        var src = a.relative(out);
                        var dst = b.relative(out);
                        Vec3 step = Vec3.atLowerCornerOf(out.getNormal()).scale(.5);
                        var first = new TrackNodeLocation(Vec3.atBottomCenterOf(src).subtract(step)).in(level);
                        var last = new TrackNodeLocation(Vec3.atBottomCenterOf(dst).subtract(step)).in(level);
                        var graph = Create.RAILWAYS.getGraph(level, first);
                        helper.assertTrue(graph != null && graph.locateNode(last) != null,
                                "each side must have a separate route to the linked door " + out);
                        var here = graph.locateNode(first);
                        var there = graph.locateNode(last);
                        var edge = graph.getConnectionsFrom(here).get(there);
                        helper.assertTrue(edge != null && edge.isInterDimensional() && edge.getLength() == 0
                                        && graph.getConnectionsFrom(there).get(here).isInterDimensional(),
                                "both directions of the portal edge must survive " + out);
                        if (out == Direction.SOUTH) {
                            assertTravels(helper, new GraphHop(graph, edge));
                        }
                    }
                    helper.succeed();
                } finally {
                    links.removePair(pair.pairId());
                    for (var cell : List.of(a, b)) {
                        clearApproach(level, cell.south(2), Direction.SOUTH);
                        clearApproach(level, cell.north(), Direction.NORTH);
                        level.setBlockAndUpdate(cell.south(), Blocks.AIR.defaultBlockState());
                        ticketApproach(level, cell, Direction.SOUTH, false);
                    }
                }
            });
        });
    }

    @GameTest(template = "portal_platform", batch = "create_train_portal_legacy_spur", timeoutTicks = 180)
    public static void removesAnOldDeadEndAfterTheTrainBacksOut(GameTestHelper helper) {
        withRails(helper, Direction.EAST, 232, false, true, rails -> {
            GraphHop hop = requirePortalEdge(helper, rails.source(), rails.entry(), rails.target(), rails.exit());
            TrackGraph graph = hop.graph();
            TrackEdge approach = incoming(hop);
            var mouth = hop.portal().node1;
            Vec3 inward = Vec3.atLowerCornerOf(ENTRY_OUT.getOpposite().getNormal());
            var existing = new DiscoveredLocation(rails.source(), mouth.getLocation().getLocation())
                    .withNormal(mouth.getNormal());
            var deadEnd = new DiscoveredLocation(rails.source(), existing.getLocation().add(inward))
                    .withNormal(mouth.getNormal());
            graph.createNodeIfAbsent(deadEnd);
            graph.connectNodes(rails.source(), existing, deadEnd, null);
            TrackEdge oldSpur = graph.getConnectionsFrom(mouth).get(graph.locateNode(deadEnd));
            helper.assertTrue(oldSpur != null && oldSpur.getLength() == 1, "fixture must restore the old spur");

            TravellingPoint leading = point(oldSpur, 0.5);
            TravellingPoint trailing = point(approach, approach.getLength() - 1.5);
            var bogey = AllBlocks.SMALL_BOGEY.get();
            Carriage carriage = new Carriage(new CarriageBogey(bogey, false, new CompoundTag(), leading, trailing),
                    null, 0);
            Train train = new Train(UUID.randomUUID(), UUID.randomUUID(), graph, List.of(carriage), List.of(), true, 0);
            carriage.setTrain(train);
            Create.RAILWAYS.trains.put(train.id, train);
            var server = rails.source().getServer();
            CreateRailPortals bridge = CreateRailPortals.INSTANCE;
            try {
                bridge.stop(server);
                bridge.start(server);
                bridge.tick(server);
                helper.assertTrue(train.graph == graph && graph.locateNode(deadEnd) != null,
                        "loading an occupied legacy spur must leave the train and its route intact");

                leading.travel(graph, -1, leading.follow(trailing));
                helper.assertTrue(leading.edge == approach, "the fixture train must back fully off the spur");
                bridge.tick(server);
                helper.assertTrue(train.graph == graph && leading.edge == approach && !train.derailed,
                        "clearing a legacy spur must preserve trains on the shared approach");
                helper.assertTrue(graph.locateNode(deadEnd) == null, "the empty legacy spur must be removed");
                assertTravels(helper, hop);
            } finally {
                Create.RAILWAYS.trains.remove(train.id);
            }
        });
    }

    @GameTest(template = "portal_platform", batch = "create_train_portal_cold", timeoutTicks = 2400)
    public static void trainWaitsForAnInactiveNetherExit(GameTestHelper helper) {
        ServerLevel source = helper.getLevel();
        ServerLevel target = source.getServer().getLevel(Level.NETHER);
        BlockPos a = helper.absolutePos(new BlockPos(2, 2, 2));
        // Keep the exit at a chunk boundary and isolate it from other runs in the saved GameTest world.
        BlockPos b = unusedExit(target);
        placeApproach(source, a, ENTRY_OUT);
        generateTrackNeighborhood(target, b);
        placeApproach(target, b, Direction.EAST);
        ticketApproach(source, a, ENTRY_OUT, true);
        // Build a working route first, then let the exit unload as it would in a saved world.
        ticketApproach(target, b, Direction.EAST, true);
        target.resetEmptyTime();
        helper.runAfterDelay(8, () -> {
            PortalLinkManager manager = AeroPortals.links();
            var pair = manager.createPair(door(a, ENTRY_OUT), door(b, Direction.EAST),
                    source.dimension(), target.dimension());
            helper.startSequence().thenWaitUntil(() -> {
                helper.assertTrue(portalEdge(source, a, target, b) != null, "initial pair must bind before unloading");
                helper.assertTrue(CarriageEntityHandler.isActiveChunk(source, a)
                                && CarriageEntityHandler.isActiveChunk(target, b), "both rail mouths must start active: " + tickingState(source, a) + " / " + tickingState(target, b));
            }).thenExecute(() -> ticketApproach(target, b, Direction.EAST, false))
                    .thenWaitUntil(() -> helper.assertTrue(!target.hasChunkAt(b), "exit must really unload before approach"))
                    .thenExecute(() -> {
                GraphHop hop = requirePortalEdge(helper, source, a, target, b);
                Carriage carriage = approachingCarriage(hop, 3);
                carriage.setContraption(source, carriageBody(3));
                Create.RAILWAYS.trains.put(carriage.train.id, carriage.train);
                carriage.manageEntities(source);
                helper.assertTrue(!CarriageEntityHandler.isActiveChunk(target, b),
                        "cold exit fixture must start without a ticking Nether chunk");
                Train train = carriage.train;
                train.speed = 0.8;
                train.tick(source);
                helper.assertTrue(carriage.getLeadingPoint().node1.getLocation().dimension.equals(source.dimension()),
                        "the leading wheel entered the Nether before the exit could spawn a carriage");
                helper.startSequence().thenWaitUntil(() -> {
                    train.speed = 0.8;
                    train.tick(source);
                    var exit = carriage.getDimensionalIfPresent(target.dimension());
                    helper.assertTrue(exit != null && exit.entity.get() != null && exit.entity.get().isAlive(),
                            "waiting train must resume with a live exit carriage on the cold track: "
                                    + tickingState(target, b) + " / " + tickingState(target, b.east(16))
                                    + " wheel=" + carriage.getLeadingPoint().node1.getLocation());
                }).thenExecute(() -> {
                    try {
                        helper.assertTrue(CarriageEntityHandler.isActiveChunk(target, b)
                                        && CarriageEntityHandler.isActiveChunk(target, b.east(16)),
                                "the exit and the next track chunk must support Create entities");
                        helper.assertTrue(!target.getForcedChunks().contains(ChunkPos.asLong(b)),
                                "no permanent forced chunk may be left behind");
                        helper.succeed();
                    } finally {
                        Create.RAILWAYS.trains.remove(train.id);
                        carriage.forEachPresentEntity(CarriageContraptionEntity::discard);
                        manager.removePair(pair.pairId());
                        clearApproach(source, a, ENTRY_OUT);
                        clearApproach(target, b, Direction.EAST);
                        ticketApproach(source, a, ENTRY_OUT, false);
                    }
                });
            });
        });
    }

    private static void generateTrackNeighborhood(ServerLevel target, BlockPos mouth) {
        // GameTest can advance thousands of ticks while a fresh Nether is still generating.
        // Generate the neighborhood before starting each fixture's ticket / unload assertions.
        ChunkPos center = new ChunkPos(mouth);
        for (int dz = -2; dz <= 2; dz++) {
            for (int dx = -3; dx <= 3; dx++) {
                target.getChunk(center.x + dx, center.z + dz);
            }
        }
    }

    private static BlockPos unusedExit(ServerLevel target) {
        for (int z = 441; z < 600; z++) {
            BlockPos candidate = new BlockPos(383, 140, z);
            PortalEndpoint endpoint = door(candidate, Direction.EAST);
            if (AeroPortals.links().all().stream().noneMatch(link -> link.dimA().equals(target.dimension())
                    && link.a().equals(endpoint))) {
                return candidate;
            }
        }
        throw new IllegalStateException("No unused cold-test exit");
    }

    @GameTest(template = "portal_platform", batch = "create_train_portal_seat", timeoutTicks = 2400)
    public static void seatedDriverRejoinsTheSameSeatAfterDimensionChange(GameTestHelper helper) {
        withRails(helper, Direction.EAST, 88, true, rails -> assertSeatedCrossing(helper, rails));
    }

    private static void assertSeatedCrossing(GameTestHelper helper, Rails rails) {
        assertSeatedCrossing(helper, rails, false);
    }

    private static void assertSeatedCrossing(GameTestHelper helper, Rails rails, boolean shortApproach) {
        GraphHop hop = requirePortalEdge(helper, rails.source(), rails.entry(), rails.target(), rails.exit());
        ServerLevel source = rails.source();
        Carriage carriage = approachingCarriage(hop, shortApproach ? 4 : 3, shortApproach);
        var profile = new GameProfile(UUID.randomUUID(), "SeatDriver");
        var player = new ServerPlayer(source.getServer(), source, profile, ClientInformation.createDefault());
        List<Packet<?>> received = new java.util.ArrayList<>();
        Connection connection = new Connection(PacketFlow.SERVERBOUND) {
            @Override
            public void send(Packet<?> packet, PacketSendListener listener, boolean flush) {
                received.add(packet);
            }
        };
        EmbeddedChannel channel = new EmbeddedChannel(connection);
        try {
            NetworkRegistry.configureMockConnection(connection);
            new ServerGamePacketListenerImpl(source.getServer(), connection, player,
                    CommonListenerCookie.createInitial(profile, false));
            var body = shortApproach ? southCarriage() : carriageBody(3);
            BlockPos controls = shortApproach ? new BlockPos(0, 1, 2) : new BlockPos(-5, 1, -1);
            for (BlockPos cab : List.of(controls, new BlockPos(-1, 1, -1))) {
                body.getBlocks().put(cab, new StructureBlockInfo(cab, AllBlocks.TRAIN_CONTROLS.getDefaultState(), null));
            }
            BlockPos seat = shortApproach ? new BlockPos(1, 1, 2) : new BlockPos(-3, 1, 0);
            body.getSeats().add(seat);
            body.getBlocks().put(seat, new StructureBlockInfo(seat,
                    AllBlocks.SEATS.get(net.minecraft.world.item.DyeColor.WHITE).getDefaultState(), null));
            carriage.setContraption(source, body);
            carriage.train.speed = shortApproach ? 1.5 : 0.5;
            carriage.travel(source, hop.graph(), 1, null, null, 0);
            var from = sideNear(carriage, rails.entry()).entity.get();
            helper.assertTrue(from != null, "seat needs the local half of the split carriage");
            player.setPos(from.toGlobalVector(Vec3.atCenterOf(seat), 1));
            source.addNewPlayer(player);
            from.addSittingPassenger(player, 0);
            helper.assertTrue(from.startControlling(controls, player), "the driver must start at the rear cab");
            from.setControllingPlayer(player.getUUID());
            ControlsServerHandler.receivePressed(source, from, controls, player.getUUID(), List.of(0), true);
            helper.assertTrue(player.getVehicle() == from, "player must start on the white seat");
            for (int i = 0; i < (shortApproach ? 4 : 12); i++) {
                carriage.travel(source, hop.graph(), shortApproach ? 1.5 : 0.5, null, null, 0);
                if (player.level() != source) {
                    // Create drops the source controls context when the player leaves the level.
                    ControlsServerHandler.tick(source);
                }
                CreateCompat.tick(source.getServer());
                for (var dimension : carriage.getPresentDimensions()) {
                    var side = carriage.getDimensionalIfPresent(dimension);
                    helper.assertTrue(Double.isFinite(side.positionAnchor.lengthSqr())
                                    && Double.isFinite(side.leadingAnchor().distanceToSqr(side.trailingAnchor())),
                            "a wheel exactly on the portal pivot must preserve finite carriage anchors");
                }
            }
            var to = sideNear(carriage, rails.exit()).entity.get();
            helper.assertTrue(to != null, "driver needs the exit half " + carriage.getPresentDimensions()
                    + " anchor=" + sideNear(carriage, rails.exit()).positionAnchor + " front="
                    + carriage.getLeadingPoint().getPosition(hop.graph()) + " train=" + carriage.train.invalid
                    + " active=" + tickingState(rails.target(), BlockPos.containing(sideNear(carriage, rails.exit()).positionAnchor)));
            helper.assertTrue(to != from && player.level() == rails.target() && player.getVehicle() == to
                            && seat.equals(to.getContraption().getSeatOf(player.getUUID())),
                    "a delayed seat lookup must not strand the rider on the exit rail: from=" + from
                            + " to=" + to + " player=" + player.position() + " mount=" + player.getVehicle());
            helper.assertTrue(to.getControllingPlayer().filter(player.getUUID()::equals).isPresent(),
                    "seated driver must keep control of the same carriage");
            helper.assertTrue(CreateRailPortals.INSTANCE.waitForPortal(carriage.train, source),
                    "a train with a seated player must wait while the client loads");
            var listener = (ServerGamePacketListenerAccessor) player.connection;
            if (shortApproach) {
                Vec3 firstSync = listener.aeroportal$getAwaitingPositionFromClient();
                helper.assertTrue(firstSync != null && firstSync.y > rails.exit().getY() + 1,
                        "the first same-level correction must land on the seat, not down on the track: " + firstSync);
            }
            player.connection.handleAcceptTeleportPacket(new ServerboundAcceptTeleportationPacket(
                    listener.aeroportal$getAwaitingTeleport()));
            // The connection has now caught up with the exit chunk. Start entity tracking
            // and require an explicit seat sync after the carriage's spawn bundle.
            player.setChunkTrackingView(net.minecraft.server.level.ChunkTrackingView.of(to.chunkPosition(), 4));
            player.connection.chunkSender.dropChunk(player, to.chunkPosition());
            rails.target().getChunkSource().move(player);
            helper.assertTrue(rails.target().getChunkSource().chunkMap.getPlayersWatching(to).contains(player),
                    "the mock client must begin tracking the destination carriage");
            received.clear();
            CreateCompat.tick(source.getServer());
            helper.assertTrue(received.stream().anyMatch(packet -> packet instanceof
                            net.minecraft.network.protocol.game.ClientboundSetPassengersPacket passengers
                            && passengers.getVehicle() == to.getId()), "the rider must receive the exit mount after spawn");
            player.connection.handleAcceptTeleportPacket(new ServerboundAcceptTeleportationPacket(
                    listener.aeroportal$getAwaitingTeleport()));
            CreateCompat.tick(source.getServer());
            helper.assertTrue(CreateRailPortals.INSTANCE.waitForPortal(carriage.train, source),
                    "ordinary position confirmation alone must not release a seated driver");
            var restore = requireHandoff(helper, received, to);
            if (shortApproach) {
                helper.assertTrue(restore.matchesSeat(player, to), "arrival must accept the tracked, aligned seat");
                Vec3 anchored = to.position();
                try {
                    to.setPos(anchored.add(0, -3, 0));
                    helper.assertTrue(!restore.matchesSeat(player, to),
                            "a mounted player must not release the train while its body is below the seat");
                } finally {
                    to.setPos(anchored);
                }
                Vec3 sitting = player.position();
                try {
                    player.setPos(sitting.add(0, -2, 0));
                    helper.assertTrue(!restore.matchesSeat(player, to), "sitting below the seat is not an arrival");
                    to.positionRider(player);
                    helper.assertTrue(restore.matchesSeat(player, to), "restoring the actual seat must release the wait");
                } finally {
                    player.setPos(sitting);
                }
            }
            helper.assertTrue(restore.feet() == null && controls.equals(restore.controls()),
                    "the exact rear cab must survive source cleanup, independent of the seat position");
            CreateRailPortals.INSTANCE.confirmArrival(player, restore.transfer());
            CreateCompat.tick(source.getServer());
            helper.assertTrue(!CreateRailPortals.INSTANCE.waitForPortal(carriage.train, source)
                            && player.getVehicle() == to, "the seated train must resume after the client confirms");
            player.stopRiding();
            CreateCompat.tick(source.getServer());
            helper.assertTrue(!player.isPassenger(), "an intentional dismount must not be undone");
        } finally {
            player.discard();
            player.getTextFilter().leave();
            channel.finishAndReleaseAll();
            carriage.forEachPresentEntity(CarriageContraptionEntity::discard);
        }
    }

    @GameTest(template = "portal_platform", batch = "create_train_same", timeoutTicks = 2400)
    public static void sameLevelStraightAndReload(GameTestHelper helper) {
        withSameLevelRails(helper, Direction.NORTH, 600, true, rails -> {
            assertGraphSync(helper, rails);
            assertReloadAndTravel(helper, rails);
            assertCarriageAcross(helper, rails);
        });
    }

    @GameTest(template = "portal_platform", batch = "create_train_same", timeoutTicks = 2400)
    public static void sameLevelQuarterTurn(GameTestHelper helper) {
        withSameLevelRails(helper, Direction.EAST, 680, false, rails -> assertCarriageAcross(helper, rails));
    }

    @GameTest(template = "portal_platform", batch = "create_train_same", timeoutTicks = 2400)
    public static void sameLevelHalfTurn(GameTestHelper helper) {
        withSameLevelRails(helper, Direction.SOUTH, 760, false, rails -> assertCarriageAcross(helper, rails));
    }

    @GameTest(template = "portal_platform", batch = "create_train_same_driver", timeoutTicks = 2400)
    public static void sameLevelStandingDriver(GameTestHelper helper) {
        withSameLevelRails(helper, Direction.EAST, 840, false, rails -> assertStandingCrossing(helper, rails, 0.5, true));
    }

    @GameTest(template = "portal_platform", batch = "create_train_same_tail", timeoutTicks = 2400)
    public static void sameLevelRearStandingDriver(GameTestHelper helper) {
        withSameLevelRails(helper, Direction.NORTH, 1080, false,
                rails -> assertStandingCrossing(helper, rails, 0.5, true, 5));
    }

    @GameTest(template = "portal_platform", batch = "create_train_rear_chunk", timeoutTicks = 2400)
    public static void standingDriverAcrossChunkBoundary(GameTestHelper helper) {
        // The rear deck extends into the next chunk while the carriage origin remains at local z=14.
        withRails(helper, Direction.NORTH, 1240, true, false, true, new BlockPos(136, 140, 1326),
                rails -> assertStandingCrossing(helper, rails, 0.5, true, 5));
    }

    @GameTest(template = "portal_platform", batch = "create_train_same_return", timeoutTicks = 2400)
    public static void sameLevelSeatedReturnFromOtherMouth(GameTestHelper helper) {
        withSameLevelRails(helper, Direction.EAST, 1160, false, rails ->
                assertSeatedCrossing(helper, new Rails(rails.target(), rails.exit(),
                        rails.source(), rails.entry(), ENTRY_OUT)));
    }

    @GameTest(template = "portal_platform", batch = "create_train_same_seat", timeoutTicks = 2400)
    public static void sameLevelSeatedDriver(GameTestHelper helper) {
        withSameLevelRails(helper, Direction.SOUTH, 920, false, rails -> assertSeatedCrossing(helper, rails));
    }

    @GameTest(template = "portal_platform", batch = "create_train_portal_driver", timeoutTicks = 2400)
    public static void standingDriverKeepsTheDeckAndControlsAcrossDimensions(GameTestHelper helper) {
        withRails(helper, Direction.EAST, 104, true, rails -> assertStandingCrossing(helper, rails, 0.5, true));
    }

    @GameTest(template = "portal_platform", batch = "create_train_portal_standing", timeoutTicks = 2400)
    public static void slowStandingPassengerFollowsWithoutTakingControl(GameTestHelper helper) {
        withRails(helper, Direction.NORTH, 136, true, rails -> assertStandingCrossing(helper, rails, 0.125, false));
    }

    @GameTest(template = "portal_platform", batch = "create_train_portal_rear_driver", timeoutTicks = 2400)
    public static void standingDriverBeyondTheRearBogeyKeepsTheRearCab(GameTestHelper helper) {
        withRails(helper, Direction.EAST, 184, true, rails -> assertStandingCrossing(helper, rails, 0.5, true, 5));
    }

    private static void assertStandingCrossing(GameTestHelper helper, Rails rails, double speed, boolean driving) {
        assertStandingCrossing(helper, rails, speed, driving, 2);
    }

    private static void assertStandingCrossing(GameTestHelper helper, Rails rails, double speed, boolean driving,
                                               int deckOffset) {
        assertStandingCrossing(helper, rails, speed, driving, deckOffset, false);
    }

    private static void assertStandingCrossing(GameTestHelper helper, Rails rails, double speed, boolean driving,
                                               int deckOffset, boolean shortApproach) {
        assertStandingCrossing(helper, rails, speed, driving, deckOffset, shortApproach, false);
    }

    private static void assertStandingCrossing(GameTestHelper helper, Rails rails, double speed, boolean driving,
                                               int deckOffset, boolean shortApproach, boolean alreadyAboard) {
        GraphHop hop = requirePortalEdge(helper, rails.source(), rails.entry(), rails.target(), rails.exit());
        Carriage carriage = approachingCarriage(hop, shortApproach ? 4 : 3, shortApproach);
        ServerLevel source = rails.source();
        List<Packet<?>> received = new java.util.ArrayList<>();
        var profile = new GameProfile(UUID.randomUUID(), "TrainDriver");
        var player = new ServerPlayer(source.getServer(), source, profile, ClientInformation.createDefault());
        Connection connection = new Connection(PacketFlow.SERVERBOUND) {
            @Override
            public void send(Packet<?> packet, PacketSendListener listener, boolean flush) {
                received.add(packet);
            }
        };
        EmbeddedChannel channel = new EmbeddedChannel(connection);
        try {
            NetworkRegistry.configureMockConnection(connection);
            new ServerGamePacketListenerImpl(source.getServer(), connection, player,
                    CommonListenerCookie.createInitial(profile, false));
            var body = shortApproach ? southCarriage() : carriageBody(Math.max(3, deckOffset + 1));
            BlockPos controls = shortApproach ? new BlockPos(0, 1, 2) : new BlockPos(deckOffset == 5 ? -5 : -1, 1, -1);
            body.getBlocks().put(controls, new StructureBlockInfo(controls, AllBlocks.TRAIN_CONTROLS.getDefaultState(), null));
            carriage.setContraption(source, body);
            carriage.train.speed = speed;
            carriage.travel(source, hop.graph(), alreadyAboard ? 0 : 1, null, null, 0);
            var entry = sideNear(carriage, rails.entry());
            var from = entry.entity.get();
            helper.assertTrue(from != null, "driver needs the local half of the split carriage");
            Vec3 feet = shortApproach ? new Vec3(1.5, 1, 2.5) : new Vec3(0.5 - deckOffset, 1, 0.5);
            BlockPos floor = BlockPos.containing(feet.subtract(0, 0.1, 0));
            player.setPos(from.toGlobalVector(feet, 1));
            player.setOnGround(true);
            source.addNewPlayer(player);
            if (driving) {
                helper.assertTrue(from.startControlling(controls, player), "Create must accept this driver");
                from.setControllingPlayer(player.getUUID());
                ControlsServerHandler.receivePressed(source, from, controls, player.getUUID(), List.of(0), true);
            }
            helper.assertTrue(!player.isPassenger() && from.getContraption().getSeats().isEmpty()
                            && !from.getContraption().isHiddenInPortal(floor),
                    "driver must start standing on a visible seatless carriage floor");

            // Exercise the floor check before advancing. At a chunk boundary the native
            // cutoff may change on a different tick than the player's support point.
            Vec3 initial = player.position();
            player.setPos(initial.subtract(0, 1, 0));
            CreateCompat.tick(source.getServer());
            helper.assertTrue(player.position().distanceTo(initial.subtract(0, 1, 0)) < 1.0e-6
                            && !CreateCompat.isTrainOrPassenger(player), "never pick up a player below the deck");
            player.setPos(initial);
            CreateCompat.tick(source.getServer());
            if (alreadyAboard) {
                helper.assertTrue(!CarriageSlots.split(carriage), "player must board on the unbroken approach");
                carriage.travel(source, hop.graph(), 1, null, null, 0);
                CreateCompat.tick(source.getServer());
            }
            if (source == rails.target()) {
                helper.assertTrue(CreateCompat.isTrainOrPassenger(player),
                        "a supported same-level rider must bypass the generic portal sweep before crossing"
                                + " [feet=" + player.position() + " origin=" + from.position() + "]");
            }
            boolean checkedUnderDeck = false;
            for (int step = 0; step < Math.round((deckOffset + 1.5) / speed); step++) {
                Vec3 previousFeet = from.toGlobalVector(feet, 1);
                carriage.travel(source, hop.graph(), speed, null, null, 0);
                // While Create still has a source floor, model normal client-side deck movement.
                // Once it is clipped, only the portal handoff can carry the standing player.
                if (player.level() == source && player.distanceToSqr(from) < 256 && !from.getContraption().isHiddenInPortal(floor)) {
                    player.setPos(shortApproach ? previousFeet : from.toGlobalVector(feet, 1));
                } else if (player.level() == source && player.distanceToSqr(from) < 256 && !checkedUnderDeck) {
                    Vec3 standing = player.position();
                    player.setPos(standing.subtract(0, 1, 0));
                    CreateCompat.tick(source.getServer());
                    helper.assertTrue(player.level() == source && player.position().distanceTo(standing.subtract(0, 1, 0)) < 1.0e-6,
                            "a player below the deck must not be picked up");
                    checkedUnderDeck = true;
                    player.setPos(standing);
                }
                CreateCompat.tick(source.getServer());
            }
            var to = sideNear(carriage, rails.exit()).entity.get();
            helper.assertTrue(to != null, "driver needs the exit half " + carriage.getPresentDimensions()
                    + " anchor=" + sideNear(carriage, rails.exit()).positionAnchor + " front="
                    + carriage.getLeadingPoint().getPosition(hop.graph()) + " train=" + carriage.train.invalid
                    + " active=" + tickingState(rails.target(), BlockPos.containing(sideNear(carriage, rails.exit()).positionAnchor)));
            helper.assertTrue(to != from && player.level() == rails.target(),
                    "standing driver must follow the carriage when the source deck is clipped"
                            + " [driver=" + player.position() + ", source=" + from.toGlobalVector(feet, 1)
                            + ", pivot=" + entry.pivot + ", exit=" + to.toGlobalVector(feet, 1) + "]");
            helper.assertTrue(to.toLocalVector(player.position(), 1).distanceTo(feet) < 0.05,
                    "the train must not drive away during the dimension change: " + to.toLocalVector(player.position(), 1));
            helper.assertTrue(!player.isPassenger() && from.getControllingPlayer().isEmpty()
                            && to.getControllingPlayer().filter(player.getUUID()::equals).isPresent() == driving,
                    "only the current driver should receive control of the exit carriage");
            helper.assertTrue(!ControlsServerHandler.receivedInputs.get(source).containsKey(player.getUUID()),
                    "the old controls must stop receiving input at handoff: checked=" + checkedUnderDeck
                            + " input=" + ControlsServerHandler.receivedInputs.get(source).containsKey(player.getUUID()));

            // A delayed vanilla acknowledgement restores the original arrival position. The next
            // tick must catch the driver up, then release them once deck contact has resumed.
            var waitingPoint = carriage.getLeadingPoint();
            TrackEdge stoppedEdge = waitingPoint.edge;
            double stoppedAt = waitingPoint.position;
            for (int i = 0; i < 35; i++) {
                carriage.train.speed = speed;
                carriage.train.tick(source);
                CreateCompat.tick(source.getServer());
            }
            helper.assertTrue(waitingPoint.edge == stoppedEdge && Math.abs(stoppedAt - waitingPoint.position) < 1.0e-4,
                    "the wheel must remain stationary during client loading");
            helper.assertTrue(CreateCompat.isTrainOrPassenger(player), "a slow dimension load must not drop a standing rider");
            helper.assertTrue(CreateRailPortals.INSTANCE.waitForPortal(carriage.train, source),
                    "the train should wait while the standing rider loads");
            var listener = (ServerGamePacketListenerAccessor) player.connection;
            player.connection.handleAcceptTeleportPacket(new ServerboundAcceptTeleportationPacket(
                    listener.aeroportal$getAwaitingTeleport()));
            CreateCompat.tick(source.getServer());
            helper.assertTrue(to.toLocalVector(player.position(), 1).distanceTo(feet) < 0.05,
                    "a late teleport acknowledgement must not leave the player behind");
            player.connection.handleAcceptTeleportPacket(new ServerboundAcceptTeleportationPacket(
                    listener.aeroportal$getAwaitingTeleport()));
            player.setOnGround(true);
            CreateCompat.tick(source.getServer());
            helper.assertTrue(CreateRailPortals.INSTANCE.waitForPortal(carriage.train, source),
                    "vanilla ground before client carriage tracking must not release the train");
            player.setChunkTrackingView(net.minecraft.server.level.ChunkTrackingView.of(to.chunkPosition(), 4));
            player.connection.chunkSender.dropChunk(player, to.chunkPosition());
            rails.target().getChunkSource().move(player);
            CreateCompat.tick(source.getServer());
            var restore = requireHandoff(helper, received, to);
            helper.assertTrue(restore.feet() != null && restore.feet().distanceTo(feet) < 0.05
                            && java.util.Objects.equals(restore.controls(), driving ? controls : null),
                    "the exit request must identify the original deck position and the driver's actual controls");
            CreateRailPortals.INSTANCE.confirmArrival(player, UUID.randomUUID());
            CreateCompat.tick(source.getServer());
            helper.assertTrue(CreateRailPortals.INSTANCE.waitForPortal(carriage.train, source),
                    "a stale confirmation must not release a new crossing");
            CreateRailPortals.INSTANCE.confirmArrival(player, restore.transfer());
            Vec3 walked = to.toGlobalVector(feet.add(0.2, 0, 0), 1);
            player.setPos(walked);
            CreateCompat.tick(source.getServer());
            helper.assertTrue(player.position().distanceTo(walked) < 0.01
                            && !CreateRailPortals.INSTANCE.waitForPortal(carriage.train, source),
                    "a player back on the floor must be free to walk");
            carriage.train.speed = speed;
            carriage.train.tick(source);
            // Position is edge-local. The very next tick may enter the adjacent curve.
            double advanced = waitingPoint.edge == stoppedEdge ? waitingPoint.position - stoppedAt
                    : waitingPoint.node1 == stoppedEdge.node2
                            ? stoppedEdge.getLength() - stoppedAt + waitingPoint.position : -1;
            helper.assertTrue(advanced > .01 && advanced < speed * 2 && !carriage.train.derailed,
                    "the train must resume along the same track after confirming the deck: " + advanced
                            + " before=" + stoppedAt + " after=" + waitingPoint.position + " speed=" + speed);
            player.setPos(walked.add(0, 4, 0));
            helper.assertTrue(!CreateCompat.isTrainOrPassenger(player),
                    "walking away from the deck must re-enable ordinary portal traversal");
        } finally {
            ControlsServerHandler.receivedInputs.get(source).remove(player.getUUID());
            player.discard();
            player.getTextFilter().leave();
            channel.finishAndReleaseAll();
            carriage.forEachPresentEntity(CarriageContraptionEntity::discard);
        }
    }

    @GameTest(template = "portal_platform", batch = "create_train_portal_90", timeoutTicks = 2400)
    public static void turnsACarriageIntoAnEastFacingExit(GameTestHelper helper) {
        withRails(helper, Direction.EAST, 120, true, rails -> assertCarriageAcross(helper, rails));
    }

    @GameTest(template = "portal_platform", batch = "create_train_portal_180", timeoutTicks = 2400)
    public static void reversesTheFacingOfACarriageAtANorthFacingExit(GameTestHelper helper) {
        withRails(helper, Direction.NORTH, 152, true, rails -> assertCarriageAcross(helper, rails));
    }

    @GameTest(template = "portal_platform", batch = "create_train_portal_reload", timeoutTicks = 180)
    public static void preservesBothPortalEdgesThroughCreateGraphSerialization(GameTestHelper helper) {
        withRails(helper, Direction.EAST, 168, false, rails -> assertReloadAndTravel(helper, rails));
    }

    @GameTest(template = "portal_platform", batch = "create_short_seated", timeoutTicks = 2400)
    public static void seatedDriverWithShortCurveApproach(GameTestHelper helper) {
        withShortApproach(helper, 1650, rails -> assertSeatedCrossing(helper, rails, true));
    }

    @GameTest(template = "portal_platform", batch = "create_short_preboard", timeoutTicks = 2400)
    public static void riderAlreadyAboardWhenFirstWheelEnters(GameTestHelper helper) {
        withShortApproach(helper, 1950, rails -> assertStandingCrossing(helper, rails, .75, true, 2, true, true));
    }

    @GameTest(template = "portal_platform", batch = "create_short_standing", timeoutTicks = 2400)
    public static void standingDriverWithShortCurveApproach(GameTestHelper helper) {
        withShortApproach(helper, 1750, rails -> assertStandingCrossing(helper, rails, .75, true, 2, true));
    }

    private static CarriageContraption southCarriage() {
        var body = new CarriageContraption(Direction.SOUTH);
        body.anchor = BlockPos.ZERO;
        body.bounds = new AABB(-6, 0, -6, 7, 2, 7);
        for (int z = -1; z <= 5; z++) {
            for (int x = -1; x <= 2; x++) {
                var pos = new BlockPos(x, 0, z);
                body.getBlocks().put(pos, new StructureBlockInfo(pos, AllBlocks.RAILWAY_CASING.getDefaultState(), null));
            }
        }
        return body;
    }

    @GameTest(template = "portal_platform", batch = "create_short_span", timeoutTicks = 2400)
    public static void ordinaryCurveBetweenWheelAndPortalDoesNotStretchCarriage(GameTestHelper helper) {
        withShortApproach(helper, 1850, rails -> {
            var hop = requirePortalEdge(helper, rails.source(), rails.entry(), rails.target(), rails.exit());
            var car = approachingCarriage(hop, 7);
            try {
                car.setContraption(rails.source(), carriageBody(7));
                car.train.speed = .5;
                for (int i = 0; i < 23; i++) {
                    car.travel(rails.source(), hop.graph(), .5, null, null, 3);
                    if (i == 1) {
                        helper.assertTrue(CarriageSlots.split(car),
                                "an intermediate non-portal Bezier must not hide the portal from the rear axle");
                    }
                    helper.assertTrue(Math.abs(car.getAnchorDiff() - 7) < 1 && !car.blocked
                                    && Math.abs(car.leadingBogey().getStress()) < 1
                                    && Math.abs(car.trailingBogey().getStress()) < 1,
                            "world-space distance entered the wheel corrections at step " + i);
                }
                helper.assertTrue(!CarriageSlots.split(car) && sideNear(car, rails.exit()).entity.get() != null,
                        "complete train must have arrived");
            } finally {
                car.forEachPresentEntity(CarriageContraptionEntity::discard);
            }
        });
    }

    @GameTest(template = "portal_platform", batch = "create_short_approach", timeoutTicks = 2400)
    public static void ordinaryTurnsBesideBothMouthsKeepWheelAndCarriagePose(GameTestHelper helper) {
        withShortApproach(helper, 1550, rails -> {
            var hop = requirePortalEdge(helper, rails.source(), rails.entry(), rails.target(), rails.exit());
            for (double speed : new double[]{.25, .75, 1.5}) {
                var car = approachingCarriage(hop, 4, true);
                try {
                    car.setContraption(rails.source(), southCarriage());
                    car.train.speed = speed;
                    for (int step = 0; step < 9 / speed; step++) {
                        car.travel(rails.source(), hop.graph(), speed, null, null, 3);
                        helper.assertTrue(!car.blocked && !car.train.derailed, "ordinary approach must stay navigable");
                        if (!CarriageSlots.split(car)) {
                            continue;
                        }
                        var entry = sideNear(car, rails.entry());
                        var exit = sideNear(car, rails.exit());
                        for (boolean front : List.of(true, false)) {
                            Vec3 local = (front ? entry.leadingAnchor() : entry.trailingAnchor())
                                    .subtract(entry.pivot.getLocation());
                            Vec3 expected = exit.pivot.getLocation().add(-local.x, local.y, -local.z);
                            Vec3 actual = front ? exit.leadingAnchor() : exit.trailingAnchor();
                            helper.assertTrue(expected.distanceTo(actual) < .001,
                                    "bogeys either side of an ordinary bend must share one pose: "
                                            + expected.distanceTo(actual) + " at " + step);
                        }
                    }
                    var exit = sideNear(car, rails.exit());
                    helper.assertTrue(exit.positionAnchor.distanceTo(Vec3.atCenterOf(rails.exit())) < 11
                                    && !CarriageSlots.split(car), "the last axle must clear the same gate");
                } finally {
                    car.forEachPresentEntity(CarriageContraptionEntity::discard);
                }
            }
        });
    }

    private static void withShortApproach(GameTestHelper helper, int z, Consumer<Rails> assertions) {
        withRails(helper, Direction.SOUTH, z, true, false, true, new BlockPos(122, 141, z - 57), true, assertions);
    }

    private static void placeShortApproach(ServerLevel level, BlockPos mouth, boolean sloped) {
        int straight = sloped ? 3 : 4;
        for (int i = 0; i < straight; i++) {
            placeRail(level, mouth.south(i), Direction.SOUTH);
        }
        var near = mouth.south(straight - 1);
        var far = sloped ? mouth.south(7).below() : mouth.south(7).east();
        placeApproach(level, far, Direction.SOUTH);
        for (var end : List.of(near, far)) {
            level.setBlockAndUpdate(end, level.getBlockState(end).setValue(TrackBlock.HAS_BE, true));
        }
        Vec3 up = new Vec3(0, 1, 0);
        Vec3 south = new Vec3(0, 0, 1);
        var curve = new BezierConnection(Couple.create(near, far),
                Couple.create(Vec3.atBottomCenterOf(near).add(0, 0, .5), Vec3.atBottomCenterOf(far).add(0, 0, -.5)),
                Couple.create(south, south.scale(-1)), Couple.create(up, up), true, false, TrackMaterial.ANDESITE);
        ((TrackBlockEntity) level.getBlockEntity(near)).addConnection(curve);
        ((TrackBlockEntity) level.getBlockEntity(far)).addConnection(curve.secondary());
    }

    @GameTest(template = "portal_platform", batch = "create_train_same_multi", timeoutTicks = 2400)
    public static void sameLevelTwoCarriagesBothDirections(GameTestHelper helper) {
        withSameLevelRails(helper, Direction.EAST, 1000, false, rails -> {
            GraphHop hop = requirePortalEdge(helper, rails.source(), rails.entry(), rails.target(), rails.exit());
            Carriage first = approachingCarriage(hop, 3);
            Carriage second = approachingCarriage(hop, 3);
            var graph = hop.graph();
            for (var bogey : second.bogeys) {
                for (var wheel : List.of(bogey.leading(), bogey.trailing())) {
                    wheel.travel(graph, -6, wheel.random());
                    helper.assertTrue(!wheel.blocked, "the rear carriage must start on the approach");
                }
            }
            Train train = new Train(UUID.randomUUID(), UUID.randomUUID(), graph, List.of(first, second),
                    List.of(3), true, 0);
            try {
                for (var carriage : train.carriages) {
                    carriage.setTrain(train);
                    carriage.setContraption(rails.source(), carriageBody(3));
                }
                for (int sign : new int[]{1, -1}) {
                    boolean firstSplit = false;
                    boolean secondSplit = false;
                    for (int tick = 0; tick < 27; tick++) {
                        train.speed = sign * 0.5;
                        train.tick(rails.source());
                        Vec3 rearWheel = first.getTrailingPoint().getPosition(graph);
                        Vec3 nextWheel = second.getLeadingPoint().getPosition(graph);
                        if (rearWheel.distanceTo(nextWheel) > 32) {
                            helper.assertTrue(!CarriageSlots.localCoupling(first, second, rearWheel, nextWheel),
                                    "never stretch a coupling cable across the two portal mouths");
                        }
                        firstSplit |= CarriageSlots.split(first);
                        secondSplit |= CarriageSlots.split(second);
                        helper.assertTrue(!train.invalid && !train.derailed && !first.blocked && !second.blocked,
                                "coupler crossing must not create long-distance stress at step " + tick + "/" + sign);
                    }
                    helper.assertTrue(firstSplit && secondSplit, "each carriage must split in both directions: " + sign + " split=" + firstSplit
                                    + "/" + secondSplit + " front=" + first.getLeadingPoint().getPosition(graph)
                                    + " rear=" + second.getLeadingPoint().getPosition(graph));
                    BlockPos mouth = sign > 0 ? rails.exit() : rails.entry();
                    var a = sideNear(first, mouth);
                    var b = sideNear(second, mouth);
                    helper.assertTrue(CarriageSlots.localCoupling(first, second, a.trailingAnchor(), b.leadingAnchor()),
                            "the coupling must be visible again when both carriages have cleared the portal");
                    helper.assertTrue(a.entity.get() != null && b.entity.get() != null
                                    && a.positionAnchor.distanceTo(Vec3.atCenterOf(mouth)) < 16
                                    && b.positionAnchor.distanceTo(Vec3.atCenterOf(mouth)) < 16
                                    && Math.abs(a.trailingAnchor().distanceTo(b.leadingAnchor()) - 3) < 0.1,
                            "both carriages must arrive with the three-block coupling intact");
                }
            } finally {
                train.carriages.forEach(c -> c.forEachPresentEntity(CarriageContraptionEntity::discard));
            }
        });
    }

    @GameTest(template = "portal_platform", batch = "create_m3_a", timeoutTicks = 1200)
    public static void sameWorldTangentEndpoint(GameTestHelper helper) {
        curveRoute(helper, true, true, 2000);
    }

    @GameTest(template = "portal_platform", batch = "create_m3_a", timeoutTicks = 1200)
    public static void netherTangentEndpoint(GameTestHelper helper) {
        curveRoute(helper, true, false, 2100);
    }

    @GameTest(template = "portal_platform", batch = "create_m3_b", timeoutTicks = 1200)
    public static void sameWorldObliqueCurve(GameTestHelper helper) {
        curveRoute(helper, false, true, 2200);
    }

    @GameTest(template = "portal_platform", batch = "create_m3_b", timeoutTicks = 1200)
    public static void netherObliqueCurve(GameTestHelper helper) {
        curveRoute(helper, false, false, 2300);
    }

    private static void curveRoute(GameTestHelper helper, boolean tangent, boolean same, int z) {
        ServerLevel level = helper.getLevel();
        ServerLevel target = same ? level : level.getServer().getLevel(Level.NETHER);
        BlockPos start = new BlockPos(500, 140, z);
        BlockPos end = start.offset(10, 0, -10);
        BlockPos mapped = new BlockPos(800 + (tangent ? 0 : 5), 140, z - 6);
        generateTrackNeighborhood(level, start);
        generateTrackNeighborhood(target, mapped);
        var chunk = new ChunkPos(mapped);
        boolean force = target.setChunkForced(chunk.x, chunk.z, true);
        target.getChunkSource().addRegionTicket(CARRIAGE_TICKING, chunk, 4, mapped);
        target.resetEmptyTime();
        ticketApproach(level, start, Direction.NORTH, true);
        ticketApproach(target, mapped, Direction.SOUTH, true);
        ticketApproach(target, mapped, Direction.EAST, true);
        placeApproach(level, start, Direction.SOUTH);
        placeApproach(target, mapped, Direction.SOUTH);
        placeRail(level, end, Direction.EAST);
        for (BlockPos pos : List.of(start, end)) {
            level.setBlockAndUpdate(pos, level.getBlockState(pos).setValue(TrackBlock.HAS_BE, true));
        }
        Vec3 p = new Vec3(500.5, 140, z);
        Vec3 q = new Vec3(510, 140, z - 9.5);
        Vec3 up = new Vec3(0, 1, 0);
        var original = new BezierConnection(Couple.create(start, end), Couple.create(p, q),
                Couple.create(new Vec3(0, 0, -1), new Vec3(-1, 0, 0)), Couple.create(up, up),
                true, false, TrackMaterial.ANDESITE);
        var sourceBE = (TrackBlockEntity) level.getBlockEntity(start);
        sourceBE.addConnection(original);
        ((TrackBlockEntity) level.getBlockEntity(end)).addConnection(original.secondary());
        double plane = z - (tangent ? 9.5 : 4.5);
        var a = PortalEndpoint.world(new Vector3d(500, 140, plane), new Vector3d(1, 0, 0),
                new Vector3d(0, 1, 0), 16, 4);
        var b = PortalEndpoint.world(new Vector3d(800.5, 140, z), new Vector3d(0, 0, -1),
                new Vector3d(0, 1, 0), 16, 4);
        helper.runAfterDelay(12, () -> {
            var manager = AeroPortals.links();
            var pair = manager.createPair(a, b, level.dimension(), target.dimension());
            // FULL chunks can precede entity-ticking chunks by many accelerated GameTest ticks.
            helper.startSequence().thenIdle(12).thenWaitUntil(() -> {
                for (int dz : new int[]{-16, 0, 16}) {
                    helper.assertTrue(CarriageEntityHandler.isActiveChunk(level, start.south(dz))
                                    && CarriageEntityHandler.isActiveChunk(target, mapped.south(dz))
                                    && CarriageEntityHandler.isActiveChunk(target, mapped.west(6).south(dz)),
                            "both curve approaches must be entity ticking");
                }
            }).thenExecute(() -> {
                try {
                    var pos = new TrackNodeLocation(p).in(level);
                    var graph = Create.RAILWAYS.getGraph(level, pos);
                    helper.assertTrue(graph != null, "source curve disappeared");
                    var from = graph.locateNode(pos);
                    TrackEdge left = graph.getConnectionsFrom(from).values().stream()
                            .filter(TrackEdge::isTurn).findFirst().orElse(null);
                    helper.assertTrue(left != null && Math.abs(left.getPosition(graph, 1).z - plane) < 1e-6,
                            "curve must end exactly on the portal plane, expected z=" + plane
                                    + ", actual=" + (left == null ? "missing" : left.getPosition(graph, 1))
                                    + ", registered=" + com.aeroportal.compat.create.bridge.CurvePortals.INSTANCE.owns(level, start)
                                    + ", host=" + target.getBlockState(mapped));
                    var jump = graph.getConnectionsFrom(left.node2).values().stream()
                            .filter(TrackEdge::isInterDimensional).findFirst().orElse(null);
                    helper.assertTrue(jump != null && jump.getLength() == 0
                                    && jump.node2.getLocation().dimension.equals(target.dimension()),
                            "missing zero-length portal hop at the curve endpoint");
                    var right = graph.getConnectionsFrom(jump.node2).values().stream()
                            .filter(edge -> !edge.isInterDimensional()).findFirst().orElse(null);
                    helper.assertTrue(right != null && right.isTurn() != tangent, "wrong exit track geometry");
                    if (!tangent) {
                        double lo = 0, hi = 1;
                        for (int i = 0; i < 45; i++) {
                            double t = (lo + hi) / 2;
                            if (original.getPosition(t).z > plane) lo = t;
                            else hi = t;
                        }
                        for (int i = 0; i <= 8; i++) {
                            double t = i / 8.0;
                            Vec3 source = original.getPosition(hi + t * (1 - hi));
                            Vec3 expected = new Vec3(800.5 + plane - source.z, 140, z - 16 + source.x - 500);
                            helper.assertTrue(left.getPosition(graph, t).distanceTo(original.getPosition(hi * t)) < 1e-4
                                            && right.getPosition(graph, t).distanceTo(expected) < 1e-4,
                                    "De Casteljau control handles changed at sample " + i);
                        }
                        helper.assertTrue(left.node2.getLocation().getLocation().distanceTo(left.getPosition(graph, 1)) < 1e-6
                                        && right.node1.getLocation().getLocation().distanceTo(right.getPosition(graph, 0)) < 1e-6,
                                "portal nodes must not snap to half blocks");
                    }
                    for (TrackEdge piece : List.of(left, right)) {
                        Vec3 normal = piece.getNormal(graph, .37);
                        helper.assertTrue(normal.distanceTo(up) < 1e-6,
                                "curve must have finite upward wheel normals, got " + normal + " input="
                                        + (piece.isTurn() ? piece.getTurn().normals : "line"));
                    }
                    var wheel = point(left, left.getLength() - .2);
                    wheel.travel(graph, .5, wheel.random());
                    helper.assertTrue(wheel.edge == right && !wheel.blocked, "wheel failed to leave the portal");
                    wheel.travel(graph, -.6, wheel.random());
                    helper.assertTrue(wheel.edge == left && !wheel.blocked, "wheel failed to return through curve");
                    var rails = new Rails(level, BlockPos.containing(jump.node1.getLocation().getLocation()),
                            target, BlockPos.containing(jump.node2.getLocation().getLocation()), Direction.SOUTH);
                    helper.assertTrue(Double.isFinite(left.getLength()) && left.getLength() > 1,
                            "invalid length " + left.getLength());
                    verifyCurvePacket(helper, graph, left, jump, right);
                    verifyClientTrack(helper, sourceBE, left);
                    if (!tangent) {
                        var exitTrack = (TrackBlockEntity) target.getBlockEntity(mapped);
                        verifyClientTrack(helper, exitTrack, right);
                        exitTrack.lazyTick();
                        helper.assertTrue(right.getTurn().secondary().rasterise().entrySet().stream()
                                        .map(cell -> mapped.offset(cell.getKey().getFirst(),
                                                (int) Math.floor(cell.getValue()) + 1, cell.getKey().getSecond()))
                                        .anyMatch(cell -> AllBlocks.FAKE_TRACK.has(target.getBlockState(cell))),
                                "Create must maintain the transformed curve's footprint on the exit side");
                    }
                    verifyCurvePersistence(helper, level, graph, left, jump);
                    verifyCurveCarriage(helper, rails, new GraphHop(graph, jump));
                    if (same) {
                        assertStandingCrossing(helper, rails, .5, true);
                    } else {
                        assertSeatedCrossing(helper, rails);
                    }
                    if (!tangent) {
                        var moved = PortalEndpoint.world(new Vector3d(832.5, 140, z), new Vector3d(0, 0, -1),
                                new Vector3d(0, 1, 0), 16, 4);
                        helper.assertTrue(manager.rebindEndpoint(b, moved) == 2, "retarget both links");
                        CreateCompat.tick(level.getServer());
                        var newHost = mapped.east(32);
                        var rebound = Create.RAILWAYS.getGraph(level, pos);
                        var newLeft = rebound.getConnectionsFrom(rebound.locateNode(pos)).values().stream()
                                .filter(TrackEdge::isTurn).findFirst().orElseThrow();
                        helper.assertTrue(rebound.getConnectionsFrom(newLeft.node2).values().stream()
                                        .anyMatch(e -> e.isInterDimensional()
                                                && Math.abs(e.node2.getLocation().getLocation().x - 832.5) < 1e-6)
                                        && target.getBlockEntity(newHost) instanceof TrackBlockEntity
                                        && !target.getBlockState(mapped).getValue(TrackBlock.HAS_BE),
                                "retarget must replace the exit and restore the old host");
                    }
                    manager.removePair(pair.pairId());
                    if (!tangent) {
                        helper.assertTrue(target.getBlockState(mapped.east(32)).isAir(),
                                "unlink must release only the generated rail");
                    }
                    var restored = Create.RAILWAYS.getGraph(level, pos);
                    helper.assertTrue(restored != null && restored.getConnectionsFrom(restored.locateNode(pos)).values()
                                    .stream().anyMatch(e -> e.isTurn() && e.getPosition(restored, 1).distanceTo(q) < 1e-6)
                                    && sourceBE.getConnections().get(end) == original,
                            "unlink must restore the original curve and keep both real endpoints, original="
                                    + (sourceBE.getConnections().get(end) == original) + " edges=" + (restored == null ? "none"
                                    : restored.getConnectionsFrom(restored.locateNode(pos)).values().stream()
                                            .map(edge -> edge.isTurn() + "@" + edge.getPosition(restored, 1)).toList()));
                    helper.succeed();
                } finally {
                    manager.removePair(pair.pairId());
                    sourceBE.removeInboundConnections(false);
                    clearApproach(level, start, Direction.SOUTH);
                    clearApproach(target, mapped, Direction.SOUTH);
                    level.setBlockAndUpdate(end, Blocks.AIR.defaultBlockState());
                    ticketApproach(level, start, Direction.NORTH, false);
                    ticketApproach(target, mapped, Direction.SOUTH, false);
                    ticketApproach(target, mapped, Direction.EAST, false);
                    target.getChunkSource().removeRegionTicket(CARRIAGE_TICKING, chunk, 4, mapped);
                    if (force) {
                        target.setChunkForced(chunk.x, chunk.z, false);
                    }
                }
            });
        });
    }

    private static void verifyCurveCarriage(GameTestHelper helper, Rails rails, GraphHop hop) {
        Carriage carriage = approachingCarriage(hop, 3);
        try {
            carriage.setContraption(rails.source(), carriageBody(3));
            carriage.train.speed = .25;
            for (int step = 0; step < 12; step++) {
                carriage.travel(rails.source(), hop.graph(), .25, null, null, 0);
            }
            var a = sideNear(carriage, rails.entry());
            var b = sideNear(carriage, rails.exit());
            helper.assertTrue(a != b && a.pivot != null && b.pivot != null && a.entity.get() != null
                            && b.entity.get() != null, "curve must produce two real carriage entities: " + a.positionAnchor + " " + b.positionAnchor
                            + " active=" + tickingState(rails.target(), BlockPos.containing(b.positionAnchor)));
            for (boolean first : List.of(true, false)) {
                var offset = (first ? a.leadingAnchor() : a.trailingAnchor()).subtract(a.pivot.getLocation());
                var expected = b.pivot.getLocation().add(-offset.z, offset.y, offset.x);
                var actual = first ? b.leadingAnchor() : b.trailingAnchor();
                helper.assertTrue(actual.distanceTo(expected) < .001,
                        "rotated bogey anchors must coincide at the cut, error " + actual.distanceTo(expected));
            }
            boolean source = false;
            boolean target = false;
            for (int i = 0; i <= 3; i++) {
                var pos = new BlockPos(-i, 0, 0);
                boolean here = !a.entity.get().getContraption().isHiddenInPortal(pos);
                boolean there = !b.entity.get().getContraption().isHiddenInPortal(pos);
                helper.assertTrue(!(here && there), "curve must not duplicate carriage floor blocks");
                source |= here;
                target |= there;
            }
            helper.assertTrue(source && target && !carriage.train.derailed, "both sides must carry a visible car slice");
            if (hop.graph().getConnectionsFrom(hop.portal().node2).values().stream().anyMatch(TrackEdge::isTurn)) {
                for (int step = 0; step < 13; step++) {
                    for (int offset = 0; offset <= 3; offset++) {
                        var local = new BlockPos(-offset, 0, 0);
                        Vec3 here = a.entity.get().toGlobalVector(Vec3.atCenterOf(local), 1);
                        Vec3 there = b.entity.get().toGlobalVector(Vec3.atCenterOf(local), 1);
                        double src = here.z - hop.portal().node1.getLocation().getLocation().z;
                        double dst = there.x - hop.portal().node2.getLocation().getLocation().x;
                        helper.assertTrue(Math.abs(src + dst) < 1e-3, "portal images must agree on distance to the cut");
                        if (Math.abs(src) > .05) {
                            helper.assertTrue(a.entity.get().getContraption().isHiddenInPortal(local) == (src < 0)
                                            && b.entity.get().getContraption().isHiddenInPortal(local) == (dst < 0),
                                    "carriage block must belong to one visible half-space: d=" + src + " step=" + step);
                        }
                    }
                    carriage.travel(rails.source(), hop.graph(), .13, null, null, 0);
                }
            }
        } finally {
            carriage.forEachPresentEntity(CarriageContraptionEntity::discard);
        }
    }

    private static void verifyCurvePacket(GameTestHelper helper, TrackGraph graph, TrackEdge left, TrackEdge jump,
                                          TrackEdge right) {
        var sync = new com.simibubi.create.content.trains.graph.TrackGraphSync();
        for (var node : List.of(left.node1, jump.node1, jump.node2, right.node2)) {
            sync.nodeAdded(graph, node);
        }
        for (var edge : List.of(left, jump, right)) {
            sync.edgeAdded(graph, edge.node1, edge.node2, edge);
        }
        var buffer = new net.minecraft.network.FriendlyByteBuf(io.netty.buffer.Unpooled.buffer());
        try {
            // Isolate a genuine Create incremental packet before it is flushed to online players.
            var field = sync.getClass().getDeclaredField("currentGraphSyncPacket");
            field.setAccessible(true);
            var packet = (com.simibubi.create.content.trains.graph.TrackGraphSyncPacket) field.get(sync);
            packet.write(buffer);
            class Receiver extends com.simibubi.create.content.trains.graph.TrackGraphSyncPacket {
                Receiver(net.minecraft.network.FriendlyByteBuf buf) {
                    super(buf);
                }
                void receive(TrackGraph remote) {
                    handle(new com.simibubi.create.content.trains.GlobalRailwayManager(), remote);
                }
            }
            TrackGraph copy = new TrackGraph(graph.id);
            new Receiver(buffer).receive(copy);
            var a = copy.getNode(jump.node1.getNetId());
            var b = copy.getNode(jump.node2.getNetId());
            var before = copy.getConnectionsFrom(copy.getNode(left.node1.getNetId())).get(a);
            var after = copy.getConnectionsFrom(b).get(copy.getNode(right.node2.getNetId()));
            helper.assertTrue(!buffer.isReadable() && copy.getConnectionsFrom(a).get(b).getLength() == 0
                            && before.getPosition(copy, .3).distanceTo(left.getPosition(graph, .3)) < 1e-6
                            && after.getPosition(copy, .7).distanceTo(right.getPosition(graph, .7)) < 1e-6,
                    "TrackGraphSyncPacket must reproduce the cut, zero-length jump and transformed exit");
        } catch (ReflectiveOperationException error) {
            throw new AssertionError(error);
        } finally {
            buffer.release();
        }
    }

    private static void verifyClientTrack(GameTestHelper helper, TrackBlockEntity be, TrackEdge edge) {
        var tag = be.getUpdateTag(be.getLevel().registryAccess());
        var curves = tag.getList("Connections", 10);
        helper.assertTrue(curves.size() == 1, "client track block must render one curve");
        var rendered = new BezierConnection(curves.getCompound(0), be.getBlockPos());
        var reference = edge.getTurn();
        if (!reference.isPrimary()) {
            reference = reference.secondary();
        }
        helper.assertTrue(rendered.isPrimary() && rendered.getPosition(.44).distanceTo(reference.getPosition(.44)) < 1e-5,
                "Flywheel/BER input must match the graph");
        int samples = 0;
        for (var segment : rendered) {
            helper.assertTrue(Double.isFinite(segment.position.lengthSqr()) && Double.isFinite(segment.normal.lengthSqr()),
                    "rail renderer has invalid segment geometry");
            samples++;
        }
        helper.assertTrue(samples > 1, "rail renderer must receive the complete segment list");
    }

    private static void verifyCurvePersistence(GameTestHelper helper, ServerLevel level, TrackGraph graph,
                                                TrackEdge left, TrackEdge jump) {
        var buffer = new net.minecraft.network.FriendlyByteBuf(io.netty.buffer.Unpooled.buffer());
        try {
            var palette = new DimensionPalette();
            jump.node1.getLocation().send(buffer, palette);
            left.getTurn().write(buffer);
            var decoded = TrackNodeLocation.receive(buffer, palette);
            var curve = new BezierConnection(buffer);
            helper.assertTrue(!buffer.isReadable() && decoded.getLocation().distanceTo(jump.node1.getLocation().getLocation()) < 1e-8
                            && curve.getPosition(.31).distanceTo(left.getPosition(graph, .31)) < 1e-6,
                    "graph packet must preserve the clipped curve and precise node");
            var saved = graph.write(level.registryAccess(), palette);
            var loaded = TrackGraph.read(saved, level.registryAccess(), palette);
            var restored = restoredHop(helper, loaded, jump);
            var restoredLeft = incoming(restored);
            helper.assertTrue(restoredLeft.getPosition(loaded, .32).distanceTo(left.getPosition(graph, .32)) < 1e-5
                            && restored.portal().node1.getLocation().getLocation()
                            .distanceTo(jump.node1.getLocation().getLocation()) < 1e-8,
                    "graph reload must preserve both independent curve handles");
        } finally {
            buffer.release();
        }
    }

    private static void assertGraphSync(GameTestHelper helper, Rails rails) {
        GraphHop hop = requirePortalEdge(helper, rails.source(), rails.entry(), rails.target(), rails.exit());
        var edge = hop.portal();
        var packet = new com.simibubi.create.content.trains.graph.TrackGraphSyncPacket(UUID.randomUUID(), 1);
        packet.syncEdgeData(edge.node1, edge.node2, edge);
        var buffer = new net.minecraft.network.FriendlyByteBuf(io.netty.buffer.Unpooled.buffer());
        try {
            packet.write(buffer);
            var decoded = com.simibubi.create.content.trains.graph.TrackGraphSyncPacket.STREAM_CODEC.decode(buffer);
            helper.assertTrue(decoded instanceof com.aeroportal.compat.create.bridge.PortalGraphPacket marker
                            && marker.aeroportal$virtual(edge.node1.getNetId(), edge.node2.getNetId())
                            && !marker.aeroportal$virtual(edge.node1.getNetId(), incoming(hop).node1.getNetId())
                            && !buffer.isReadable(),
                    "same-world portal edges must survive packet decoding without marking normal rails");
        } finally {
            buffer.release();
        }
    }

    private static void assertReloadAndTravel(GameTestHelper helper, Rails rails) {
        GraphHop forward = requirePortalEdge(helper, rails.source(), rails.entry(), rails.target(), rails.exit());
        GraphHop reverse = requirePortalEdge(helper, rails.target(), rails.exit(), rails.source(), rails.entry());
        DimensionPalette writtenDimensions = new DimensionPalette();
        CompoundTag savedGraph = forward.graph().write(rails.source().registryAccess(), writtenDimensions);
        CompoundTag savedPalette = new CompoundTag();
        writtenDimensions.write(savedPalette);
        TrackGraph loaded = TrackGraph.read(savedGraph, rails.source().registryAccess(), DimensionPalette.read(savedPalette));
        assertTravels(helper, restoredHop(helper, loaded, forward.portal()));
        assertTravels(helper, restoredHop(helper, loaded, reverse.portal()));
    }

    @GameTest(template = "portal_platform", batch = "anchor_rail_undo", timeoutTicks = 180)
    public static void undoRestoresBothRailEdges(GameTestHelper h) {
        ServerLevel a = h.getLevel(), b = a.getServer().getLevel(Level.NETHER);
        BlockPos from = h.absolutePos(new BlockPos(2, 2, 2)), to = new BlockPos(312, 140, 112);
        placeApproach(a, from, ENTRY_OUT);
        placeApproach(b, to, Direction.SOUTH);
        var manager = AeroPortals.links();
        var pair = manager.createPair(door(from,ENTRY_OUT), door(to,Direction.SOUTH), a.dimension(), b.dimension());
        h.runAfterDelay(15, () -> {
            requirePortalEdge(h,a,from,b,to);
            var undo = com.aeroportal.anchor.DeletionGameTest.disconnect(h,pair.pairId());
            h.assertTrue(portalEdge(a,from,b,to) == null && portalEdge(b,to,a,from) == null,"rail edge still active");
            undo.run();
            h.runAfterDelay(15, () -> {
                try {
                    assertBound(h,a,from,b,to);
                    assertBound(h,b,to,a,from);
                    assertTravels(h,requirePortalEdge(h,a,from,b,to));
                    assertTravels(h,requirePortalEdge(h,b,to,a,from));
                    h.succeed();
                } finally { manager.removePair(pair.pairId()); }
            });
        });
    }

    @GameTest(template = "portal_platform", batch = "create_train_portal_retarget", timeoutTicks = 180)
    public static void retargetsTheEntranceWithoutLeavingTheOldEdge(GameTestHelper helper) {
        ServerLevel source = helper.getLevel();
        ServerLevel target = source.getServer().getLevel(Level.NETHER);
        helper.assertTrue(target != null, "Nether required");
        BlockPos a = helper.absolutePos(new BlockPos(2, 2, 2));
        BlockPos b = new BlockPos(264, 140, 72);
        BlockPos c = b.offset(32, 0, 16);
        placeApproach(source, a, ENTRY_OUT);
        placeApproach(target, b, Direction.SOUTH);
        placeApproach(target, c, Direction.EAST);
        PortalLinkManager manager = AeroPortals.links();
        PortalLinkManager.PortalPair first = manager.createPair(door(a, ENTRY_OUT), door(b, Direction.SOUTH),
                source.dimension(), target.dimension());

        helper.runAfterDelay(15, () -> {
            requirePortalEdge(helper, source, a, target, b);
            manager.removePair(first.pairId());
            PortalLinkManager.PortalPair second = manager.createPair(door(a, ENTRY_OUT), door(c, Direction.EAST),
                    source.dimension(), target.dimension());
            helper.runAfterDelay(15, () -> {
                try {
                    assertBound(helper, source, a, target, c);
                    assertBound(helper, target, c, source, a);
                    assertTravels(helper, requirePortalEdge(helper, source, a, target, c));
                    helper.assertTrue(portalEdge(source, a, target, b) == null && portalEdge(target, b, source, a) == null
                                    && shape(target, b) == TrackShape.ZO,
                            "retarget must leave the previous track ordinary and disconnected");
                    helper.succeed();
                } finally {
                    manager.removePair(second.pairId());
                    clearApproach(source, a, ENTRY_OUT);
                    clearApproach(target, b, Direction.SOUTH);
                    clearApproach(target, c, Direction.EAST);
                }
            });
        });
    }

    @GameTest(template = "portal_platform", batch = "create_train_portal_riders")
    public static void skipsCarriageAndItsPlayerAndNestedEntityPassengers(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        CarriageContraptionEntity carriage = AllEntityTypes.CARRIAGE_CONTRAPTION.get().create(level);
        helper.assertTrue(carriage != null, "Create carriage entity type required");
        Player player = helper.makeMockPlayer(GameType.SURVIVAL);
        ArmorStand mounted = new ArmorStand(level, 0, 0, 0);
        ArmorStand nested = new ArmorStand(level, 0, 0, 0);
        ArmorStand ordinary = new ArmorStand(level, 0, 0, 0);

        helper.assertTrue(player.startRiding(carriage, true) && mounted.startRiding(carriage, true)
                        && nested.startRiding(mounted, true),
                "fixture must have one player, one direct entity, and one nested passenger");
        helper.assertTrue(CreateCompat.isTrainOrPassenger(carriage), "generic portal scan must ignore the carriage");
        helper.assertTrue(CreateCompat.isTrainOrPassenger(player), "generic portal scan must ignore the player");
        helper.assertTrue(CreateCompat.isTrainOrPassenger(mounted), "generic portal scan must ignore the direct rider");
        helper.assertTrue(CreateCompat.isTrainOrPassenger(nested), "generic portal scan must ignore the root carriage rider");
        helper.assertTrue(!CreateCompat.isTrainOrPassenger(ordinary), "unrelated entities still use the generic scan");
        helper.succeed();
    }

    private static void withRails(GameTestHelper helper, Direction exitOut, int netherZ, boolean testEntities,
                                  Consumer<Rails> assertions) {
        withRails(helper, exitOut, netherZ, testEntities, false, assertions);
    }

    private static void withRails(GameTestHelper helper, Direction exitOut, int netherZ, boolean testEntities,
                                  boolean extraRailInside, Consumer<Rails> assertions) {
        withRails(helper, exitOut, netherZ, testEntities, extraRailInside, false, assertions);
    }

    private static void withSameLevelRails(GameTestHelper helper, Direction out, int z, boolean interior,
                                           Consumer<Rails> assertions) {
        withRails(helper, out, z, true, interior, true, assertions);
    }

    private static void withRails(GameTestHelper helper, Direction exitOut, int netherZ, boolean testEntities,
                                  boolean extraRailInside, boolean sameLevel, Consumer<Rails> assertions) {
        withRails(helper, exitOut, netherZ, testEntities, extraRailInside, sameLevel,
                helper.absolutePos(new BlockPos(2, 2, 2)), assertions);
    }

    private static void withRails(GameTestHelper helper, Direction exitOut, int netherZ, boolean testEntities,
                                  boolean extraRailInside, boolean sameLevel, BlockPos a, Consumer<Rails> assertions) {
        withRails(helper, exitOut, netherZ, testEntities, extraRailInside, sameLevel, a, false, assertions);
    }

    private static void withRails(GameTestHelper helper, Direction exitOut, int netherZ, boolean testEntities,
                                  boolean extraRailInside, boolean sameLevel, BlockPos a, boolean shortApproach,
                                  Consumer<Rails> assertions) {
        ServerLevel source = helper.getLevel();
        ServerLevel target = sameLevel ? source : source.getServer().getLevel(Level.NETHER);
        helper.assertTrue(target != null, "Target level required");
        // Use distinct roof-level exits away from the origin. Other GameTests explicitly unload
        // the Nether origin, and Create's temporary arrival tickets must not warm their fixture.
        BlockPos b = new BlockPos(testEntities ? 136 : 40, 140, netherZ);
        if (testEntities) {
            generateTrackNeighborhood(source, a);
            generateTrackNeighborhood(target, b);
        }
        Rails rails = new Rails(source, a, target, b, exitOut);
        if (shortApproach) {
            placeShortApproach(source, a, true);
            placeShortApproach(target, b, false);
        } else {
            placeApproach(source, a, ENTRY_OUT);
            placeApproach(target, b, exitOut);
        }
        BlockPos insideA = a.relative(ENTRY_OUT.getOpposite());
        BlockPos insideB = b.relative(exitOut.getOpposite());
        if (extraRailInside) {
            placeRail(source, insideA, ENTRY_OUT);
            placeRail(target, insideB, exitOut);
        }
        ChunkPos exitChunk = new ChunkPos(b);
        if (testEntities) {
            ticketApproach(source, a, ENTRY_OUT, true);
            ticketApproach(target, b, exitOut, true);
        }
        // GameTest has no player in the Nether. Use a temporary forced chunk for Create's check
        // and for ServerLevel's empty-dimension tick policy.
        boolean forced = testEntities && target.setChunkForced(exitChunk.x, exitChunk.z, true);
        if (forced) {
            helper.runAtTickTime(2390, () -> target.setChunkForced(exitChunk.x, exitChunk.z, false));
        }

        // Let Create finish processing both independent tracks before introducing the portal link.
        helper.runAfterDelay(8, () -> {
            PortalLinkManager manager = AeroPortals.links();
            PortalLinkManager.PortalPair pair = manager.createPair(
                    door(a, ENTRY_OUT, shortApproach ? 7 : 1), door(b, exitOut, shortApproach ? 7 : 1),
                    source.dimension(), target.dimension());
            PortalTrackProvider provider = PortalTrackProvider.REGISTRY.get(ModBlocks.PORTAL_FRAME.get());
            PortalTrackProvider.Exit exit = provider.findExit(source, new BlockFace(a, ENTRY_OUT.getOpposite()));
            helper.assertTrue(exit != null && exit.level() == target && exit.face().getPos().equals(b)
                            && exit.face().getFace() == exitOut.getOpposite(),
                    "provider must select the actual target rail and Create's inward-facing BlockFace");
            helper.startSequence().thenWaitUntil(() -> {
                if (testEntities) {
                    helper.assertTrue(CarriageEntityHandler.isActiveChunk(source, a)
                                    && CarriageEntityHandler.isActiveChunk(target, b)
                                    && CarriageEntityHandler.isActiveChunk(source, a.relative(ENTRY_OUT, 16))
                                    && CarriageEntityHandler.isActiveChunk(source, a.relative(ENTRY_OUT, -16))
                                    && CarriageEntityHandler.isActiveChunk(target, b.relative(exitOut, 16))
                                    && CarriageEntityHandler.isActiveChunk(target, b.relative(exitOut, -16)),
                            "Create requires entity-ticking chunks at the two track mouths"
                                    + " [" + tickingState(source, a) + "; " + tickingState(target, b) + "]");
                }
                assertBound(helper, source, a, target, b);
                assertBound(helper, target, b, source, a);
                requirePortalEdge(helper, source, a, target, b);
            }).thenExecute(() -> {
                try {
                    assertBound(helper, source, a, target, b);
                    assertBound(helper, target, b, source, a);
                    assertions.accept(rails);
                    manager.removePair(pair.pairId());
                    helper.assertTrue(portalEdge(source, a, target, b) == null && portalEdge(target, b, source, a) == null,
                            "unlink must remove both directions of the native cross-dimensional graph edge");
                    helper.assertTrue(shape(source, a) == TrackShape.ZO && shape(target, b) == straight(exitOut),
                            "unlink must preserve both pre-existing rails as normal straight tracks");
                    helper.succeed();
                } finally {
                    manager.removePair(pair.pairId());
                    clearApproach(source, a, ENTRY_OUT);
                    clearApproach(target, b, exitOut);
                    if (shortApproach) {
                        clearApproach(source, a.south(7).below(), Direction.SOUTH);
                        clearApproach(target, b.south(7).east(), Direction.SOUTH);
                    }
                    if (extraRailInside) {
                        source.setBlockAndUpdate(insideA, Blocks.AIR.defaultBlockState());
                        target.setBlockAndUpdate(insideB, Blocks.AIR.defaultBlockState());
                    }
                    if (testEntities) {
                        ticketApproach(source, a, ENTRY_OUT, false);
                        ticketApproach(target, b, exitOut, false);
                    }
                    if (forced) {
                        target.setChunkForced(exitChunk.x, exitChunk.z, false);
                    }
                }
            });
        });
    }

    private static TrainHandoff.Restore requireHandoff(GameTestHelper helper, List<Packet<?>> received,
                                                        CarriageContraptionEntity target) {
        var packet = received.stream().filter(ClientboundCustomPayloadPacket.class::isInstance)
                .map(ClientboundCustomPayloadPacket.class::cast).map(ClientboundCustomPayloadPacket::payload)
                .filter(TrainHandoff.Restore.class::isInstance).map(TrainHandoff.Restore.class::cast)
                .findFirst().orElse(null);
        helper.assertTrue(packet != null && packet.entityId() == target.getId() && packet.train().equals(target.trainId)
                        && packet.carriageIndex() == target.carriageIndex,
                "client must receive a request for the exact destination carriage");
        var buffer = new net.minecraft.network.FriendlyByteBuf(io.netty.buffer.Unpooled.buffer());
        try {
            TrainHandoff.Restore.CODEC.encode(buffer, packet);
            var decoded = TrainHandoff.Restore.CODEC.decode(buffer);
            helper.assertTrue(packet.equals(decoded) && decoded.aligned(target),
                    "the wire format must preserve the physical carriage anchor, deck or seat and exact cab");
            var ready = new TrainHandoff.Ready(decoded.transfer());
            TrainHandoff.Ready.CODEC.encode(buffer, ready);
            helper.assertTrue(ready.equals(TrainHandoff.Ready.CODEC.decode(buffer)) && !buffer.isReadable(),
                    "the confirmation must identify the same handoff after network decoding");
            return decoded;
        } finally {
            buffer.release();
        }
    }

    private static Carriage approachingCarriage(GraphHop hop, int spacing) {
        return approachingCarriage(hop, spacing, false);
    }

    private static Carriage approachingCarriage(GraphHop hop, int spacing, boolean mixedBogeys) {
        TrackEdge approach = incoming(hop);
        var bogey = AllBlocks.SMALL_BOGEY.get();
        double wheelSpacing = bogey.getWheelPointSpacing();
        double lead = approach.getLength() - 0.5;
        TravellingPoint frontLeading = point(approach, lead);
        TravellingPoint frontTrailing = point(approach, lead);
        TravellingPoint rearLeading = point(approach, lead);
        TravellingPoint rearTrailing = point(approach, lead);
        frontTrailing.travel(hop.graph(), -wheelSpacing, frontTrailing.random());
        rearLeading.travel(hop.graph(), -spacing, rearLeading.random());
        rearTrailing.travel(hop.graph(), -spacing - wheelSpacing, rearTrailing.random());
        Carriage carriage = new Carriage(new CarriageBogey(bogey, false, new CompoundTag(), frontLeading, frontTrailing),
                new CarriageBogey(mixedBogeys ? AllBlocks.LARGE_BOGEY.get() : bogey, false,
                        new CompoundTag(), rearLeading, rearTrailing), spacing);
        Train train = new Train(UUID.randomUUID(), UUID.randomUUID(), hop.graph(), List.of(carriage), List.of(), true, 0);
        carriage.setTrain(train);
        return carriage;
    }

    private static Carriage.DimensionalCarriageEntity sideNear(Carriage carriage, BlockPos mouth) {
        Vec3 center = Vec3.atCenterOf(mouth);
        return java.util.stream.Stream.concat(carriage.getPresentDimensions().stream(),
                        java.util.stream.Stream.of(CarriageSlots.REAR))
                .map(carriage::getDimensionalIfPresent).filter(java.util.Objects::nonNull)
                .min(Comparator.comparingDouble(d -> d.positionAnchor == null
                        ? Double.POSITIVE_INFINITY : d.positionAnchor.distanceToSqr(center))).orElseThrow();
    }

    private static void assertCarriageAcross(GameTestHelper helper, Rails rails) {
        GraphHop hop = requirePortalEdge(helper, rails.source(), rails.entry(), rails.target(), rails.exit());
        int spacing = 6;
        Carriage carriage = approachingCarriage(hop, spacing);
        Train train = carriage.train;
        var frontTrailing = carriage.leadingBogey().trailing();
        var rearLeading = carriage.trailingBogey().leading();
        double wheelSpacing = AllBlocks.SMALL_BOGEY.get().getWheelPointSpacing();
        try {
            carriage.setContraption(rails.source(), carriageBody(spacing));
            double advance = wheelSpacing + 1.25;
            train.speed = advance;
            carriage.travel(rails.source(), hop.graph(), advance, null, null, 0);
            helper.assertTrue(frontTrailing.node1.getLocation().dimension.equals(rails.target().dimension())
                            && rearLeading.node1.getLocation().dimension.equals(rails.source().dimension()),
                    "front and rear bogeys must occupy opposite dimensions during native Create travel");
            var entry = sideNear(carriage, rails.entry());
            var exit = sideNear(carriage, rails.exit());
            helper.assertTrue(entry != null && exit != null && entry != exit, "Create must have a dimensional carriage at each mouth");
            assertAnchors(helper, entry, ENTRY_OUT.getOpposite(), spacing);
            assertAnchors(helper, exit, rails.exitOut(), spacing);
            boolean sourceTicking = CarriageEntityHandler.isActiveChunk(
                    rails.source(), BlockPos.containing(entry.positionAnchor));
            boolean targetTicking = CarriageEntityHandler.isActiveChunk(
                    rails.target(), BlockPos.containing(exit.positionAnchor));
            helper.assertTrue(sourceTicking && targetTicking, "fixture must keep both carriage anchor chunks ticking"
                    + " [source=" + sourceTicking + ", target=" + targetTicking + "]");
            carriage.manageEntities(rails.source());
            var entryEntity = entry.entity.get();
            var exitEntity = exit.entity.get();
            helper.assertTrue(entryEntity != null && exitEntity != null && entryEntity != exitEntity
                            && rails.source().getEntity(entryEntity.getUUID()) == entryEntity
                            && rails.target().getEntity(exitEntity.getUUID()) == exitEntity
                            && entryEntity.level() == rails.source() && exitEntity.level() == rails.target(),
                    "Create must spawn the two local carriage entities without generic teleportation"
                            + " [source=" + entryEntity + ", exit=" + exitEntity + ", invalid=" + train.invalid + "]");
            helper.assertTrue(entryEntity.getContraption() instanceof CarriageContraption entryBody && !entryBody.notInPortal()
                            && exitEntity.getContraption() instanceof CarriageContraption exitBody && !exitBody.notInPortal(),
                    "Create's original carriage cutoff must be active on both sides");
            if (rails.source() == rails.target()) {
                helper.assertTrue(CarriageSlots.tracked(rails.source(), entryEntity)
                                && CarriageSlots.tracked(rails.source(), exitEntity)
                                && CarriageSlots.clientSlot(carriage, entryEntity) == entry
                                && CarriageSlots.clientSlot(carriage, exitEntity) == exit,
                        "both real entities in a live same-world split must keep their own slot");
                helper.assertTrue(train.getPresentDimensions().equals(List.of(rails.source().dimension())),
                        "side slots are not real dimensions in train status");
                helper.assertTrue(CreateCompat.isTrainOrPassenger(entryEntity) && CreateCompat.isTrainOrPassenger(exitEntity),
                        "both local entities must bypass generic teleportation");
                for (int i = 0; i <= spacing; i++) {
                    BlockPos block = new BlockPos(-i, 0, 0);
                    boolean here = !entryEntity.getContraption().isHiddenInPortal(block);
                    boolean there = !exitEntity.getContraption().isHiddenInPortal(block);
                    helper.assertTrue(here != there && here == (i >= 2),
                            "the leading and trailing floor slices must be complementary at " + block);
                }
                var palette = new DimensionPalette();
                var saved = carriage.write(palette, rails.source().registryAccess());
                var restored = Carriage.read(saved, rails.source().registryAccess(), hop.graph(), palette);
                restored.setTrain(train);
                restored.updateContraptionAnchors();
                var restoredEntry = sideNear(restored, rails.entry());
                var restoredExit = sideNear(restored, rails.exit());
                helper.assertTrue(restoredEntry != restoredExit && restoredEntry.pivot.equals(entry.pivot)
                                && restoredExit.pivot.equals(exit.pivot),
                        "a carriage saved astride one portal needs both pivots on reload");
            }
            helper.assertTrue(!train.invalid, "Create must retain a valid train while the carriage spans the portal");
        } finally {
            carriage.forEachPresentEntity(CarriageContraptionEntity::discard);
        }
    }

    private static CarriageContraption carriageBody(int spacing) {
        CarriageContraption body = new CarriageContraption(Direction.WEST);
        body.anchor = BlockPos.ZERO;
        // Rotating contraptions use a swept horizontal bounding box in Create.
        body.bounds = new AABB(-spacing, 0, -spacing, spacing + 1, 1, spacing + 1);
        for (int i = 0; i <= spacing; i++) {
            BlockPos pos = new BlockPos(-i, 0, 0);
            body.getBlocks().put(pos, new StructureBlockInfo(pos, Blocks.OAK_PLANKS.defaultBlockState(), null));
        }
        return body;
    }

    private static void assertAnchors(GameTestHelper helper, Carriage.DimensionalCarriageEntity side,
                                      Direction forward, int spacing) {
        Vec3 leading = side.leadingAnchor();
        Vec3 trailing = side.trailingAnchor();
        helper.assertTrue(leading != null && trailing != null && side.positionAnchor != null,
                "each native carriage side must have its own position and two rotation anchors");
        Vec3 direction = leading.subtract(trailing);
        helper.assertTrue(direction.normalize().dot(Vec3.atLowerCornerOf(forward.getNormal())) > 0.999,
                "carriage yaw on this side must follow its local track");
        helper.assertTrue(Math.abs(direction.length() - spacing) < 0.5,
                "anchor separation must remain close to the carriage's bogey spacing");
    }

    private static TravellingPoint point(TrackEdge edge, double position) {
        return new TravellingPoint(edge.node1, edge.node2, edge, position, false);
    }

    private static void assertTravels(GameTestHelper helper, GraphHop hop) {
        TrackEdge approach = incoming(hop);
        TravellingPoint point = point(approach, approach.getLength() - 0.5);
        double traversed = point.travel(hop.graph(), 1, point.random());
        var destination = hop.portal().node2.getLocation().dimension;
        helper.assertTrue(Math.abs(traversed - 1.0) < 1.0e-6
                        && point.node1 == hop.portal().node2 && Math.abs(point.position - 0.5) < 1.0e-6
                        && point.node1.getLocation().dimension.equals(destination)
                        && point.node2.getLocation().dimension.equals(destination),
                "Create's travelling point must cross the zero-length edge and continue on the exit rail");
    }

    private static TrackEdge incoming(GraphHop hop) {
        TrackEdge out = hop.graph().getConnectionsFrom(hop.portal().node1).values().stream()
                .filter(edge -> !edge.isInterDimensional()).findFirst().orElseThrow();
        return hop.graph().getConnectionsFrom(out.node2).get(out.node1);
    }

    private static GraphHop restoredHop(GameTestHelper helper, TrackGraph graph, TrackEdge original) {
        var from = graph.locateNode(original.node1.getLocation());
        var to = graph.locateNode(original.node2.getLocation());
        helper.assertTrue(from != null && to != null, "dimension palette and portal node positions must survive load");
        TrackEdge edge = graph.getConnectionsFrom(from).get(to);
        helper.assertTrue(edge != null && edge.isInterDimensional() && edge.getLength() == 0,
                "the restored graph must have the same directed cross-dimensional portal edge");
        return new GraphHop(graph, edge);
    }

    private static GraphHop requirePortalEdge(GameTestHelper helper, ServerLevel from, BlockPos a, ServerLevel to, BlockPos b) {
        GraphHop hop = portalEdge(from, a, to, b);
        helper.assertTrue(hop != null && hop.portal().getLength() == 0,
                "Create must build its native zero-length cross-dimensional portal edge");
        return hop;
    }

    private static GraphHop portalEdge(ServerLevel from, BlockPos a, ServerLevel to, BlockPos b) {
        for (TrackGraph graph : Create.RAILWAYS.trackNetworks.values()) {
            for (var position : graph.getNodes()) {
                if (!position.dimension.equals(from.dimension())
                        || position.getLocation().distanceToSqr(Vec3.atCenterOf(a)) > 4) {
                    continue;
                }
                for (TrackEdge edge : graph.getConnectionsFrom(graph.locateNode(position)).values()) {
                    var destination = edge.node2.getLocation();
                    if (edge.isInterDimensional() && destination.dimension.equals(to.dimension())
                            && destination.getLocation().distanceToSqr(Vec3.atCenterOf(b)) <= 4) {
                        return new GraphHop(graph, edge);
                    }
                }
            }
        }
        return null;
    }

    private static void assertBound(GameTestHelper helper, ServerLevel origin, BlockPos from,
                                    ServerLevel destination, BlockPos to) {
        helper.assertTrue(origin.getBlockEntity(from) instanceof TrackBlockEntity track
                        && track.boundLocation != null
                        && track.boundLocation.getFirst().equals(destination.dimension())
                        && track.boundLocation.getSecond().equals(to),
                "Create did not bind " + origin.dimension().location() + " rail to the other AeroPortal mouth");
    }

    private static PortalEndpoint door(BlockPos rail, Direction outward) {
        return door(rail, outward, 1);
    }

    private static PortalEndpoint door(BlockPos rail, Direction outward, int size) {
        Vector3d width = new Vector3d(outward.getStepZ(), 0, -outward.getStepX());
        Vector3d origin = new Vector3d(rail.getX() + 0.5, rail.getY(), rail.getZ() + 0.5)
                .add(-outward.getStepX(), 0, -outward.getStepZ()).fma(-0.5 * size, width);
        return PortalEndpoint.world(origin, width, new Vector3d(0, 1, 0), size, Math.max(size, 3));
    }

    private static void placeApproach(ServerLevel level, BlockPos pos, Direction outward) {
        for (int i = 0; i < APPROACH_LENGTH; i++) {
            BlockPos rail = pos.relative(outward, i);
            placeRail(level, rail, outward);
        }
    }

    private static void placeRail(ServerLevel level, BlockPos pos, Direction axis) {
        level.setBlockAndUpdate(pos.below(), Blocks.STONE.defaultBlockState());
        level.setBlockAndUpdate(pos, AllBlocks.TRACK.getDefaultState().setValue(TrackBlock.SHAPE, straight(axis)));
    }

    private static void clearApproach(ServerLevel level, BlockPos pos, Direction outward) {
        for (int i = 0; i < APPROACH_LENGTH; i++) {
            level.setBlockAndUpdate(pos.relative(outward, i), Blocks.AIR.defaultBlockState());
        }
    }

    private static TrackShape shape(ServerLevel level, BlockPos pos) {
        return level.getBlockState(pos).getOptionalValue(TrackBlock.SHAPE).orElse(null);
    }

    private static TrackShape straight(Direction direction) {
        return direction.getAxis() == Direction.Axis.X ? TrackShape.XO : TrackShape.ZO;
    }

    private static String tickingState(ServerLevel level, BlockPos pos) {
        long chunk = ChunkPos.asLong(pos);
        return level.dimension().location() + " entities=" + level.areEntitiesLoaded(chunk)
                + " canTick=" + level.isNaturalSpawningAllowed(pos)
                + " tickingRange=" + level.getChunkSource().chunkMap.getDistanceManager().inEntityTickingRange(chunk);
    }

    private static void ticketApproach(ServerLevel level, BlockPos pos, Direction axis, boolean add) {
        for (int offset : new int[]{-16, 0, 16}) {
            ChunkPos chunk = new ChunkPos(pos.relative(axis, offset));
            if (add) {
                level.getChunkSource().addRegionTicket(CARRIAGE_TICKING, chunk, 2, pos);
            } else {
                level.getChunkSource().removeRegionTicket(CARRIAGE_TICKING, chunk, 2, pos);
            }
        }
    }
}
