package com.aeroportal.compat.create.bridge;

import com.aeroportal.AeroPortals;
import com.aeroportal.compat.IpCompat;
import com.aeroportal.compat.create.PortalRailLayout;
import com.aeroportal.compat.create.PortalRailLayout.Crossing;
import com.aeroportal.compat.create.PortalRailLayout.Mouth;
import com.aeroportal.compat.create.PortalRailLayout.RailPosition;
import com.aeroportal.portal.PortalLink;
import com.simibubi.create.api.contraption.train.PortalTrackProvider;
import com.simibubi.create.content.trains.graph.TrackNodeLocation.DiscoveredLocation;
import com.simibubi.create.content.trains.track.TrackBlock;
import com.simibubi.create.content.trains.track.TrackBlockEntity;
import com.simibubi.create.content.trains.track.TrackShape;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.createmod.catnip.data.Pair;
import net.createmod.catnip.math.BlockFace;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.level.ChunkEvent;
import org.jetbrains.annotations.Nullable;

/** AeroPortal's virtual track mouth. Create still owns the graph, train, carriages, and seats. */
public final class CreateRailPortals implements PortalTrackProvider {
    public static final CreateRailPortals INSTANCE = new CreateRailPortals();
    /** Safety limit for a client that never finishes loading the destination dimension. */
    private static final String BINDING = "AeroPortalTrackBinding";
    private static final ThreadLocal<Attempt> CONNECTING = new ThreadLocal<>();
    private static final ThreadLocal<Restore> RESTORING = new ThreadLocal<>();

    private volatile MinecraftServer server;
    private boolean registered;
    private Map<RailPosition, Crossing> crossings = Map.of();
    private Map<RailChunk, List<RailPosition>> mouthsByChunk = Map.of();
    private final Set<RailPosition> pending = new HashSet<>();

    private record RailChunk(ResourceKey<Level> dimension, long pos) {
        RailChunk(RailPosition rail) {
            this(rail.dimension(), new ChunkPos(rail.pos()).toLong());
        }
    }

    public record Attempt(ServerLevel source, Mouth entry, Exit exit, Crossing crossing,
                          BlockState beforeEntry, BlockState beforeExit) {
        public boolean includes(LevelAccessor level, BlockPos pos) {
            return (level == source && pos.equals(entry.rail().pos()))
                    || (level == exit.level() && pos.equals(exit.face().getPos()));
        }
    }

    private record Restore(ServerLevel level, TrackBlockEntity track, BlockState state,
                           Collection<DiscoveredLocation> connections) {
    }

    private CreateRailPortals() {
    }

    private void start(MinecraftServer newServer) {
        if (!registered) {
            NeoForge.EVENT_BUS.addListener(this::onChunkLoad);
            registered = true;
        }
        server = newServer;
    }

    void stop() {
        server = null;
        crossings = Map.of();
        mouthsByChunk = Map.of();
        pending.clear();
    }

    void linksChanged(MinecraftServer changedServer) {
        if (AeroPortals.links() == null) return;
        if (server != changedServer) start(changedServer);
        Map<RailPosition, Crossing> previous = crossings;
        crossings = IpCompat.pipelineDelegated() ? Map.of() : index(AeroPortals.links().all());
        Map<RailChunk, List<RailPosition>> chunks = new HashMap<>();
        for (var entry : crossings.entrySet()) {
            RailPosition rail = entry.getKey();
            RailChunk outer = new RailChunk(rail);
            chunks.computeIfAbsent(outer, ignored -> new ArrayList<>()).add(rail);
            BlockPos inside = rail.pos().relative(entry.getValue().at(rail).towardPortal());
            RailChunk inner = new RailChunk(rail.dimension(), ChunkPos.asLong(inside));
            if (!inner.equals(outer)) {
                chunks.computeIfAbsent(inner, ignored -> new ArrayList<>()).add(rail);
            }
        }
        mouthsByChunk = chunks;

        // Loaded mouths are reconciled on the next server tick. Unloaded mouths
        // are discovered from their own persisted binding tag on ChunkEvent.Load.
        for (RailPosition old : previous.keySet()) {
            if (!crossings.containsKey(old)) pending.add(old);
        }
        for (var entry : crossings.entrySet()) {
            if (!entry.getValue().equals(previous.get(entry.getKey()))) {
                pending.add(entry.getKey());
            }
        }
    }

    private static Map<RailPosition, Crossing> index(Collection<PortalLink> links) {
        Map<UUID, List<PortalLink>> pairs = new HashMap<>();
        for (PortalLink link : links) {
            pairs.computeIfAbsent(link.pairId(), ignored -> new ArrayList<>()).add(link);
        }
        Map<RailPosition, List<Crossing>> candidates = new HashMap<>();
        for (List<PortalLink> pair : pairs.values()) {
            if (pair.size() != 2) {
                continue;
            }
            PortalLink a = pair.getFirst();
            PortalLink b = pair.getLast();
            if (!a.a().equals(b.b()) || !a.b().equals(b.a())
                    || !a.dimA().equals(b.dimB()) || !a.dimB().equals(b.dimA())) {
                continue;
            }
            for (Crossing crossing : PortalRailLayout.between(a)) {
                candidates.computeIfAbsent(crossing.first().rail(), ignored -> new ArrayList<>()).add(crossing);
                candidates.computeIfAbsent(crossing.second().rail(), ignored -> new ArrayList<>()).add(crossing);
            }
        }
        Map<RailPosition, Crossing> result = new HashMap<>();
        for (var entry : candidates.entrySet()) {
            if (entry.getValue().size() != 1) {
                continue;
            }
            Crossing only = entry.getValue().getFirst();
            if (candidates.get(only.other(entry.getKey()).rail()).size() == 1) {
                result.put(entry.getKey(), only);
            }
        }
        return result;
    }

    private void onChunkLoad(ChunkEvent.Load event) {
        if (event.getLevel() instanceof ServerLevel level && level.getServer() == server
                && event.getChunk() instanceof LevelChunk chunk) {
            level.getServer().execute(() -> queueChunk(level, chunk));
        }
    }

    private void queueChunk(ServerLevel level, LevelChunk chunk) {
        if (level.getServer() != server) {
            return;
        }
        pending.addAll(mouthsByChunk.getOrDefault(new RailChunk(level.dimension(), chunk.getPos().toLong()), List.of()));
        for (BlockEntity blockEntity : chunk.getBlockEntities().values()) {
            if (blockEntity instanceof TrackBlockEntity track && isManaged(track)) {
                pending.add(new RailPosition(level.dimension(), track.getBlockPos()));
            }
        }
    }

    void tick(MinecraftServer tickingServer) {
        // AeroPortals creates its link manager after the bridge's server-start callback.
        if (server != tickingServer) linksChanged(tickingServer);
        if (server != tickingServer || IpCompat.pipelineDelegated()) return;
        if (pending.isEmpty()) {
            return;
        }
        List<RailPosition> work = new ArrayList<>(pending);
        pending.clear();
        for (RailPosition rail : work) {
            ServerLevel level = server.getLevel(rail.dimension());
            if (level == null || !level.hasChunkAt(rail.pos())) {
                continue;
            }
            Crossing crossing = crossings.get(rail);
            if (level.getBlockEntity(rail.pos()) instanceof TrackBlockEntity track && isManaged(track)) {
                Pair<ResourceKey<Level>, BlockPos> binding = track.boundLocation;
                UUID pairId = bindingData(track).getUUID("pair");
                RailPosition peer = binding == null ? rail : new RailPosition(binding.getFirst(), binding.getSecond());
                // Leave legacy same-level bindings outside the scope of this adapter.
                if (binding != null && rail.dimension().equals(peer.dimension())) continue;
                if (crossing != null && crossing.pairId().equals(pairId) && crossing.other(rail).rail().equals(peer)
                        && stillFacesMouth(track, crossing.at(rail))) {
                    ServerLevel otherLevel = server.getLevel(peer.dimension());
                    // Reading back a healthy, previously bound rail should not wake an unloaded peer.
                    if (otherLevel != null && !otherLevel.hasChunkAt(peer.pos())) {
                        continue;
                    }
                    TrackBlockEntity otherTrack = ownedTrack(peer, rail, pairId);
                    if (otherTrack != null && stillFacesMouth(otherTrack, crossing.other(rail))) {
                        continue;
                    }
                }
                disconnect(rail, peer, pairId);
            }
            BlockState state = level.getBlockState(rail.pos());
            if (crossing != null && state.getBlock() instanceof TrackBlock
                    && state.getValue(TrackBlock.SHAPE).isPortal()) {
                state = recoverInterruptedMouth(level, rail, crossing, state);
            }
            if (crossing != null && straightAxis(state) == crossing.at(rail).towardPortal().getAxis()) {
                level.scheduleTick(rail.pos(), state.getBlock(), 1);
            }
        }
    }

    // A crash during Create's first setBlock can persist the portal shape without a
    // binding. Only retry when the opposite mouth across this same cell proves ownership.
    private BlockState recoverInterruptedMouth(ServerLevel level, RailPosition rail, Crossing crossing,
                                               BlockState state) {
        Direction inward = crossing.at(rail).towardPortal();
        BlockPos pos = rail.pos();
        TrackShape axis = inward.getAxis() == Direction.Axis.X ? TrackShape.XO : TrackShape.ZO;
        if (state.getValue(TrackBlock.SHAPE) != TrackShape.asPortal(inward)
                || !(level.getBlockEntity(pos) instanceof TrackBlockEntity track)
                || track.boundLocation != null || isManaged(track) || !track.getConnections().isEmpty()
                || level.getBlockState(pos.relative(inward)).getOptionalValue(TrackBlock.SHAPE).orElse(null) != axis) {
            return state;
        }
        var opposite = new RailPosition(rail.dimension(), pos.relative(inward, 2));
        var known = crossings.get(opposite);
        if (known == null || !known.pairId().equals(crossing.pairId())
                || known.at(opposite).towardPortal() != inward.getOpposite()) {
            return state;
        }
        var owner = ownedTrack(opposite, known.other(opposite).rail(), crossing.pairId());
        if (owner == null || !stillFacesMouth(owner, known.at(opposite))) {
            return state;
        }
        BlockState straight = state.setValue(TrackBlock.SHAPE, axis).setValue(TrackBlock.HAS_BE, false);
        if (prepare(level, pos, straight) != null) {
            level.setBlockAndUpdate(pos, straight);
        }
        return level.getBlockState(pos);
    }

    @Override
    @Nullable
    public Exit findExit(ServerLevel source, BlockFace entry) {
        Attempt attempt = CONNECTING.get();
        return attempt != null && attempt.source() == source && attempt.entry().rail().pos().equals(entry.getPos())
                && attempt.entry().towardPortal() == entry.getFace() ? attempt.exit() : null;
    }

    @Nullable
    private Attempt prepare(ServerLevel source, BlockPos pos, BlockState state) {
        if (source.getServer() != server || IpCompat.pipelineDelegated()) {
            return null;
        }
        RailPosition rail = new RailPosition(source.dimension(), pos);
        Crossing crossing = crossings.get(rail);
        Direction.Axis axis = straightAxis(state);
        if (crossing == null || axis == null || axis != crossing.at(rail).towardPortal().getAxis()) {
            return null;
        }
        Mouth entry = crossing.at(rail);
        for (Direction direction : List.of(entry.towardPortal(), entry.towardPortal().getOpposite())) {
            BlockState adjacent = source.getBlockState(pos.relative(direction));
            if (PortalTrackProvider.isSupportedPortal(adjacent)) {
                return null;
            }
        }

        Mouth other = crossing.other(rail);
        ServerLevel target = server.getLevel(other.rail().dimension());
        BlockPos exitPos = other.rail().pos();
        if (target == null || !target.isInWorldBounds(exitPos)) {
            return null;
        }
        // At this point the source is a real straight rail. Native binding needs access to the exit
        // even if its chunk was unloaded after the linked portal was built.
        BlockState exitState = target.getBlockState(exitPos);
        if (!exitState.isAir() && (straightAxis(exitState) != other.towardPortal().getAxis()
                || target.getBlockEntity(exitPos) instanceof TrackBlockEntity track && track.boundLocation != null)) {
            return null;
        }
        return new Attempt(source, entry, new Exit(target, new BlockFace(exitPos, other.towardPortal())),
                crossing, state, exitState);
    }

    public void connect(ServerLevel level, BlockPos pos, BlockState state, Runnable nativeConnect) {
        Attempt attempt = CONNECTING.get() == null ? prepare(level, pos, state) : null;
        if (attempt == null) {
            nativeConnect.run();
            return;
        }

        CONNECTING.set(attempt);
        try {
            nativeConnect.run();
        } finally {
            CONNECTING.remove();
            finish(attempt);
        }
    }

    boolean isKnownMouth(ServerLevel level, BlockPos pos, Direction towardPortal) {
        if (level.getServer() != server) {
            return false;
        }
        RailPosition rail = new RailPosition(level.dimension(), pos);
        Crossing crossing = crossings.get(rail);
        return crossing != null && crossing.at(rail).towardPortal() == towardPortal;
    }

    @Nullable
    public static Attempt connecting() {
        return CONNECTING.get();
    }

    private void finish(Attempt attempt) {
        RailPosition first = attempt.entry().rail();
        RailPosition second = attempt.crossing().other(first).rail();
        UUID pairId = attempt.crossing().pairId();
        boolean a = mark(first, second, pairId, attempt.beforeEntry());
        boolean b = mark(second, first, pairId, attempt.beforeExit());
        if (a && b) {
            pending.add(first);
            pending.add(second);
        } else if (a || b) {
            disconnect(first, second, pairId);
        }
    }

    private boolean mark(RailPosition rail, RailPosition peer, UUID pairId, BlockState original) {
        TrackBlockEntity track = track(rail);
        if (track == null || !boundTo(track, peer)) {
            return false;
        }
        CompoundTag tag = new CompoundTag();
        tag.putUUID("pair", pairId);
        tag.putBoolean("generated", original.isAir());
        tag.putBoolean("hadBlockEntity", original.getOptionalValue(TrackBlock.HAS_BE).orElse(false));
        track.getPersistentData().put(BINDING, tag);
        track.setChanged();
        track.sendData();
        return true;
    }

    public void onRailRemoved(TrackBlockEntity track) {
        if (track.getLevel() instanceof ServerLevel level && level.getServer() == server && track.boundLocation != null) {
            pending.add(new RailPosition(track.boundLocation.getFirst(), track.boundLocation.getSecond()));
        }
    }

    private void disconnect(RailPosition a, RailPosition b, UUID pairId) {
        if (a.equals(b)) {
            TrackBlockEntity track = track(a);
            if (track != null && isManaged(track) && bindingData(track).getUUID("pair").equals(pairId)) {
                Restore restore = capture(track);
                clear(track);
                restore(restore);
            }
            return;
        }
        TrackBlockEntity first = ownedTrack(a, b, pairId);
        TrackBlockEntity second = ownedTrack(b, a, pairId);
        Restore restoreA = first == null ? null : capture(first);
        Restore restoreB = second == null ? null : capture(second);
        if (first != null) {
            clear(first);
        }
        if (second != null) {
            clear(second);
        }
        if (restoreA != null) {
            restore(restoreA);
        }
        if (restoreB != null) {
            restore(restoreB);
        }
    }

    private static Restore capture(TrackBlockEntity track) {
        ServerLevel level = (ServerLevel) track.getLevel();
        BlockPos pos = track.getBlockPos();
        BlockState state = level.getBlockState(pos);
        TrackBlock block = (TrackBlock) state.getBlock();
        Collection<DiscoveredLocation> oldConnections = block.getConnected(level, pos, state, false, null);
        TrackShape shape = state.getValue(TrackBlock.SHAPE);
        if (!shape.isPortal()) {
            return new Restore(level, track, state, oldConnections);
        }
        CompoundTag tag = bindingData(track);
        boolean hasCurves = !track.getConnections().isEmpty();
        BlockState restored = Blocks.AIR.defaultBlockState();
        if (!tag.getBoolean("generated") || hasCurves) {
            Direction.Axis axis = shape.getAxes().getFirst().x == 0
                    ? Direction.Axis.Z : Direction.Axis.X;
            restored = state.setValue(TrackBlock.SHAPE, axis == Direction.Axis.X ? TrackShape.XO : TrackShape.ZO)
                    .setValue(TrackBlock.HAS_BE, tag.getBoolean("hadBlockEntity") || hasCurves);
        }
        return new Restore(level, track, restored, oldConnections);
    }

    private static void clear(TrackBlockEntity track) {
        track.boundLocation = null;
        track.getPersistentData().remove(BINDING);
        track.setChanged();
    }

    private static void restore(Restore restore) {
        BlockPos pos = restore.track().getBlockPos();
        Restore outer = RESTORING.get();
        RESTORING.set(restore);
        try {
            restore.level().setBlockAndUpdate(pos, restore.state());
        } finally {
            if (outer == null) {
                RESTORING.remove();
            } else {
                RESTORING.set(outer);
            }
        }
        if (restore.level().getBlockEntity(pos) == restore.track()) {
            restore.track().sendData();
        }
    }

    @Nullable
    public static Collection<DiscoveredLocation> oldConnections(LevelAccessor level, BlockPos pos) {
        Restore restoring = RESTORING.get();
        return restoring != null && level == restoring.level() && pos.equals(restoring.track().getBlockPos())
                ? restoring.connections() : null;
    }

    @Nullable
    private TrackBlockEntity ownedTrack(RailPosition pos, RailPosition peer, UUID pairId) {
        TrackBlockEntity track = track(pos);
        return track != null && isManaged(track) && bindingData(track).getUUID("pair").equals(pairId)
                && boundTo(track, peer) ? track : null;
    }

    @Nullable
    private TrackBlockEntity track(RailPosition rail) {
        ServerLevel level = server.getLevel(rail.dimension());
        return level != null && level.getBlockEntity(rail.pos()) instanceof TrackBlockEntity track ? track : null;
    }

    private static boolean stillFacesMouth(TrackBlockEntity track, Mouth mouth) {
        return track.getBlockState().getOptionalValue(TrackBlock.SHAPE).orElse(null)
                == TrackShape.asPortal(mouth.towardPortal());
    }

    private static boolean boundTo(TrackBlockEntity track, RailPosition peer) {
        return track.boundLocation != null && track.boundLocation.getFirst().equals(peer.dimension())
                && track.boundLocation.getSecond().equals(peer.pos());
    }

    public static boolean isManaged(TrackBlockEntity track) {
        return track.getPersistentData().contains(BINDING, Tag.TAG_COMPOUND) && bindingData(track).hasUUID("pair");
    }

    private static CompoundTag bindingData(TrackBlockEntity track) {
        return track.getPersistentData().getCompound(BINDING);
    }

    @Nullable
    private static Direction.Axis straightAxis(BlockState state) {
        if (!(state.getBlock() instanceof TrackBlock)) {
            return null;
        }
        TrackShape shape = state.getValue(TrackBlock.SHAPE);
        return shape == TrackShape.XO ? Direction.Axis.X : shape == TrackShape.ZO ? Direction.Axis.Z : null;
    }
}
