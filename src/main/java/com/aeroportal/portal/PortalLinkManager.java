package com.aeroportal.portal;

import com.aeroportal.AeroPortalsNetwork;
import com.aeroportal.data.PortalSavedData;
import com.aeroportal.teleport.PortalChunkWarmer;
import java.util.Collection;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.Level;

/** 服务端的门对索引；真正的存储在 {@link PortalSavedData}。 */
public final class PortalLinkManager {

    /** 一对双向传送门：正向（A → B）与反向（B → A）共享 {@code pairId}，各自持有独立 {@code id}。 */
    public record PortalPair(UUID pairId, PortalLink forward, PortalLink reverse) {
    }

    private final MinecraftServer server;
    private final PortalFrameProvider frameProvider;

    public PortalLinkManager(MinecraftServer server, PortalFrameProvider frameProvider) {
        this.server = server;
        this.frameProvider = frameProvider;
    }

    public PortalFrameProvider frameProvider() {
        return frameProvider;
    }

    public PortalSavedData data() {
        return server.overworld().getDataStorage()
                .computeIfAbsent(PortalSavedData.factory(), PortalSavedData.NAME);
    }

    public Collection<PortalLink> all() {
        return data().links().values();
    }

    public Optional<PortalLink> get(UUID id) {
        return Optional.ofNullable(data().links().get(id));
    }

    public PortalLink create(PortalEndpoint a, PortalEndpoint b,
                             ResourceKey<Level> dimA, ResourceKey<Level> dimB) {
        UUID id = UUID.randomUUID();
        PortalLink link = new PortalLink(id, id, a, b, dimA, dimB);
        data().put(link);
        syncClients();
        return link;
    }

    /**
     * 同时注册正向 Link（A → B）与反向 Link（B → A），二者共享同一个 {@code pairId}。
     */
    public PortalPair createPair(PortalEndpoint a, PortalEndpoint b,
                                 ResourceKey<Level> dimA, ResourceKey<Level> dimB) {
        UUID pairId = UUID.randomUUID();
        PortalLink forward = new PortalLink(UUID.randomUUID(), pairId, a, b, dimA, dimB);
        PortalLink reverse = new PortalLink(UUID.randomUUID(), pairId, b, a, dimB, dimA);
        PortalSavedData store = data();
        store.put(forward);
        store.put(reverse);
        syncClients();
        return new PortalPair(pairId, forward, reverse);
    }

    /** 按 Link ID 或 {@code pairId} 成对移除整组双向门，并同步更新所有客户端缓存。 */
    public boolean remove(UUID id) {
        return removePair(id) > 0;
    }

    /**
     * 删除一批指定 id 的记录（不做成对展开，展开由 {@link PortalRemovalService} 决定）。
     *
     * <p>为什么单独一个入口而不是让调用方循环 {@code data().remove(id)}：
     * 删完必须<b>一次性</b>释放预热票据并广播一次门列表。逐条删会广播 N 次全量列表，
     * 多人服务器上一次 {@code clear} 能把每个客户端刷屏几百个包。
     */
    public int removeLinks(Collection<UUID> ids) {
        if (ids == null || ids.isEmpty()) {
            return 0;
        }
        PortalSavedData store = data();
        int removed = 0;
        for (UUID id : ids) {
            if (id != null && store.remove(id)) {
                removed++;
            }
        }
        if (removed > 0) {
            PortalChunkWarmer.releaseAll(server);
            syncClients();
        }
        return removed;
    }

    /** 按 Link ID 或 {@code pairId} 成对移除整组双向门；返回移除的 Link 数量。 */
    public int removePair(UUID linkOrPairId) {
        int removed = data().removePairByLinkOrPairId(linkOrPairId);
        if (removed > 0) {
            // 解链即释放对侧区块预热票据；仍在门口的其他门会在下一 tick 重新挂上。
            PortalChunkWarmer.releaseAll(server);
            syncClients();
        }
        return removed;
    }

    private void syncClients() {
        if (server != null && server.getPlayerList() != null) {
            AeroPortalsNetwork.broadcast(server);
        }
    }
}
