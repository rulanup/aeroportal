package com.aeroportal.client;

import com.aeroportal.portal.PortalFrameProvider;
import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.teleport.PortalViewStreamer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import net.minecraft.resources.ResourceKey;
import net.minecraft.util.Mth;
import net.minecraft.world.level.Level;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 门被移除后的<b>客户端</b>清理：摘列表 → 按引用计数释放远端数据 → 作废渲染/宽限期状态。
 *
 * <h2>为什么远端数据必须按引用计数释放，而不是整片清掉</h2>
 * <p>{@link RemoteChunkStorage} 的键是 {@code (维度, 区块)}，<b>不带门 id</b>。
 * 两扇门的出口区域完全可能重叠（同维度门对、或两对门通往同一片地形），
 * 于是"删掉 A 就按 A 的半径清一遍"会把 B 仍在使用的那片区块一起挖掉，
 * 实机表现是"删了一扇门，旁边那扇门里出现一条虚空裂缝"。
 *
 * <p>所以释放口径改成<b>保留集合</b>：先按<b>剩余门</b>算出"哪些区块还有人要"，
 * 再让存储删掉集合外的键。这就是一次引用计数回收——只是计数不是整数，而是集合。
 *
 * <h2>为什么不在这里做几何以外的事</h2>
 * <p>本类只碰客户端缓存与渲染状态，不碰存档、不碰服务端：客户端永远不是权威，
 * 它只是把"已经不需要了"的东西释放掉。服务端就算漏发/多发一个 id，最坏也只是多留或少留一点内存。
 */
public final class PortalRemovalCleanup {

    private static final Logger LOGGER = LoggerFactory.getLogger("aeroportal-removal");

    /**
     * 释放半径的兜底下限（区块），必须与 {@link PortalViewStreamer#STREAM_RADIUS_CHUNKS} 一致。
     *
     * <p>与服务端 {@link PortalViewStreamer#STREAM_RADIUS_CHUNKS}（4）一致：当前自动流式按半径 4 推送，
     * 保留盒与真实推送半径一致才能既保住重叠共享块、又不把已无人订阅的外圈区块无限滞留。
     */
    private static final int MIN_RELEASE_RADIUS_CHUNKS = PortalViewStreamer.STREAM_RADIUS_CHUNKS;

    private PortalRemovalCleanup() {
    }

    /**
     * 移除同步包的客户端入口（主线程）。
     *
     * @return 释放掉的远端区块数量（诊断/单测用）
     */
    public static int apply(Collection<UUID> removedIds) {
        if (removedIds == null || removedIds.isEmpty()) {
            return 0;
        }
        Set<UUID> ids = new LinkedHashSet<>(removedIds);
        // 先抓一份"移除前"的快照：被删门的几何只存在于这份快照里，摘完列表就再也拿不到
        List<PortalLink> before = new ArrayList<>(ClientPortalCache.links());
        List<PortalLink> removedLinks = new ArrayList<>();
        for (PortalLink link : before) {
            if (link != null && ids.contains(link.id())) {
                removedLinks.add(link);
            }
        }
        // 两个包（全量列表 / 移除通知）到达顺序不确定，所以这里无条件再摘一次（幂等）
        ClientPortalCache.removeSynced(ids);
        List<PortalLink> remaining = new ArrayList<>(ClientPortalCache.links());
        int released = releaseRemoteData(removedLinks, remaining, PortalRenderHook.frameProvider(),
                releaseRadiusChunks());
        PortalRenderHook.invalidatePortalRenderState(ids);
        LOGGER.debug("portal removal: {} id(s), {} link(s) known locally, {} remote chunk(s) released",
                ids.size(), removedLinks.size(), released);
        return released;
    }

    static int releaseRadiusChunks() {
        // 与服务端实际流式推送半径（4，9×9）对齐，不再按未生效的 viewRadiusChunks=8 保留 17×17 区块盒
        // （viewRadiusChunks 在自动流式架构下不再触发订阅；保留过大半径会让重叠残留区块长期滞留）。
        return MIN_RELEASE_RADIUS_CHUNKS;
    }

    /**
     * 按"剩余门"重算保留集合，释放其余远端数据。
     *
     * @return 释放的区块总数
     */
    public static int releaseRemoteData(List<PortalLink> removedLinks, List<PortalLink> remaining,
                                        PortalFrameProvider frames, int radius) {
        if (removedLinks == null || removedLinks.isEmpty()) {
            return 0;
        }
        Set<ResourceKey<Level>> dimensions = new LinkedHashSet<>();
        for (PortalLink link : removedLinks) {
            if (link != null && link.dimB() != null) {
                dimensions.add(link.dimB());
            }
        }
        int released = 0;
        for (ResourceKey<Level> dimension : dimensions) {
            Set<Long> keep = retainedChunkKeys(remaining, dimension, frames, radius);
            released += RemoteChunkStorage.clearExcept(dimension, keep);
            // 维度环境状态（天空/雾/环境光）也是按目标维度共享的：还有门指向它就不能清
            if (!dimensionStillReferenced(remaining, dimension)) {
                RemoteDimensionStateCache.clear(dimension);
            }
            // 被释放区块的远端网格已在 clearExcept 内通过 releaseRemovedRemoteMeshes 精确释放；
            // 不再在此调用同时清 LOCAL_CACHE 的 prune，避免删一扇门误杀同维所有本地列网格。
            // RemoteMeshCache.prune 方法本身保留原有语义供 RemoteMeshLifetimeTest 等直接调用。
        }
        return released;
    }

    /**
     * 纯函数：还有哪些远端区块被剩余门引用着。
     *
     * <p>用<b>出口端点</b>（{@code link.b()}）而不是入口：远端数据永远属于"透过门看过去的那一侧"。
     */
    public static Set<Long> retainedChunkKeys(Collection<PortalLink> remaining, ResourceKey<Level> dimension,
                                              PortalFrameProvider frames, int radius) {
        Set<Long> keep = new LinkedHashSet<>();
        if (remaining == null || dimension == null) {
            return keep;
        }
        int r = Math.max(0, radius);
        for (PortalLink link : remaining) {
            if (link == null || link.b() == null || !dimension.equals(link.dimB())) {
                continue;
            }
            PortalGeometry exit;
            try {
                exit = link.b().resolve(frames);
            } catch (RuntimeException broken) {
                // 单条几何坏掉就按"这片区块没人要"处理：宁可多释放（下一 tick 服务端会重推）
                continue;
            }
            int centerX = Mth.floor(exit.origin().x) >> 4;
            int centerZ = Mth.floor(exit.origin().z) >> 4;
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    keep.add(RemoteChunkStorage.chunkKey(centerX + dx, centerZ + dz));
                }
            }
        }
        return keep;
    }

    /** 是否还有门把这个维度当出口。 */
    public static boolean dimensionStillReferenced(Collection<PortalLink> remaining, ResourceKey<Level> dimension) {
        if (remaining == null || dimension == null) {
            return false;
        }
        for (PortalLink link : remaining) {
            if (link != null && dimension.equals(link.dimB())) {
                return true;
            }
        }
        return false;
    }
}
