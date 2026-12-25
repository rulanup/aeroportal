package com.aeroportal.client;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.client.renderer.block.BlockRenderDispatcher;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;

/**
 * 远端区块的网格缓存：区块数据不变就复用上一次烘焙的顶点。
 *
 * <p><b>失效判据是对象身份</b>：{@link RemoteChunkStorage#put} 每次都用新的
 * {@link RemoteChunkData} 实例替换旧的，所以"同一个实例"就等价于"数据没变"。
 * 用全局 revision 会过度失效——流式推送期间每来一个区块都会把所有缓存重建一遍。
 *
 * <p><b>整帧共享烘焙预算</b>：一个区块的烘焙要跑上千次方块模型求值，一次做完会掉帧。
 * 调用方按"距门心由近及远"喂进来，所以核心视野先成型，边缘在随后几十帧补齐。
 */
final class RemoteMeshCache {

    // Two exits can occupy one column at different heights. Their baked ranges are not interchangeable.
    private record Window(long column, int minY, int maxY) {}

    private static final class Entry {
        final RemoteChunkData source;
        final long builtTick;
        final long revision;
        final Object localChunkIdentity;
        final RemoteChunkMesh mesh;
        long lastUsed = frame;

        Entry(RemoteChunkData source, long builtTick, RemoteChunkMesh mesh) {
            this(source, builtTick, mesh, Long.MIN_VALUE, null);
        }

        Entry(RemoteChunkData source, long builtTick, RemoteChunkMesh mesh, long revision) {
            this(source, builtTick, mesh, revision, null);
        }

        Entry(RemoteChunkData source, long builtTick, RemoteChunkMesh mesh, long revision, Object localChunkIdentity) {
            this.source = source;
            this.builtTick = builtTick;
            this.mesh = mesh;
            this.revision = revision;
            this.localChunkIdentity = localChunkIdentity;
        }

        RemoteChunkMesh use() {
            lastUsed = frame;
            return mesh;
        }
    }

    private static final Map<ResourceKey<Level>, Map<Window, Entry>> CACHE = new ConcurrentHashMap<>();
    private static final Map<ResourceKey<Level>, Map<Window, Entry>> LOCAL_CACHE = new ConcurrentHashMap<>();
    private static long frame;

    /**
     * 本地区块网格的刷新间隔（tick）。
     *
     * <p>本地区块会随玩家/爆炸/红石变化，但每帧重建代价太大；2 秒的滞后在"透过门看远处"
     * 这个用途里几乎察觉不到，而方块更新的可见延迟也不会超过它。
     */
    static final int LOCAL_REFRESH_TICKS = 40;

    /**
     * 每帧最多烘焙几个区块。
     *
     * <p>原先的 2 是"首帧不至于只有一块地形"和"单帧不至于卡顿"之间的折中，但超远门对
     * （中远距离出口，超出主相机 ViewArea）场景下一次要填满 9×9=81 个区块，2 个/帧意味着
     * 刚转向门口的几十帧里近景核心视野都是半烘焙状态——这正是"退后几步斜看时左边缩成一个
     * 尖角绿色锥形"外观的另一个独立放大因素（即使网格误判修好后，烘焙跟不上同样会看起来
     * 像只画了门心一小块）。提到 6：每块烘焙仍是毫秒级，6 个约 6~18ms，仍在一帧预算内，
     * 但转向后只需几帧（~0.1 秒）就能把核心视野铺满，而不是十几帧。
     */
    static final int MAX_BAKES_PER_FRAME = 6;

    private static int bakedThisFrame;

    private RemoteMeshCache() {
    }

    private static long key(int chunkX, int chunkZ) {
        return ((long) chunkX << 32) ^ (chunkZ & 0xFFFFFFFFL);
    }

    static void beginFrame() {
        bakedThisFrame = 0;
        // Never prune one portal using a sibling's frustum. Retain recently used windows across
        // rapid turns, then drop them even if no other portal in that dimension was drawn.
        if ((++frame & 15) == 0) {
            expire(CACHE);
            expire(LOCAL_CACHE);
        }
    }

    private static void expire(Map<ResourceKey<Level>, Map<Window, Entry>> cache) {
        cache.values().removeIf(entries -> {
            entries.values().removeIf(entry -> {
                if (frame - entry.lastUsed <= 16) return false;
                entry.mesh.release();
                return true;
            });
            return entries.isEmpty();
        });
    }

    static int bakedThisFrame() {
        return bakedThisFrame;
    }

    /** 当前帧号（供同帧失败退避去重；每帧 beginFrame 递增）。 */
    static long frameId() {
        return frame;
    }

    /**
     * 取该区块的烘焙网格。
     *
     * @return 网格；若本帧烘焙预算已用完且该区块尚未烘焙，返回 {@code null}（本帧跳过、下帧继续）
     */
    static RemoteChunkMesh meshFor(ResourceKey<Level> dimension, RemoteChunkData chunk, RemoteBlockView view,
                                   int minY, int maxY, BlockRenderDispatcher dispatcher,
                                   double anchorX, double anchorY, double anchorZ) {
        return meshFor(dimension, chunk, view, minY, maxY, dispatcher, anchorX, anchorY, anchorZ, true);
    }

    /**
     * 取远端列网格（带是否允许新烘焙开关）。
     * 阴影 pass（allowBake=false）只回放已有网格，不消耗每帧烘焙预算；预算满时若已有旧网格则回退旧网格
     * 避免画面空洞，而从未烘焙过的新窗口仍返回 null（保持 RemoteMeshLifetimeTest 契约）。
     */
    static RemoteChunkMesh meshFor(ResourceKey<Level> dimension, RemoteChunkData chunk, RemoteBlockView view,
                                   int minY, int maxY, BlockRenderDispatcher dispatcher,
                                   double anchorX, double anchorY, double anchorZ, boolean allowBake) {
        Map<Window, Entry> entries = CACHE.computeIfAbsent(dimension, ignored -> new ConcurrentHashMap<>());
        var key = new Window(key(chunk.chunkX(), chunk.chunkZ()), minY, maxY);
        Entry existing = entries.get(key);
        if (existing != null && existing.source == chunk) {
            return existing.use();
        }
        if (!allowBake || bakedThisFrame >= MAX_BAKES_PER_FRAME) {
            return existing != null ? existing.use() : null;
        }
        RemoteChunkMesh mesh = RemoteChunkMesh.bake(chunk, view, minY, maxY, dispatcher,
                anchorX, anchorY, anchorZ);
        if (existing != null) existing.mesh.release();
        entries.put(key, new Entry(chunk, 0, mesh));
        bakedThisFrame++;
        return mesh;
    }

    /**
     * 取<b>本地已加载</b>区块的烘焙网格（数据直接来自客户端真实世界）。
     *
     * @param tick 当前游戏时间，用于按 {@link #LOCAL_REFRESH_TICKS} 失效
     * @return 网格；本帧烘焙预算已用完且该区块尚未烘焙时返回 {@code null}
     */
    static RemoteChunkMesh localMeshFor(ResourceKey<Level> dimension, int chunkX, int chunkZ, RemoteBlockView view,
                                        int minY, int maxY, BlockRenderDispatcher dispatcher,
                                        double anchorX, double anchorY, double anchorZ, long tick) {
        return localMeshFor(dimension, chunkX, chunkZ, view, minY, maxY, dispatcher, anchorX, anchorY, anchorZ,
                tick, true, Long.MIN_VALUE);
    }

    /**
     * 取本地列网格：有真实区块 revision 时按 revision 失效（消掉 40 tick 盲烘与 2 秒陈旧窗口），
     * 无 revision（纯无头测试夹具）退回原 LOCAL_REFRESH_TICKS 规则。
     */
    static RemoteChunkMesh localMeshFor(ResourceKey<Level> dimension, int chunkX, int chunkZ, RemoteBlockView view,
                                        int minY, int maxY, BlockRenderDispatcher dispatcher,
                                        double anchorX, double anchorY, double anchorZ, long tick,
                                        boolean allowBake, long sourceRevision) {
        Map<Window, Entry> entries = LOCAL_CACHE.computeIfAbsent(dimension,
                ignored -> new ConcurrentHashMap<>());
        var key = new Window(key(chunkX, chunkZ), minY, maxY);
        Entry existing = entries.get(key);
        boolean hasRevision = sourceRevision != Long.MIN_VALUE;
        Object currentIdentity = hasRevision && view != null ? view.localChunkIdentity(chunkX, chunkZ) : null;
        if (existing != null) {
            boolean fresh = isLocalEntryFresh(hasRevision, existing.localChunkIdentity, existing.revision,
                    currentIdentity, sourceRevision, existing.builtTick, tick);
            if (fresh) {
                return existing.use();
            }
        }
        if (!allowBake || bakedThisFrame >= MAX_BAKES_PER_FRAME) {
            return existing != null ? existing.use() : null;
        }
        RemoteChunkMesh mesh = RemoteChunkMesh.bakeLocal(chunkX, chunkZ, view, minY, maxY, dispatcher,
                anchorX, anchorY, anchorZ);
        if (existing != null) existing.mesh.release();
        entries.put(key, new Entry(null, tick, mesh, hasRevision ? sourceRevision : Long.MIN_VALUE, currentIdentity));
        bakedThisFrame++;
        return mesh;
    }

    /**
     * 本地列网格新鲜度判据（纯函数便于无头单测）：
     * 1) 区块卸载重载后 LevelChunk 新实例的 aeroportal$revision 会从 0 重算，仅凭 revision 数值相等会永久命中旧网格，
     *    所以必须同时满足 LevelChunk 实例对象同一性（identity ==）与 revision 数值相等；
     * 2) 方块改光后光照引擎异步收敛，setBlockState 时 revision 已自增但烘焙读到的亮度可能仍是中间态，
     *    保留 LOCAL_REFRESH_TICKS（40 tick=2s）最大年龄上限兜底自愈（同时保证新鲜度严格不差于基线）。
     */
    static boolean isLocalEntryFresh(boolean hasRevision, Object existingIdentity, long existingRevision,
                                     Object currentIdentity, long currentRevision, long builtTick, long tick) {
        if (tick < builtTick || tick - builtTick >= LOCAL_REFRESH_TICKS) return false;
        if (!hasRevision) return true;
        return existingIdentity != null && existingIdentity == currentIdentity
                && existingRevision == currentRevision;
    }

    /** 丢掉已经不在远端缓存里的区块（卸载后不再占内存）。 */
    static void prune(ResourceKey<Level> dimension, Set<Long> liveChunkKeys) {
        prune(CACHE, dimension, liveChunkKeys);
        prune(LOCAL_CACHE, dimension, liveChunkKeys);
    }

    private static void prune(Map<ResourceKey<Level>, Map<Window, Entry>> cache, ResourceKey<Level> dimension,
                              Set<Long> liveChunkKeys) {
        var entries = cache.get(dimension);
        if (entries == null) return;
        entries.entrySet().removeIf(entry -> {
            if (liveChunkKeys.contains(entry.getKey().column())) return false;
            entry.getValue().mesh.release();
            return true;
        });
        if (entries.isEmpty()) cache.remove(dimension, entries);
    }

    /**
     * 卸载区块时只清理远端快照网格 CACHE（绝不碰本地列 LOCAL_CACHE，保留原有 prune 方法行为不变）。
     * mesh.release() 只关闭 GPU VertexBuffer，CPU groups 仍保留给地形桥过渡。
     */
    static void releaseRemovedRemoteMeshes(ResourceKey<Level> dimension,
            it.unimi.dsi.fastutil.longs.LongSet removedChunkKeys) {
        if (removedChunkKeys == null || removedChunkKeys.isEmpty()) {
            return;
        }
        Map<Window, Entry> entries = CACHE.get(dimension);
        if (entries == null) {
            return;
        }
        entries.entrySet().removeIf(entry -> {
            if (!removedChunkKeys.contains(entry.getKey().column())) {
                return false;
            }
            entry.getValue().mesh.release();
            return true;
        });
        if (entries.isEmpty()) {
            CACHE.remove(dimension, entries);
        }
    }

    static Set<Long> keysOf(Iterable<RemoteChunkData> chunks) {
        Set<Long> keys = new HashSet<>();
        for (RemoteChunkData chunk : chunks) {
            keys.add(key(chunk.chunkX(), chunk.chunkZ()));
        }
        return keys;
    }

    static int size() {
        int total = 0;
        for (Map<Window, Entry> entries : CACHE.values()) {
            total += entries.size();
        }
        return total;
    }

    /** Pin already baked exit meshes before retarget/unload or another portal prunes the live cache. */
    static Map<Long, RemoteChunkMesh> snapshotNear(ResourceKey<Level> dimension, int centerX, int centerZ,
                                                   int centerY, int radius, long tick) {
        Map<Long, RemoteChunkMesh> snapshot = new java.util.LinkedHashMap<>();
        addNearby(snapshot, CACHE.get(dimension), centerX, centerZ, centerY, radius, tick);
        addNearby(snapshot, LOCAL_CACHE.get(dimension), centerX, centerZ, centerY, radius, tick);
        return Map.copyOf(snapshot);
    }

    private static void addNearby(Map<Long, RemoteChunkMesh> snapshot, Map<Window, Entry> entries,
                                  int cx, int cz, int y, int radius, long tick) {
        if (entries == null) return;
        entries.forEach((window, entry) -> {
            long column = window.column();
            if (Math.abs((int) (column >> 32) - cx) > radius || Math.abs((int) column - cz) > radius
                    || y < window.minY() || y >= window.maxY() || entry.mesh.isEmpty()) return;
            if (entry.source == null && (tick < entry.builtTick || tick - entry.builtTick >= LOCAL_REFRESH_TICKS)) return;
            snapshot.putIfAbsent(column, entry.mesh);
        });
    }

    static void clear() {
        frame = 0;
        CACHE.values().forEach(entries -> entries.values().forEach(entry -> entry.mesh.release()));
        LOCAL_CACHE.values().forEach(entries -> entries.values().forEach(entry -> entry.mesh.release()));
        CACHE.clear();
        LOCAL_CACHE.clear();
        bakedThisFrame = 0;
    }
}
