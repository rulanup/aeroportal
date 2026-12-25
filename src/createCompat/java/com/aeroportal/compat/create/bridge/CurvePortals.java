package com.aeroportal.compat.create.bridge;

import com.aeroportal.compat.create.PortalRailLayout.Crossing;
import com.aeroportal.compat.create.PortalRailLayout.Mouth;
import com.aeroportal.compat.create.PortalRailLayout.RailPosition;
import com.aeroportal.portal.PortalLink;
import com.simibubi.create.Create;
import com.simibubi.create.content.trains.graph.TrackNodeLocation;
import com.simibubi.create.content.trains.graph.TrackNodeLocation.DiscoveredLocation;
import com.simibubi.create.content.trains.track.BezierConnection;
import com.simibubi.create.content.trains.track.TrackBlock;
import com.simibubi.create.content.trains.track.TrackBlockEntity;
import com.simibubi.create.content.trains.track.TrackPropagator;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

/** Server-side overlay. Never replace an original Create connection in the world save. */
public final class CurvePortals {
    public static final CurvePortals INSTANCE = new CurvePortals();
    private static final String OWNER = "AeroPortalCurveExit";
    private final Set<RailPosition> pending = new HashSet<>();
    private final Map<TrackNodeLocation, CurveRoute> paths = new HashMap<>();
    private final Map<RailPosition, CurveRoute> rails = new HashMap<>();
    private final Map<RailPosition, CurveRoute> mouths = new HashMap<>();
    private List<PortalLink> links = List.of();
    /** 按入口维度分桶的 links：tick 与 linksChanged 只遍历当前维度候选，避免全图 O(links) 扫描。 */
    private Map<net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level>, List<PortalLink>> linksByDim = Map.of();
    private MinecraftServer server;
    @Nullable private RailPosition editing;

    public boolean owns(ServerLevel level, BlockPos pos) {
        if (level.getServer() != server || rails.isEmpty() && editing == null) {
            return false;
        }
        var key = new RailPosition(level.dimension(), pos);
        return key.equals(editing) || rails.containsKey(key) && level.getBlockState(pos).getBlock() instanceof TrackBlock;
    }

    private boolean changeHost(ServerLevel level, BlockPos pos, BlockState state) {
        var previous = editing;
        editing = new RailPosition(level.dimension(), pos);
        try {
            return level.setBlockAndUpdate(pos, state);
        } finally {
            editing = previous;
        }
    }

    private CurvePortals() {}

    void clear() {
        server = null;
        links = List.of();
        linksByDim = Map.of();
        paths.clear();
        rails.clear();
        mouths.clear();
        pending.clear();
    }

    void linksChanged(MinecraftServer server, Collection<PortalLink> all) {
        boolean starting = this.server == null;
        this.server = server;
        // 双向配对过滤与原语义完全一致：要求存在另一个不同元素 r != l 满足配对条件
        // （all 内若只有一个自配对 link，原 anyMatch 因 r != l 为 false 不会收录）。
        List<PortalLink> nextLinks = new java.util.ArrayList<>();
        for (PortalLink l : all) {
            if (l == null) continue;
            for (PortalLink r : all) {
                if (r == l || r == null) continue;
                if (java.util.Objects.equals(r.pairId(), l.pairId())
                        && java.util.Objects.equals(r.a(), l.b()) && java.util.Objects.equals(r.b(), l.a())
                        && java.util.Objects.equals(r.dimA(), l.dimB())
                        && java.util.Objects.equals(r.dimB(), l.dimA())) {
                    nextLinks.add(l);
                    break;
                }
            }
        }
        List<PortalLink> newLinks = List.copyOf(nextLinks);
        boolean linksUnchanged = !starting && newLinks.equals(links);
        links = newLinks;
        Map<net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level>, List<PortalLink>> byDim = new HashMap<>();
        for (PortalLink l : links) {
            byDim.computeIfAbsent(l.dimA(), k -> new java.util.ArrayList<>()).add(l);
        }
        linksByDim = byDim;
        if (starting) {
            // Re-index before chunk activation. Do not rebuild a healthy graph under a saved train.
            for (CompoundTag tag : RailPortalSavedData.get(server).curves()) {
                try {
                    PortalLink link = PortalLink.fromTag(tag.getCompound("Link"));
                    var route = CurveRoute.plan(link, new BezierConnection(tag.getCompound("Curve"), BlockPos.ZERO));
                    if (route != null && level(route.start()) != null && level(route.target()) != null) {
                        index(route);
                    }
                } catch (IllegalArgumentException malformed) {
                    com.aeroportal.AeroPortals.LOGGER.warn("Ignoring invalid saved portal curve", malformed);
                }
            }
        }
        for (var route : new HashSet<>(rails.values())) {
            if (!links.contains(route.link())) {
                detach(route);
            }
        }
        // links 未发生变化时不重复全图扫描所有 trackNetworks 节点（门增删触发的 linksChanged 才需要）。
        if (!links.isEmpty() && !linksUnchanged && Create.RAILWAYS.trackNetworks != null) {
            // Inspect the in-memory curve first. An unrelated door edit must not load every
            // rail chunk on the server.
            for (var graph : Create.RAILWAYS.trackNetworks.values()) {
                for (var node : graph.getNodes()) {
                    List<PortalLink> dimLinks = linksByDim.get(node.dimension);
                    if (dimLinks == null || dimLinks.isEmpty()) continue;
                    for (var edge : graph.getConnectionsFrom(graph.locateNode(node)).values()) {
                        if (edge.isTurn() && edge.getTurn().isPrimary() && !CurvePose.sliced(edge)) {
                            for (PortalLink link : dimLinks) {
                                if (CurveRoute.near(link, edge.getTurn())) {
                                    pending.add(new RailPosition(node.dimension, edge.getTurn().bePositions.getFirst()));
                                    break;
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    public void observe(TrackBlockEntity track) {
        if (track.getLevel() instanceof ServerLevel level && level.getServer() == server) {
            var pos = new RailPosition(level.dimension(), track.getBlockPos());
            if (rails.containsKey(pos) || !links.isEmpty() && !track.getConnections().isEmpty()) {
                pending.add(pos);
            }
        }
    }

    private ServerLevel level(RailPosition rail) {
        return server.getLevel(rail.dimension());
    }

    private TrackBlockEntity track(RailPosition rail) {
        var world = level(rail);
        return world != null && world.getBlockEntity(rail.pos()) instanceof TrackBlockEntity be ? be : null;
    }

    void tick() {
        if (pending.isEmpty()) {
            return;
        }
        var work = List.copyOf(pending);
        pending.clear();
        for (var pos : work) {
            var route = rails.get(pos);
            if (route != null) {
                var source = track(route.start());
                var end = track(route.originalEnd());
                var target = track(route.target());
                if (source != null && end != null && target != null && !source.isRemoved()
                        && end.getConnections().containsKey(route.start().pos())
                        && target.getBlockState().getValue(TrackBlock.SHAPE) == route.shape()
                        && source.getConnections().get(route.originalEnd().pos()) != null
                        && source.getConnections().get(route.originalEnd().pos()).equalsSansMaterial(route.original())
                        && source.getConnections().get(route.originalEnd().pos()).getMaterial() == route.original().getMaterial()) {
                    continue;
                }
                detach(route);
            }
            var be = track(pos);
            List<PortalLink> dimLinks = linksByDim.get(pos.dimension());
            if (be == null || be.isRemoved() || dimLinks == null || dimLinks.isEmpty()) {
                continue;
            }
            for (var bc : List.copyOf(be.getConnections().values())) {
                if (!bc.isPrimary() || rails.containsKey(pos)) {
                    continue;
                }
                for (var link : dimLinks) {
                    if (!CurveRoute.near(link, bc)) {
                        continue;
                    }
                    CurveRoute found = CurveRoute.plan(link, bc);
                    if (found == null) {
                        found = CurveRoute.plan(link, bc.secondary());
                    }
                    if (found != null && attach(found)) {
                        break;
                    }
                }
            }
        }
    }

    private boolean attach(CurveRoute route) {
        if (rails.containsKey(route.start()) || rails.containsKey(route.originalEnd()) || rails.containsKey(route.target())
                || paths.containsKey(route.sourceNode()) || paths.containsKey(route.targetNode())
                || paths.containsKey(route.entrance()) || paths.containsKey(route.exit())
                || mouths.containsKey(route.crossing().first().rail()) || mouths.containsKey(route.crossing().second().rail())) {
            return false;
        }
        var start = track(route.start());
        var end = track(route.originalEnd());
        if (start == null || end == null || !end.getConnections().containsKey(route.start().pos())
                || !start.getConnections().containsKey(route.originalEnd().pos())) {
            return false;
        }
        var target = level(route.target());
        BlockPos pos = route.target().pos();
        if (target == null || !target.isInWorldBounds(pos)) {
            return false;
        }
        var state = target.getBlockState(pos);
        boolean generated = state.isAir();
        if (!generated && (!(state.getBlock() instanceof TrackBlock)
                || state.getValue(TrackBlock.SHAPE) != route.shape())) {
            return false;
        }
        boolean needsEntity = generated || !state.getValue(TrackBlock.HAS_BE);
        if (needsEntity) {
            var block = generated ? end.getBlockState().getBlock().defaultBlockState() : state;
            if (!changeHost(target, pos, block.setValue(TrackBlock.HAS_BE, true)
                    .setValue(TrackBlock.SHAPE, route.shape()))) {
                return false;
            }
        }
        var host = track(route.target());
        if (host == null) {
            if (needsEntity) {
                changeHost(target, pos, state);
            }
            return false;
        }
        if (needsEntity) {
            var tag = host.getPersistentData();
            tag.putUUID(OWNER, route.link().pairId());
            tag.putBoolean(OWNER + "Generated", generated);
            host.setChanged();
        }
        index(route);
        RailPortalSavedData.get(server).saveCurve(route);
        rebuild(route);
        return true;
    }

    private void index(CurveRoute route) {
        for (var rail : List.of(route.start(), route.originalEnd(), route.target())) {
            rails.put(rail, route);
        }
        for (var node : List.of(route.sourceNode(), route.entrance(), route.exit(), route.targetNode())) {
            paths.put(node, route);
        }
        mouths.put(route.crossing().first().rail(), route);
        mouths.put(route.crossing().second().rail(), route);
    }

    private void detach(CurveRoute route) {
        RailPortalSavedData.get(server).forgetCurve(route);
        rails.values().removeIf(r -> r == route);
        paths.values().removeIf(r -> r == route);
        mouths.values().removeIf(r -> r == route);
        var host = track(route.target());
        if (host != null) {
            var tag = host.getPersistentData();
            if (tag.hasUUID(OWNER) && tag.getUUID(OWNER).equals(route.link().pairId())) {
                boolean generated = tag.getBoolean(OWNER + "Generated");
                tag.remove(OWNER);
                tag.remove(OWNER + "Generated");
                host.setChanged();
                if (host.getConnections().isEmpty() && host.boundLocation == null
                        && host.getBlockState().getValue(TrackBlock.SHAPE) == route.shape()) {
                    changeHost(level(route.target()), route.target().pos(), generated
                            ? Blocks.AIR.defaultBlockState() : host.getBlockState().setValue(TrackBlock.HAS_BE, false));
                }
            }
        }
        rebuild(route);
        pending.add(route.start());
        pending.add(route.originalEnd());
    }

    private void rebuild(CurveRoute route) {
        for (var location : List.of(route.entrance(), route.exit())) {
            var level = server.getLevel(location.dimension);
            for (var graph : Create.RAILWAYS.getGraphs(level, location)) {
                var node = graph.locateNode(location);
                graph.removeNode(level, location);
                Create.RAILWAYS.sync.nodeRemoved(graph, node);
                if (graph.isEmpty()) {
                    Create.RAILWAYS.removeGraphAndGroup(graph);
                    Create.RAILWAYS.sync.graphRemoved(graph);
                } else {
                    Create.RAILWAYS.updateSplitGraph(level, graph);
                }
            }
        }
        for (var rail : List.of(route.originalEnd(), route.start(), route.target())) {
            var world = level(rail);
            var state = world.getBlockState(rail.pos());
            if (state.getBlock() instanceof TrackBlock) {
                TrackPropagator.onRailAdded(world, rail.pos(), state);
            }
            var track = track(rail);
            if (track != null) {
                track.sendData();
            }
        }
    }

    public void walk(ServerLevel world, TrackNodeLocation node, Collection<DiscoveredLocation> result) {
        if (world.getServer() == server) {
            var route = paths.get(node);
            if (route != null) {
                route.walk(node, result);
            }
        }
    }

    public void filter(ServerLevel world, BlockPos pos, @Nullable TrackNodeLocation from,
                       Collection<DiscoveredLocation> list) {
        if (world.getServer() != server || rails.isEmpty()) {
            return;
        }
        var key = new RailPosition(from == null ? world.dimension() : from.dimension, pos);
        var route = rails.get(key);
        if (route != null && !key.equals(route.target())) {
            BlockPos peer = key.equals(route.start()) ? route.originalEnd().pos() : route.start().pos();
            list.removeIf(end -> end.getTurn() != null && end.getTurn().getKey().equals(peer));
        }
    }

    public boolean replaced(TrackBlockEntity be, BezierConnection curve) {
        if (!(be.getLevel() instanceof ServerLevel level) || level.getServer() != server || rails.isEmpty()) {
            return false;
        }
        var key = new RailPosition(level.dimension(), be.getBlockPos());
        var route = rails.get(key);
        return route != null && (key.equals(route.start()) && curve.getKey().equals(route.originalEnd().pos())
                || key.equals(route.originalEnd()) && curve.getKey().equals(route.start().pos()));
    }

    public void maintainSegments(TrackBlockEntity be) {
        if (!(be.getLevel() instanceof ServerLevel level) || level.getServer() != server || rails.isEmpty()) {
            return;
        }
        var key = new RailPosition(level.dimension(), be.getBlockPos());
        var route = rails.get(key);
        if (route != null && key.equals(route.start())) {
            be.manageFakeTracksAlong(route.left(), false);
        } else if (route != null && key.equals(route.target()) && route.right() != null) {
            be.manageFakeTracksAlong(route.right(), false);
        }
    }

    public void writeClient(TrackBlockEntity be, CompoundTag tag) {
        if (!(be.getLevel() instanceof ServerLevel level) || level.getServer() != server) {
            return;
        }
        var key = new RailPosition(level.dimension(), be.getBlockPos());
        var route = rails.get(key);
        if (route == null) {
            return;
        }
        var list = new ListTag();
        for (var original : be.getConnections().values()) {
            if (replaced(be, original)) {
                continue;
            }
            list.add(original.write(key.pos()));
        }
        if (key.equals(route.start())) {
            list.add(route.left().write(key.pos()));
        } else if (key.equals(route.target()) && route.right() != null) {
            list.add(route.right().write(key.pos()));
        }
        tag.put("Connections", list);
    }

    public boolean joins(TrackNodeLocation a, TrackNodeLocation b) {
        if (server == null || !server.isSameThread()) {
            return false;
        }
        var route = paths.get(a);
        return route != null && (route.entrance().equals(a) && route.exit().equals(b)
                || route.exit().equals(a) && route.entrance().equals(b));
    }

    boolean isDirection(PortalLink link, Mouth entry) {
        var route = mouths.get(entry.rail());
        return route != null && route.link().pairId().equals(link.pairId())
                && route.link().equals(link) == route.crossing().first().equals(entry);
    }

    boolean active() {
        return !paths.isEmpty();
    }

    Crossing crossing(RailPosition position) {
        var route = mouths.get(position);
        return route == null ? null : route.crossing();
    }

    Vec3 travelDirection(Mouth mouth) {
        var route = mouths.get(mouth.rail());
        if (route == null) {
            return Vec3.atLowerCornerOf(mouth.towardPortal().getNormal());
        }
        if (mouth.equals(route.crossing().first())) {
            return route.left().axes.getSecond().normalize().scale(-1);
        }
        return route.right() == null ? Vec3.atLowerCornerOf(mouth.towardPortal().getNormal())
                : route.right().axes.getSecond().normalize().scale(-1);
    }

    Vec3 pivot(Mouth mouth) {
        var route = mouths.get(mouth.rail());
        if (route != null) {
            return (route.crossing().first().equals(mouth) ? route.entrance() : route.exit()).getLocation();
        }
        return Vec3.atBottomCenterOf(mouth.rail().pos()).add(travelDirection(mouth).scale(0.5));
    }

    Mouth mouth(ServerLevel level, Vec3 point) {
        if (paths.isEmpty()) {
            return null;
        }
        var route = paths.get(new TrackNodeLocation(point).in(level));
        if (route == null) {
            return null;
        }
        if (route.link().dimA().equals(level.dimension()) && route.entrance().getLocation().distanceToSqr(point) < 1e-8) {
            return route.crossing().first();
        }
        if (route.link().dimB().equals(level.dimension()) && route.exit().getLocation().distanceToSqr(point) < 1e-8) {
            return route.crossing().second();
        }
        return null;
    }
}
