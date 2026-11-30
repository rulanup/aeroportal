package com.aeroportal.client;

import com.aeroportal.portal.PortalLink;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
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
    }

    public static int syncedCount() {
        return SYNCED.size();
    }

    public static void addLocal(PortalLink link) {
        LOCAL.add(link);
    }

    public static void clearLocal() {
        LOCAL.clear();
    }
}
