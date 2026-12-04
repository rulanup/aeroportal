package com.aeroportal.client;

import java.util.HashMap;
import java.util.Map;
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
        CHUNKS.computeIfAbsent(dimension, ignored -> new ConcurrentHashMap<>())
                .put(key(chunkX, chunkZ), decoded);
        revision++;
    }

    /** 释放一片区域（服务端的卸载通知）：玩家离开门口或门解链时调用。 */
    public static int clearRegion(ResourceKey<Level> dimension, int centerChunkX, int centerChunkZ, int radius) {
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
            revision++;
        }
        if (chunks.isEmpty()) {
            CHUNKS.remove(dimension);
        }
        return removed;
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

    /** 渲染侧用的只读快照：一次帧内不再加锁。 */
    public static Map<Long, RemoteChunkData> snapshot(ResourceKey<Level> dimension) {
        Map<Long, RemoteChunkData> chunks = CHUNKS.get(dimension);
        return chunks == null ? Map.of() : new HashMap<>(chunks);
    }

    public static RemoteChunkData get(ResourceKey<Level> dimension, int chunkX, int chunkZ) {
        Map<Long, RemoteChunkData> chunks = CHUNKS.get(dimension);
        return chunks == null ? null : chunks.get(key(chunkX, chunkZ));
    }

    public static void clear() {
        CHUNKS.clear();
        revision++;
    }
}
