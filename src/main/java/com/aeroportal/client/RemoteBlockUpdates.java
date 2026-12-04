package com.aeroportal.client;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

/**
 * 客户端：把服务端下发的<b>单个方块变更</b>写进远端区块缓存。
 *
 * <p><b>为什么不能就地改 {@link RemoteChunkData}：</b>网格缓存
 * （{@link RemoteMeshCache}）的失效判据是<b>对象身份</b>（{@code existing.source() == chunk}）。
 * 就地改字段等于"数据变了但身份没变"，门内那片地形会一直停在改动前那一帧；
 * 因此这里走 {@link RemoteChunkData#withBlockState} 产出新实例，再由
 * {@link RemoteChunkStorage#putDecoded} 换进缓存。
 *
 * <p><b>为什么区块不在缓存里时不能直接丢弃（旧行为）：</b>旧实现的理由是
 * "收到不在缓存里的更新，说明这条订阅已经结束（玩家走开 / 门被清除），或者包比区块本身先到"。
 * 前半句成立，后半句却正是常态：方块更新是一个 5 字段的小包，区块是几十 KB 的 NBT，
 * 两者走同一条连接但后者要过压缩与分片，客户端完全可能先拿到更新。此时丢弃，那块方块
 * 就永远停在改动前——直到服务端把整块重发（可能是几分钟，甚至要等玩家重新走到门口）。
 *
 * <p>因此这里把"区块还没到"的更新放进一个有界的<b>待补表</b>，等区块落缓存后由
 * {@link #onChunkArrived} 重放。待补表与"凭空造区块"是两件事：这里<b>从不</b>创建
 * {@link RemoteChunkData}，造出来的区块缺光照与群系，会画出错误的染色与亮度。
 *
 * <p>线程模型：两个入口都在客户端主线程上跑——网络处理器一律经 {@code enqueueWork}
 * 投递到主线程，{@link #onChunkArrived} 由 {@code PortalChunkPayload} 的处理器在同一处调用。
 * 所以待补表不加锁。
 */
public final class RemoteBlockUpdates {

    /**
     * 待补更新总条数上限。
     *
     * <p>为什么需要上限：订阅结束（玩家走开 / 门被清除）之后，服务端可能还有一批在途更新，
     * 它们的区块永远不会到达。没有上限时这些条目会永久占住内存；上限兜住它，
     * 超出时丢"最久没被更新的区块里最旧的一条"，而不是整片丢弃。
     */
    static final int MAX_PENDING = 2048;

    /** 一条待补的方块更新（记录最终状态 id，重放时才查 {@link Block#stateById}）。 */
    private record PendingUpdate(int x, int y, int z, int blockStateId) {
    }

    /**
     * 待补表：维度 → (区块长键 → 该区块里等待重放的更新)。
     *
     * <p>外层按"最近有没有新的待补更新"排序（{@code accessOrder=true}），
     * 于是 {@link #trim()} 取迭代器第一个元素就是最久没动过的那片区域。
     * 内层同样用 {@code accessOrder=true}，让"同一区块里先入队的那条"排在前面。
     *
     * <p>区块长键必须与 {@link RemoteChunkStorage#chunkKey} 用同一个公式，
     * 否则 {@link #onChunkArrived} 永远匹配不上——那里直接复用它的公开入口，不再各写一份。
     */
    private static final Map<ResourceKey<Level>, LinkedHashMap<Long, List<PendingUpdate>>> PENDING =
            new LinkedHashMap<>(8, 0.75F, true);

    /** 待补表里的总条数（跨所有维度/区块），用于 O(1) 判上限。 */
    private static int pendingCount;

    /** 已成功应用的更新条数，供冒烟 harness 与诊断使用（判断这条链路有没有真的在跑）。 */
    private static int appliedCount;

    private RemoteBlockUpdates() {
    }

    /**
     * 应用一条远端方块更新。
     *
     * <p>区块已经在缓存里就当场写回；否则进待补表，等 {@link #onChunkArrived} 重放。
     *
     * @param dimension    目标维度（包里的维度字符串还原而来）
     * @param x            方块世界坐标 X
     * @param y            方块世界坐标 Y
     * @param z            方块世界坐标 Z
     * @param blockStateId 全局方块状态 id（{@link Block#getId(BlockState)} 的逆运算）
     */
    public static void apply(ResourceKey<Level> dimension, int x, int y, int z, int blockStateId) {
        if (dimension == null) {
            return;
        }
        if (applyIfCached(dimension, x, y, z, blockStateId)) {
            return;
        }
        enqueue(dimension, x, y, z, blockStateId);
    }

    /**
     * 区块在缓存里就应用并返回 {@code true}；不在则返回 {@code false}（<b>不</b>入待补表）。
     *
     * <p>抽出来是为了让重放路径能"只应用、不再入队"：否则「到达 → 卸载 → 到达」会让
     * 同一批更新在待补表里反复循环，永远清不掉。
     *
     * @return 是否已经"处理过"这条更新（含"状态没变所以什么都不用做"）
     */
    private static boolean applyIfCached(ResourceKey<Level> dimension, int x, int y, int z, int blockStateId) {
        RemoteChunkData chunk = RemoteChunkStorage.get(dimension, x >> 4, z >> 4);
        if (chunk == null) {
            return false;
        }
        BlockState state = Block.stateById(blockStateId);
        RemoteChunkData updated = chunk.withBlockState(x & 15, y, z & 15, state);
        if (updated == chunk) {
            // 越界或状态没变：withBlockState 原样返回 this。此时绝不能写回缓存——
            // 写回会自增 revision 并换实例，让同一片区域每收到一条重复包就重烘焙一次。
            return true;
        }
        RemoteChunkStorage.putDecoded(dimension, updated);
        appliedCount++;
        return true;
    }

    /** 把一条暂时无处可写的更新放进待补表，并按上限淘汰最旧的。 */
    private static void enqueue(ResourceKey<Level> dimension, int x, int y, int z, int blockStateId) {
        LinkedHashMap<Long, List<PendingUpdate>> chunks =
                PENDING.computeIfAbsent(dimension, ignored -> new LinkedHashMap<>(16, 0.75F, true));
        chunks.computeIfAbsent(RemoteChunkStorage.chunkKey(x >> 4, z >> 4),
                ignored -> new ArrayList<>(4)).add(new PendingUpdate(x, y, z, blockStateId));
        pendingCount++;
        trim();
    }

    /**
     * 区块到达客户端缓存：把之前"比区块先到"的更新补上。
     *
     * <p>由 {@code PortalChunkPayload} 的处理器在 {@link RemoteChunkStorage#put} 之后调用。
     * 放在网络处理器里而不是 {@code RemoteChunkStorage} 内部：存储类只管区块，不该知道
     * 还有一条增量更新链路在等它（那会让两个缓存互相依赖成环）。
     */
    public static void onChunkArrived(ResourceKey<Level> dimension, int chunkX, int chunkZ) {
        if (dimension == null) {
            return;
        }
        LinkedHashMap<Long, List<PendingUpdate>> chunks = PENDING.get(dimension);
        if (chunks == null) {
            return;
        }
        List<PendingUpdate> queued = chunks.remove(RemoteChunkStorage.chunkKey(chunkX, chunkZ));
        if (queued == null) {
            return;
        }
        pendingCount -= queued.size();
        if (chunks.isEmpty()) {
            PENDING.remove(dimension);
        }
        for (PendingUpdate update : queued) {
            // 只走 applyIfCached：万一区块在同一个 tick 里又被卸载，这条更新直接丢。
            // 再入队会让「到达 → 卸载 → 到达」变成无限循环，而漏掉的那一条迟早会被整块重发覆盖。
            applyIfCached(dimension, update.x(), update.y(), update.z(), update.blockStateId());
        }
    }

    /** 超出上限时按"最久没被更新"的顺序丢单条，而不是整片丢：核心视野里刚改的方块必须留下。 */
    private static void trim() {
        while (pendingCount > MAX_PENDING && !PENDING.isEmpty()) {
            var dimensions = PENDING.entrySet().iterator();
            if (!dimensions.hasNext()) {
                return;
            }
            Map.Entry<ResourceKey<Level>, LinkedHashMap<Long, List<PendingUpdate>>> eldest = dimensions.next();
            LinkedHashMap<Long, List<PendingUpdate>> chunks = eldest.getValue();
            var chunkEntries = chunks.entrySet().iterator();
            if (!chunkEntries.hasNext()) {
                dimensions.remove();
                continue;
            }
            Map.Entry<Long, List<PendingUpdate>> chunkEntry = chunkEntries.next();
            List<PendingUpdate> updates = chunkEntry.getValue();
            if (!updates.isEmpty()) {
                updates.remove(0);
                pendingCount--;
            }
            if (updates.isEmpty()) {
                chunkEntries.remove();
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

    /** 诊断/测试：清零计数与待补表（客户端每次连接/断开时调用，避免跨会话串数）。 */
    public static void reset() {
        appliedCount = 0;
        PENDING.clear();
        pendingCount = 0;
    }
}
