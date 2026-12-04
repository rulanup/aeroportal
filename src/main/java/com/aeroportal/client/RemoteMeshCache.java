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
 * <p><b>每帧只烘焙一个区块</b>：一个区块的烘焙要跑上千次方块模型求值，一次做完会掉帧。
 * 调用方按"距门心由近及远"喂进来，所以核心视野先成型，边缘在随后几十帧补齐。
 */
final class RemoteMeshCache {

    private record Entry(RemoteChunkData source, RemoteChunkMesh mesh) {
    }

    /** 本地区块的烘焙结果：方块会被改，靠刷新间隔而不是身份来失效。 */
    private record LocalEntry(long builtTick, RemoteChunkMesh mesh) {
    }

    private static final Map<ResourceKey<Level>, Map<Long, Entry>> CACHE = new ConcurrentHashMap<>();
    private static final Map<ResourceKey<Level>, Map<Long, LocalEntry>> LOCAL_CACHE = new ConcurrentHashMap<>();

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
    }

    static int bakedThisFrame() {
        return bakedThisFrame;
    }

    /**
     * 取该区块的烘焙网格。
     *
     * @return 网格；若本帧烘焙预算已用完且该区块尚未烘焙，返回 {@code null}（本帧跳过、下帧继续）
     */
    static RemoteChunkMesh meshFor(ResourceKey<Level> dimension, RemoteChunkData chunk, RemoteBlockView view,
                                   int minY, int maxY, BlockRenderDispatcher dispatcher,
                                   double anchorX, double anchorY, double anchorZ) {
        Map<Long, Entry> entries = CACHE.computeIfAbsent(dimension, ignored -> new ConcurrentHashMap<>());
        long key = key(chunk.chunkX(), chunk.chunkZ());
        Entry existing = entries.get(key);
        if (existing != null && existing.source() == chunk) {
            return existing.mesh();
        }
        if (bakedThisFrame >= MAX_BAKES_PER_FRAME) {
            return null;
        }
        RemoteChunkMesh mesh = RemoteChunkMesh.bake(chunk, view, minY, maxY, dispatcher,
                anchorX, anchorY, anchorZ);
        entries.put(key, new Entry(chunk, mesh));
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
        Map<Long, LocalEntry> entries = LOCAL_CACHE.computeIfAbsent(dimension,
                ignored -> new ConcurrentHashMap<>());
        long key = key(chunkX, chunkZ);
        LocalEntry existing = entries.get(key);
        if (existing != null && tick - existing.builtTick() < LOCAL_REFRESH_TICKS) {
            return existing.mesh();
        }
        if (bakedThisFrame >= MAX_BAKES_PER_FRAME) {
            return null;
        }
        RemoteChunkMesh mesh = RemoteChunkMesh.bakeLocal(chunkX, chunkZ, view, minY, maxY, dispatcher,
                anchorX, anchorY, anchorZ);
        entries.put(key, new LocalEntry(tick, mesh));
        bakedThisFrame++;
        return mesh;
    }

    /** 丢掉已经不在远端缓存里的区块（卸载后不再占内存）。 */
    static void prune(ResourceKey<Level> dimension, Set<Long> liveChunkKeys) {
        Map<Long, Entry> entries = CACHE.get(dimension);
        if (entries == null) {
            return;
        }
        entries.keySet().retainAll(liveChunkKeys);
        if (entries.isEmpty()) {
            CACHE.remove(dimension);
        }
        Map<Long, LocalEntry> localEntries = LOCAL_CACHE.get(dimension);
        if (localEntries != null) {
            localEntries.keySet().retainAll(liveChunkKeys);
            if (localEntries.isEmpty()) {
                LOCAL_CACHE.remove(dimension);
            }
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
        for (Map<Long, Entry> entries : CACHE.values()) {
            total += entries.size();
        }
        return total;
    }

    /** Pin already baked exit meshes before retarget/unload or another portal prunes the live cache. */
    static Map<Long, RemoteChunkMesh> snapshotNear(ResourceKey<Level> dimension, int centerX, int centerZ,
                                                   int radius, long tick) {
        Map<Long, RemoteChunkMesh> snapshot = new java.util.LinkedHashMap<>();
        Map<Long, Entry> streamed = CACHE.getOrDefault(dimension, Map.of());
        Map<Long, LocalEntry> local = LOCAL_CACHE.getOrDefault(dimension, Map.of());
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                long key = key(centerX + dx, centerZ + dz);
                Entry remote = streamed.get(key);
                LocalEntry nearby = local.get(key);
                RemoteChunkMesh mesh = remote != null ? remote.mesh()
                        : nearby != null && tick >= nearby.builtTick() && tick - nearby.builtTick() < LOCAL_REFRESH_TICKS
                        ? nearby.mesh() : null;
                if (mesh != null && !mesh.isEmpty()) snapshot.put(key, mesh);
            }
        }
        return Map.copyOf(snapshot);
    }

    static void clear() {
        CACHE.clear();
        LOCAL_CACHE.clear();
        bakedThisFrame = 0;
    }
}
