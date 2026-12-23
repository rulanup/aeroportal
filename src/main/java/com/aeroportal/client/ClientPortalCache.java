package com.aeroportal.client;

import com.aeroportal.portal.PortalLink;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 客户端持有的门列表，分成两份：
 * <ul>
 *   <li>{@code SYNCED}：服务端 {@code PortalLinkSyncPayload} 下发的权威数据；</li>
 *   <li>{@code LOCAL}：冒烟 harness 注入的测试门，不干扰同步结果。</li>
 * </ul>
 * 渲染线程与网络线程都会访问，用 {@link CopyOnWriteArrayList}。
 */
public final class ClientPortalCache {

    private static final List<PortalLink> SYNCED = new CopyOnWriteArrayList<>();
    private static final List<PortalLink> LOCAL = new CopyOnWriteArrayList<>();

    static {
        // 客户端跨门碰撞投影的门来源。放在这里而不是启动事件里：这个类的静态初始化本来
        // 就发生在首次同步/首次渲染之前，登记早于任何一次 Entity#collide。
        com.aeroportal.portal.CrossPortalCollisionSources.setClient(ClientPortalCache::links,
                com.aeroportal.portal.CrossPortalCollisionSources.IDENTITY);
    }

    private ClientPortalCache() {
    }

    /** 渲染用：同步来的 + 本地测试的。 */
    public static List<PortalLink> links() {
        if (LOCAL.isEmpty()) {
            return SYNCED;
        }
        List<PortalLink> all = new ArrayList<>(SYNCED);
        all.addAll(LOCAL);
        return all;
    }

    public static void setSynced(Collection<PortalLink> links) {
        SYNCED.clear();
        SYNCED.addAll(links);
        ClientPortalApertureClip.refreshCurrentLevel();
    }

    /**
     * 从权威列表里摘掉指定 id（服务端移除通知的即时生效路径）。
     *
     * <p>为什么不能只依赖随后的全量 {@code setSynced}：两个包走同一条通道但语义不同——
     * 全量列表是"现在的真相"，移除包是"这些门已经没了"。若移除包先到、全量包还在路上，
     * 中间这段时间渲染器仍会去画一扇已经不存在的门（读到的远端区块刚被清空，画面是黑的）。
     * 两边都做，顺序就无关紧要了。
     *
     * @return 实际摘掉的条数
     */
    public static int removeSynced(Collection<UUID> ids) {
        if (ids == null || ids.isEmpty()) {
            return 0;
        }
        Set<UUID> removed = new HashSet<>(ids);
        int before = SYNCED.size();
        SYNCED.removeIf(link -> link != null && removed.contains(link.id()));
        int count = before - SYNCED.size();
        if (count > 0) {
            ClientPortalApertureClip.refreshCurrentLevel();
        }
        return count;
    }

    public static int syncedCount() {
        return SYNCED.size();
    }

    /** Disconnect only. Dimension changes on the same connection keep the authoritative links. */
    static void disconnect() {
        SYNCED.clear();
        LOCAL.clear();
    }

    public static void addLocal(PortalLink link) {
        LOCAL.add(link);
        ClientPortalApertureClip.refreshCurrentLevel();
    }

    public static void clearLocal() {
        LOCAL.clear();
        ClientPortalApertureClip.refreshCurrentLevel();
    }
}
