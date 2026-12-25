package com.aeroportal.teleport;

import com.aeroportal.AeroPortalsNetwork;
import com.aeroportal.net.RemoteBlockUpdatePayload;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.network.PacketDistributor;

/**
 * 服务端：把远端视区里的方块变更<b>增量</b>推给正在透过门看那片地形的玩家。
 *
 * <p>同一坐标只保留最后一次写入，每 tick 统一 flush 一次。入表前先按当前订阅区块集合
 * O(1) 预过滤（仅主线程，故普通 {@link LinkedHashMap} 不加锁），无关区块的海量 churn 不再占用
 * {@link #MAX_PENDING} 额度、也不会挤掉真正订阅区块的更新。
 */
public final class RemoteViewBlockWatcher {

    /** 暂存上限（方块条数）。 */
    static final int MAX_PENDING = 4096;

    /** 暂存分组键：维度 + 区块坐标。 */
    private record ChunkKey(ResourceKey<Level> dimension, int chunkX, int chunkZ) {
    }

    private static final Map<ChunkKey, LinkedHashMap<BlockPos, BlockState>> PENDING =
            new LinkedHashMap<>(64, 0.75F, true);

    private static int pendingEntries;

    /**
     * 需要整块重发才能刷新光照的区块 → 最早可发 tick 与首次入表 tick。
     * 光照引擎异步收敛，增量通道只带 blockStateId，故光源/遮光变化延迟 2 tick 后整块重发。
     */
    private static final Map<ChunkKey, LightRefresh> LIGHT_REFRESH = new LinkedHashMap<>();

    private record LightRefresh(long dueTick, long firstSeenTick) {
        private LightRefresh earlier(LightRefresh other) {
            return new LightRefresh(
                    Math.min(this.dueTick, other.dueTick),
                    Math.min(this.firstSeenTick, other.firstSeenTick));
        }
    }

    private static final int LIGHT_REFRESH_DELAY_TICKS = 2;
    private static final int MAX_LIGHT_DELAY_TICKS = 20;

    /**
     * 同一区块持续蔓延时的最小重发间隔（tick）：首次光照刷新仍 2 tick 即发，不因限速丢更新；
     * 只有同区块连续反复触发时才按间隔限速，避免蔓延期间每 2 tick 重编码+整列重发。
     */
    private static final int LIGHT_MIN_RESEND_INTERVAL_TICKS = 10;

    /** 上次光照重发完成的 tick（小容量 LRU，硬上限兜住内存）。 */
    private static final Map<ChunkKey, Long> LAST_LIGHT_SENT = new LinkedHashMap<>(64, 0.75F, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<ChunkKey, Long> eldest) {
            return size() > 1024;
        }
    };

    private RemoteViewBlockWatcher() {
    }

    /**
     * 记录一次方块落定（由 {@code LevelChunk#setBlockState} 的 RETURN 注入调用）。
     */
    public static void onBlockChanged(Level level, BlockPos pos, BlockState previous, BlockState state) {
        if (!(level instanceof ServerLevel serverLevel) || pos == null || state == null) {
            return;
        }
        if (!serverLevel.getServer().isSameThread()) {
            return;
        }
        if (PortalViewStreamer.trackedRegions() == 0) {
            return;
        }
        ResourceKey<Level> dimension = level.dimension();
        int chunkX = pos.getX() >> 4;
        int chunkZ = pos.getZ() >> 4;
        // 入表前按订阅区块 O(1) 预过滤：没人订阅的区块无论增量还是光照刷新最终都会被 match 丢弃，
        // 提前丢弃既不改变任何外发结果，也避免无关 churn 挤满 4096 上限淘汰核心视野的真更新。
        if (!PortalViewStreamer.isSubscribedChunk(dimension, chunkX, chunkZ)) {
            return;
        }
        ChunkKey key = new ChunkKey(dimension, chunkX, chunkZ);
        if (previous == null
                || previous.getLightEmission() != state.getLightEmission()
                || previous.getLightBlock(level, pos) != state.getLightBlock(level, pos)) {
            long now = serverLevel.getServer().getTickCount();
            LIGHT_REFRESH.merge(key, new LightRefresh(now + LIGHT_REFRESH_DELAY_TICKS, now),
                    LightRefresh::earlier);
        }
        LinkedHashMap<BlockPos, BlockState> blocks = PENDING.get(key);
        if (blocks == null) {
            blocks = new LinkedHashMap<>(16, 0.75F, true);
            PENDING.put(key, blocks);
        }
        if (blocks.put(pos.immutable(), state) == null) {
            pendingEntries++;
            trim();
        }
    }

    /** 每 tick flush 一次：本 tick 只取一次订阅快照并复用同一分桶表供光照重发与增量使用。 */
    public static void tick(MinecraftServer server) {
        if (server == null || (PENDING.isEmpty() && LIGHT_REFRESH.isEmpty())) {
            return;
        }
        List<PortalViewStreamer.Subscription> subscriptions = PortalViewStreamer.subscriptions();
        Map<ResourceKey<Level>, List<PortalViewStreamer.Subscription>> byDimension = new HashMap<>();
        for (PortalViewStreamer.Subscription subscription : subscriptions) {
            byDimension.computeIfAbsent(subscription.dimension(), ignored -> new ArrayList<>())
                    .add(subscription);
        }
        // 光照刷新排在增量之前（它可能整块覆盖）
        flushLightRefresh(server, subscriptions, byDimension);
        if (PENDING.isEmpty()) {
            return;
        }
        Iterator<Map.Entry<ChunkKey, LinkedHashMap<BlockPos, BlockState>>> chunks = PENDING.entrySet().iterator();
        while (chunks.hasNext()) {
            Map.Entry<ChunkKey, LinkedHashMap<BlockPos, BlockState>> entry = chunks.next();
            ChunkKey key = entry.getKey();
            LinkedHashMap<BlockPos, BlockState> blocks = entry.getValue();
            List<PortalViewStreamer.Subscription> matched = match(byDimension.get(key.dimension()), key);
            if (!matched.isEmpty()) {
                String dimensionId = key.dimension().location().toString();
                for (Map.Entry<BlockPos, BlockState> block : blocks.entrySet()) {
                    int stateId = Block.getId(block.getValue());
                    BlockPos pos = block.getKey();
                    for (PortalViewStreamer.Subscription subscription : matched) {
                        if (!AeroPortalsNetwork.accepts(subscription.player(), RemoteBlockUpdatePayload.TYPE)) {
                            continue;
                        }
                        PacketDistributor.sendToPlayer(subscription.player(), new RemoteBlockUpdatePayload(
                                dimensionId, pos.getX(), pos.getY(), pos.getZ(), stateId));
                    }
                }
            }
            pendingEntries -= blocks.size();
            chunks.remove();
        }
        pendingEntries = 0;
    }

    /** 把到期需要刷新光照的区块整块重发给订阅者。 */
    private static void flushLightRefresh(
            MinecraftServer server,
            List<PortalViewStreamer.Subscription> subscriptions,
            Map<ResourceKey<Level>, List<PortalViewStreamer.Subscription>> byDimension) {
        if (LIGHT_REFRESH.isEmpty()) {
            return;
        }
        if (subscriptions.isEmpty()) {
            LIGHT_REFRESH.clear();
            return;
        }
        long now = server.getTickCount();
        Iterator<Map.Entry<ChunkKey, LightRefresh>> due = LIGHT_REFRESH.entrySet().iterator();
        while (due.hasNext()) {
            Map.Entry<ChunkKey, LightRefresh> entry = due.next();
            LightRefresh refresh = entry.getValue();
            if (refresh.dueTick() > now && now - refresh.firstSeenTick() <= MAX_LIGHT_DELAY_TICKS) {
                continue;
            }
            ChunkKey key = entry.getKey();
            List<PortalViewStreamer.Subscription> matched = match(byDimension.get(key.dimension()), key);
            if (matched.isEmpty()) {
                due.remove();
                continue;
            }
            Long lastSent = LAST_LIGHT_SENT.get(key);
            if (lastSent != null && now - lastSent < LIGHT_MIN_RESEND_INTERVAL_TICKS) {
                // 限速而不是丢弃：推迟到本间隔到期后再发，保证光照最终一定刷新
                entry.setValue(new LightRefresh(lastSent + LIGHT_MIN_RESEND_INTERVAL_TICKS, refresh.firstSeenTick()));
                continue;
            }
            due.remove();
            LAST_LIGHT_SENT.put(key, now);
            ServerLevel level = server.getLevel(key.dimension());
            if (level == null) {
                continue;
            }
            net.minecraft.world.level.ChunkPos chunkPos =
                    new net.minecraft.world.level.ChunkPos(key.chunkX(), key.chunkZ());
            for (PortalViewStreamer.Subscription subscription : matched) {
                PortalViewStreamer.resendChunk(subscription.player(), level, chunkPos);
            }
        }
    }

    /** 该区块落在哪些订阅的推送半径内；同一玩家有多扇门重叠时只保留一条（一包就够）。 */
    private static List<PortalViewStreamer.Subscription> match(
            List<PortalViewStreamer.Subscription> candidates, ChunkKey key) {
        if (candidates == null || candidates.isEmpty()) {
            return List.of();
        }
        List<PortalViewStreamer.Subscription> matched = new ArrayList<>();
        Set<UUID> players = candidates.size() > 1 ? new HashSet<>() : null;
        for (PortalViewStreamer.Subscription subscription : candidates) {
            if (Math.abs(key.chunkX() - subscription.centerChunkX()) > subscription.radiusChunks()
                    || Math.abs(key.chunkZ() - subscription.centerChunkZ()) > subscription.radiusChunks()) {
                continue;
            }
            if (players != null && !players.add(subscription.playerId())) {
                continue;
            }
            matched.add(subscription);
        }
        return matched.isEmpty() ? List.of() : matched;
    }

    /** 超出上限时按最久没被更新顺序丢单条。 */
    private static void trim() {
        while (pendingEntries > MAX_PENDING && !PENDING.isEmpty()) {
            Iterator<Map.Entry<ChunkKey, LinkedHashMap<BlockPos, BlockState>>> chunks = PENDING.entrySet().iterator();
            if (!chunks.hasNext()) {
                return;
            }
            Map.Entry<ChunkKey, LinkedHashMap<BlockPos, BlockState>> eldest = chunks.next();
            LinkedHashMap<BlockPos, BlockState> blocks = eldest.getValue();
            Iterator<BlockPos> oldest = blocks.keySet().iterator();
            if (oldest.hasNext()) {
                oldest.next();
                oldest.remove();
                pendingEntries--;
            }
            if (blocks.isEmpty()) {
                chunks.remove();
            }
        }
    }

    /** 诊断/测试：当前暂存（尚未 flush）的方块变更条数。 */
    public static int pending() {
        return pendingEntries;
    }

    /** 服务端停止时清空暂存。 */
    public static void reset() {
        LIGHT_REFRESH.clear();
        LAST_LIGHT_SENT.clear();
        PENDING.clear();
        pendingEntries = 0;
    }
}
