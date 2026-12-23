package com.aeroportal.client;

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
 * <p>它<b>不是</b> {@code ClientChunkCache} 的替代品，也从不写回原版区块表：
 * 主视角的区块、光照、实体一律只来自玩家真正所在的维度。这里只服务于
 * 「透过门看远处」这条链路——门对相距超过客户端视距时，出口那片区块原版根本不会下发。
 *
 * <p>写入即解码（{@link RemoteChunkData}），读侧是 {@link RemoteBlockView}。
 * {@code revision} 每次内容变化自增，渲染侧据此判断是否需要重建网格缓存。
 */
public final class RemoteChunkStorage {

    private static final Logger LOGGER = LoggerFactory.getLogger("aeroportal-remote");

    private static final Map<ResourceKey<Level>, Map<Long, RemoteChunkData>> CHUNKS = new ConcurrentHashMap<>();
    // Shared by the environment, terrain, picking and sibling views until this dimension changes.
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
            // 单个区块解不出来只丢这一块：让异常冒到 tick 里会整帧崩，而远端层本来是可选的。
            LOGGER.warn("skipping undecodable remote chunk {} {}", chunkX, chunkZ, broken);
            return;
        }
        putDecoded(dimension, decoded);
    }

    /**
     * 把<b>已解码</b>的区块实例直接放进缓存（方块增量更新的写入口）。
     *
     * <p>为什么不复用 {@link #put}：那条入口收的是区块 NBT，每次都要按调色板重解 24 个区段；
     * 而一条方块更新只有一个方块变了，走 NBT 等于为一个方块重解整片地形。
     * 这里只换实例并自增 revision，{@link RemoteMeshCache} 的"身份失效"照旧生效。
     *
     * <p>为什么 revision 必须自增：它同时是渲染侧的粗粒度失效信号（地形桥、维度状态重算）；
     * 漏掉这一步会让某些依赖 revision 的路径看不到这次改动。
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

    /** 释放一片区域（服务端的卸载通知）：玩家离开门口或门解链时调用。 */
    public static synchronized int clearRegion(ResourceKey<Level> dimension, int centerChunkX, int centerChunkZ, int radius) {
        Map<Long, RemoteChunkData> chunks = CHUNKS.get(dimension);
        if (chunks == null) {
            return 0;
        }
        int r = Math.max(0, radius);
        int removed = 0;
        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                if (chunks.remove(key(centerChunkX + dx, centerChunkZ + dz)) != null) {
                    removed++;
                }
            }
        }
        if (removed > 0) {
            SNAPSHOTS.remove(dimension);
            revision++;
        }
        if (chunks.isEmpty()) {
            CHUNKS.remove(dimension);
        }
        return removed;
    }

    /**
     * 只保留 {@code keep} 里的区块，其余全部释放；返回释放数量。
     *
     * <p><b>为什么需要"保留集合"而不是 {@link #clearRegion}：</b>客户端缓存是按区块共享的，
     * 两扇门的出口区域可以重叠。门被清除时若按半径整片清，会把另一扇仍在使用的门挖掉一块，
     * 表现为"删了一扇门，旁边那扇门里出现一条虚空裂缝"。保留集合由
     * {@link PortalRemovalCleanup} 按<b>剩余门</b>重算，等价于一次引用计数回收。
     */
    public static synchronized int clearExcept(ResourceKey<Level> dimension, Set<Long> keep) {
        Map<Long, RemoteChunkData> chunks = CHUNKS.get(dimension);
        if (chunks == null) {
            return 0;
        }
        int removed = 0;
        for (Long key : new java.util.ArrayList<>(chunks.keySet())) {
            if (keep != null && keep.contains(key)) {
                continue;
            }
            if (chunks.remove(key) != null) {
                removed++;
            }
        }
        if (removed > 0) {
            SNAPSHOTS.remove(dimension);
            revision++;
        }
        if (chunks.isEmpty()) {
            CHUNKS.remove(dimension, chunks);
        }
        return removed;
    }

    /** 区块键：与内部 {@code key} 同一公式，供清除链路构造"保留集合"（两处公式必须一致）。 */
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
