package com.aeroportal.compat.pipe;

import com.aeroportal.AeroPortals;
import com.aeroportal.compat.IpCompat;
import com.aeroportal.config.AeroPortalsConfig;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.ModList;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import net.neoforged.neoforge.fluids.capability.IFluidHandler;

/** Server-only port matching. No portal blocks, replicated inventories, or saved fluid buffers. */
@EventBusSubscriber(modid = AeroPortals.MODID)
public final class PipeLinks {
    public enum Kind {
        CREATE, FLUID, ITEM, CHEMICAL, ENERGY, HEAT;
        public boolean fluid() { return this == FLUID || this == CREATE; }
    }

    public record Face(ServerLevel level, BlockPos pos, Direction side) {
        public BlockEntity tile() {
            var chunk = level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
            return chunk == null ? null : chunk.getBlockEntity(pos);
        }
    }
    public record End(Face face, BlockEntity tile, Kind kind, Adapter adapter) {
        boolean valid() {
            return !tile.isRemoved() && face.tile() == tile && adapter.open(tile, face.side);
        }
    }
    public record Edge(End a, End b) {
        public boolean live() { return a.valid() && b.valid(); }
    }

    public interface Adapter {
        Kind kind(BlockEntity tile);
        boolean open(BlockEntity tile, Direction side);
        void refresh(Face face);
        default void tick(List<Edge> edges) {}
        default IFluidHandler fluid(Face face) { return null; }
    }

    private static final List<Adapter> adapters = new ArrayList<>();
    private static final TicketType<ChunkPos> WARM =
            TicketType.create("aeroportal_pipes", Comparator.comparingLong(ChunkPos::toLong), 60);
    private static List<PipeLayout.Pair> pairs = List.of();
    private static final Map<ServerLevel, Set<BlockPos>> watched = new HashMap<>();
    private static Map<Face, End> ports = Map.of();
    private static Map<Face, End> peers = Map.of();
    private static List<Edge> edges = List.of();
    private static boolean rebuild, dirty, cross, nativePipeline;
    private PipeLinks() {}

    @SubscribeEvent
    public static void start(ServerStartedEvent event) {
        reset();
        install("create", "com.aeroportal.compat.create.bridge.CreatePipes");
        install("mekanism", "com.aeroportal.compat.mek.MekPipes");
        rebuild = true;
    }

    private static void install(String id, String name) {
        if (!ModList.get().isLoaded(id)) return;
        try {
            adapters.add((Adapter) Class.forName(name).getConstructor().newInstance());
            AeroPortals.LOGGER.info("[pipes] installed {} bridge", id);
        } catch (ClassNotFoundException missing) {
            AeroPortals.LOGGER.warn("[pipes] {} present but bridge omitted from this build", id);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot load " + name, e);
        }
    }

    @SubscribeEvent
    public static void stop(ServerStoppingEvent event) { reset(); }

    private static void reset() {
        adapters.clear();
        watched.clear();
        pairs = List.of();
        ports = Map.of();
        peers = Map.of();
        edges = List.of();
        rebuild = dirty = false;
    }

    public static void invalidate() { rebuild = true; }

    public static void changed(ServerLevel level, BlockPos pos) {
        // 没有任何被监视管口时 O(1) 直接返回，避免每次邻块方块变化都进入线程判断与 HashMap 查询。
        if (watched.isEmpty() || dirty) return;
        if (level.getServer().isSameThread()) {
            var cells = watched.get(level);
            if (cells != null && cells.contains(pos)) dirty = true;
        }
    }

    public static boolean reserved(Level level, BlockPos pos, Direction side) {
        return level instanceof ServerLevel world && !ports.isEmpty() && ports.containsKey(new Face(world, pos, side));
    }

    public static End peer(Face face) {
        if (rebuild || ports.isEmpty()) return null;
        End local = ports.get(face);
        if (local == null) return null;
        End remote = peers.get(face);
        return remote != null && local.valid() && remote.valid() ? remote : null;
    }

    public static End peer(Level level, BlockPos pos, Direction side) {
        return level instanceof ServerLevel world && !peers.isEmpty() ? peer(new Face(world, pos, side)) : null;
    }

    @SubscribeEvent
    public static void tick(ServerTickEvent.Post event) {
        if (adapters.isEmpty() || AeroPortals.links() == null) return;
        MinecraftServer server = event.getServer();
        boolean enabled = !IpCompat.pipelineDelegated();
        boolean allowCross = AeroPortalsConfig.ENABLE_CROSS_DIMENSION.get();
        if (rebuild || allowCross != cross || enabled != nativePipeline) {
            rebuild = false;
            nativePipeline = enabled;
            cross = allowCross;
            pairs = enabled ? PipeLayout.build(AeroPortals.links().all(), cross) : List.of();
            watched.clear();
            for (var pair : pairs) {
                watch(server, pair.first());
                watch(server, pair.second());
            }
            dirty = true;
        }
        // Chunk arrivals, wrench and redstone modes can change without a block event.
        if (dirty || !pairs.isEmpty() && server.getTickCount() % 10 == 0) scan(server);
        if (!edges.isEmpty()) for (var adapter : adapters) adapter.tick(edges);
    }

    private static void watch(MinecraftServer server, PipeLayout.Mouth mouth) {
        var level = server.getLevel(mouth.level());
        if (level == null) return;
        var cells = watched.computeIfAbsent(level, k -> new HashSet<>());
        for (int i = -1; i <= 1; i++) cells.add(mouth.cell().relative(mouth.normal(), i));
    }

    private static void scan(MinecraftServer server) {
        dirty = false;
        Map<Face, End> next = new HashMap<>(), links = new HashMap<>();
        List<Edge> connected = new ArrayList<>();
        Map<Face, PipeLayout.Mouth> exits = new HashMap<>();
        for (var pair : pairs) {
            for (int sign = 1; sign >= -1; sign -= 2) {
                End a = find(server, pair.first(), sign);
                End b = find(server, pair.second(), sign);
                // Two isolated in-frame pipes have one virtual joint, not a second
                // parallel path bypassing PUSH/PULL/NONE on their front faces.
                if (sign < 0 && a != null && b != null && a.face.pos.equals(pair.first().cell())
                        && b.face.pos.equals(pair.second().cell()) && !backed(a.face) && !backed(b.face)) continue;
                if (a != null) {
                    next.put(a.face, a);
                    exits.put(a.face, pair.second());
                }
                if (b != null) {
                    next.put(b.face, b);
                    exits.put(b.face, pair.first());
                }
                if (a == null || b == null || a.tile == b.tile
                        || a.kind != b.kind && !(a.kind.fluid() && b.kind.fluid())
                        || links.containsKey(a.face) || links.containsKey(b.face)) continue;
                links.put(a.face, b);
                links.put(b.face, a);
                connected.add(new Edge(a, b));
            }
        }
        // In an occupied aperture both normals touch the same pipe. Once one face
        // has a partner, its unpaired back is an ordinary local outlet.
        next.keySet().removeIf(f -> !links.containsKey(f)
                && links.containsKey(new Face(f.level, f.pos, f.side.getOpposite())));
        var update = new HashSet<>(ports.keySet());
        update.addAll(next.keySet());
        update.removeIf(f -> java.util.Objects.equals(ports.get(f), next.get(f))
                && java.util.Objects.equals(peers.get(f), links.get(f)));
        var old = ports;
        ports = next;
        peers = links;
        edges = connected;
        if (server.getTickCount() % 20 == 0) warm(server, exits);
        for (var face : update) {
            var end = next.getOrDefault(face, old.get(face));
            if (face.tile() == end.tile) end.adapter.refresh(face);
        }
    }

    private static boolean backed(Face f) {
        return new Face(f.level, f.pos.relative(f.side.getOpposite()), f.side).tile() != null;
    }

    private record Region(ServerLevel level, ChunkPos chunk) {}

    // Only players or independently forced chunks can seed this walk. Portal tickets
    // never seed one another after the last player leaves. Follow loaded pipes between
    // successive gates, even if the intermediate dimension has no players.
    private static void warm(MinecraftServer server, Map<Face, PipeLayout.Mouth> exits) {
        if (ports.isEmpty()) return;
        var queue = new java.util.ArrayDeque<End>();
        var seen = new HashSet<BlockEntity>();
        var regions = new HashSet<Region>();
        for (var end : ports.values()) {
            var f = end.face;
            if (f.level.hasNearbyAlivePlayer(f.pos.getX(), f.pos.getY(), f.pos.getZ(), 64)
                    || f.level.getForcedChunks().contains(ChunkPos.asLong(f.pos))) {
                if (seen.add(end.tile)) queue.add(end);
            }
        }
        while (!queue.isEmpty()) {
            End current = queue.removeFirst();
            var f = current.face;
            for (var side : Direction.values()) {
                var here = new Face(f.level, f.pos, side);
                var other = peers.get(here);
                if (ports.containsKey(here)) {
                    var exit = exits.get(here);
                    if (exit == null) continue;
                    var level = server.getLevel(exit.level());
                    if (level == null) continue;
                    var chunk = new ChunkPos(exit.cell());
                    if (regions.add(new Region(level, chunk))) {
                        level.getChunkSource().addRegionTicket(WARM, chunk, 3, chunk);
                        level.resetEmptyTime();
                    }
                    if (other != null && seen.add(other.tile)) queue.add(other);
                    continue;
                }
                if (!current.adapter.open(current.tile, side)) continue;
                var next = new Face(f.level, f.pos.relative(side), side.getOpposite());
                var tile = next.tile();
                if (tile == null || tile.isRemoved() || seen.contains(tile)) continue;
                if (current.adapter.kind(tile) != current.kind || !current.adapter.open(tile, next.side)) continue;
                seen.add(tile);
                queue.add(new End(next, tile, current.kind, current.adapter));
            }
        }
    }

    private static End find(MinecraftServer server, PipeLayout.Mouth mouth, int sign) {
        var level = server.getLevel(mouth.level());
        if (level == null) return null;
        var cell = mouth.cell();
        var chunk = level.getChunkSource().getChunkNow(cell.getX() >> 4, cell.getZ() >> 4);
        if (chunk == null) return null;
        Direction side = sign > 0 ? mouth.normal().getOpposite() : mouth.normal();
        var pos = cell;
        var tile = chunk.getBlockEntity(pos);
        if (tile == null) {
            if (!chunk.getBlockState(cell).isAir()) return null;
            pos = cell.relative(side.getOpposite());
            tile = new Face(level, pos, side).tile();
        } else if (new Face(level, cell.relative(side), side).tile() != null) {
            // An actual neighbour on the same face owns it, including a local tank.
            return null;
        }
        if (tile == null || tile.isRemoved()) return null;
        for (var adapter : adapters) {
            var kind = adapter.kind(tile);
            if (kind != null && adapter.open(tile, side)) return new End(new Face(level, pos, side), tile, kind, adapter);
        }
        return null;
    }
}
