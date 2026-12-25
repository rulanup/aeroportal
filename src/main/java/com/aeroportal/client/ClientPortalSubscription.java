package com.aeroportal.client;

import com.aeroportal.AeroPortals;
import com.aeroportal.config.AeroPortalsConfig;
import com.aeroportal.net.PortalViewSubscribePayload;
import com.aeroportal.portal.PortalLink;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.event.level.LevelEvent;
import net.neoforged.neoforge.network.PacketDistributor;

/**
 * 真实运行时的区块订阅：普通玩家进门后，客户端主动向服务端要目标侧的区块/地形。
 *
 * <p>为什么需要这个类：{@code PortalViewSubscribePayload} 此前只有冒烟 harness
 * （{@link ClientSmokeHarness}）会发，也就是只有 CI 能拿到目标侧数据。普通玩家进门后
 * 服务端只在登录/建门时下发 <em>门列表</em>（{@code PortalLinkSyncPayload}），
 * 目标侧区块数据没有任何人请求，于是透视永远画不出地形。这里把"客户端发现新门 → 订阅"
 * 接进正常 tick 循环。
 *
 * <p>为什么按"新增的门"而不是每 tick 全量发：服务端 {@code handleSubscribe} 会
 * 同步生成半径内所有区块再逐个序列化，单个包就够重；每 tick 重发会把服务端打满，
 * 网络层也会刷屏。
 */
@EventBusSubscriber(modid = AeroPortals.MODID, value = Dist.CLIENT)
public final class ClientPortalSubscription {

    /**
     * 配置未加载时的兜底半径。数值必须与 {@code AeroPortalsConfig.VIEW_RADIUS_CHUNKS}
     * 的默认值（8）一致：兜底路径只在启动早期/配置异常时走到，一旦和默认值不同，
     * 表现就成了"有时候透视范围突然变一半"，很难查。
     */
    private static final int FALLBACK_RADIUS_CHUNKS = 8;

    /**
     * 无头冒烟（{@code AEROPORTAL_SMOKE=1}）时让 {@link ClientSmokeHarness} 独占订阅。
     *
     * <p>原因有两个：①冒烟世界是复用存档，里面留着几百万格外的历史测试门，
     * 按配置半径 8 订阅会在那些坐标强制生成 17×17 区块，CI 里极易像此前跨维度 GameTest
     * 那样卡死；②harness 自己用半径 2 已经覆盖了断言需要的区块，两边都发只是重复冲服务端。
     */
    private static final boolean SMOKE_HARNESS_OWNS_SUBSCRIPTION =
            "1".equals(System.getenv("AEROPORTAL_SMOKE"));

    /** 上一次 tick 看到的门 id。用来算出"这一帧新增了哪些门"。 */
    private static Set<UUID> previousIds = Set.of();
    private static List<PortalLink> lastObservedLinks = List.of();

    /**
     * 已经发过订阅的门。防止同一扇门每 tick 重复发包。
     *
     * <p>断线/切世界时清空（见 {@link #onLoggingOut} 和 {@link #onLevelUnload}）：区块数据全部作废，
     * 重连进同一个存档时如果还记着"订阅过"，客户端就再也不会请求，画面会是空的。
     */
    private static final Set<UUID> subscribedIds = new LinkedHashSet<>();

    private ClientPortalSubscription() {
    }

    @SubscribeEvent
    public static void onClientTick(ClientTickEvent.Post event) {
        if (SMOKE_HARNESS_OWNS_SUBSCRIPTION) {
            return;
        }
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft.level == null || minecraft.player == null) {
            // 这里只清订阅记录。世界缓存由卸载事件清理，避免删掉先于玩家/门列表到达的新数据。
            reset();
            return;
        }
        if (minecraft.getConnection() == null) {
            // 连接已断开但 level 字段还没清（登出中的一帧）：这时候发包会打空，顺便清记录。
            reset();
            return;
        }

        List<PortalLink> links = ClientPortalCache.links();
        if (links.isEmpty()) {
            // 没有门：等于"不在任何门的观测期"，清空记录，下次同步到门时重新订阅。
            reset();
            return;
        }

        // 稳态零分配快路径：门列表元素引用与上次观测完全一致（PortalLink 为不可变 record，同步替换实例）时直接返回，
        // 不再每个客户端 tick 为纯记录/日志目的构造两份 LinkedHashSet 集合差集。
        if (links.size() == lastObservedLinks.size()) {
            boolean unchanged = true;
            for (int i = 0; i < links.size(); i++) {
                if (links.get(i) != lastObservedLinks.get(i)) {
                    unchanged = false;
                    break;
                }
            }
            if (unchanged) {
                return;
            }
        }
        Set<UUID> current = ids(links);
        List<UUID> fresh = newIds(previousIds, current);
        previousIds = current;
        lastObservedLinks = List.copyOf(links);
        if (fresh.isEmpty()) {
            return;
        }

        // 自动订阅已交给服务端：玩家靠近门口时由 PortalViewStreamer 主动推送对侧区块，
        // 走时再发卸载。这里只保留记录，避免同一片区块被订阅包和流式推送各发一遍。
        for (UUID id : fresh) {
            subscribedIds.add(id);
        }
        AeroPortals.LOGGER.debug("tracked {} new portal(s); remote chunks are streamed by the server (total {})",
                fresh.size(), subscribedIds.size());
    }

    /**
     * 远端实体的每帧推进：插值基准（{@code lastUpdateTick}）与"这一帧有没有新数据"都靠它。
     *
     * <p><b>为什么单独一个订阅方法，而不是塞进 {@link #onClientTick}</b>：那个方法有三处早退
     * ——冒烟模式整段跳过、没有玩家/连接、门列表为空——每一处都会让实体插值停摆。
     * 停摆的实机表现是"门里生物定格在收到 spawn 的那一帧"，而且只在特定状态下出现，很难归因。
     * 实体表自己的生命周期（清空）由 {@link #clearWorldState} 与卸载包负责，不依赖这里。
     *
     * <p>顺序无关：它与其它 {@code ClientTickEvent.Post} 订阅者之间没有共享可变状态，
     * 渲染侧读的是插值结果，差一 tick 只影响一帧的插值起点。
     */
    @SubscribeEvent
    public static void onClientTickRemoteEntities(ClientTickEvent.Post event) {
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft.level == null) {
            // 世界未就绪时表里不该有东西（切世界/断线都走 clearWorldState），
            // 这里直接跳过，免得 store 内部按 level 取维度时踩空。
            return;
        }
        RemoteEntityStore.tick(minecraft);
    }

    /**
     * 门被移除时的远端实体清理（在 {@link PortalRemovalCleanup#apply} <b>之前</b>调用）。
     *
     * <p><b>为什么必须排在 apply 之前</b>：维度信息只存在于被删的那条 {@code PortalLink} 上
     * （{@code link.dimB()}），而 {@code apply} 第一件事就是把它们从 {@link ClientPortalCache} 摘掉，
     * 摘完就再也问不出"这扇门看向哪个维度"。
     *
     * <p><b>口径必须与 {@link PortalRemovalCleanup} 一致</b>：那边只按 {@code dimB} 收集维度
     * （远端数据永远属于"透过门看过去的那一侧"），并且只在"剩余门不再引用该维度"时才释放
     * 该维度的共享状态。这里照抄同一套判断，否则会出现两种错位：
     * 少清——被删门是某维度的最后一个引用，实体永远留在表里（画面上是门没了但生物还飘在原地）；
     * 多清——同维度还有别的门在用，把它们的生物一起抹掉。
     *
     * <p>不在这里碰区块：区块的引用计数回收是 {@code apply} 的职责（保留集合口径），
     * 这里只补实体这一层，避免两条清理逻辑各算一遍半径。
     */
    public static void onPortalsRemoved(Collection<UUID> removedIds) {
        if (removedIds == null || removedIds.isEmpty()) {
            return;
        }
        Set<UUID> ids = new LinkedHashSet<>(removedIds);
        Set<ResourceKey<Level>> dimensions = new LinkedHashSet<>();
        List<PortalLink> remaining = new ArrayList<>();
        for (PortalLink link : ClientPortalCache.links()) {
            if (link == null) {
                continue;
            }
            if (ids.contains(link.id())) {
                if (link.dimB() != null) {
                    dimensions.add(link.dimB());
                }
            } else {
                remaining.add(link);
            }
        }
        for (ResourceKey<Level> dimension : dimensions) {
            if (PortalRemovalCleanup.dimensionStillReferenced(remaining, dimension)) {
                continue;
            }
            // 维度串的写法必须与网络包一致（服务端发的就是 dim.location().toString()），
            // 否则清的是一个永远不会被写入的键，等于没清。
            RemoteEntityStore.clearDimension(dimension.location().toString());
        }
    }

    /** 断线时远端数据和订阅记录全部失效。 */
    @SubscribeEvent
    public static void onLoggingOut(ClientPlayerNetworkEvent.LoggingOut event) {
        ClientPortalCache.disconnect();
        var client = Minecraft.getInstance();
        com.aeroportal.compat.SableCompat.retireClient(client == null ? null : client.level);
        clearWorldState();
    }

    /**
     * NeoForge 在 Minecraft.setLevel 替换旧世界之前同步发出此事件，普通切维度不会登出。
     * 必须当场清理，不能延迟到 tick，否则可能清掉新世界刚收到的流式数据。
     */
    @SubscribeEvent
    public static void onLevelUnload(LevelEvent.Unload event) {
        // Dist.CLIENT 只限制物理端；单人游戏的服务端世界也会在同一事件总线上卸载。
        if (event.getLevel().isClientSide()) {
            com.aeroportal.compat.SableCompat.retireClient(
                    event.getLevel() instanceof net.minecraft.world.level.Level level ? level : null);
            // A dimension change can replace the level without a LoggingOut event.
            CrossPortalClientLifecycle.resetAll();
            clearWorldState();
        }
    }

    private static void clearWorldState() {
        reset();
        FrameLight.clearWorld();
        PlotRenderer.clear();
        RemoteLevelCache.clear();
        RemoteTerrainCache.clear();
        RemoteChunkStorage.clear();
        RemoteDimensionStateCache.clear();
        PortalRenderHook.releaseRenderResources();
        // 远端实体与区块同寿命：区块没了，按远端坐标画出来的生物就没有立足的地形。
        // 漏掉这一步的实机表现是"退出重进后门里站着上一局的人形"，因为它们只在
        // 服务端主动发 remove 时才会消失，而重连后的新会话并不知道旧的那批 id。
        RemoteEntityStore.clearAll();
    }

    private static void reset() {
        previousIds = Set.of();
        subscribedIds.clear();
        lastObservedLinks = List.of();
    }

    /** 门列表 → id 集合。保留顺序，方便测试和日志稳定。 */
    static Set<UUID> ids(Collection<PortalLink> links) {
        Set<UUID> out = new LinkedHashSet<>();
        if (links == null) {
            return out;
        }
        for (PortalLink link : links) {
            if (link == null || link.id() == null) {
                // 缓存里不该有 null（服务端下发的都是完整门），但这里抛异常会打断整帧 tick，
                // 代价远大于丢一扇门的订阅。
                continue;
            }
            out.add(link.id());
        }
        return out;
    }

    /**
     * 纯函数：当前集合里有哪些 id 是上一个集合没有的。
     *
     * <p>抽成静态纯函数是为了能脱离 Minecraft 运行时做单元测试——
     * 订阅时机一旦写错，表现是"每 tick 刷包"或者"新门永远不订阅"，
     * 两种都不会崩，靠肉眼很难发现。
     */
    static List<UUID> newIds(Set<UUID> previous, Collection<UUID> current) {
        if (current == null || current.isEmpty()) {
            return List.of();
        }
        Set<UUID> before = previous == null ? Set.of() : previous;
        Set<UUID> seenInThisCall = new LinkedHashSet<>();
        List<UUID> fresh = new ArrayList<>();
        for (UUID id : current) {
            if (id == null || before.contains(id)) {
                continue;
            }
            if (seenInThisCall.add(id)) {
                fresh.add(id);
            }
        }
        return fresh;
    }

    /**
     * 订阅半径：取配置值，配置还没加载完时退回 {@link #FALLBACK_RADIUS_CHUNKS}。
     *
     * <p>{@code ModConfigSpec.ConfigValue.get()} 在配置未加载时会抛
     * {@code IllegalStateException}——客户端在 config 落盘前就开始 tick 是有可能的，
     * 而这里只是一个半径，不值得让整个 tick 挂掉。
     */
    static int viewRadiusChunks() {
        try {
            if (AeroPortalsConfig.SPEC != null && AeroPortalsConfig.SPEC.isLoaded()) {
                // 服务端 AeroPortalsNetwork.handleSubscribe 会把值夹到 1..16，这里原样传，
                // 不做二次裁剪：否则配置写 24 时客户端和服务端各夹一次，行为难以解释。
                return AeroPortalsConfig.VIEW_RADIUS_CHUNKS.get();
            }
        } catch (RuntimeException ignored) {
            // 见方法注释：读配置失败退默认值，不打断 tick。
        }
        return FALLBACK_RADIUS_CHUNKS;
    }
}
