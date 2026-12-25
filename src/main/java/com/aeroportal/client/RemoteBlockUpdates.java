package com.aeroportal.client;

import it.unimi.dsi.fastutil.longs.LongSet;
import java.util.LinkedHashMap;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

/**
 * 客户端：把服务端下发的<b>单个方块变更</b>写进远端区块缓存。
 *
 * <p>区块已在缓存里时当场通过 {@link RemoteChunkData#withBlockState} 换实例写回；区块尚未到达时
 * 暂存进有界、带 TTL、按位置合并的待补表，区块落缓存后批量重放一次（只换一次实例、只增一次全局 revision）。
 * 区域卸载/释放时同步清除该区域的待补项，避免上次订阅周期的旧更新在下次重订阅时覆盖新快照。
 */
public final class RemoteBlockUpdates {

    /** 待补更新总条数上限（按合并后的不同坐标条数计）。 */
    static final int MAX_PENDING = 2048;
    /** 待补区块桶数上限（防止每桶一条的洪峰绕过条数上限堆积 Map）。 */
    static final int MAX_PENDING_CHUNKS = 2048;
    /** 待补更新最大存活时间（纳秒，5 秒 ≈ 100 tick）：防止跨订阅周期的迟到旧包污染新快照。 */
    static final long PENDING_TTL_NANOS = 5_000_000_000L;

    private record PendingUpdate(int x, int y, int z, int blockStateId, long createdNanos) {
    }

    /** 维度 → (区块长键 → (方块坐标长键 → 最新待补更新))，三层均 accessOrder 保 LRU 淘汰顺序。 */
    private static final Map<ResourceKey<Level>, LinkedHashMap<Long, LinkedHashMap<Long, PendingUpdate>>> PENDING =
            new LinkedHashMap<>(8, 0.75F, true);

    private static int pendingCount;
    private static int chunkGroupCount;
    private static int appliedCount;

    private RemoteBlockUpdates() {
    }

    /**
     * 应用一条远端方块更新。
     */
    public static void apply(ResourceKey<Level> dimension, int x, int y, int z, int blockStateId) {
        if (dimension == null) {
            return;
        }
        if (applyIfCached(dimension, x, y, z, blockStateId)) {
            return;
        }
        enqueue(dimension, x, y, z, blockStateId, System.nanoTime());
    }

    /** 区块在缓存里就应用并返回 true（含幂等未变）；不在则返回 false。 */
    private static boolean applyIfCached(ResourceKey<Level> dimension, int x, int y, int z, int blockStateId) {
        RemoteChunkData chunk = RemoteChunkStorage.get(dimension, x >> 4, z >> 4);
        if (chunk == null) {
            return false;
        }
        BlockState state = Block.stateById(blockStateId);
        RemoteChunkData updated = chunk.withBlockState(x & 15, y, z & 15, state);
        if (updated == chunk) {
            return true;
        }
        RemoteChunkStorage.putDecoded(dimension, updated);
        appliedCount++;
        return true;
    }

    private static void enqueue(ResourceKey<Level> dimension, int x, int y, int z, int blockStateId, long nowNanos) {
        LinkedHashMap<Long, LinkedHashMap<Long, PendingUpdate>> chunks =
                PENDING.get(dimension);
        if (chunks == null) {
            chunks = new LinkedHashMap<>(16, 0.75F, true);
            PENDING.put(dimension, chunks);
        }
        long chunkKey = RemoteChunkStorage.chunkKey(x >> 4, z >> 4);
        LinkedHashMap<Long, PendingUpdate> positions = chunks.get(chunkKey);
        if (positions == null) {
            positions = new LinkedHashMap<>(16, 0.75F, true);
            chunks.put(chunkKey, positions);
            chunkGroupCount++;
        }
        long posKey = BlockPos.asLong(x, y, z);
        PendingUpdate previous = positions.put(posKey, new PendingUpdate(x, y, z, blockStateId, nowNanos));
        if (previous == null) {
            pendingCount++;
        }
        trim();
    }

    /**
     * 区块到达客户端缓存：重放尚未过期的待补更新（一次批量写回，只 putDecoded 一次）。
     */
    public static void onChunkArrived(ResourceKey<Level> dimension, int chunkX, int chunkZ) {
        onChunkArrivedAt(dimension, chunkX, chunkZ, System.nanoTime());
    }

    /** 包级时钟注入重放入口：供无头单测精确验证 TTL 过滤而无需 sleep。 */
    static void onChunkArrivedAt(ResourceKey<Level> dimension, int chunkX, int chunkZ, long nowNanos) {
        if (dimension == null) {
            return;
        }
        LinkedHashMap<Long, LinkedHashMap<Long, PendingUpdate>> chunks = PENDING.get(dimension);
        if (chunks == null) {
            return;
        }
        LinkedHashMap<Long, PendingUpdate> queued = chunks.remove(RemoteChunkStorage.chunkKey(chunkX, chunkZ));
        if (queued == null) {
            return;
        }
        pendingCount -= queued.size();
        chunkGroupCount--;
        if (chunks.isEmpty()) {
            PENDING.remove(dimension);
        }
        if (queued.isEmpty()) {
            return;
        }
        RemoteChunkData accumulator = RemoteChunkStorage.get(dimension, chunkX, chunkZ);
        if (accumulator == null) {
            // 区块实际没到（例如解码失败）：丢弃而不重新入队，防止无限循环（测试钉死）。
            return;
        }
        int appliedNow = 0;
        for (PendingUpdate update : queued.values()) {
            long age = nowNanos - update.createdNanos();
            if (age > PENDING_TTL_NANOS) {
                // 早于当前订阅周期的陈旧更新：不覆盖新快照
                continue;
            }
            RemoteChunkData next = accumulator.withBlockState(
                    update.x() & 15, update.y(), update.z() & 15, Block.stateById(update.blockStateId()));
            if (next != accumulator) {
                accumulator = next;
                appliedNow++;
            }
        }
        if (appliedNow > 0) {
            RemoteChunkStorage.putDecoded(dimension, accumulator);
            appliedCount += appliedNow;
        }
    }

    /** 区域卸载时清除该范围内待补项（不再调用 RemoteChunkStorage，避免锁顺序反转）。 */
    static void removeChunkKeysInRegion(ResourceKey<Level> dimension, int centerX, int centerZ, int radius) {
        if (dimension == null) {
            return;
        }
        LinkedHashMap<Long, LinkedHashMap<Long, PendingUpdate>> chunks = PENDING.get(dimension);
        if (chunks == null) {
            return;
        }
        int r = Math.max(0, radius);
        var iterator = chunks.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<Long, LinkedHashMap<Long, PendingUpdate>> entry = iterator.next();
            long key = entry.getKey().longValue();
            int cx = (int) (key >> 32);
            int cz = (int) key;
            if (Math.abs(cx - centerX) <= r && Math.abs(cz - centerZ) <= r) {
                pendingCount -= entry.getValue().size();
                chunkGroupCount--;
                iterator.remove();
            }
        }
        if (chunks.isEmpty()) {
            PENDING.remove(dimension);
        }
    }

    /** 按键集合清除待补项（clearExcept 释放区块时调用）。 */
    static void removeChunkKeys(ResourceKey<Level> dimension, LongSet chunkKeys) {
        if (dimension == null || chunkKeys == null || chunkKeys.isEmpty()) {
            return;
        }
        LinkedHashMap<Long, LinkedHashMap<Long, PendingUpdate>> chunks = PENDING.get(dimension);
        if (chunks == null) {
            return;
        }
        var iterator = chunks.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<Long, LinkedHashMap<Long, PendingUpdate>> entry = iterator.next();
            if (chunkKeys.contains(entry.getKey().longValue())) {
                pendingCount -= entry.getValue().size();
                chunkGroupCount--;
                iterator.remove();
            }
        }
        if (chunks.isEmpty()) {
            PENDING.remove(dimension);
        }
    }

    /** 超出条数或桶数上限时按最久未更新顺序淘汰单条。 */
    private static void trim() {
        while ((pendingCount > MAX_PENDING || chunkGroupCount > MAX_PENDING_CHUNKS) && !PENDING.isEmpty()) {
            var dimensions = PENDING.entrySet().iterator();
            Map.Entry<ResourceKey<Level>, LinkedHashMap<Long, LinkedHashMap<Long, PendingUpdate>>> eldestDim =
                    dimensions.next();
            LinkedHashMap<Long, LinkedHashMap<Long, PendingUpdate>> chunks = eldestDim.getValue();
            if (chunks.isEmpty()) {
                dimensions.remove();
                continue;
            }
            var chunkEntries = chunks.entrySet().iterator();
            Map.Entry<Long, LinkedHashMap<Long, PendingUpdate>> eldestChunk = chunkEntries.next();
            LinkedHashMap<Long, PendingUpdate> positions = eldestChunk.getValue();
            if (!positions.isEmpty()) {
                var posIt = positions.entrySet().iterator();
                posIt.next();
                posIt.remove();
                pendingCount--;
            }
            if (positions.isEmpty()) {
                chunkEntries.remove();
                chunkGroupCount--;
            }
            if (chunks.isEmpty()) {
                dimensions.remove();
            }
        }
    }

    /** 诊断/测试：当前待补（尚未重放）的更新条数。 */
    public static int pendingCount() {
        return pendingCount;
    }

    /** 诊断/测试：累计应用了多少条更新。 */
    public static int applied() {
        return appliedCount;
    }

    /** 诊断/测试：清空计数与待补表。 */
    public static void reset() {
        appliedCount = 0;
        pendingCount = 0;
        chunkGroupCount = 0;
        PENDING.clear();
    }
}
