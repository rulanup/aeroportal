package com.aeroportal.client;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.nbt.CompoundTag;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 外来维度的区块缓存：<b>服务端流式下发、客户端解码后的方块与光照快照</b>。
 *
 * <p>它不进入原版 {@code ClientChunkCache}。写入即解码成 {@link RemoteChunkData}，读侧是
 * {@link RemoteBlockView}。全量包 {@link #put} 若解出与当前缓存完全等价的内容，保留原实例不替换，
 * 使按对象身份失效的 {@code RemoteMeshCache} 直接命中已有网格；真实内容/光照变化才换实例。
 */
public final class RemoteChunkStorage {

    private static final Logger LOGGER = LoggerFactory.getLogger("aeroportal-remote");

    private static final Map<ResourceKey<Level>, Map<Long, RemoteChunkData>> CHUNKS = new ConcurrentHashMap<>();
    private static final Map<ResourceKey<Level>, Map<Long, RemoteChunkData>> SNAPSHOTS = new ConcurrentHashMap<>();

    /** 内容版本：任何一次写入/释放都会自增，渲染侧用它做缓存失效。 */
    private static volatile long revision;

    private RemoteChunkStorage() {
    }

    private static long key(int chunkX, int chunkZ) {
        return ((long) chunkX << 32) ^ (chunkZ & 0xFFFFFFFFL);
    }

    public static void put(ResourceKey<Level> dimension, int chunkX, int chunkZ, CompoundTag data) {
        if (dimension == null || data == null) {
            return;
        }
        RemoteChunkData decoded;
        try {
            RemoteDimensionState state = RemoteDimensionStateCache.get(dimension);
            decoded = state == null
                    ? RemoteChunkData.decode(chunkX, chunkZ, data)
                    : RemoteChunkData.decode(chunkX, chunkZ, data, state.minBuildHeight(), state.height());
        } catch (RuntimeException broken) {
            LOGGER.warn("skipping undecodable remote chunk {} {}", chunkX, chunkZ, broken);
            return;
        }
        // 内容（含 SkyLight/BlockLight 光照字节与群系）完全相等时保留原实例：
        // RemoteMeshCache 以 RemoteChunkData 对象身份判失效，不换实例就不会白白整列重烘焙。
        Map<Long, RemoteChunkData> map = CHUNKS.get(dimension);
        RemoteChunkData existing = map == null ? null : map.get(key(decoded.chunkX(), decoded.chunkZ()));
        if (existing != null && existing.sameContentAs(decoded)) {
            return;
        }
        putDecoded(dimension, decoded);
    }

    /**
     * 把已解码的区块实例直接放进缓存（方块增量更新的写入口）。
     * 注意：本入口始终按原语义换实例并自增 revision（调用方 {@code RemoteBlockUpdates} 已做幂等判断）。
     */
    public static synchronized void putDecoded(ResourceKey<Level> dimension, RemoteChunkData data) {
        if (dimension == null || data == null) {
            return;
        }
        CHUNKS.computeIfAbsent(dimension, ignored -> new ConcurrentHashMap<>())
                .put(key(data.chunkX(), data.chunkZ()), data);
        SNAPSHOTS.remove(dimension);
        revision++;
    }

    /** 释放一片区域（服务端的卸载通知）：同步清掉该区域的待补方块更新并释放对应远端网格。 */
    public static synchronized int clearRegion(ResourceKey<Level> dimension, int centerChunkX, int centerChunkZ, int radius) {
        int r = Math.max(0, radius);
        RemoteBlockUpdates.removeChunkKeysInRegion(dimension, centerChunkX, centerChunkZ, r);
        Map<Long, RemoteChunkData> chunks = CHUNKS.get(dimension);
        if (chunks == null) {
            return 0;
        }
        LongOpenHashSet removedKeys = new LongOpenHashSet();
        int removed = 0;
        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                long k = key(centerChunkX + dx, centerChunkZ + dz);
                if (chunks.remove(k) != null) {
                    removed++;
                    removedKeys.add(k);
                }
            }
        }
        if (removed > 0) {
            SNAPSHOTS.remove(dimension);
            revision++;
            RemoteMeshCache.releaseRemovedRemoteMeshes(dimension, removedKeys);
        }
        if (chunks.isEmpty()) {
            CHUNKS.remove(dimension);
        }
        return removed;
    }

    /**
     * 只保留 keep 里的区块，其余全部释放；返回释放数量。
     */
    public static synchronized int clearExcept(ResourceKey<Level> dimension, Set<Long> keep) {
        Map<Long, RemoteChunkData> chunks = CHUNKS.get(dimension);
        if (chunks == null) {
            return 0;
        }
        LongOpenHashSet removedKeys = new LongOpenHashSet();
        int removed = 0;
        for (Long k : new java.util.ArrayList<>(chunks.keySet())) {
            if (keep != null && keep.contains(k)) {
                continue;
            }
            if (chunks.remove(k) != null) {
                removed++;
                removedKeys.add(k.longValue());
            }
        }
        if (removed > 0) {
            SNAPSHOTS.remove(dimension);
            revision++;
            RemoteBlockUpdates.removeChunkKeys(dimension, removedKeys);
            RemoteMeshCache.releaseRemovedRemoteMeshes(dimension, removedKeys);
        }
        if (chunks.isEmpty()) {
            CHUNKS.remove(dimension, chunks);
        }
        return removed;
    }

    /** 区块键：与内部 key 同一公式，供清除链路构造保留集合。 */
    public static long chunkKey(int chunkX, int chunkZ) {
        return key(chunkX, chunkZ);
    }

    /** 当前缓存的区块数（全部维度合计），供冒烟 harness 与诊断使用。 */
    public static int size() {
        int total = 0;
        for (Map<Long, RemoteChunkData> chunks : CHUNKS.values()) {
            total += chunks.size();
        }
        return total;
    }

    public static int size(ResourceKey<Level> dimension) {
        Map<Long, RemoteChunkData> chunks = CHUNKS.get(dimension);
        return chunks == null ? 0 : chunks.size();
    }

    public static long revision() {
        return revision;
    }

    /** Lock-free for repeated reads. Published maps are never edited in place. */
    public static Map<Long, RemoteChunkData> snapshot(ResourceKey<Level> dimension) {
        var cached = SNAPSHOTS.get(dimension);
        if (cached != null) return cached;
        return CHUNKS.containsKey(dimension) ? publish(dimension) : Map.of();
    }

    // Mutations and the first copy share one lock. A slow reader cannot republish after unload.
    private static synchronized Map<Long, RemoteChunkData> publish(ResourceKey<Level> dimension) {
        Map<Long, RemoteChunkData> chunks = CHUNKS.get(dimension);
        if (chunks == null) return Map.of();
        return SNAPSHOTS.computeIfAbsent(dimension, ignored -> Collections.unmodifiableMap(new HashMap<>(chunks)));
    }

    public static RemoteChunkData get(ResourceKey<Level> dimension, int chunkX, int chunkZ) {
        Map<Long, RemoteChunkData> chunks = CHUNKS.get(dimension);
        return chunks == null ? null : chunks.get(key(chunkX, chunkZ));
    }

    public static synchronized void clear() {
        CHUNKS.clear();
        SNAPSHOTS.clear();
        revision++;
    }
}
