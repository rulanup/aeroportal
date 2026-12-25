package com.aeroportal.compat.create.bridge;

import com.aeroportal.AeroPortals;
import com.aeroportal.compat.IpCompat;
import com.aeroportal.compat.create.PortalRailLayout;
import com.aeroportal.compat.create.PortalRailLayout.Crossing;
import com.aeroportal.compat.create.PortalRailLayout.Mouth;
import com.aeroportal.compat.create.PortalRailLayout.RailPosition;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.registry.ModBlocks;
import com.simibubi.create.api.contraption.train.PortalTrackProvider;
import com.simibubi.create.content.trains.entity.Carriage;
import com.simibubi.create.content.trains.entity.CarriageContraptionEntity;
import com.simibubi.create.content.trains.entity.Train;
import com.simibubi.create.content.trains.graph.TrackNodeLocation.DiscoveredLocation;
import com.simibubi.create.content.trains.track.TrackBlock;
import com.simibubi.create.content.trains.track.TrackBlockEntity;
import com.simibubi.create.content.trains.track.TrackPropagator;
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
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.level.ChunkEvent;
import org.jetbrains.annotations.Nullable;

/** AeroPortal's virtual track mouth. Create still owns the graph, train, carriages, and seats. */
public final class CreateRailPortals implements PortalTrackProvider {
    public static final CreateRailPortals INSTANCE = new CreateRailPortals();
    /** Safety limit for a client that never finishes loading the destination dimension. */
    public static final int HANDOFF_TIMEOUT_TICKS = 300;

    private static final String BINDING = "AeroPortalTrackBinding";
    private static final ThreadLocal<Attempt> CONNECTING = new ThreadLocal<>();
    private static final ThreadLocal<Restore> RESTORING = new ThreadLocal<>();

    private volatile MinecraftServer server;
    private StandingTrainRiders standingRiders;
    private TrainSeatTransfers seatedRiders;
    private boolean registered;
    private Map<RailPosition, Crossing> crossings = Map.of();
    private Map<RailChunk, List<RailPosition>> mouthsByChunk = Map.of();
    /** 门嘴区块及其 ±6 区块（96 格）邻域的 packed chunk 集合，按维度分表，仅 linksChanged 整体替换。 */
    private volatile Map<ResourceKey<Level>, it.unimi.dsi.fastutil.longs.LongOpenHashSet>
            standingMouthChunksByDim = Map.of();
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

    public void start(MinecraftServer newServer) {
        if (!registered) {
            PortalTrackProvider.REGISTRY.register(ModBlocks.PORTAL_FRAME.get(), this);
            NeoForge.EVENT_BUS.addListener(this::onChunkLoad);
            registered = true;
        }
        server = newServer;
        standingRiders = new StandingTrainRiders();
        seatedRiders = new TrainSeatTransfers();
        linksChanged(newServer);
    }

    public void stop(MinecraftServer stopping) {
        if (server == stopping) {
            CurvePortals.INSTANCE.clear();
            server = null;
            standingRiders = null;
            seatedRiders = null;
            crossings = Map.of();
            mouthsByChunk = Map.of();
            standingMouthChunksByDim = Map.of();
            pending.clear();
        }
    }

    public void linksChanged(MinecraftServer changedServer) {
        if (server != changedServer || AeroPortals.links() == null) {
            return;
        }
        CurvePortals.INSTANCE.linksChanged(server, IpCompat.pipelineDelegated() ? List.of() : AeroPortals.links().all());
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
        rebuildStandingMouthChunks();

        for (RailPortalSavedData.Binding bound : RailPortalSavedData.get(server).bindings()) {
            Crossing crossing = crossings.get(bound.first());
            if (crossing == null || !crossing.pairId().equals(bound.pairId())
                    || !crossing.other(bound.first()).rail().equals(bound.second())) {
                disconnect(bound.first(), bound.second(), bound.pairId());
            }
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
            if (blockEntity instanceof TrackBlockEntity track) {
                CurvePortals.INSTANCE.observe(track);
            }
            if (blockEntity instanceof TrackBlockEntity track && isManaged(track)) {
                pending.add(new RailPosition(level.dimension(), track.getBlockPos()));
            }
        }
    }

    boolean isArriving(UUID player) {
        return server != null && (standingRiders.isArriving(player) || seatedRiders.isArriving(player));
    }

    public boolean beginSeatTransfer(ServerLevel level, ServerPlayer player, CarriageContraptionEntity source, int index) {
        return server == level.getServer() && hasCrossings() && seatedRiders.begin(level, player, source, index);
    }

    @Nullable
    PortalLink directedLink(Mouth entry) {
        Crossing crossing = crossingAt(entry.rail());
        if (crossing == null) {
            return null;
        }
        return AeroPortals.links().all().stream()
                .filter(link -> link.pairId().equals(crossing.pairId())
                        && link.dimA().equals(entry.rail().dimension())
                        && (CurvePortals.INSTANCE.isDirection(link, entry)
                        || PortalRailLayout.between(link).stream().anyMatch(c -> c.first().equals(entry)
                                && c.second().equals(crossing.other(entry.rail())))))
                .findFirst().orElse(null);
    }

    public void registrationFailed(ServerLevel level, Carriage carriage, Carriage.DimensionalCarriageEntity side) {
        if (server == level.getServer() && seatedRiders != null) seatedRiders.rejected(level, carriage, side);
    }

    public void confirmArrival(ServerPlayer player, UUID transfer) {
        if (server != null && server == player.getServer()) {
            standingRiders.confirm(player, transfer);
            seatedRiders.confirm(player, transfer);
        }
    }

    public boolean waitingForRider(Train train) {
        return server != null && (standingRiders.waitingFor(train) || seatedRiders.waitingFor(train));
    }

    public boolean waitForPortal(Train train, Level level) {
        if (server == null || server != level.getServer() || !hasCrossings()) {
            return false;
        }
        return TrainPortalChunks.waitForExit(server, train)
                || standingRiders.waitingFor(train) || seatedRiders.waitingFor(train);
    }

    public void tick(MinecraftServer tickingServer) {
        if (server != tickingServer) {
            return;
        }
        CurvePortals.INSTANCE.tick();
        seatedRiders.tick();
        standingRiders.tick(server);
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
                if (crossing != null && crossing.pairId().equals(pairId) && crossing.other(rail).rail().equals(peer)
                        && stillFacesMouth(track, crossing.at(rail))) {
                    if (!PortalMouthTracks.repairInteriorBranch(level, crossing.at(rail))) {
                        pending.add(rail);
                    }
                    ServerLevel otherLevel = server.getLevel(peer.dimension());
                    // Reading back a healthy, previously bound rail should not wake an unloaded peer.
                    if (otherLevel != null && !otherLevel.hasChunkAt(peer.pos())) {
                        continue;
                    }
                    TrackBlockEntity otherTrack = ownedTrack(peer, rail, pairId);
                    if (otherTrack != null && stillFacesMouth(otherTrack, crossing.other(rail))) {
                        RailPortalSavedData.get(server).add(new RailPortalSavedData.Binding(pairId, rail, peer));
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
        if (attempt == null) {
            attempt = prepare(source, entry.getPos(), source.getBlockState(entry.getPos()));
        }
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
            if (!isProviderBlock(adjacent) && PortalTrackProvider.isSupportedPortal(adjacent)) {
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

    @Nullable
    public Direction pivotDirection(Carriage.DimensionalCarriageEntity side) {
        if (side.pivot == null) {
            return null;
        }
        Vec3 pivot = side.pivot.getLocation();
        if (server != null && server.isSameThread()) {
            ServerLevel level = server.getLevel(side.pivot.dimension);
            Mouth mouth = level == null ? null : boundMouth(level, pivot);
            return mouth == null ? null : mouth.towardPortal();
        }
        var entity = side.entity.get();
        if (entity == null || !entity.level().isClientSide()) {
            return null;
        }
        for (PortalLink link : com.aeroportal.client.ClientPortalCache.links()) {
            if (!link.dimA().equals(side.pivot.dimension)) {
                continue;
            }
            for (Crossing crossing : PortalRailLayout.between(link)) {
                Mouth mouth = crossing.first();
                BlockPos pos = mouth.rail().pos();
                var inward = mouth.towardPortal();
                if (Vec3.atBottomCenterOf(pos).add(Vec3.atLowerCornerOf(inward.getNormal()).scale(0.5))
                        .distanceToSqr(pivot) < 1.0e-8 && entity.level().getBlockState(pos)
                        .getOptionalValue(TrackBlock.SHAPE).orElse(null) == TrackShape.asPortal(inward)) {
                    return inward;
                }
            }
        }
        return null;
    }

    public boolean hasCrossings() {
        return !crossings.isEmpty() || CurvePortals.INSTANCE.active();
    }

    /** isKnownMouth 只查直线 crossings 表，因此 crossings 为空时 PortalMouthTracks 可 O(1) 跳过。 */
    boolean hasStraightCrossings() {
        return !crossings.isEmpty();
    }

    /**
     * 站立乘客扫描的区块粗筛：mouthsByChunk 已含门嘴所在 outer chunk 与向内一格 inner chunk。
     * 预先将每个 mouth chunk 向外膨胀 ±4 个区块（64 格）存入只读集合，查询时单次 O(1) contains。
     *
     * <p>覆盖证明：cross() 要求 boundMouth(source, pivot) 精确匹配门轨方块，玩家必须站在该车厢甲板上
     * 距门轨 pivot 有限距离内；±6 区块（96 格）邻域远大于任何单节车厢长度与 search box（±16.9 格），
     * 是原容差范围的严格超集，不会漏掉任何原本会被 cross() 判中的站立乘客；远离任何门嘴 96 格以上的
     * 玩家直接跳过 getEntitiesOfClass。存在弯轨门（CurvePortals.active）时保守返回 true 走原查询。
     */
    boolean hasStandingMouthNear(ServerLevel level, double x, double z) {
        if (level == null) return false;
        if (CurvePortals.INSTANCE.active()) return true;
        Map<ResourceKey<Level>, it.unimi.dsi.fastutil.longs.LongOpenHashSet> byDim = standingMouthChunksByDim;
        it.unimi.dsi.fastutil.longs.LongOpenHashSet set = byDim.get(level.dimension());
        if (set == null || set.isEmpty()) return false;
        int cx = (int) Math.floor(x) >> 4;
        int cz = (int) Math.floor(z) >> 4;
        return set.contains(net.minecraft.world.level.ChunkPos.asLong(cx, cz));
    }

    private void rebuildStandingMouthChunks() {
        if (mouthsByChunk.isEmpty()) {
            standingMouthChunksByDim = Map.of();
            return;
        }
        Map<ResourceKey<Level>, it.unimi.dsi.fastutil.longs.LongOpenHashSet> byDim = new HashMap<>();
        for (Map.Entry<RailChunk, List<RailPosition>> entry : mouthsByChunk.entrySet()) {
            RailChunk mouth = entry.getKey();
            if (entry.getValue() == null || entry.getValue().isEmpty()) continue;
            net.minecraft.world.level.ChunkPos center = new net.minecraft.world.level.ChunkPos(mouth.pos());
            it.unimi.dsi.fastutil.longs.LongOpenHashSet set =
                    byDim.computeIfAbsent(mouth.dimension(), ignored -> new it.unimi.dsi.fastutil.longs.LongOpenHashSet());
            for (int dx = -6; dx <= 6; dx++) {
                for (int dz = -6; dz <= 6; dz++) {
                    set.add(net.minecraft.world.level.ChunkPos.asLong(center.x + dx, center.z + dz));
                }
            }
        }
        Map<ResourceKey<Level>, it.unimi.dsi.fastutil.longs.LongOpenHashSet> frozen = new HashMap<>();
        for (Map.Entry<ResourceKey<Level>, it.unimi.dsi.fastutil.longs.LongOpenHashSet> e : byDim.entrySet()) {
            frozen.put(e.getKey(), e.getValue());
        }
        standingMouthChunksByDim = Map.copyOf(frozen);
    }

    public boolean linksPivots(com.simibubi.create.content.trains.graph.TrackNodeLocation a,
                               com.simibubi.create.content.trains.graph.TrackNodeLocation b) {
        if (CurvePortals.INSTANCE.joins(a, b)) {
            return true;
        }
        if (server == null || !server.isSameThread() || crossings.isEmpty() || a.dimension == null
                || !a.dimension.equals(b.dimension)) {
            return false;
        }
        ServerLevel level = server.getLevel(a.dimension);
        Mouth first = level == null ? null : boundMouth(level, a.getLocation());
        return first != null && crossingAt(first.rail()).other(first.rail()).equals(boundMouth(level, b.getLocation()));
    }

    @Nullable
    Mouth boundMouth(ServerLevel level, Vec3 pivot) {
        if (level.getServer() != server) {
            return null;
        }
        Mouth curve = CurvePortals.INSTANCE.mouth(level, pivot);
        if (curve != null) {
            return curve;
        }
        for (Direction inward : Direction.Plane.HORIZONTAL) {
            Vec3 normal = Vec3.atLowerCornerOf(inward.getNormal());
            BlockPos pos = BlockPos.containing(pivot.subtract(normal.scale(0.5)));
            RailPosition rail = new RailPosition(level.dimension(), pos);
            Crossing crossing = crossings.get(rail);
            if (crossing != null && crossing.at(rail).towardPortal() == inward && level.hasChunkAt(pos)
                    && Vec3.atBottomCenterOf(pos).add(normal.scale(0.5)).distanceToSqr(pivot) < 1.0e-8
                    && ownedTrack(rail, crossing.other(rail).rail(), crossing.pairId()) != null) {
                return crossing.at(rail);
            }
        }
        return null;
    }

    @Nullable
    Crossing crossingAt(RailPosition position) {
        Crossing curve = CurvePortals.INSTANCE.crossing(position);
        return curve == null ? crossings.get(position) : curve;
    }

    boolean isKnownMouth(ServerLevel level, BlockPos pos, Direction towardPortal) {
        if (level.getServer() != server || crossings.isEmpty()) {
            return false;
        }
        RailPosition rail = new RailPosition(level.dimension(), pos);
        Crossing crossing = crossings.get(rail);
        return crossing != null && crossing.at(rail).towardPortal() == towardPortal;
    }

    public static boolean isProviderBlock(BlockState state) {
        return state.is(ModBlocks.PORTAL_FRAME.get());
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
            RailPortalSavedData.get(server).add(new RailPortalSavedData.Binding(pairId, first, second));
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
            RailPortalSavedData.get(server).remove(pairId, a);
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
        RailPortalSavedData.get(server).remove(pairId, a);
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
