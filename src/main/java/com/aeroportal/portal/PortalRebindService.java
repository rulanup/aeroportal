package com.aeroportal.portal;

import com.aeroportal.AeroPortals;
import com.aeroportal.compat.SableCompat;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;

/**
 * 把"物理化之后才落进子层级"的 World 端点重绑成子层级端点。
 *
 * <h2>为什么需要这个服务</h2>
 * <p>{@code PortalEndpoint} 在建门那一刻就冻结了坐标系：{@link FrameSpace.World} 或
 * {@link FrameSpace.SubLevel}。而 {@code WorldFrameProvider} 对 World 端点恒等解析
 * （{@code poseOf(World) -> Pose.IDENTITY}）。于是"门先在世界里建好、之后 Sable 才把门框方块
 * 搬进子层级"这条时间线会留下一个错误状态：门框方块已经跟着船走，门面/传送平面却留在旧世界坐标。
 * 这不是几何算错，而是<b>坐标系标签过期</b>——所以修复手段是重绑标签，不是挪方块。
 *
 * <h2>为什么是轮转扫描，不是每 tick 全量</h2>
 * <p>每次判定要么是 O(1) 的 plot 查表，要么（物理化场景）是一次 O(N) 的子层级过滤
 * （{@link SableCompat#subLevelContaining}）。每 tick 对每扇门都做一次，会把这套本已
 * "按需刷新"的兼容层重新拖回全量扫描。这里因此：
 * <ul>
 *   <li>每 {@link #INTERVAL_TICKS} tick 才跑一次；</li>
 *   <li>每次最多处理 {@link #MAX_LINKS_PER_RUN} 条 Link（正/反向各算一次端点）；</li>
 *   <li>用游标轮转，保证"门多"时也只是把同一扇门的复查周期拉长，而不是单 tick 抖动。</li>
 * </ul>
 * <p>重绑本身是幂等的：一旦端点变成 SubLevel，后续扫描会直接跳过它，所以稳态成本会自然回落。
 *
 * <h2>只读当前存档，不做世界写入</h2>
 * <p>本服务不复制方块、不改世界坐标语义，只做两件事：算出新端点、让 {@link PortalLinkManager}
 * 写回存档并广播。客户端拿到新的 SubLevel 端点后，会走常规的
 * {@code poseOfSubLevel} 路径解析门面几何/法线/传送目标。
 */
public final class PortalRebindService {

    /** 复查间隔（tick）。20 tick = 1 秒；重绑是低频事件，没有必要更快。 */
    public static final int INTERVAL_TICKS = 20;

    /** 单次扫描最多处理的 Link 条数（每条最多两个端点）。 */
    public static final int MAX_LINKS_PER_RUN = 4;

    /** 上次执行扫描的服务端 tick；{@link Long#MIN_VALUE} 表示"还没跑过"。 */
    private static long lastTick = Long.MIN_VALUE;

    /** 轮转游标：下一次从第几条 Link 开始。 */
    private static int cursor;

    /** 累计重绑的 Link 条数，供日志/诊断读取。 */
    private static long totalRebinds;

    private PortalRebindService() {
    }

    /**
     * 服务端 tick 入口。必须放在 {@code SableCompat.refresh} 之后、Create 索引重建之前：
     * <ul>
     *   <li>refresh 之后：本 tick 刚被枚举到的子层级已经在索引里，重绑可以立即解析；</li>
     *   <li>CreateCompat.tick 之前：{@code rebindEndpoint} 触发的
     *       {@code onLinksChanged} 能在同一 tick 的索引重建里被消费。</li>
     * </ul>
     */
    public static void tick(MinecraftServer server) {
        if (server == null) {
            return;
        }
        PortalLinkManager manager = AeroPortals.links();
        if (manager == null) {
            // 服务器还没 Started（数据生成/测试环境），没有存档可读
            return;
        }
        long now = server.getTickCount();
        if (now < lastTick) {
            // 集成服务器重开世界时 tick 计数回到 0：不重置的话 "now - lastTick" 为负，
            // 会被当成"还没到间隔"而永久跳过。
            lastTick = Long.MIN_VALUE;
            cursor = 0;
        }
        if (lastTick != Long.MIN_VALUE && now - lastTick < INTERVAL_TICKS) {
            return;
        }
        lastTick = now;
        if (!SableCompat.isAvailable()) {
            // 没有 Sable 就没有子层级，保持原样（也避免在降级环境里空转）
            return;
        }
        scan(server, manager);
    }

    /** 重置全部轮转状态；世界卸载/测试之间复用。 */
    public static void reset() {
        lastTick = Long.MIN_VALUE;
        cursor = 0;
    }

    /** 累计重绑的 Link 条数（诊断用）。 */
    public static long totalRebinds() {
        return totalRebinds;
    }

    private static void scan(MinecraftServer server, PortalLinkManager manager) {
        List<PortalLink> links = new ArrayList<>(manager.all());
        if (links.isEmpty()) {
            cursor = 0;
            return;
        }
        int start = Math.floorMod(cursor, links.size());
        int budget = Math.min(MAX_LINKS_PER_RUN, links.size());
        for (int i = 0; i < budget; i++) {
            PortalLink snapshot = links.get((start + i) % links.size());
            // 用实时记录而不是快照：本轮前面的重绑可能已经替换掉快照里的端点，
            // 拿旧快照去替换会得到 0 条匹配（无害但白算），更糟的是可能对已更新的
            // 记录做一次多余的写回。
            PortalLink live = manager.get(snapshot.id()).orElse(null);
            if (live != null) {
                tryRebind(server, manager, live);
            }
        }
        cursor = (start + budget) % links.size();
    }

    /** 一条 Link 的两侧分别尝试重绑；A 侧改完要重新取记录再处理 B 侧。 */
    private static void tryRebind(MinecraftServer server, PortalLinkManager manager, PortalLink live) {
        rebindSide(server, manager, live, true);
        PortalLink refreshed = manager.get(live.id()).orElse(live);
        rebindSide(server, manager, refreshed, false);
    }

    private static void rebindSide(MinecraftServer server, PortalLinkManager manager,
                                   PortalLink link, boolean sideA) {
        PortalEndpoint endpoint = sideA ? link.a() : link.b();
        if (!(endpoint.space() instanceof FrameSpace.World)) {
            // 已经是子层级端点（或未来新增的坐标系）：不需要、也不应该重绑
            return;
        }
        ResourceKey<Level> dimension = sideA ? link.dimA() : link.dimB();
        ServerLevel level = server.getLevel(dimension);
        if (level == null) {
            // 维度缺失/未加载：保持原样，等它回来再处理
            return;
        }
        Optional<PortalEndpoint> rebound = SableCompat.rebindToSubLevel(level, endpoint);
        if (rebound.isEmpty()) {
            return;
        }
        // 重绑前后必须是同一世界几何。若 Pose 公式/索引有问题，rebound 会解析到 plot 坐标；
        // 这里直接拒绝，绝不把错误端点写进存档（否则下次传送会把玩家送到远端虚空）。
        PortalGeometry expected = endpoint.resolve(manager.frameProvider());
        PortalGeometry actual = rebound.get().resolve(manager.frameProvider());
        if (!sameWorldGeometry(expected, actual)) {
            AeroPortals.LOGGER.warn("{} rejected portal {} side {} rebind: world geometry changed {} -> {}",
                    AeroPortals.MODID, shortId(link.id()), sideA ? "A" : "B",
                    expected.origin(), actual.origin());
            return;
        }
        int updated = manager.rebindEndpoint(endpoint, rebound.get());
        if (updated > 0) {
            totalRebinds += updated;
            String subLevelId = rebound.get().space() instanceof FrameSpace.SubLevel sub
                    ? sub.id().toString()
                    : "?";
            AeroPortals.LOGGER.info("{} rebound portal {} side {} to sublevel {} ({} link record(s))",
                    AeroPortals.MODID, shortId(link.id()), sideA ? "A" : "B",
                    shortId(subLevelId), updated);
        }
    }

    private static boolean sameWorldGeometry(PortalGeometry expected, PortalGeometry actual) {
        if (expected == null || actual == null) {
            return false;
        }
        double tolerance = 1.0e-4;
        return expected.origin().distance(actual.origin()) <= tolerance
                && expected.axisW().distance(actual.axisW()) <= tolerance
                && expected.axisH().distance(actual.axisH()) <= tolerance
                && Math.abs(expected.width() - actual.width()) <= tolerance
                && Math.abs(expected.height() - actual.height()) <= tolerance;
    }

    private static String shortId(Object id) {
        String text = String.valueOf(id);
        return text.length() <= 8 ? text : text.substring(0, 8);
    }
}
