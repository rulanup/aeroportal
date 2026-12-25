package com.aeroportal.client;

import com.aeroportal.portal.PortalLink;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import net.minecraft.client.Minecraft;

/**
 * 客户端持有的门列表，分成两份：
 * <ul>
 *   <li>{@code syncedSnapshot}：服务端 {@code PortalLinkSyncPayload} 下发的权威数据；</li>
 *   <li>{@code localSnapshot}：冒烟 harness 注入的测试门，不干扰同步结果。</li>
 * </ul>
 * 读侧（渲染线程、网络/主线程碰撞查询等）只做一次 {@code volatile} 引用读，拿到不可变列表快照，
 * 永不加锁、永不分配合并列表，也不会看到 {@code clear()+addAll()} 两步之间的半空列表。
 * 写侧方法用 {@code synchronized} 串行化“读-改-写 + 合并快照发布 + 孔洞刷新”，避免并发写丢失更新。
 */
public final class ClientPortalCache {

    private static volatile List<PortalLink> syncedSnapshot = List.of();
    private static volatile List<PortalLink> localSnapshot = List.of();
    private static volatile List<PortalLink> combinedSnapshot = List.of();

    static {
        // 客户端跨门碰撞投影的门来源。放在这里而不是启动事件里：这个类的静态初始化本来
        // 就发生在首次同步/首次渲染之前，登记早于任何一次 Entity#collide。
        com.aeroportal.portal.CrossPortalCollisionSources.setClient(ClientPortalCache::links,
                com.aeroportal.portal.CrossPortalCollisionSources.IDENTITY);
    }

    private ClientPortalCache() {
    }

    /** 渲染/碰撞查询用：同步来的 + 本地测试的（不可变快照，顺序为 synced 后 local）。 */
    public static List<PortalLink> links() {
        return combinedSnapshot;
    }

    public static synchronized void setSynced(Collection<PortalLink> links) {
        List<PortalLink> next = immutableCopy(links);
        List<PortalLink> current = syncedSnapshot;
        // PortalLink 为 record，equals 按字段值比较；内容未变时既不重发引用也不重做孔洞刷新。
        if (next.equals(current)) {
            return;
        }
        syncedSnapshot = next;
        combinedSnapshot = mergeLists(next, localSnapshot);
        refreshApertureClip();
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
    public static synchronized int removeSynced(Collection<UUID> ids) {
        if (ids == null || ids.isEmpty()) {
            return 0;
        }
        List<PortalLink> current = syncedSnapshot;
        if (current.isEmpty()) {
            return 0;
        }
        // 小批量 id 直接 contains 免去 HashSet 拷贝分配；大批量非 Set 入参才建一次查找集。
        Collection<UUID> lookup = ids.size() > 16 && !(ids instanceof Set<?>) ? new HashSet<UUID>(ids) : ids;
        int firstRemoved = -1;
        for (int i = 0; i < current.size(); i++) {
            PortalLink link = current.get(i);
            if (link != null && lookup.contains(link.id())) {
                firstRemoved = i;
                break;
            }
        }
        if (firstRemoved < 0) {
            return 0;
        }
        ArrayList<PortalLink> kept = new ArrayList<>(current.size() - 1);
        for (int i = 0; i < current.size(); i++) {
            PortalLink link = current.get(i);
            if (link != null && !lookup.contains(link.id())) {
                kept.add(link);
            }
        }
        List<PortalLink> next = kept.isEmpty() ? List.of() : List.copyOf(kept);
        int count = current.size() - next.size();
        if (count > 0) {
            syncedSnapshot = next;
            combinedSnapshot = mergeLists(next, localSnapshot);
            refreshApertureClip();
        }
        return count;
    }

    public static int syncedCount() {
        return syncedSnapshot.size();
    }

    /** Disconnect only. Dimension changes on the same connection keep the authoritative links. */
    static synchronized void disconnect() {
        syncedSnapshot = List.of();
        localSnapshot = List.of();
        combinedSnapshot = List.of();
    }

    public static synchronized void addLocal(PortalLink link) {
        if (link == null) {
            return;
        }
        List<PortalLink> current = localSnapshot;
        ArrayList<PortalLink> next = new ArrayList<>(current.size() + 1);
        next.addAll(current);
        next.add(link);
        List<PortalLink> immutableNext = List.copyOf(next);
        localSnapshot = immutableNext;
        combinedSnapshot = mergeLists(syncedSnapshot, immutableNext);
        refreshApertureClip();
    }

    public static synchronized void clearLocal() {
        List<PortalLink> current = localSnapshot;
        if (current.isEmpty()) {
            return;
        }
        localSnapshot = List.of();
        combinedSnapshot = mergeLists(syncedSnapshot, List.of());
        refreshApertureClip();
    }

    /** 复制非空元素到不可变列表（List.copyOf 不接受 null 元素，入参为 null 视为空集合）。 */
    private static List<PortalLink> immutableCopy(Collection<PortalLink> source) {
        if (source == null || source.isEmpty()) {
            return List.of();
        }
        ArrayList<PortalLink> copy = new ArrayList<>(source.size());
        for (PortalLink link : source) {
            if (link != null) {
                copy.add(link);
            }
        }
        return copy.isEmpty() ? List.of() : List.copyOf(copy);
    }

    /** synced 在前、local 在后的不可变合并列表；任一侧为空时直接复用另一侧不可变引用。 */
    private static List<PortalLink> mergeLists(List<PortalLink> synced, List<PortalLink> local) {
        if (local.isEmpty()) {
            return synced;
        }
        if (synced.isEmpty()) {
            return local;
        }
        ArrayList<PortalLink> merged = new ArrayList<>(synced.size() + local.size());
        merged.addAll(synced);
        merged.addAll(local);
        return List.copyOf(merged);
    }

    /**
     * 无客户端世界时孔洞快照本身就是 EMPTY、也没有区段需要标脏，直接跳过刷新。
     * 这样纯无头 JUnit（{@code Minecraft.getInstance()} 为 null）调用缓存写接口不会 NPE，
     * 且不吞任何运行期异常（真实客户端里 level 非空时照常委托原刷新入口）。
     */
    private static void refreshApertureClip() {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.level == null) {
            return;
        }
        ClientPortalApertureClip.refreshCurrentLevel();
    }
}
