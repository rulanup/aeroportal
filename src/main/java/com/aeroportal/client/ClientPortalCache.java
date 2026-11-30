package com.aeroportal.client;

import com.aeroportal.portal.PortalLink;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 客户端持有的门列表。
 *
 * <p>M3b 阶段由冒烟 harness 直接注入；M4 会换成服务端 {@code PortalLinkSyncPayload} 的下发。
 * 渲染线程与网络线程都会访问，所以用 {@link CopyOnWriteArrayList}。
 */
public final class ClientPortalCache {

    private static final List<PortalLink> LINKS = new CopyOnWriteArrayList<>();

    private ClientPortalCache() {
    }

    public static List<PortalLink> links() {
        return LINKS;
    }

    public static void set(Collection<PortalLink> links) {
        LINKS.clear();
        LINKS.addAll(new ArrayList<>(links));
    }

    public static void add(PortalLink link) {
        LINKS.add(link);
    }

    public static void clear() {
        LINKS.clear();
    }
}
