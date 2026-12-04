package com.aeroportal.teleport;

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
 * <p><b>为什么需要这条链路：</b>远端区块是一次性快照（{@link PortalViewStreamer} 按 tick 限额
 * 序列化下发），快照之后那片地形就不再更新。玩家站在门口时，另一侧的活塞、红石、熔炉、爆炸
 * 全都不会出现在门里——表现为"门内那个世界是冻结的"。整片重发代价太大（一个区块 24 个区段、
 * 含光照），所以这里只发"变了的那一个方块"。
 *
 * <p><b>为什么必须在服务端去抖/合并：</b>一次连锁更新（水流动、爆炸、活塞推拉）会在同一 tick 内
 * 对同一片区域调用成百上千次 {@code setBlockState}。逐次发包会把带宽打满，而客户端真正需要的
 * 只是"这一 tick 结束时那片区域长什么样"。因此同一坐标只保留最后一次写入（方块更新是幂等的，
 * 最后写入者胜），每 tick 统一 flush 一次。
 *
 * <p><b>为什么按区块分组暂存：</b>flush 时要把"这个方块该不该发"与每条订阅的半径比对。
 * 按区块分组后，每 tick 每个有变更的区块只做一次半径判定与一次接收者去重，
 * 而不是逐方块重算——爆炸场景下这个差别是几十倍。
 *
 * <p>线程模型：写入（{@code LevelChunk#setBlockState} 注入点）与 flush 都在服务端主线程，
 * 因此暂存表不加锁——这一点由 {@link #onBlockChanged} 开头的主线程断言强制，
 * 而不是靠"调用方都是主线程"这个口头约定（世界生成在 worker 线程上也会走同一个注入点）。
 */
public final class RemoteViewBlockWatcher {

    /**
     * 暂存上限（方块条数）。
     *
     * <p>为什么需要上限：区块生成/世界编辑（{@code /fill}、大范围爆炸）能在几个 tick 内产生
     * 几十万条变更，而这些变更大多落在没人看的区块里。上限兜住内存，超出时丢"最久没被更新"的条目，
     * 而不是整片丢弃——核心视野里刚改的方块必须留下。
     */
    static final int MAX_PENDING = 4096;

    /** 暂存分组键：维度 + 区块坐标（flush 的半径判定与接收者去重都以区块为单位）。 */
    private record ChunkKey(ResourceKey<Level> dimension, int chunkX, int chunkZ) {
    }

    /**
     * 待发送的方块变更：{@code ChunkKey → (BlockPos → 最后一次写入的状态)}。
     *
     * <p>两层都用 {@code accessOrder=true} 的 {@link LinkedHashMap}：外层按"最近有没有新的变更"
     * 排序，内层按"最近有没有被改写"排序，于是 {@link #trim()} 直接取迭代器的第一个元素就是最旧的。
     */
    private static final Map<ChunkKey, LinkedHashMap<BlockPos, BlockState>> PENDING =
            new LinkedHashMap<>(64, 0.75F, true);

    /** {@link #PENDING} 里的方块总条数（跨所有分组），用于 O(1) 判上限。 */
    private static int pendingEntries;

    /**
     * 需要**整块重发**才能刷新光照的区块 → 最早可发的 gameTime。
     *
     * <p>增量通道只带 blockStateId，客户端的光照数组永远停在快照时刻，所以「放火把」
     * 会出现「火把本体亮、周围地面黑」。这里记下受影响的区块，延迟几 tick 后整块重发。
     *
     * <p>为什么延迟：光照引擎的收敛是异步的——{@code LevelChunk#setBlockState} 只是把坐标
     * {@code checkBlock} 进队列，真正的计算在 light mailbox 上跑，变更当 tick 读到的
     * {@code DataLayer} 一定是旧值。实测 2 tick 足够（1 tick 常还在 sorterMailbox 里）。
     */
    private static final Map<ChunkKey, Long> LIGHT_REFRESH = new LinkedHashMap<>();

    /** 光照收敛的保守等待（tick）。取 2 而不是 1：1 tick 时常还在 sorterMailbox 排队。 */
    private static final int LIGHT_REFRESH_DELAY_TICKS = 2;

    private RemoteViewBlockWatcher() {
    }

    /**
     * 记录一次方块落定（由 {@code LevelChunk#setBlockState} 的 RETURN 注入调用）。
     *
     * <p>这里只入暂存、不发包：同一个方块在本 tick 内可能被改好几次，发中间态纯属浪费带宽。
     *
     * @param level 发生变更的 Level；非 {@link ServerLevel} 直接忽略（客户端也走同一个 setBlockState）
     * @param pos   变更坐标（调用方可能传可变 {@code BlockPos}，入表前取不可变副本）
     * @param state 变更后的实际状态（<b>不是</b> {@code setBlockState} 的返回值——那个是旧状态）
     */
    public static void onBlockChanged(Level level, BlockPos pos, BlockState previous, BlockState state) {
        if (!(level instanceof ServerLevel serverLevel) || pos == null || state == null) {
            return;
        }
        // 主线程断言：下面现在会**无条件**入表，而暂存表是普通 LinkedHashMap（不加锁）。
        // 世界生成/区块装饰/结构放置都在 worker 线程上跑 setBlockState，那里产生的变更
        // 不可能命中订阅（订阅只在主线程的 tick 里建立），却会和主线程的 trim/flush
        // 抢同一个迭代器。丢弃这些变更不丢功能：对应区域若真有人在看，
        // 那片区块本来就是整块下发的快照，而不是靠增量更新拼出来的。
        if (!serverLevel.getServer().isSameThread()) {
            return;
        }
        // 没有任何「玩家 × 门」订阅时直接早退：这条链路每次方块变更都要建 ChunkKey + immutable()
        // 入表，而无人观看时它没有任何产出。曾尝试去掉这个早退（担心「玩家走到门口与订阅建立
        // 之间那一 tick 的变更被永久丢掉」），实测代价不可接受：整台服务器的每一次 setBlockState
        // 都要走一遍暂存表，GameTest 里方块churn 极大的用例（如 180 tick 窗口内的实体传送）
        // 会被拖慢到超时——僵尸双向传送用例因此 4/4 稳定失败。
        //
        // 早退是**安全**的，因为窗口期的变更本来就不需要增量补：订阅建立时下发的是
        // 整块 chunk 的 NBT 全量快照（PortalViewStreamer#drain → ChunkSerializer.write），
        // 快照里已经包含那一 tick 的改动，不靠增量拼出来。
        if (PortalViewStreamer.trackedRegions() == 0) {
            return;
        }
        ResourceKey<Level> dimension = level.dimension();
        int chunkX = pos.getX() >> 4;
        int chunkZ = pos.getZ() >> 4;
        ChunkKey key = new ChunkKey(dimension, chunkX, chunkZ);
        // 这次变更动了「发光量」或「是否遮挡」→ 该区块的光照需要整块刷新。
        //
        // 判据必须用**新旧对比**：只看新状态识别不出「把火把挖掉」这种变暗。
        // `previous == null` 说明原版没给旧状态（理论上不会走到，因为无变化时 mixin 已提前 return），
        // 保守起见按「可能影响光照」处理。
        if (previous == null
                || previous.getLightEmission() != state.getLightEmission()
                || previous.canOcclude() != state.canOcclude()) {
            LIGHT_REFRESH.put(key, level.getServer() == null
                    ? level.getGameTime() + LIGHT_REFRESH_DELAY_TICKS
                    : level.getServer().getTickCount() + LIGHT_REFRESH_DELAY_TICKS);
        }
        LinkedHashMap<BlockPos, BlockState> blocks = PENDING.get(key);
        if (blocks == null) {
            blocks = new LinkedHashMap<>(16, 0.75F, true);
            PENDING.put(key, blocks);
        }
        // 同坐标只留最后一次写入：put 覆盖时不会新增条数，所以只有"首次出现"才计数。
        if (blocks.put(pos.immutable(), state) == null) {
            pendingEntries++;
            trim();
        }
    }

    /**
     * 每 tick flush 一次（由 {@code ServerTickEvent.Post} 调用）。
     *
     * <p>两件事：① 丢弃已经没有对应订阅的暂存项（玩家走开、门被清除、换侧）；
     * ② 把剩下的逐方块发给命中的订阅者。
     */
    public static void tick(MinecraftServer server) {
        if (server == null) {
            return;
        }
        // 光照刷新排在增量之前：它可能把整片区块覆盖掉，先发能省掉同一 tick 的逐方块包。
        flushLightRefresh(server);
        if (PENDING.isEmpty()) {
            return;
        }
        // 每 tick 只取一次订阅快照：setBlockState 路径上每次调用都去问一遍会是 O(变更数 × 订阅数)。
        List<PortalViewStreamer.Subscription> subscriptions = PortalViewStreamer.subscriptions();
        Map<ResourceKey<Level>, List<PortalViewStreamer.Subscription>> byDimension = new HashMap<>();
        for (PortalViewStreamer.Subscription subscription : subscriptions) {
            byDimension.computeIfAbsent(subscription.dimension(), ignored -> new ArrayList<>())
                    .add(subscription);
        }
        Iterator<Map.Entry<ChunkKey, LinkedHashMap<BlockPos, BlockState>>> chunks = PENDING.entrySet().iterator();
        while (chunks.hasNext()) {
            Map.Entry<ChunkKey, LinkedHashMap<BlockPos, BlockState>> entry = chunks.next();
            ChunkKey key = entry.getKey();
            LinkedHashMap<BlockPos, BlockState> blocks = entry.getValue();
            List<PortalViewStreamer.Subscription> matched = match(byDimension.get(key.dimension()), key);
            if (matched.isEmpty()) {
                // 这片区块已经没人看了（玩家离开门口 / 门被清除 / 换到了另一侧）：直接丢，不发。
                pendingEntries -= blocks.size();
                chunks.remove();
                continue;
            }
            String dimensionId = key.dimension().location().toString();
            for (Map.Entry<BlockPos, BlockState> block : blocks.entrySet()) {
                int stateId = Block.getId(block.getValue());
                BlockPos pos = block.getKey();
                for (PortalViewStreamer.Subscription subscription : matched) {
                    PacketDistributor.sendToPlayer(subscription.player(), new RemoteBlockUpdatePayload(
                            dimensionId, pos.getX(), pos.getY(), pos.getZ(), stateId));
                }
            }
            pendingEntries -= blocks.size();
            chunks.remove();
        }
        // 所有分组都已出队；兜底归零，避免任何分支漏减后上限判定永久失真。
        pendingEntries = 0;
    }

    /**
     * 把到期需要刷新光照的区块整块重发给订阅者。
     *
     * <p>只发「真的有人在看」的区块：{@link #match} 已经按推送半径筛过，并顺手按玩家去重
     * （同一玩家有多扇门重叠时只发一次）。没人看就丢掉，不占带宽也不占表。
     */
    private static void flushLightRefresh(MinecraftServer server) {
        if (LIGHT_REFRESH.isEmpty()) {
            return;
        }
        List<PortalViewStreamer.Subscription> subscriptions = PortalViewStreamer.subscriptions();
        if (subscriptions.isEmpty()) {
            // 没有任何订阅：连重发的意义都没有，直接清空（否则表会一直攒到天荒地老）。
            LIGHT_REFRESH.clear();
            return;
        }
        Map<ResourceKey<Level>, List<PortalViewStreamer.Subscription>> byDimension = new HashMap<>();
        for (PortalViewStreamer.Subscription subscription : subscriptions) {
            byDimension.computeIfAbsent(subscription.dimension(), ignored -> new ArrayList<>())
                    .add(subscription);
        }
        long now = server.getTickCount();
        Iterator<Map.Entry<ChunkKey, Long>> due = LIGHT_REFRESH.entrySet().iterator();
        while (due.hasNext()) {
            Map.Entry<ChunkKey, Long> entry = due.next();
            if (entry.getValue() > now) {
                continue;
            }
            due.remove();
            ChunkKey key = entry.getKey();
            List<PortalViewStreamer.Subscription> matched = match(byDimension.get(key.dimension()), key);
            if (matched.isEmpty()) {
                continue;
            }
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
        List<PortalViewStreamer.Subscription> matched = new ArrayList<>(candidates.size());
        Set<UUID> players = new HashSet<>(candidates.size());
        for (PortalViewStreamer.Subscription subscription : candidates) {
            if (Math.abs(key.chunkX() - subscription.centerChunkX()) > subscription.radiusChunks()
                    || Math.abs(key.chunkZ() - subscription.centerChunkZ()) > subscription.radiusChunks()) {
                continue;
            }
            if (players.add(subscription.playerId())) {
                matched.add(subscription);
            }
        }
        return matched;
    }

    /** 超出上限时按"最久没被更新"的顺序丢单条，而不是整片丢：核心视野里刚改的方块必须留下。 */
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

    /** 服务端停止时清空暂存（与 {@link PortalViewStreamer#reset()} 一起调用）。 */
    public static void reset() {
        LIGHT_REFRESH.clear();
        PENDING.clear();
        pendingEntries = 0;
    }
}
