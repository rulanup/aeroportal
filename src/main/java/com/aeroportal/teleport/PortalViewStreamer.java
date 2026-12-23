package com.aeroportal.teleport;

import com.aeroportal.AeroPortals;
import com.aeroportal.net.PortalChunkPayload;
import com.aeroportal.net.PortalChunkUnloadPayload;
import com.aeroportal.net.PortalDimensionStatePayload;
import com.aeroportal.net.PortalTerrainPayload;
import com.aeroportal.portal.FrameSpace;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalFrameProvider;
import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalLink;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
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
 * <p><b>为什么必须有这一步：</b>出口超出客户端视距时，原版根本不会下发那片区块，
 * 客户端离屏通道只能画到天空——这就是"透过门看过去什么都没有"。服务端这里把区块
 * （含方块实体与 SkyLight/BlockLight）序列化下发，客户端解码成只读方块视图后
 * 在离屏 FBO 里画出真实方块（{@code RemoteTerrainRenderer}）。
 *
 * <p><b>为什么按"是否已在该玩家视距内"判定：</b>视距内的区块原版会正常同步，
 * 再发一遍纯属浪费带宽；只有出口落在视距外才需要这条旁路。判定用客户端自己的
 * 视距请求（{@code requestedViewDistance}），而不是服务端配置值——两者经常不同。
 *
 * <p><b>为什么要逐 tick 限额：</b>{@code ChunkSerializer.write} 是同步且不便宜的，
 * 一次推 25 个区块会在主线程上造成可见卡顿。这里每 tick 只发 {@link #CHUNKS_PER_TICK} 个，
 * 剩下的排队，玩家走到门口的那一两秒足够发完。
 */
public final class PortalViewStreamer {

    /** 与 {@link PortalChunkWarmer#ACTIVATION_RANGE} 一致：玩家到这个距离内才开始推送。 */
    public static final double ACTIVATION_RANGE = PortalChunkWarmer.ACTIVATION_RANGE;
    /**
     * 推送半径（区块）：以出口门所在区块为中心。
     *
     * <p><b>为什么是 4：</b>透过 2×3 的门洞往斜前方看，视锥纵深大约覆盖 60~80 格；
     * 半径 2（5×5 区块 = 80×80 格）只够看到门口一小片，稍微斜视就是虚空。
     * 半径 4 = 9×9 = 144×144 格，配合离屏层的视锥裁剪正好盖住这个纵深。
     */
    public static final int STREAM_RADIUS_CHUNKS = 4;
    /** 每个玩家每 tick 最多序列化多少个区块，避免一次性卡住主线程。 */
    static final int CHUNKS_PER_TICK = 8;
    /** 全服每 tick 的序列化上限：多人同时站在门口时按轮转公平分配，不互相饿死。 */
    static final int GLOBAL_CHUNKS_PER_TICK = CHUNKS_PER_TICK * 3;

    private record Key(UUID player, UUID link) {
    }

    /**
     * 一个「玩家 × 门」的推送目标。
     *
     * <p>直接持有 {@link ServerPlayer} 而不是按 UUID 回查 {@code PlayerList}：
     * 集成服务器与测试夹具里的玩家不一定在 PlayerList 中（GameTest 的玩家只挂在 level 上），
     * 回查会静默丢掉这些玩家。
     */
    private record Target(ServerPlayer player, ResourceKey<Level> dimension, int centerChunkX, int centerChunkZ,
                          boolean streamChunks, boolean crossDimension) {
    }

    private record Pending(ServerPlayer player, Key key, ResourceKey<Level> dimension, int centerChunkX,
                           int centerChunkZ, boolean crossDimension, List<ChunkPos> remaining) {
    }

    private record StateStamp(ResourceKey<Level> dimension, long gameTime) {
    }

    private static final Map<Key, Target> SENT = new HashMap<>();
    private static final ArrayDeque<Pending> QUEUE = new ArrayDeque<>();
    private static final Map<Key, StateStamp> LAST_STATE_SENT = new HashMap<>();

    private PortalViewStreamer() {
    }

    /**
     * 纯判定：出口区块是否落在该玩家的客户端视距之外。
     *
     * <p>抽成静态纯函数是为了能单测——判定写错的表现是"永远不发"或"每 tick 重发"，
     * 两者都不会崩，靠肉眼在实机里极难分辨。
     *
     * @param playerX           玩家 X
     * @param playerZ           玩家 Z
     * @param clientViewDistance 客户端请求的视距（区块）
     * @param exitChunkX        出口门所在区块 X
     * @param exitChunkZ        出口门所在区块 Z
     */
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
        // 原版只保证"视距内"的区块会进客户端，但**进得了 ClientChunkCache 不等于画得出来**：
        // 离屏通道复用主相机的 ViewArea 网格，出口落在网格外时原版一个区段都取不到（中远距离盲区）。
        // 因此提前 (viewDistance - 4) 个区块就开始推送，把 200~260 格这种"区块已同步但画不到"的距离也盖住。
        // 下限 32 格：视距极小的客户端（或测试夹具）也要能拿到出口区块。
        double reach = Math.max(32.0, (Math.max(0, clientViewDistance) - 4) * 16.0);
        double dx = (exitChunkX << 4) + 8.0 - playerX;
        double dz = (exitChunkZ << 4) + 8.0 - playerZ;
        return dx * dx + dz * dz > reach * reach;
    }

    /** 每 tick 调用：维护「谁该收哪片远端区块」的期望集合，并按限额出队发送。 */
    public static void tick(MinecraftServer server, Collection<PortalLink> links, PortalFrameProvider frames) {
        if (server == null) {
            return;
        }
        Map<Key, Target> desired = new HashMap<>();
        Set<Key> liveLinks = new HashSet<>();
        for (PortalLink link : links) {
            liveLinks.add(new Key(null, link.id()));
            collectSide(server, link, true, frames, desired);
            collectSide(server, link, false, frames, desired);
        }
        // 玩家走远、换侧、出口移动或门被解链：释放旧区域，再为新的目标重新排队。
        // Key 只含玩家与门 ID：穿门后它不变，但此时所需的对侧区块已经换了，不能只 containsKey。
        PlotStreamer.tick(server, links, frames, (player, link, target, center) -> {
            Key key = new Key(player.getUUID(), link.id());
            if (desired.containsKey(key)) return;
            int cx = Mth.floor(center.x) >> 4, cz = Mth.floor(center.z) >> 4;
            boolean cross = target != player.serverLevel();
            if (!needsRemoteStreaming(player.getX(), player.getZ(), player.requestedViewDistance(), cx, cz, cross)) return;
            if (cross) sendDimensionStateIfDue(server, player, link, target);
            desired.put(key, new Target(player, target.dimension(), cx, cz, true, cross));
        });
        for (Map.Entry<Key, Target> entry : new ArrayList<>(SENT.entrySet())) {
            Key key = entry.getKey();
            Target target = entry.getValue();
            if (target.equals(desired.get(key))) {
                continue;
            }
            SENT.remove(key);
            // Pending 也按同一个 key 归属；旧队列必须丢掉，否则它会占住新目标的 queued 标记。
            QUEUE.removeIf(pending -> pending.key().equals(key));
            ServerPlayer player = target.player();
            if (player == null || player.isRemoved() || player.connection == null) {
                continue;
            }
            unloadUnused(target, desired.values());
        }
        // 新出现的需求：入队（同一个 key 已在队列里就不重复入队）。
        Set<Key> queued = new HashSet<>();
        for (Pending pending : QUEUE) {
            queued.add(pending.key());
        }
        for (Map.Entry<Key, Target> entry : desired.entrySet()) {
            Key key = entry.getKey();
            Target target = entry.getValue();
            if (SENT.containsKey(key) || queued.contains(key)) {
                continue;
            }
            SENT.put(key, target);
            QUEUE.add(new Pending(target.player(), key, target.dimension(),
                    target.centerChunkX(), target.centerChunkZ(), target.crossDimension(),
                    target.streamChunks()
                            ? orderedChunks(target.centerChunkX(), target.centerChunkZ(), STREAM_RADIUS_CHUNKS)
                            : List.of()));
        }
        LAST_STATE_SENT.keySet().removeIf(key -> !desired.containsKey(key));
        drain(server);
    }

    /**
     * 门被清除时立刻停掉它的推送，并归还它独占的远端区块。
     *
     * <p><b>为什么不能只等下一 tick 的差分：</b>{@link #tick} 是按"门列表里还有没有它"重算的，
     * 记录删掉后它确实会在下一 tick 被回收，但那一步只会发<b>区块卸载包</b>；
     * 客户端此时已经拿到了"门被移除"的通知，需要的是"哪些远端区块该留、哪些该丢"的确定答案。
     * 早一步把服务端的发送状态清干净，客户端那边的引用计数才不会和仍在排队的包打架
     * （排队中的区块包会让刚被清掉的区域又长回来）。
     *
     * <p>仍然共享给同一玩家其它门的区域<b>不会</b>被卸载：回收走 {@link #unloadUnused}，
     * 它按剩余目标求差集，只发真正的差集。
     *
     * @return 被停掉的「玩家 × 门」目标数量
     */
    public static int releasePortal(UUID linkId) {
        if (linkId == null) {
            return 0;
        }
        // 先清排队与状态戳：否则排队中的区块包会在卸载之后又把同一片区域推回来
        QUEUE.removeIf(pending -> linkId.equals(pending.key().link()));
        LAST_STATE_SENT.keySet().removeIf(key -> linkId.equals(key.link()));
        List<Key> keys = new ArrayList<>();
        for (Key key : SENT.keySet()) {
            if (linkId.equals(key.link())) {
                keys.add(key);
            }
        }
        if (keys.isEmpty()) {
            return 0;
        }
        // 剩余目标必须在移除之前快照：unloadUnused 的差集判定要看"还有谁需要这片区块"
        Map<Key, Target> remaining = new HashMap<>(SENT);
        List<Target> released = new ArrayList<>();
        for (Key key : keys) {
            Target target = SENT.remove(key);
            remaining.remove(key);
            if (target != null) {
                released.add(target);
            }
        }
        for (Target target : released) {
            ServerPlayer player = target.player();
            if (player == null || player.isRemoved() || player.connection == null) {
                continue;
            }
            unloadUnused(target, remaining.values());
        }
        return keys.size();
    }

    /** 客户端缓存按区块共享；一个门退休时不能清掉其它门（或新目标）仍持有的区域。 */
    private static void unloadUnused(Target old, Collection<Target> desired) {
        if (!old.streamChunks()) {
            return;
        }
        int radius = STREAM_RADIUS_CHUNKS;
        List<Target> overlapping = desired.stream().filter(target -> target.streamChunks()
                && target.player().getUUID().equals(old.player().getUUID())
                && target.dimension().equals(old.dimension())
                && Math.abs(target.centerChunkX() - old.centerChunkX()) <= radius * 2
                && Math.abs(target.centerChunkZ() - old.centerChunkZ()) <= radius * 2).toList();
        if (overlapping.isEmpty()) {
            PacketDistributor.sendToPlayer(old.player(), new PortalChunkUnloadPayload(
                    old.dimension().location().toString(), old.centerChunkX(), old.centerChunkZ(), radius));
            return;
        }
        // 协议支持 radius=0：只释放差集，无需重传未变化门的整片区块，也不会留下永久空洞。
        for (ChunkPos chunk : orderedChunks(old.centerChunkX(), old.centerChunkZ(), radius)) {
            boolean retained = overlapping.stream().anyMatch(target ->
                    Math.abs(chunk.x - target.centerChunkX()) <= radius
                            && Math.abs(chunk.z - target.centerChunkZ()) <= radius);
            if (!retained) {
                PacketDistributor.sendToPlayer(old.player(), new PortalChunkUnloadPayload(
                        old.dimension().location().toString(), chunk.x, chunk.z, 0));
            }
        }
    }

    /** 玩家站在某一侧门口时，把另一侧门所在区块登记为需求。 */
    private static void collectSide(MinecraftServer server, PortalLink link, boolean sideA,
                                    PortalFrameProvider frames, Map<Key, Target> desired) {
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
            if (crossDimension) {
                sendDimensionStateIfDue(server, player, link, farLevel);
            }
            desired.put(new Key(player.getUUID(), link.id()),
                    new Target(player, farDim, exitChunk.x, exitChunk.z, true, crossDimension));
        }
    }

    private static void sendDimensionStateIfDue(MinecraftServer server, ServerPlayer player, PortalLink link,
                                                ServerLevel target) {
        Key key = new Key(player.getUUID(), link.id());
        long gameTime = target.getGameTime();
        StateStamp previous = LAST_STATE_SENT.get(key);
        if (previous != null && previous.dimension().equals(target.dimension())
                && gameTime - previous.gameTime() < 20L) {
            return;
        }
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

    /**
     * 按「距出口门心由近及远」排出要推送的区块（纯函数，可单测）。
     *
     * <p>门口核心视野必须先到：如果按行优先推送，半径 4 的 81 个区块要十几 tick 才发完，
     * 这段时间里玩家看到的就是"只有门口一小块 + 大片虚空"。按距离排序后，前几 tick
     * 到达的正好是视野中心那一圈。
     *
     * <p>距离相同（同一圈）时保持行优先的插入顺序，结果确定、可回归。
     */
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
        // 轮转出队：每 tick 从队头取一个、发一块、再放回队尾，每人另有 {@link #CHUNKS_PER_TICK} 的额度。
        // 两个上限缺一不可：只按全局先进先出会让后入队的人饿死；只按"队列长度"轮转则单人时每 tick
        // 只能发一块（81 个区块要 4 秒才铺满，实机表现就是"先只看到门口，其它地方慢慢长出来"）。
        int budget = GLOBAL_CHUNKS_PER_TICK;
        Map<UUID, Integer> perPlayer = new HashMap<>();
        int guard = GLOBAL_CHUNKS_PER_TICK + QUEUE.size() * CHUNKS_PER_TICK;
        while (budget > 0 && !QUEUE.isEmpty() && guard-- > 0) {
            Pending pending = QUEUE.poll();
            ServerPlayer player = pending.player();
            if (player == null || player.isRemoved() || player.connection == null
                    || !SENT.containsKey(pending.key())) {
                continue;
            }
            int used = perPlayer.getOrDefault(player.getUUID(), 0);
            if (used >= CHUNKS_PER_TICK) {
                // 这个玩家本 tick 的额度用完了，放回队尾让其他人先发。
                QUEUE.addLast(pending);
                continue;
            }
            perPlayer.put(player.getUUID(), used + 1);
            ServerLevel level = server.getLevel(pending.dimension());
            if (level == null) {
                continue;
            }
            if (!pending.remaining().isEmpty()) {
                ChunkPos pos = pending.remaining().remove(0);
                ChunkAccess chunk = level.getChunk(pos.x, pos.z, ChunkStatus.FULL, true);
                if (chunk != null) {
                    CompoundTag tag = net.minecraft.world.level.chunk.storage.ChunkSerializer.write(level, chunk);
                    PacketDistributor.sendToPlayer(player, new PortalChunkPayload(
                            pending.dimension().location().toString(), pos.x, pos.z, tag));
                }
                budget--;
                if (!pending.remaining().isEmpty()) {
                    QUEUE.addLast(pending);
                } else {
                    if (!pending.crossDimension()) {
                        sendTerrain(player, level, pending);
                    }
                }
                continue;
            }
            budget--;
        }
    }

    /**
     * 把一片区块**整块**重发给某个玩家（含光照层）。
     *
     * <p><b>为什么需要这条路：</b>增量通道（{@code RemoteBlockUpdatePayload}）只带
     * {@code blockStateId}，客户端的 {@code RemoteChunkData#withBlockState} 也从不触碰
     * {@code skyLight}/{@code blockLight} 数组。于是「隔门放一支火把」会出现
     * 「火把本体亮（{@code LevelRenderer} 会把亮度提升到 {@code getLightEmission}）、
     * 周围地面仍旧黑」——几何变了、亮度停在快照时刻。
     *
     * <p>修法刻意选**整块重发**而不是新增光照增量包：
     * ① 零新协议、零客户端改动（{@code RemoteChunkData.decode} 本来就读 SkyLight/BlockLight，
     *    而 {@code RemoteChunkStorage.put} 会造新实例，{@code RemoteMeshCache} 按身份失效自动重烘焙）；
     * ② 手工放置/破坏光源是低频操作，一个区块几十 KB 可接受；
     * ③ 光照引擎的收敛是**异步**的（{@code checkBlock} 只入队，实际计算在 light mailbox 上），
     *    增量包还得自己算「受影响区段 + 邻域」，反而更容易错。
     *
     * <p><b>硬约束：</b>绝不能在服务端调 {@code runLightUpdates()}——
     * {@code ThreadedLevelLightEngine#runLightUpdates} 直接抛 {@code UnsupportedOperationException}。
     * 这里只是「读当前状态并序列化」，光照由引擎自己在后续 tick 收敛；调用方延迟 2 tick 再发即可。
     */
    public static void resendChunk(ServerPlayer player, ServerLevel level, ChunkPos pos) {
        if (player == null || level == null || pos == null) {
            return;
        }
        try {
            ChunkAccess chunk = level.getChunk(pos.x, pos.z, ChunkStatus.FULL, true);
            if (chunk == null) {
                return;
            }
            CompoundTag tag = net.minecraft.world.level.chunk.storage.ChunkSerializer.write(level, chunk);
            PacketDistributor.sendToPlayer(player, new PortalChunkPayload(
                    level.dimension().location().toString(), pos.x, pos.z, tag));
        } catch (RuntimeException broken) {
            // 单块重发失败不该冒回服务端 tick：光照刷新是增强项，丢了只是那一格亮度晚一点。
            AeroPortals.LOGGER.debug("{} cross-portal chunk resend failed at {} {}: {}",
                    AeroPortals.MODID, level.dimension().location(), pos, broken.toString());
        }
    }

    private static void sendTerrain(ServerPlayer player, ServerLevel level, Pending pending) {
        int size = 16;
        int baseX = (pending.centerChunkX() << 4) + 8 - size / 2;
        int baseZ = (pending.centerChunkZ() << 4) + 8 - size / 2;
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
                pending.dimension().location().toString(), baseX, baseY, baseZ, size, heights));
        AeroPortals.LOGGER.debug("streamed remote chunks around {} to {}",
                new ChunkPos(pending.centerChunkX(), pending.centerChunkZ()), player.getGameProfile().getName());
    }

    /** 服务端停止时清空排队与记录（票据由 {@link PortalChunkWarmer} 负责释放）。 */
    /** The client discarded its entire view when leaving a level. Even identical exits need fresh snapshots. */
    public static void forget(ServerPlayer player) {
        SENT.keySet().removeIf(key -> player.getUUID().equals(key.player()));
        QUEUE.removeIf(pending -> pending.player() == player);
        LAST_STATE_SENT.keySet().removeIf(key -> player.getUUID().equals(key.player()));
        PlotStreamer.forget(player);
        RemoteEntityStreamer.forget(player);
    }

    public static void reset() {
        PlotStreamer.reset();
        SENT.clear();
        QUEUE.clear();
        LAST_STATE_SENT.clear();
    }

    /** 诊断/测试：当前有多少个「已推送」的区域。 */
    public static int trackedRegions() {
        return SENT.size();
    }

    /**
     * 一条「玩家 × 门」的远端视区订阅快照：谁、正在看哪个维度、以哪个区块为中心、半径多大。
     *
     * <p><b>为什么把 {@link ServerPlayer} 也带出来：</b>{@link RemoteViewBlockWatcher} 要用
     * {@code PacketDistributor.sendToPlayer} 发包；按 UUID 回查 {@code PlayerList} 会丢掉
     * GameTest 夹具里的玩家（他们只挂在 level 上，不在 PlayerList 中），理由与 {@link Target} 相同。
     */
    public record Subscription(UUID playerId, UUID linkId, ResourceKey<Level> dimension,
                               int centerChunkX, int centerChunkZ, int radiusChunks, ServerPlayer player) {
    }

    /**
     * 当前所有订阅的快照（供方块变更监听判断"这个方块该发给谁"）。
     *
     * <p>过滤掉已失效的玩家：{@code isRemoved()} 或断线的记录还留在 {@link #SENT} 里时发包会抛异常，
     * 而它们的清理要等到下一 tick 的差分——中间这一 tick 正好是方块更新可能命中的窗口。
     *
     * <p>返回新的不可变列表而不是暴露 {@link #SENT}：调用方每 tick 都会读它，
     * 不应该拿到可写的内部集合；订阅数是几十条量级，拷贝代价可忽略。
     *
     * <p>只能在服务端主线程调用（{@link #SENT} 是普通 {@link HashMap}）。
     */
    public static List<Subscription> subscriptions() {
        List<Subscription> out = new ArrayList<>(SENT.size());
        for (Map.Entry<Key, Target> entry : SENT.entrySet()) {
            Target target = entry.getValue();
            ServerPlayer player = target.player();
            if (player == null || player.isRemoved() || player.connection == null) {
                continue;
            }
            out.add(new Subscription(entry.getKey().player(), entry.getKey().link(), target.dimension(),
                    target.centerChunkX(), target.centerChunkZ(), STREAM_RADIUS_CHUNKS, player));
        }
        return List.copyOf(out);
    }
}
