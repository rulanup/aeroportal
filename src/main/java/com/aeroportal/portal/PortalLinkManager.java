package com.aeroportal.portal;

import com.aeroportal.AeroPortalsNetwork;
import com.aeroportal.compat.create.CreateCompat;
import com.aeroportal.data.PortalSavedData;
import com.aeroportal.teleport.PortalChunkWarmer;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;

/**
 * 服务端的门对索引；真正的存储在 {@link PortalSavedData}。
 *
 * <h2>与 Immersive Portals 的关系：只做「让位」，不做桥接</h2>
 * <p>2026-12-07 之前这里挂过一条几何桥：把 aeroportal 的 {@link PortalGeometry} 手工换算成
 * IP 的 4 个传送门实体（中心 + 双轴 + 目标点），并在进服时 reconcile 补建。
 * 实机证明这条路不成立——中心换算、朝向旋转、特殊框架与生命周期同步四处都要各写一遍，
 * 任何一处写错都只在实机暴露，且错误会被 IP 的「从基准门反推其余三个」放大四倍。
 *
 * <p>现在的边界很干脆：<b>装 IP 时不在这里创建任何东西</b>。
 * 建门触发点（{@code PortalLinkBuilder#confirm}）在 IP 托管期间直接放弃建门，
 * 门实体、朝向、跨门交互与破坏自毁全部由 IP 自己的机制负责；
 * 本类只服务 aeroportal 的原生管线。
 */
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
        return data().linkValues();
    }

    /** O(1) 无分配判空：供碰撞/镜像/音效等零门热路径在遍历前快速退出。 */
    public boolean isEmpty() {
        return data().isEmpty();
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
        // 新门可能正好把两侧已放好的传动轴连起来（"先放轴后开传送门"）
        CreateCompat.onLinksChanged(server);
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
        CreateCompat.onLinksChanged(server);
        return new PortalPair(pairId, forward, reverse);
    }

    /** Install all original IDs, owners and names before exposing the group to any bridge or client. */
    public boolean restore(java.util.List<PortalSavedData.OwnedLink> batch) {
        PortalSavedData store = data();
        if (!store.restore(batch)) return false;
        try {
            CreateCompat.onLinksChanged(server);
            syncClients();
            return true;
        } catch (RuntimeException failure) {
            // Do not use removeLinks here: rollback must never clear real blocks.
            batch.forEach(entry -> store.remove(entry.link().id()));
            try {
                CreateCompat.onLinksChanged(server);
                syncClients();
            } catch (RuntimeException cleanup) {
                failure.addSuppressed(cleanup);
            }
            com.aeroportal.AeroPortals.LOGGER.error("Failed to restore portal group", failure);
            return false;
        }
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
        // 拆门前先把内腔里的方块静默清掉，否则会留下"门没了、洞里还卡着一根轴"的孤儿方块
        clearCavities(ids.stream().map(id -> store.links().get(id))
                .filter(java.util.Objects::nonNull).toList());
        int removed = 0;
        for (UUID id : ids) {
            if (id != null && store.remove(id)) {
                removed++;
            }
        }
        if (removed > 0) {
            PortalChunkWarmer.releaseAll(server);
            syncClients();
            CreateCompat.onLinksChanged(server);
        }
        return removed;
    }

    /** 按 Link ID 或 {@code pairId} 成对移除整组双向门；返回移除的 Link 数量。 */
    public int removePair(UUID linkOrPairId) {
        PortalSavedData store = data();
        clearCavities(store.links().values().stream()
                .filter(link -> link.id().equals(linkOrPairId) || link.pairId().equals(linkOrPairId))
                .toList());
        int removed = store.removePairByLinkOrPairId(linkOrPairId);
        if (removed > 0) {
            // 解链即释放对侧区块预热票据；仍在门口的其他门会在下一 tick 重新挂上。
            PortalChunkWarmer.releaseAll(server);
            syncClients();
            // 拆门后两侧的动能必须重算：旧索引已经没这扇门了，CreateCompat 会先抓旧格子再刷
            CreateCompat.onLinksChanged(server);
        }
        return removed;
    }

    /**
     * 把所有 {@code a}/{@code b} 端点等于 {@code old} 的 Link 替换成 {@code newEndpoint}。
     *
     * <p><b>为什么按端点而不是按 Link id 替换：</b>双向门是两条独立记录（正向 A→B、反向 B→A），
     * 它们共享的是<b>端点对象</b>而不是 id。只改"当前扫到的那一条"会留下另一条仍指向旧的
     * World 端点，于是同一个门面在正向渲染里跟着船、在反向渲染里留在原地。
     * 一次替换覆盖所有匹配项，正/反向自然一起更新；对不匹配的记录完全不动。
     *
     * <p>端点比较用 {@link PortalEndpoint#equals}（record + {@code Vector3d} 分量比较），
     * 所以调用方可以直接把从 Link 里读出的那个实例传进来。
     *
     * @return 实际被改写的 Link 条数（0 表示没有匹配项，不会触发任何广播/索引失效）
     */
    public int rebindEndpoint(PortalEndpoint old, PortalEndpoint newEndpoint) {
        if (old == null || newEndpoint == null || old.equals(newEndpoint)) {
            return 0;
        }
        PortalSavedData store = data();
        int updated = 0;
        // 必须先快照：store.put 会改同一个 LinkedHashMap，边遍历边写会抛 ConcurrentModificationException
        for (PortalLink link : java.util.List.copyOf(store.links().values())) {
            PortalLink rebound = rebindLink(link, old, newEndpoint);
            if (rebound != null) {
                store.put(rebound);
                updated++;
            }
        }
        if (updated > 0) {
            // 客户端缓存里仍是旧端点，必须重推；Create 的动能索引按端点记账，也必须整体作废
            syncClients();
            CreateCompat.onLinksChanged(server);
        }
        return updated;
    }

    /**
     * 纯函数：单条 Link 的端点替换；没有字段变化时返回 {@code null}。
     *
     * <p>抽出来是为了能脱离 {@code MinecraftServer} 单测——{@link #rebindEndpoint} 本身
     * 每一步都要 {@code server.overworld().getDataStorage()}，纯 JUnit 里造不出来。
     */
    public static PortalLink rebindLink(PortalLink link, PortalEndpoint old, PortalEndpoint newEndpoint) {
        if (link == null || old == null || newEndpoint == null) {
            return null;
        }
        PortalEndpoint a = old.equals(link.a()) ? newEndpoint : link.a();
        PortalEndpoint b = old.equals(link.b()) ? newEndpoint : link.b();
        if (a == link.a() && b == link.b()) {
            return null;
        }
        return new PortalLink(link.id(), link.pairId(), a, b, link.dimA(), link.dimB());
    }

    /** Move only the chosen entrance and the matching return, keeping IDs and ownership stable. */
    public boolean moveEntrance(PortalLink expected, PortalEndpoint next) {
        PortalSavedData store = data();
        if (!expected.equals(store.links().get(expected.id())) || next.equals(expected.a())) return false;
        store.put(new PortalLink(expected.id(), expected.pairId(), next, expected.b(), expected.dimA(), expected.dimB()));
        for (PortalLink other : java.util.List.copyOf(store.links().values())) {
            if (!other.id().equals(expected.id()) && other.pairId().equals(expected.pairId())
                    && other.dimB().equals(expected.dimA()) && other.b().equals(expected.a())) {
                store.put(new PortalLink(other.id(), other.pairId(), other.a(), next, other.dimA(), other.dimB()));
            }
        }
        syncClients();
        CreateCompat.onLinksChanged(server);
        return true;
    }

    public record Aperture(ResourceKey<Level> dimension, PortalEndpoint endpoint) {}

    /** Shared by preview and removal. This only identifies potential sites, without touching any chunks. */
    public static Set<Aperture> cavityTargets(Collection<PortalLink> doomed, Collection<PortalLink> all) {
        if (doomed.isEmpty() || !CavityMirror.enabled()) return Set.of();
        // A one-way copy shares its exit. Never clear a different live pair's aperture.
        var removing = new HashSet<UUID>();
        var sites = new LinkedHashSet<Aperture>();
        for (PortalLink link : doomed) {
            removing.add(link.id());
            if (!link.dimA().equals(link.dimB())
                    || !(link.a().space() instanceof FrameSpace.World)
                    || !(link.b().space() instanceof FrameSpace.World)) {
                continue;
            }
            sites.add(new Aperture(link.dimA(), link.a()));
            sites.add(new Aperture(link.dimB(), link.b()));
        }
        for (PortalLink other : all) {
            if (sites.isEmpty()) break;
            if (removing.contains(other.id())) continue;
            sites.remove(new Aperture(other.dimA(), other.a()));
            sites.remove(new Aperture(other.dimB(), other.b()));
        }
        return sites;
    }

    private void clearCavities(Collection<PortalLink> doomed) {
        for (Aperture site : cavityTargets(doomed, all())) {
            ServerLevel level = server.getLevel(site.dimension());
            if (level != null) CavityMirror.clearCavity(level, site.endpoint().resolve(frameProvider));
        }
    }

    private void syncClients() {
        if (server != null && server.getPlayerList() != null) {
            AeroPortalsNetwork.broadcast(server);
        }
    }
}
