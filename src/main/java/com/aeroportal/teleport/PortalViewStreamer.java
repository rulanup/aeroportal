package com.aeroportal.teleport;

import com.aeroportal.AeroPortals;
import com.aeroportal.AeroPortalsNetwork;
import com.aeroportal.net.PortalChunkPayload;
import com.aeroportal.net.PortalChunkUnloadPayload;
import com.aeroportal.net.PortalDimensionStatePayload;
import com.aeroportal.net.PortalTerrainPayload;
import com.aeroportal.portal.FrameSpace;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalFrameProvider;
import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalLink;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.neoforged.neoforge.network.PacketDistributor;

/**
 * 超远门对的远端区块流式同步：玩家走到入口门口时，把出口门周围的区块推给他。
 *
 * <p><b>订阅按物理视区合并：</b>一对双向门在门列表里有两条 {@code PortalLink} 记录
 * （forward/reverse，不同的 {@code link.id()}，指向同一出口或互为入口），但站在同一侧看过去
 * 需要的远端 9×9 区域是同一个。这里以 {@code (玩家, 目标维度, 中心区块X, 中心区块Z)} 作为
 * 物理视区键（仍取出口端点 {@code origin} 所在区块，保持原有首块与卸载中心口径），内部用
 * {@code contributingLinkIds} 记录贡献该视区的所有 link：某条 link 解链/退休只移除其贡献，
 * 贡献集合为空才释放视区并发送卸载。多玩家看同一物理区域仍各自在队列里接收（网络寻址必须），
 * 但同一区块同版本的编码结果通过 {@link RemoteChunkSnapshotWriter} 短时共享。
 *
 * <p>为什么按是否已在该玩家视距内判定：见 {@link #needsRemoteStreaming}。跨维两侧不共享
 * 空间，远端流式仅由门口激活距离决定。
 */
public final class PortalViewStreamer {

    /** 与 {@link PortalChunkWarmer#ACTIVATION_RANGE} 一致：玩家到这个距离内才开始推送。 */
    public static final double ACTIVATION_RANGE = PortalChunkWarmer.ACTIVATION_RANGE;

    /** 推送半径（区块）：9×9 = 81 个区块。 */
    public static final int STREAM_RADIUS_CHUNKS = 4;
    /** 每个玩家每 tick 最多序列化多少个区块，避免一次性卡住主线程。 */
    static final int CHUNKS_PER_TICK = 8;
    /** 全服每 tick 的序列化上限。 */
    static final int GLOBAL_CHUNKS_PER_TICK = CHUNKS_PER_TICK * 3;

    /** 物理视区键：同玩家同目标维度同中心区块的所有有向 link 共享一个流式目标。 */
    private record RegionKey(UUID playerId, ResourceKey<Level> dimension, int centerChunkX, int centerChunkZ) {
    }

    /** 本轮期望集合里某物理视区的需求描述。 */
    private static final class Demand {
        final ServerPlayer player;
        final boolean crossDimension;
        final Set<UUID> linkIds = new LinkedHashSet<>();

        Demand(ServerPlayer player, boolean crossDimension) {
            this.player = player;
            this.crossDimension = crossDimension;
        }
    }

    /**
     * 已建立的流式目标（保存贡献 link 集合，支持部分贡献者解链时只减量、不抖掉整个视区）。
     */
    private static final class SentRegion {
        final RegionKey key;
        final boolean crossDimension;
        final Set<UUID> contributingLinkIds = new LinkedHashSet<>();
        ServerPlayer player;
        UUID primaryLinkId;

        SentRegion(RegionKey key, ServerPlayer player, boolean crossDimension, Set<UUID> contributors) {
            this.key = key;
            this.player = player;
            this.crossDimension = crossDimension;
            this.contributingLinkIds.addAll(contributors);
            this.primaryLinkId = contributors.isEmpty() ? null : contributors.iterator().next();
        }

        void replaceContributors(ServerPlayer newPlayer, Set<UUID> contributors) {
            this.player = newPlayer;
            this.contributingLinkIds.clear();
            this.contributingLinkIds.addAll(contributors);
            if (this.primaryLinkId == null || !contributors.contains(this.primaryLinkId)) {
                this.primaryLinkId = contributors.isEmpty() ? null : contributors.iterator().next();
            }
        }
    }

    private record Pending(SentRegion region, ArrayDeque<ChunkPos> remaining) {
    }

    private record StateKey(UUID playerId, ResourceKey<Level> dimension) {
    }

    private record StateStamp(ResourceKey<Level> dimension, long gameTime) {
    }

    private static final Map<RegionKey, SentRegion> SENT = new HashMap<>();
    private static final ArrayDeque<Pending> QUEUE = new ArrayDeque<>();
    private static final Map<StateKey, StateStamp> LAST_STATE_SENT = new HashMap<>();

    /** 当前有任一玩家订阅的区块并集（按维度存 primitive long key，供方块监听器 O(1) 预过滤，仅服务端主线程访问）。 */
    private static final Map<ResourceKey<Level>, LongOpenHashSet> SUBSCRIBED_CHUNKS = new HashMap<>();

    private PortalViewStreamer() {
    }

    /** 纯判定：同维度是否超出视距（不含跨维恒真）。 */
    public static boolean needsRemoteStreaming(double playerX, double playerZ, int clientViewDistance,
                                               int exitChunkX, int exitChunkZ) {
        return needsRemoteStreaming(playerX, playerZ, clientViewDistance, exitChunkX, exitChunkZ, false);
    }

    /** 跨维度两侧坐标不共享空间，远端流式仅由门口激活距离决定。 */
    public static boolean needsRemoteStreaming(double playerX, double playerZ, int clientViewDistance,
                                               int exitChunkX, int exitChunkZ, boolean crossDimension) {
        if (!Double.isFinite(playerX) || !Double.isFinite(playerZ)) {
            return false;
        }
        if (crossDimension) {
            return true;
        }
        double reach = Math.max(32.0, (Math.max(0, clientViewDistance) - 4) * 16.0);
        double dx = (exitChunkX << 4) + 8.0 - playerX;
        double dz = (exitChunkZ << 4) + 8.0 - playerZ;
        return dx * dx + dz * dz > reach * reach;
    }

    /** 每 tick 调用：维护物理视区期望集合、增量释放/合并贡献者，并按限额出队发送。 */
    public static void tick(MinecraftServer server, Collection<PortalLink> links, PortalFrameProvider frames) {
        if (server == null) {
            return;
        }
        Map<RegionKey, Demand> desired = new HashMap<>();
        if (links != null) {
            for (PortalLink link : links) {
                if (link == null) continue;
                collectSide(server, link, true, frames, desired);
                collectSide(server, link, false, frames, desired);
            }
        }
        // PlotStreamer.tick 即使 links 为空也必须照常调用：它负责给不再可见的船发送 PlotPayload.Remove。
        PlotStreamer.tick(server, links, frames, (player, link, target, center) -> {
            if (!AeroPortalsNetwork.accepts(player, PortalChunkPayload.TYPE)) return;
            PortalGeometry farGeometry = link.b().resolveOrEmpty(frames).orElse(null);
            if (farGeometry == null) return;
            int cx = Mth.floor(farGeometry.origin().x) >> 4;
            int cz = Mth.floor(farGeometry.origin().z) >> 4;
            boolean cross = target != player.serverLevel();
            if (!needsRemoteStreaming(player.getX(), player.getZ(), player.requestedViewDistance(), cx, cz, cross)) return;
            if (cross) sendDimensionStateIfDue(server, player, target);
            RegionKey regionKey = new RegionKey(player.getUUID(), target.dimension(), cx, cz);
            Demand demand = desired.computeIfAbsent(regionKey, k -> new Demand(player, cross));
            demand.linkIds.add(link.id());
        });

        // 1) 退休：desired 中已不存在的物理视区从 SENT 移除（稍后在 SENT 反映最新 desired 后统一发差集卸载）
        List<SentRegion> retired = new ArrayList<>();
        var sentIterator = SENT.entrySet().iterator();
        while (sentIterator.hasNext()) {
            Map.Entry<RegionKey, SentRegion> entry = sentIterator.next();
            if (!desired.containsKey(entry.getKey())) {
                retired.add(entry.getValue());
                sentIterator.remove();
            }
        }
        // 2) 保留与新增：保留的视区原地更新贡献者集合（中心不变绝不重新入队重推！），新增的建 Pending 入队。
        for (Map.Entry<RegionKey, Demand> entry : desired.entrySet()) {
            RegionKey key = entry.getKey();
            Demand demand = entry.getValue();
            SentRegion existing = SENT.get(key);
            if (existing != null) {
                existing.replaceContributors(demand.player, demand.linkIds);
            } else {
                SentRegion created = new SentRegion(key, demand.player, demand.crossDimension, demand.linkIds);
                SENT.put(key, created);
                QUEUE.addLast(new Pending(created,
                        new ArrayDeque<>(orderedChunks(key.centerChunkX(), key.centerChunkZ(), STREAM_RADIUS_CHUNKS))));
            }
        }
        // 丢弃已退休视区在队列里的残留 Pending（正在出队中的条目也会按 SENT 身份再校验一次）
        QUEUE.removeIf(pending -> SENT.get(pending.region().key) != pending.region());

        // 3) 卸载退休区域：此时 SENT.values() 与最新 desired 完全一致，差集不会误伤新目标或共享目标
        for (SentRegion old : retired) {
            unloadUnused(old, SENT.values());
        }

        Set<StateKey> liveStateKeys = new HashSet<>();
        for (RegionKey key : desired.keySet()) {
            liveStateKeys.add(new StateKey(key.playerId(), key.dimension()));
        }
        LAST_STATE_SENT.keySet().retainAll(liveStateKeys);
        rebuildSubscribedIndex();
        drain(server);
    }

    /**
     * 门被清除时从所有物理视区的贡献者集合中移除该 link，贡献清空才停视区推送并发差集卸载。
     */
    public static int releasePortal(UUID linkId) {
        if (linkId == null) {
            return 0;
        }
        List<SentRegion> retired = new ArrayList<>();
        var iterator = SENT.entrySet().iterator();
        while (iterator.hasNext()) {
            SentRegion region = iterator.next().getValue();
            if (region.contributingLinkIds.remove(linkId)) {
                if (region.contributingLinkIds.isEmpty()) {
                    retired.add(region);
                    iterator.remove();
                } else if (linkId.equals(region.primaryLinkId)) {
                    region.primaryLinkId = region.contributingLinkIds.iterator().next();
                }
            }
        }
        QUEUE.removeIf(pending -> SENT.get(pending.region().key) != pending.region());
        for (SentRegion old : retired) {
            unloadUnused(old, SENT.values());
        }
        if (!retired.isEmpty()) {
            Set<StateKey> liveStateKeys = new HashSet<>();
            for (RegionKey key : SENT.keySet()) {
                liveStateKeys.add(new StateKey(key.playerId(), key.dimension()));
            }
            LAST_STATE_SENT.keySet().retainAll(liveStateKeys);
            rebuildSubscribedIndex();
        }
        return retired.size();
    }

    /** 只释放已退休区域独占的区块，仍被剩余目标引用的区块绝不卸载。 */
    private static void unloadUnused(SentRegion old, Collection<SentRegion> remaining) {
        ServerPlayer player = old.player;
        // 卸载会清掉客户端对应缓存：同时清掉外部直发标记，防止后续重推把已卸载块误判为“已有同版本”而跳过
        ExternalMarks.removeDimension(old.key.playerId(), old.key.dimension());
        if (player == null || player.isRemoved() || player.connection == null
                || !AeroPortalsNetwork.accepts(player, PortalChunkUnloadPayload.TYPE)) {
            return;
        }
        int radius = STREAM_RADIUS_CHUNKS;
        List<SentRegion> overlapping = remaining.stream()
                .filter(target -> target.key.playerId().equals(old.key.playerId())
                        && target.key.dimension().equals(old.key.dimension())
                        && Math.abs(target.key.centerChunkX() - old.key.centerChunkX()) <= radius * 2
                        && Math.abs(target.key.centerChunkZ() - old.key.centerChunkZ()) <= radius * 2)
                .toList();
        if (overlapping.isEmpty()) {
            PacketDistributor.sendToPlayer(player, new PortalChunkUnloadPayload(
                    old.key.dimension().location().toString(), old.key.centerChunkX(), old.key.centerChunkZ(), radius));
            return;
        }
        for (ChunkPos chunk : orderedChunks(old.key.centerChunkX(), old.key.centerChunkZ(), radius)) {
            boolean retained = overlapping.stream().anyMatch(target ->
                    Math.abs(chunk.x - target.key.centerChunkX()) <= radius
                            && Math.abs(chunk.z - target.key.centerChunkZ()) <= radius);
            if (!retained) {
                PacketDistributor.sendToPlayer(player, new PortalChunkUnloadPayload(
                        old.key.dimension().location().toString(), chunk.x, chunk.z, 0));
            }
        }
    }

    /** 站在某一侧门口时登记对侧物理视区需求。 */
    private static void collectSide(MinecraftServer server, PortalLink link, boolean sideA,
                                    PortalFrameProvider frames, Map<RegionKey, Demand> desired) {
        PortalEndpoint near = sideA ? link.a() : link.b();
        PortalEndpoint far = sideA ? link.b() : link.a();
        ResourceKey<Level> nearDim = sideA ? link.dimA() : link.dimB();
        ResourceKey<Level> farDim = sideA ? link.dimB() : link.dimA();
        ServerLevel nearLevel = server.getLevel(nearDim);
        ServerLevel farLevel = server.getLevel(farDim);
        if (nearLevel == null || farLevel == null) {
            return;
        }
        if (!(near.space() instanceof FrameSpace.World) && frames.poseOf(near.space()).isEmpty()) {
            return;
        }
        if (!(far.space() instanceof FrameSpace.World) && frames.poseOf(far.space()).isEmpty()) {
            return;
        }
        PortalGeometry nearGeometry = near.resolve(frames);
        PortalGeometry farGeometry = far.resolve(frames);
        ChunkPos exitChunk = new ChunkPos(Mth.floor(farGeometry.origin().x) >> 4,
                Mth.floor(farGeometry.origin().z) >> 4);
        for (ServerPlayer player : nearLevel.players()) {
            if (player.isRemoved() || player.isSpectator()) {
                continue;
            }
            if (player.position().distanceToSqr(nearGeometry.origin().x, nearGeometry.origin().y,
                    nearGeometry.origin().z) > ACTIVATION_RANGE * ACTIVATION_RANGE) {
                continue;
            }
            boolean crossDimension = !farDim.equals(nearDim);
            if (!needsRemoteStreaming(player.getX(), player.getZ(), player.requestedViewDistance(),
                    exitChunk.x, exitChunk.z, crossDimension)) {
                continue;
            }
            if (!AeroPortalsNetwork.accepts(player, PortalChunkPayload.TYPE)) continue;
            if (crossDimension) {
                sendDimensionStateIfDue(server, player, farLevel);
            }
            RegionKey regionKey = new RegionKey(player.getUUID(), farDim, exitChunk.x, exitChunk.z);
            Demand demand = desired.computeIfAbsent(regionKey, k -> new Demand(player, crossDimension));
            demand.linkIds.add(link.id());
        }
    }

    private static void sendDimensionStateIfDue(MinecraftServer server, ServerPlayer player, ServerLevel target) {
        StateKey key = new StateKey(player.getUUID(), target.dimension());
        long gameTime = target.getGameTime();
        StateStamp previous = LAST_STATE_SENT.get(key);
        if (previous != null && previous.dimension().equals(target.dimension())
                && gameTime - previous.gameTime() < 20L) {
            return;
        }
        if (!AeroPortalsNetwork.accepts(player, PortalDimensionStatePayload.TYPE)) return;
        var dimensionType = target.dimensionType();
        String dimensionTypeId = target.dimensionTypeRegistration().unwrapKey()
                .map(typeKey -> typeKey.location().toString()).orElse("");
        PacketDistributor.sendToPlayer(player, new PortalDimensionStatePayload(
                target.dimension().location().toString(),
                target.getMinBuildHeight(),
                target.getHeight(),
                dimensionTypeId,
                dimensionType.effectsLocation().toString(),
                dimensionType.hasSkyLight(),
                dimensionType.hasCeiling(),
                dimensionType.ultraWarm(),
                dimensionType.ambientLight(),
                gameTime,
                target.getDayTime(),
                target.getRainLevel(1.0F),
                target.getThunderLevel(1.0F)));
        LAST_STATE_SENT.put(key, new StateStamp(target.dimension(), gameTime));
    }

    /** 按「距中心由近及远」排出要推送的区块（纯函数，可单测）。 */
    static List<ChunkPos> orderedChunks(int centerX, int centerZ, int radius) {
        List<ChunkPos> chunks = new ArrayList<>();
        int r = Math.max(0, radius);
        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                chunks.add(new ChunkPos(centerX + dx, centerZ + dz));
            }
        }
        chunks.sort(Comparator.comparingInt(pos ->
                (pos.x - centerX) * (pos.x - centerX) + (pos.z - centerZ) * (pos.z - centerZ)));
        return chunks;
    }

    private static void drain(MinecraftServer server) {
        if (QUEUE.isEmpty()) {
            return;
        }
        int budget = GLOBAL_CHUNKS_PER_TICK;
        Map<UUID, Integer> perPlayer = null;
        int guard = GLOBAL_CHUNKS_PER_TICK + QUEUE.size() * CHUNKS_PER_TICK;
        while (budget > 0 && !QUEUE.isEmpty() && guard-- > 0) {
            Pending pending = QUEUE.pollFirst();
            SentRegion region = pending.region();
            if (SENT.get(region.key) != region) {
                continue;
            }
            ServerPlayer player = region.player;
            if (player == null || player.isRemoved() || player.connection == null
                    || !AeroPortalsNetwork.accepts(player, PortalChunkPayload.TYPE)) {
                continue;
            }
            if (perPlayer == null) {
                perPlayer = new HashMap<>();
            }
            UUID playerId = player.getUUID();
            int used = perPlayer.getOrDefault(playerId, 0);
            if (used >= CHUNKS_PER_TICK) {
                QUEUE.addLast(pending);
                continue;
            }
            ServerLevel level = server.getLevel(region.key.dimension());
            if (level == null) {
                continue;
            }
            ChunkPos pos = pending.remaining().pollFirst();
            if (pos == null) {
                continue;
            }
            perPlayer.put(playerId, used + 1);
            long chunkKey = chunkKey(pos.x, pos.z);

            // 外部直发（handleSubscribe 等）已发过当前 revision 且未被本地卸载时，跳过同版本重复序列化。
            boolean skippedAsAlreadySent = false;
            if (ExternalMarks.contains(playerId, region.key.dimension(), chunkKey)) {
                ChunkAccess resident = level.getChunkSource().getChunkNow(pos.x, pos.z);
                long currentRevision = resident == null ? Long.MIN_VALUE
                        : RemoteChunkSnapshotWriter.blockRevisionOf(resident);
                if (resident != null && ExternalMarks.consumeIfMatches(
                        playerId, region.key.dimension(), chunkKey, currentRevision)) {
                    skippedAsAlreadySent = true;
                } else {
                    // revision 已变化（真实方块修改）或标记失效：清掉旧标记走正常重发
                    ExternalMarks.removeOne(playerId, region.key.dimension(), chunkKey);
                }
            }
            if (!skippedAsAlreadySent) {
                ChunkAccess chunk = level.getChunk(pos.x, pos.z, ChunkStatus.FULL, true);
                if (chunk != null) {
                    CompoundTag tag = RemoteChunkSnapshotWriter.writeCached(level, chunk);
                    PacketDistributor.sendToPlayer(player, new PortalChunkPayload(
                            region.key.dimension().location().toString(), pos.x, pos.z, tag));
                }
            }
            budget--;
            if (!pending.remaining().isEmpty()) {
                QUEUE.addLast(pending);
            } else if (!region.crossDimension) {
                sendTerrain(player, level, region.key.centerChunkX(), region.key.centerChunkZ());
            }
        }
    }

    /**
     * 把一片区块重发给某个玩家（含光照层），走精简快照编码器避免重序列化实体与方块实体 NBT。
     */
    public static void resendChunk(ServerPlayer player, ServerLevel level, ChunkPos pos) {
        if (level == null || pos == null || !AeroPortalsNetwork.accepts(player, PortalChunkPayload.TYPE)) {
            return;
        }
        try {
            ChunkAccess chunk = level.getChunk(pos.x, pos.z, ChunkStatus.FULL, true);
            if (chunk == null) {
                return;
            }
            CompoundTag tag = RemoteChunkSnapshotWriter.writeCached(level, chunk);
            PacketDistributor.sendToPlayer(player, new PortalChunkPayload(
                    level.dimension().location().toString(), pos.x, pos.z, tag));
        } catch (RuntimeException broken) {
            AeroPortals.LOGGER.debug("{} cross-portal chunk resend failed at {} {}: {}",
                    AeroPortals.MODID, level.dimension().location(), pos, broken.toString());
        }
    }

    private static void sendTerrain(ServerPlayer player, ServerLevel level, int centerChunkX, int centerChunkZ) {
        if (!AeroPortalsNetwork.accepts(player, PortalTerrainPayload.TYPE)) return;
        int size = 16;
        int baseX = (centerChunkX << 4) + 8 - size / 2;
        int baseZ = (centerChunkZ << 4) + 8 - size / 2;
        int baseY = player.getBlockY();
        byte[] heights = new byte[size * size];
        for (int i = 0; i < size; i++) {
            for (int j = 0; j < size; j++) {
                int surface = level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE,
                        baseX + i, baseZ + j);
                heights[i * size + j] = (byte) Math.max(-16, Math.min(16, surface - baseY));
            }
        }
        PacketDistributor.sendToPlayer(player, new PortalTerrainPayload(
                level.dimension().location().toString(), baseX, baseY, baseZ, size, heights));
        AeroPortals.LOGGER.debug("streamed remote chunks around {} to {}",
                new ChunkPos(centerChunkX, centerChunkZ), player.getGameProfile().getName());
    }

    /**
     * 声明玩家刚通过外部路径（如 {@code handleSubscribe}）收到了这些区块当前版本快照。
     * 只按玩家 UUID 记录，不持有额外 {@code ServerPlayer} 强引用；真实方块 revision 变化后照常重发。
     */
    public static void markExternallySent(net.minecraft.server.level.ServerPlayer player,
            net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level> dimension,
            java.util.Collection<net.minecraft.world.level.ChunkPos> sentPositions) {
        if (player == null || dimension == null || sentPositions == null || sentPositions.isEmpty()) {
            return;
        }
        MinecraftServer server = player.getServer();
        if (server == null) {
            return;
        }
        ServerLevel level = server.getLevel(dimension);
        if (level == null) {
            return;
        }
        for (ChunkPos pos : sentPositions) {
            if (pos == null) continue;
            ChunkAccess chunk = level.getChunkSource().getChunkNow(pos.x, pos.z);
            if (chunk == null) continue;
            long revision = RemoteChunkSnapshotWriter.blockRevisionOf(chunk);
            ExternalMarks.record(player.getUUID(), dimension, chunkKey(pos.x, pos.z), revision);
        }
    }

    /** 客户端离开世界/断线时丢弃该玩家的流式追踪（客户端同时自行清空远端缓存，故不发卸载包）。 */
    public static void forget(ServerPlayer player) {
        if (player == null) {
            return;
        }
        UUID playerId = player.getUUID();
        SENT.entrySet().removeIf(entry -> entry.getKey().playerId().equals(playerId));
        QUEUE.removeIf(pending -> pending.region().key.playerId().equals(playerId));
        LAST_STATE_SENT.keySet().removeIf(key -> key.playerId().equals(playerId));
        ExternalMarks.forget(playerId);
        rebuildSubscribedIndex();
        PlotStreamer.forget(player);
        RemoteEntityStreamer.forget(player);
    }

    public static void reset() {
        PlotStreamer.reset();
        SENT.clear();
        QUEUE.clear();
        LAST_STATE_SENT.clear();
        SUBSCRIBED_CHUNKS.clear();
        ExternalMarks.clear();
        RemoteChunkSnapshotWriter.clearCache();
    }

    /** 诊断/测试：当前有多少个活跃物理视区目标。 */
    public static int trackedRegions() {
        return SENT.size();
    }

    /**
     * 当前所有订阅的快照（供方块/实体监听判断发包对象）。
     * 组件与 record 签名保持不变；物理视区去重后每个玩家同一区域只返回一条订阅。
     */
    public static List<Subscription> subscriptions() {
        List<Subscription> out = new ArrayList<>(SENT.size());
        for (SentRegion region : SENT.values()) {
            ServerPlayer player = region.player;
            if (player == null || player.isRemoved() || player.connection == null) {
                continue;
            }
            UUID linkId = region.primaryLinkId != null
                    ? region.primaryLinkId : region.contributingLinkIds.iterator().next();
            out.add(new Subscription(region.key.playerId(), linkId, region.key.dimension(),
                    region.key.centerChunkX(), region.key.centerChunkZ(), STREAM_RADIUS_CHUNKS, player));
        }
        return List.copyOf(out);
    }

    /** 供方块变更监听器在入表前 O(1) 判断区块是否落在任何订阅的推送范围内（仅服务端主线程调用）。 */
    static boolean isSubscribedChunk(ResourceKey<Level> dimension, int chunkX, int chunkZ) {
        LongOpenHashSet set = SUBSCRIBED_CHUNKS.get(dimension);
        long key = chunkKey(chunkX, chunkZ);
        if (set != null && set.contains(key)) {
            return true;
        }
        if (set == null && SENT.isEmpty()) {
            return false;
        }
        // 兜底扫描（SENT 刚被外部/测试路径修改而索引尚未重建时）
        for (SentRegion region : SENT.values()) {
            if (region.key.dimension().equals(dimension)
                    && Math.abs(region.key.centerChunkX() - chunkX) <= STREAM_RADIUS_CHUNKS
                    && Math.abs(region.key.centerChunkZ() - chunkZ) <= STREAM_RADIUS_CHUNKS) {
                return true;
            }
        }
        return false;
    }

    private static void rebuildSubscribedIndex() {
        SUBSCRIBED_CHUNKS.clear();
        int radius = STREAM_RADIUS_CHUNKS;
        for (SentRegion region : SENT.values()) {
            LongOpenHashSet set = SUBSCRIBED_CHUNKS.computeIfAbsent(
                    region.key.dimension(), ignored -> new LongOpenHashSet(256));
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    set.add(chunkKey(region.key.centerChunkX() + dx, region.key.centerChunkZ() + dz));
                }
            }
        }
    }

    private static long chunkKey(int chunkX, int chunkZ) {
        return ((long) chunkX << 32) ^ (chunkZ & 0xFFFFFFFFL);
    }

    public record Subscription(UUID playerId, UUID linkId, ResourceKey<Level> dimension,
                               int centerChunkX, int centerChunkZ, int radiusChunks, ServerPlayer player) {
    }

    /**
     * 外部直发区块的版本标记纯逻辑（包级静态内部类，供纯无头 JUnit 直接验证去重与失效语义）。
     * 键只含 UUID 与维度/区块值对象，不含任何 {@code ServerPlayer} 引用。
     */
    static final class ExternalMarks {
        private static final int MAX_MARKS = 16384;

        private record MarkKey(UUID playerId, ResourceKey<Level> dimension, long chunkKey) {
        }

        private static final Map<MarkKey, Long> MARKS = new LinkedHashMap<>(256, 0.75F, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<MarkKey, Long> eldest) {
                return size() > MAX_MARKS;
            }
        };

        private ExternalMarks() {
        }

        static void record(UUID playerId, ResourceKey<Level> dimension, long chunkKey, long revision) {
            MARKS.put(new MarkKey(playerId, dimension, chunkKey), revision);
        }

        static boolean contains(UUID playerId, ResourceKey<Level> dimension, long chunkKey) {
            return MARKS.containsKey(new MarkKey(playerId, dimension, chunkKey));
        }

        /**
         * 仅当标记版本与当前版本一致时消费标记并返回 true（可以安全跳过重复快照）；
         * 版本不一致（区块已发生真实修改）时移除陈旧标记并返回 false（必须重发）。
         */
        static boolean consumeIfMatches(UUID playerId, ResourceKey<Level> dimension, long chunkKey,
                                        long currentRevision) {
            MarkKey key = new MarkKey(playerId, dimension, chunkKey);
            Long marked = MARKS.remove(key);
            return marked != null && marked.longValue() == currentRevision;
        }

        static void removeOne(UUID playerId, ResourceKey<Level> dimension, long chunkKey) {
            MARKS.remove(new MarkKey(playerId, dimension, chunkKey));
        }

        static void removeDimension(UUID playerId, ResourceKey<Level> dimension) {
            MARKS.keySet().removeIf(key -> key.playerId().equals(playerId) && key.dimension().equals(dimension));
        }

        static void forget(UUID playerId) {
            MARKS.keySet().removeIf(key -> key.playerId().equals(playerId));
        }

        static void clear() {
            MARKS.clear();
        }

        static int size() {
            return MARKS.size();
        }
    }
}
