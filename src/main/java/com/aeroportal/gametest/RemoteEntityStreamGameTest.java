package com.aeroportal.gametest;

import com.aeroportal.AeroPortals;
import com.aeroportal.AeroPortalsNetwork;
import com.aeroportal.manager.ManagerProtocol;
import com.aeroportal.manager.ManagerServer;
import com.aeroportal.net.PortalChunkPayload;
import com.aeroportal.net.RemoteEntityRemovePayload;
import com.aeroportal.net.RemoteEntitySpawnPayload;
import com.aeroportal.net.RemoteEntityUpdatePayload;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalLinkManager;
import com.aeroportal.teleport.PortalViewStreamer;
import com.aeroportal.teleport.RemoteEntityStreamer;
import com.mojang.authlib.GameProfile;
import io.netty.channel.embedded.EmbeddedChannel;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestAssertException;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.Connection;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.PacketSendListener;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.network.registration.ChannelAttributes;
import net.neoforged.neoforge.network.registration.NetworkRegistry;
import org.joml.Vector3d;

/**
 * 门内远端实体同步（{@link RemoteEntityStreamer}）：跨维度与同维度远距离的 spawn / remove / 心跳。
 *
 * <h2>为什么只能在服务端"看包"</h2>
 * <p>GameTest 没有客户端，{@code RemoteEntityStore} / {@code RemoteEntityRenderer} 一行都不会跑。
 * 这条链路在服务端唯一可观测的产物就是发往订阅者连接的 {@link RemoteEntitySpawnPayload} /
 * {@link RemoteEntityUpdatePayload} / {@link RemoteEntityRemovePayload}。因此每个用例都用
 * {@link RecordingConnection}（{@code Connection} 的真实子类，只覆写三参 {@code send}）把出站包记下来，
 * 再对包里的字段做断言。这也是 {@code CrossPortalDigFeedbackGameTest} 已经验证过的同一套仪器。
 *
 * <h2>为什么必须"两个真实 ServerPlayer"</h2>
 * <p>观测点有两端：{@code RemoteEntityStreamer} 只给<b>订阅者</b>发包，而"被观察的实体"必须真的
 * 存在于出口维度的实体索引里（它走的是 {@code ServerLevel#getEntities(EntityTypeTest, AABB, Predicate)}）。
 * 所以夹具必须造两个玩家：一个站在入口门口当订阅者，一个站在出口门口当被观察者。
 * 两者都用 {@code ServerPlayer} + {@code EmbeddedChannel} + {@code NetworkRegistry.configureMockConnection}
 * （与 {@code CrossPortalCrossDimensionGameTest#openPlayer} 同一份夹具），因为 spawn 包要断言
 * {@code uuid} 与 {@code name} —— 只有玩家才有 {@code GameProfile} 这两个权威字段。
 *
 * <h2>订阅是怎么来的（本类最容易被误判的一环）</h2>
 * <p>{@link RemoteEntityStreamer} 不自己算视区，它读 {@link PortalViewStreamer#subscriptions()}，
 * 而那张表由 {@code PortalTeleportService} 在每 tick 的 {@code ServerTickEvent.Post}（NORMAL）里
 * 调 {@link PortalViewStreamer#tick} 重算；实体侧在 LOWEST 的处理器里随后跟进。
 * GameTestServer 同样会派发 {@code ServerTickEvent.Post}（{@code MinecraftServer#tickServer} 末尾
 * 调 {@code EventHooks.fireServerTickPost}，且它不覆写 {@code runServer}，
 * 所以 {@code ServerStartedEvent} 也照常触发、{@code PortalTeleportService} 确实被注册），
 * 也就是说<b>生产链路本来就在 tick</b>。
 * 即便如此，本类的每个用例仍会显式调一次 {@link PortalViewStreamer#tick} + {@link RemoteEntityStreamer#tick}：
 * 显式调用让"发包"与"断言"落在同一 tick 内，不受事件优先级与调用顺序的影响；
 * 重复调用是幂等的（订阅表按 (玩家, 门) 去重、差分表按"已发送快照"去重）。
 *
 * <h2>为什么必须等"实体能被 AABB 扫描扫到"，而且这个等待是真前提</h2>
 * <p>{@code ServerLevel#getEntities(AABB)} 读的是 {@code PersistentEntitySectionManager} 的
 * 可见段索引：实体段的状态来自 {@code chunkVisibility}，而后者只在区块的 {@code FullChunkStatus}
 * <b>发生跃迁</b>时由 {@code ChunkMap#onFullChunkStatusChange} 写入。
 * 刚 {@code addNewPlayer} 的玩家所在区块如果还没跃迁过，实体段就停在 HIDDEN，
 * {@code EntitySectionStorage#forEachAccessibleNonEmptySection} 会直接跳过它 —— 于是
 * {@code RemoteEntityStreamer} 的视区扫描扫不到任何东西。这与 {@code PortalTeleportGameTest}
 * 用探针物品自证"落点区块确实 entity-ticking"是同一个坑。
 * 所以夹具先 {@code getChunk} + {@code addRegionTicket(distance=2)}（等级 33-2=31 = entity-ticking），
 * 再逐 tick 轮询<b>与流式器同一条查询</b>（{@code getEntitiesOfClass} 即 AABB 扫描）直到命中；
 * 等不到就直接失败并打印区块状态（这是<b>环境前提</b>，不是产品判定）。
 *
 * <p><b>这里有个必须避开的假门槛：</b>{@code Player#isAlwaysTicking()} 为真，所以玩家一
 * {@code addNewPlayer} 就进了 {@code visibleEntityStorage} —— {@code level.getEntities().get(uuid)}
 * <b>立刻</b>返回非 null，与区块状态无关；而 AABB 扫描还要求 {@code EntitySection#getStatus().isAccessible()}
 * （区块跃迁到 FULL 以上）。用 byId 当等待条件就会提前放行，然后在"流式器扫不到实体"上误报产品缺陷。
 * 本类因此只用 AABB 扫描做门槛，并在诊断里把两条路径分开打印。
 *
 * <h2>为什么每个用例一个独立 batch</h2>
 * <p>{@code RemoteEntityStreamer.TRACKED} 与 {@link PortalViewStreamer} 的 {@code SENT}/{@code QUEUE}
 * 都是进程级静态表，出口门坐标在同类用例之间也是共用的。同 batch 的 GameTest 是并行 tick 的，
 * 共用状态会让"收到几条包"互相污染。一个用例一个 batch ⇒ 串行 ⇒ 可复现。
 *
 * <h2>为什么断言一律抛 {@link GameTestAssertException}</h2>
 * <p>{@code GameTestInfo#tickInternal} 只 {@code catch (Exception)}。{@code AssertionError} 是
 * {@code Error}，会一路穿出服务端 tick 直接把 GameTestServer 打死（整批测试全灭、无失败详情）；
 * {@code GameTestAssertException} 是 {@code RuntimeException}，会被记成"这一条测试失败"。
 *
 * <h2>模板</h2>
 * <p>{@code @GameTest(template = "portal_platform")} 会被 NeoForge 按<b>类名小写</b>加前缀，
 * 解析成 {@code aeroportal:remoteentitystreamgametest.portal_platform}，
 * 因此资源目录里必须有同名 nbt（{@code data/aeroportal/structure/}）。
 */
@GameTestHolder("aeroportal")
public class RemoteEntityStreamGameTest {

    private static final Vector3d AXIS_W = new Vector3d(1, 0, 0);
    private static final Vector3d AXIS_H = new Vector3d(0, 1, 0);

    /** 门矩形尺寸：局部 u∈[0,WIDTH]、v∈[0,HEIGHT]，法向 = axisW × axisH = +Z。 */
    private static final double WIDTH = 2.0;
    private static final double HEIGHT = 3.0;

    /** 入口门在结构里的原点（相对坐标）：portal_platform 是 5×5 的石头平台，y=0 一层，上面全是空气。 */
    private static final BlockPos ENTRY_RELATIVE = new BlockPos(1, 1, 1);

    /** 跨维度用例的出口门落点：近原点（GameTest 结构在 ~-7.2M，下界绝不能跟着去那里冷生成区块）。 */
    private static final int NETHER_X = 0;
    private static final int NETHER_Y = 64;
    private static final int NETHER_Z = 0;

    /**
     * 同维度用例的出口门水平距离（格）。
     *
     * <p>必须显著大于原版实体追踪距离（{@code ChunkMap} 对玩家的追踪视锥 ≈ 80 格），
     * 否则"原版自己就会发"和"本模组补发"在观测上无法区分，这条用例会退化成空断言。
     */
    private static final double SAME_DIMENSION_FAR_DISTANCE = 200.0;

    /** 原版实体追踪距离的保守上界（格）：{@link #SAME_DIMENSION_FAR_DISTANCE} 的前提参照。 */
    private static final double VANILLA_TRACKING_RANGE = 80.0;

    /** 观察者站位：入口门正前方 {@code ENTRY_DISTANCE} 格（门法向 +Z），眼位取门矩形内 (1.5, 1.5)。 */
    private static final double EYE_U = 1.5;
    private static final double EYE_V = 1.5;
    private static final double ENTRY_DISTANCE = 2.0;

    /**
     * 被观察者站位：出口门正前方 {@code TARGET_STANDOFF} 格。
     *
     * <p>必须同时满足两件事：① 落在 {@code RemoteEntityStreamer#box} 的视区盒内
     * （出口区块 ±{@link #STREAM_RADIUS_CHUNKS} 区块）；② 与出口门原点距离 ≤ 24 格，
     * 从而自己也形成一个订阅 —— 这恰好复现了"玩家站在门口看对侧"的真实形态，
     * 顺带覆盖"两条订阅各自记账、remove 前要查 trackedElsewhere"的互不干扰。
     */
    private static final double TARGET_STANDOFF = 2.5;

    /** 与 {@code PortalViewStreamer.STREAM_RADIUS_CHUNKS} 一致；本类只用来把"盒内"自证出来。 */
    private static final int STREAM_RADIUS_CHUNKS = 4;

    /** 等待"被观察者进入实体索引"的 tick 上限（区块跃迁 + 票据生效）。 */
    private static final int VISIBILITY_DEADLINE_TICKS = 120;

    /** 等待 remove 包的 tick 上限。 */
    private static final int REMOVE_DEADLINE_TICKS = 40;

    /** 心跳窗口（tick）。{@code HEARTBEAT_INTERVAL_TICKS=40} 时窗口内应至少两次。 */
    private static final int HEARTBEAT_WINDOW_TICKS = 120;

    /** 坐标断言容差（格）：任务要求 < 0.01。 */
    private static final double COORD_EPSILON = 0.01;

    /** 静止判定容差（格）：心跳窗口内被观察者不应移动，否则 UpdatePayload 无法归因到心跳。 */
    private static final double STATIONARY_EPSILON = 0.02;

    /** 被观察者"离开视区"后的落点：离入口门原点的水平偏移（格），仍在入口区块周围已加载的区块带内。 */
    private static final double LEAVE_VIEW_OFFSET_X = 32.0;

    private static final String NAME_OBSERVER = "APRemoteObserver";
    private static final String NAME_OBSERVED = "APRemoteTarget";

    /** 用例内部阶段：先等 spawn，再做第二条断言（remove / 心跳）。 */
    private static final int PHASE_SPAWN = 0;
    private static final int PHASE_SECOND = 1;

    /**
     * 测试自建的区块票据类型。
     *
     * <p>两参 {@code TicketType.create(name, comparator)} 的 timeout 是 0（永不过期），
     * 比 {@code TicketType.PORTAL} 的 300 tick 更可控；比较器必须与 {@code PLAYER}/{@code FORCED}
     * 一致用 {@code ChunkPos::toLong}，否则同一个 key 会被当成两个条目。
     *
     * <p>为什么不用 {@code setChunkForced}：那会把坐标写进 {@code ForcedChunksSavedData} 并落盘，
     * 下一次跑测试时那些区块在服务端启动阶段就被加载好，于是"本地绿、CI 红"（热世界假绿）。
     */
    private static final TicketType<ChunkPos> EXIT_CHUNK_TICKET =
            TicketType.create("aeroportal_gametest_remote_entity", Comparator.comparingLong(ChunkPos::toLong));

    // ------------------------------------------------------------------ 用例

    /**
     * 跨维度（主世界 ↔ 下界）：观察者站在主世界门口，被观察者站在下界出口门口，必须收到 spawn 包。
     *
     * <p>这是本模组存在的理由本身：原版实体同步被 {@code ChunkMap#applyChunkTrackingView} 的
     * {@code player.level() == this.level} 守卫挡住，跨维度时<b>一个实体包都不会发</b>。
     * 断言因此覆盖三件事：① 真的发了 spawn；② 包的 {@code entityId}/{@code uuid} 就是被观察者
     * （服务端 id 是客户端镜像的主键，id 错了 update/remove 会永远打空）；③ 坐标是实体当前坐标
     * （镜像必须出现在门内正确的位置，而不是原点或上一帧）。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 400, batch = "remote1")
    public static void crossDimensionSpawnsRemotePlayer(GameTestHelper helper) {
        Rig rig = open(helper, true);
        eachTick(helper, rig, () -> {
            if (!rig.awaitSpawnable("跨维度")) {
                return;
            }
            RemoteEntitySpawnPayload spawn = rig.forceSpawn("跨维度");
            assertSpawn(spawn, rig, "跨维度");
            rig.close();
            helper.succeed();
        });
    }

    @GameTest(template = "portal_platform", timeoutTicks = 400, batch = "manager_channels")
    public static void managerNeedsBothChannels(GameTestHelper helper) {
        Rig rig = open(helper, false);
        try {
            var observer = rig.observer;
            var player = observer.player();
            var channels = ChannelAttributes.getPayloadSetup(observer.connection()).getChannels(ConnectionProtocol.PLAY);
            var requestId = ManagerProtocol.Request.TYPE.id();
            var replyId = ManagerProtocol.Reply.TYPE.id();
            var request = channels.get(requestId);
            var reply = channels.remove(replyId);
            check(request != null && reply != null, "管理通道未注册");
            var id = rig.pair.forward().id();
            var data = rig.links.data();
            data.setOwner(id, player.getUUID());
            data.setOwner(rig.pair.reverse().id(), player.getUUID());
            var rename = new ManagerProtocol.Request(1, ManagerProtocol.Action.RENAME, id, "Port", null,
                    "", ManagerProtocol.Filter.ALL, 0, 6);
            observer.connection().packets().clear();
            ManagerServer.handle(player, rename);
            channels.remove(requestId);
            channels.put(replyId, reply);
            ManagerServer.handle(player, rename);
            check(data.name(id).isEmpty() && observer.connection().packets().isEmpty(), "单边管理通道不应改名或发包");
            channels.put(requestId, request);
            ManagerServer.handle(player, rename);
            check(data.name(id).equals("Port") && observer.connection().packets().stream().anyMatch(packet ->
                    packet instanceof ClientboundCustomPayloadPacket custom && custom.payload() instanceof ManagerProtocol.Reply result
                            && result.serial() == 1), "双通道协商后管理请求没有生效");
        } finally {
            rig.close();
        }
        helper.succeed();
    }

    /** 可选通道按包协商。缺少维度、卸载和加载屏通道时，区块仍可单独同步。 */
    @GameTest(template = "portal_platform", timeoutTicks = 400, batch = "remote_channels")
    public static void optionalViewChannels(GameTestHelper helper) {
        Rig rig = open(helper, true);
        try {
            var observer = rig.observer;
            var channels = ChannelAttributes.getPayloadSetup(observer.connection()).getChannels(ConnectionProtocol.PLAY);
            var chunk = PortalChunkPayload.TYPE.id();
            var negotiated = channels.get(chunk);
            check(negotiated != null, "区块通道未注册");
            channels.keySet().removeIf(id -> id.getNamespace().equals(AeroPortals.MODID));
            AeroPortalsNetwork.sendSuppressLoading(observer.player(), 40);
            rig.pumpView();
            check(rig.observerSubscription() == null, "未协商区块通道的连接不应创建远端订阅");

            channels.put(chunk, negotiated);
            rig.pumpView();
            check(observer.connection().packets().stream().anyMatch(packet ->
                    packet instanceof ClientboundCustomPayloadPacket custom && custom.payload() instanceof PortalChunkPayload),
                    "仅协商区块通道的连接没有收到区块");
            observer.player().moveTo(rig.entryOrigin.x + 128, rig.entryOrigin.y, rig.entryOrigin.z);
            rig.pumpView();
            check(rig.observerSubscription() == null, "缺少卸载通道时也必须清理订阅");
        } finally {
            rig.close();
        }
        helper.succeed();
    }

    /**
     * 同维度、出口 200 格外：原版追踪（≈80 格）覆盖不到，仍必须收到 spawn 包。
     *
     * <p>这条是本类最核心的回归：同维度时"实体就在同一个 {@code ServerLevel} 里"，
     * 任何"跨维度特判"式的实现都会在这里露馅 —— 但反过来，若实现只复用原版通道，
     * 出口在追踪视锥之外时同样是零发包，门内看到的是一片只有地形的空世界。
     * 前提自证（{@link #SAME_DIMENSION_FAR_DISTANCE} > 80、{@code needsRemoteStreaming} 为真）
     * 写在 {@link Rig#build()} 里，缺了它这条断言证明不了"补发"。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 400, batch = "remote2")
    public static void sameDimensionFarSpawnsRemotePlayer(GameTestHelper helper) {
        Rig rig = open(helper, false);
        eachTick(helper, rig, () -> {
            if (!rig.awaitSpawnable("同维度远距离")) {
                return;
            }
            RemoteEntitySpawnPayload spawn = rig.forceSpawn("同维度远距离");
            assertSpawn(spawn, rig, "同维度远距离");
            rig.close();
            helper.succeed();
        });
    }

    /**
     * 先发 spawn，再把被观察者挪到视区盒之外，下一次差分必须发 remove。
     *
     * <h2>为什么 remove 一定要断言"包里有这个 id"</h2>
     * <p>客户端的镜像表只在收到 {@link RemoteEntityRemovePayload} 时清理（另有 100 tick 过期兜底）。
     * 漏一条 remove 的可见后果是：门内站着一只永远不动的影子 —— 它不会被本地物理推动，
     * 也不会自愈（服务端认为"已经发过了"，不会补发 spawn）。
     *
     * <h2>为什么"离开视区"用同维度夹具而不是跨维度</h2>
     * <p>跨维度挪动玩家要走 {@code changeDimension}（旧实体移除 + 目标维度新建副本），
     * 那样测到的是"换维度"这条完全不同的分支，而且会顺带把被观察者的服务端 id 换掉，
     * remove 断言就无法与"id 变了"区分。同维度内水平挪走，走的是纯粹的
     * "差分发现它不在盒里 → sendRemoves"，正是要钉住的那条路。
     *
     * <p>落点选在入口门旁 {@link #LEAVE_VIEW_OFFSET_X} 格：那里仍在观察者视距请求（2 区块）
     * 覆盖的已加载区块带内，因此这条用例<b>不生成任何新区块</b>；同时它离出口门约 170 格，
     * 远在视区盒（出口区块 ±4 区块 = ±64 格，即 [136, 280]）之外。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 400, batch = "remote3")
    public static void removesWhenLeavingView(GameTestHelper helper) {
        Rig rig = open(helper, false);
        eachTick(helper, rig, () -> {
            if (rig.phase() == PHASE_SPAWN) {
                if (!rig.awaitSpawnable("离开视区")) {
                    return;
                }
                RemoteEntitySpawnPayload spawn = rig.forceSpawn("离开视区");
                assertSpawn(spawn, rig, "离开视区");
                rig.moveObservedOutOfView();
                rig.beginSecondPhase();
                return;
            }
            rig.pump();
            int entityId = rig.observed().player().getId();
            RemoteEntityRemovePayload remove = rig.removeFor(entityId);
            if (remove == null) {
                rig.requireWithinPhaseDeadline("离开视区", "RemoteEntityRemovePayload（id=" + entityId + "）");
                return;
            }
            check(remove.dimension().equals(rig.exitDimensionId()),
                    "remove 包的维度必须是出口维度（客户端按「维度 + id」两级键定位镜像，维度错了删不掉）："
                            + "期望 " + rig.exitDimensionId() + "，实际 " + remove.dimension());
            rig.close();
            helper.succeed();
        });
    }

    /**
     * 静止实体必须靠心跳维持：连跑 {@link #HEARTBEAT_WINDOW_TICKS} tick，至少收到 2 条 update。
     *
     * <h2>为什么这条不能省</h2>
     * <p>{@code RemoteEntityStreamer} 是差分推送：只有位置/角度超过阈值、离散状态变化、
     * 或超过 {@code HEARTBEAT_INTERVAL_TICKS=40} 才发包。若心跳那一条被删掉（或阈值算错），
     * 一个站着不动的玩家会在 100 tick 后从门里消失 —— 因为客户端 {@code RemoteEntityStore}
     * 有过期清理，而服务端认为"已经发过了"、不会重发 spawn。这类缺陷在实机上表现为
     * "门里的人过几秒就没了"，且只在静止实体上出现，跨维度/远距离用例都抓不到。
     *
     * <h2>为什么还要断言"没有移动"</h2>
     * <p>如果被观察者在窗口内漂移了，UpdatePayload 就可能是"位置变化"而不是心跳发出来的，
     * 那样这条用例即使全绿也证明不了心跳。所以窗口结束时先断言位移 <
     * {@link #STATIONARY_EPSILON}，再断言条数 —— 归因不清就直接红，不留假绿。
     *
     * <h2>为什么必须真的推进 tick</h2>
     * <p>{@code now = server.getTickCount()}：在同一个 tick 里连调 80 次 {@code tick()} 拿到的是
     * 同一个时钟，心跳永远不会触发。所以这里用 {@code onEachTick} 每 tick 各跑一次，
     * 让 {@code getTickCount()} 真的走 80 格。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 400, batch = "remote4")
    public static void heartbeatKeepsStationaryEntityAlive(GameTestHelper helper) {
        Rig rig = open(helper, true);
        eachTick(helper, rig, () -> {
            if (rig.phase() == PHASE_SPAWN) {
                if (!rig.awaitSpawnable("心跳")) {
                    return;
                }
                RemoteEntitySpawnPayload spawn = rig.forceSpawn("心跳");
                assertSpawn(spawn, rig, "心跳");
                rig.beginHeartbeatWindow();
                return;
            }
            rig.pump();
            if (!rig.heartbeatWindowElapsed()) {
                return;
            }
            ServerPlayer observed = rig.observed().player();
            double drift = observed.position().distanceTo(rig.windowAnchor());
            check(drift < STATIONARY_EPSILON,
                    "被观察者在心跳窗口内移动了 " + drift + " 格（> " + STATIONARY_EPSILON
                            + "），因此收到的 UpdatePayload 无法归因到心跳，这条用例证明不了心跳："
                            + "pos=" + describe(observed.position()) + " anchor=" + describe(rig.windowAnchor()));
            int updates = rig.updateCount(observed.getId());
            check(updates >= 2,
                    "静止实体在 " + HEARTBEAT_WINDOW_TICKS + " tick 内只收到 " + updates
                            + " 条 RemoteEntityUpdatePayload（期望 ≥ 2）。"
                            + "若为 0：说明只在变化时发包，客户端 RemoteEntityStore 会在 100 tick 后"
                            + "清掉这个镜像 —— 门里的人会凭空消失，且不会自愈（服务端不会补发 spawn）。"
                            + "诊断：" + rig.diagnose());
            int resyncSpawns = rig.spawnCount(observed.getId());
            check(resyncSpawns >= 1,
                    "静止实体在 " + HEARTBEAT_WINDOW_TICKS + " tick 自愈窗口内没有收到周期性完整 spawn（期望 ≥ 1），"
                            + "客户端若因暂停/切屏/丢包丢失镜像就无法恢复。诊断：" + rig.diagnose());
            rig.close();
            helper.succeed();
        });
    }

    // ------------------------------------------------------------------ 断言

    /**
     * spawn 包的字段一致性。
     *
     * <p>四个字段各有各的失效后果，缺一条断言就会漏掉一类缺陷：
     * {@code entityId} 错 ⇒ 后续 update/remove 永远打空（镜像定在出生点）；
     * {@code uuid} 错 ⇒ 客户端按 uuid 去重/取皮肤时对不上；
     * {@code name} 错或空 ⇒ 客户端构造 {@code GameProfile} 失败，玩家镜像根本建不出来；
     * 坐标错 ⇒ 镜像出现在门内的错误位置（典型表现是贴门框或飘在虚空里）。
     */
    private static void assertSpawn(RemoteEntitySpawnPayload spawn, Rig rig, String scenario) {
        ServerPlayer observed = rig.observed().player();
        check(spawn.entityId() == observed.getId(),
                scenario + "：spawn 包的 entityId 必须是被观察者的服务器 id（客户端镜像以它为唯一主键，"
                        + "id 不一致会让后续 update/remove 全部打空）：期望 " + observed.getId()
                        + "，实际 " + spawn.entityId() + "。诊断：" + rig.diagnose());
        check(spawn.uuid().equals(observed.getUUID()),
                scenario + "：spawn 包的 uuid 必须是被观察者的 uuid：期望 " + observed.getUUID()
                        + "，实际 " + spawn.uuid());
        check(spawn.name().equals(NAME_OBSERVED),
                scenario + "：spawn 包的 name 必须是被观察者的 GameProfile 名字（客户端要用它构造 "
                        + "GameProfile 才能建出玩家镜像）：期望 " + NAME_OBSERVED + "，实际 '" + spawn.name() + "'");
        check("minecraft:player".equals(spawn.typeId()),
                scenario + "：spawn 包的 typeId 必须走注册名（客户端按 ResourceLocation 查自己的注册表）："
                        + "期望 minecraft:player，实际 " + spawn.typeId());
        check(spawn.dimension().equals(rig.exitDimensionId()),
                scenario + "：spawn 包的维度必须是出口维度（客户端按维度把镜像放进对应的远端视图，"
                        + "写成本地维度会让镜像落进玩家自己的世界）：期望 " + rig.exitDimensionId()
                        + "，实际 " + spawn.dimension());
        check(Math.abs(spawn.yBodyRot() - observed.yBodyRot) < 0.001F,
                scenario + "：spawn 必须传递服务端 yBodyRot，不能用 yRot 伪代：期望 " + observed.yBodyRot
                        + "，实际 " + spawn.yBodyRot());
        check(Math.abs(spawn.x() - observed.getX()) < COORD_EPSILON
                        && Math.abs(spawn.y() - observed.getY()) < COORD_EPSILON
                        && Math.abs(spawn.z() - observed.getZ()) < COORD_EPSILON,
                scenario + "：spawn 包坐标必须是被观察者的当前坐标（容差 " + COORD_EPSILON + "）：包内 ("
                        + spawn.x() + ", " + spawn.y() + ", " + spawn.z() + ")，实体 "
                        + describe(observed.position()));
    }

    /**
     * 带消息的断言。
     *
     * <p>不用 {@code helper.assertTrue(boolean, int)} 那个重载：它的第二个参数在部分版本里是
     * "失败前等待的 tick 数"而不是消息。自己抛 {@link GameTestAssertException} 既能带消息，
     * 又不会像 {@code AssertionError} 那样逃出 {@code catch (Exception)} 打死服务端。
     */
    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new GameTestAssertException(message);
        }
    }

    // ------------------------------------------------------------------ 每 tick 调度

    /**
     * 注册"每 tick 跑一次"的调度器，并把失败路径上的清场钉在这里。
     *
     * <p>两个必须这么写的理由：
     * <ol>
     *   <li><b>必须在测试方法体内一次性注册完</b>：{@code GameTestInfo#tickInternal} 是边迭代
     *       {@code runAtTickTimeMap} 边执行、边删除。若在回调内部再注册（例如回调里调
     *       {@code onEachTick}/{@code runAfterDelay}），就会在迭代中修改这张表 ——
     *       {@code ConcurrentModificationException} 从 {@code hasNext()} 抛出，
     *       而那一行<b>不在</b> {@code catch (Exception)} 的范围内，服务端 tick 会直接崩。
     *       所以所有 tick 都在方法体里注册好，回调只推进内部状态机。</li>
     *   <li><b>清场必须早于抛异常</b>：延时序列某一步抛异常后不会再继续，挂在末尾的清场回调
     *       永远不执行；失败的用例就会把玩家、门对与静态表留给同服务器的后续用例。</li>
     * </ol>
     */
    private static void eachTick(GameTestHelper helper, Rig rig, Runnable body) {
        helper.onEachTick(() -> {
            if (rig.isClosed()) {
                return;
            }
            try {
                body.run();
            } catch (RuntimeException | Error failure) {
                rig.close();
                throw failure;
            }
        });
    }

    // ------------------------------------------------------------------ 夹具

    /**
     * 一套完整夹具：一对门 + 一个观察者 + 一个被观察者 + 出口区块票据 + 被改写的方块快照。
     *
     * <p>{@link #close()} 幂等：成功路径、失败路径与"构建到一半失败"都会调它。
     */
    private static final class Rig {

        private final GameTestHelper helper;
        private final boolean crossDimension;
        private final MinecraftServer server;
        private final ServerLevel entryLevel;
        private final ServerLevel exitLevel;
        private final PortalLinkManager links;
        private final Vector3d entryOrigin;
        private final Vector3d exitOrigin;
        private final ChunkPos exitChunk;

        /** 被改写过的方块 → 原始状态：清场时逐格还原，不在世界里留洞。 */
        private final Map<BlockPos, BlockState> touched = new LinkedHashMap<>();

        private PortalLinkManager.PortalPair pair;
        private PlayerFixture observer;
        private PlayerFixture observed;

        private long waitDeadline;
        private long phaseDeadline;
        private int phase = PHASE_SPAWN;
        private long windowStart;
        private Vec3 windowAnchor;
        private boolean closed;

        private Rig(GameTestHelper helper, boolean crossDimension) {
            this.helper = helper;
            this.crossDimension = crossDimension;
            this.entryLevel = helper.getLevel();
            this.server = entryLevel.getServer();
            this.links = AeroPortals.links();
            this.exitLevel = crossDimension ? server.getLevel(Level.NETHER) : entryLevel;
            BlockPos base = helper.absolutePos(ENTRY_RELATIVE);
            this.entryOrigin = new Vector3d(base.getX(), base.getY(), base.getZ());
            // 同维度：出口门沿 +X 推 200 格（远超原版 80 格追踪距离）；
            // 跨维度：出口门落在下界近原点（绝不能跟着结构跑到 ~-7.2M 去冷生成区块）。
            this.exitOrigin = crossDimension
                    ? new Vector3d(NETHER_X, NETHER_Y, NETHER_Z)
                    : new Vector3d(base.getX() + SAME_DIMENSION_FAR_DISTANCE, base.getY(), base.getZ());
            this.exitChunk = new ChunkPos(Mth.floor(exitOrigin.x) >> 4, Mth.floor(exitOrigin.z) >> 4);
        }

        private void build() {
            check(links != null, "portal link manager not initialised");
            check(exitLevel != null,
                    "下界 ServerLevel 不存在，跨维度用例的前提不成立（GameTestServer 的世界取自 "
                            + "WorldPresets.FLAT，该预设与普通世界一样声明了 overworld/nether/end 三个 LevelStem）");
            // 上一个用例若因超时没能清场，静态表会留脏数据；这里先归零，让每个用例从同一状态开始。
            RemoteEntityStreamer.reset();
            PortalViewStreamer.reset();

            // 1) 出口区块先显式生成，再挂 region ticket：33 - 2 = 31 = entity-ticking。
            //    没有这一步，被观察者的实体段会一直停在 HIDDEN，AABB 扫描根本看不见它。
            exitLevel.getChunk(exitChunk.x, exitChunk.z);
            exitLevel.getChunkSource().addRegionTicket(EXIT_CHUNK_TICKET, exitChunk, 2, exitChunk);

            // 2) 清出被观察者的站位：下界 (0,64,0) 一带是实心地狱岩，玩家卡在方块里会被
            //    isInWall 判定持续掉血（血量变化会被差分当成 critical 状态变化），
            //    那样心跳用例就分不清"心跳"与"掉血"。
            clearBox(exitOrigin.x + 0.5, exitOrigin.y + 1.0, exitOrigin.z + TARGET_STANDOFF);

            // 3) 门对：A 在结构内，B 在出口侧；两扇门基底相同（axisW=+X, axisH=+Y）。
            pair = links.createPair(
                    PortalEndpoint.world(entryOrigin, AXIS_W, AXIS_H, WIDTH, HEIGHT),
                    PortalEndpoint.world(exitOrigin, AXIS_W, AXIS_H, WIDTH, HEIGHT),
                    entryLevel.dimension(), exitLevel.dimension());

            // 4) 两个真实 ServerPlayer：观察者在入口门口，被观察者在出口门口。
            observer = openPlayer(entryLevel, NAME_OBSERVER,
                    entryOrigin.x + EYE_U, entryOrigin.y + EYE_V, entryOrigin.z + ENTRY_DISTANCE);
            observed = openPlayer(exitLevel, NAME_OBSERVED,
                    exitOrigin.x + 0.5, exitOrigin.y + 1.62, exitOrigin.z + TARGET_STANDOFF);

            // 5) 同维度用例的核心前提：出口确实在原版追踪距离之外、确实被判为"需要远端流式"。
            //    这两条不成立时，"收到 spawn" 证明不了本模组补发过任何东西。
            if (!crossDimension) {
                check(SAME_DIMENSION_FAR_DISTANCE > VANILLA_TRACKING_RANGE,
                        "常量前提不成立：出口距离 " + SAME_DIMENSION_FAR_DISTANCE + " 格必须大于原版追踪距离 "
                                + VANILLA_TRACKING_RANGE + " 格，否则原版自己就会发包，这条用例变成空断言");
                check(PortalViewStreamer.needsRemoteStreaming(
                                observer.player().getX(), observer.player().getZ(),
                                observer.player().requestedViewDistance(),
                                exitChunk.x, exitChunk.z, false),
                        "前提：出口必须落在客户端视距之外（观察者视距请求="
                                + observer.player().requestedViewDistance() + " 区块，出口区块="
                                + exitChunk.x + "," + exitChunk.z + "）。needsRemoteStreaming 为假说明"
                                + "出口在视距内，这条用例测不到「同维度远距离补发」");
            }
            waitDeadline = helper.getTick() + VISIBILITY_DEADLINE_TICKS;
        }

        private PlayerFixture observed() {
            return this.observed;
        }

        private int phase() {
            return this.phase;
        }

        private Vec3 windowAnchor() {
            return this.windowAnchor;
        }

        private boolean isClosed() {
            return this.closed;
        }

        private String exitDimensionId() {
            return exitLevel.dimension().location().toString();
        }

        // ---------------------------------------------------------- 观测

        /**
         * 等到"被观察者能被 AABB 扫描扫到"且"观察者的订阅已建立"。
         *
         * <p>两个条件缺一不可：前者决定 {@code RemoteEntityStreamer} 的视区扫描能不能扫到它，
         * 后者决定它会不会为这位玩家开一条追踪区。
         * 任一条件在 {@link #VISIBILITY_DEADLINE_TICKS} 内不成立就直接失败 ——
         * 那是环境前提失败（区块没跃迁 / 玩家没进 players()），不是产品判定。
         *
         * @return 两个条件都成立时返回 {@code true}（调用方可以立刻发包断言）
         */
        private boolean awaitSpawnable(String scenario) {
            if (!observedVisible()) {
                requireWithinWaitDeadline(scenario);
                return false;
            }
            // 只推订阅表：这一步不碰实体差分，重复调用幂等（SENT 按 (玩家, 门) 去重）。
            pumpView();
            if (observerSubscription() == null) {
                requireWithinWaitDeadline(scenario);
                return false;
            }
            return true;
        }

        /**
         * 被观察者是否真的能被"视区盒子扫描"扫到 —— 必须用 AABB 扫描，不能用 {@code getEntities().get(uuid)}。
         *
         * <p>这两条路径的可见性判据不同，而且对玩家恰好会分叉：
         * {@code Player#isAlwaysTicking()} 为真，所以玩家一 {@code addNewPlayer} 就进
         * {@code visibleEntityStorage}（byId/byKey 查得到），<b>与区块状态无关</b>；
         * 而 AABB 扫描（{@code forEachAccessibleNonEmptySection}）还会额外要求
         * {@code EntitySection#getStatus().isAccessible()}，也就是该区块的 {@code FullChunkStatus}
         * 必须已经跃迁到 FULL（TRACKED）以上。
         * 用 byId 当门槛就会在"区块还没跃迁"的那几 tick 提前放行，然后
         * {@link RemoteEntityStreamer} 扫不到实体、一条 spawn 都不发 —— 失败信息会指向产品，
         * 而真正的原因是夹具的等待条件写错了。
         *
         * <p>所以这里用与 {@code RemoteEntityStreamer#box} 同一条查询路径
         * （{@code EntityGetter#getEntitiesOfClass} 就是 {@code getEntities(EntityTypeTest, AABB, Predicate)}），
         * 并核对是同一个实例。
         */
        private boolean observedVisible() {
            Vec3 position = observed.player().position();
            AABB box = new AABB(position.x - 1.0, position.y - 1.0, position.z - 1.0,
                    position.x + 1.0, position.y + 2.0, position.z + 1.0);
            for (ServerPlayer candidate : exitLevel.getEntitiesOfClass(ServerPlayer.class, box)) {
                if (candidate == observed.player()) {
                    return true;
                }
            }
            return false;
        }

        private PortalViewStreamer.Subscription observerSubscription() {
            UUID playerId = observer.player().getUUID();
            for (PortalViewStreamer.Subscription subscription : PortalViewStreamer.subscriptions()) {
                if (subscription.playerId().equals(playerId)
                        && subscription.dimension().equals(exitLevel.dimension())) {
                    return subscription;
                }
            }
            return null;
        }

        /**
         * 强制重发一次 spawn 并返回它。
         *
         * <p>为什么先 {@code RemoteEntityStreamer.reset()}：生产链路每 tick 也在跑，
         * 它很可能在本 tick 更早的时候就把 spawn 发掉了（差分记着"已发送"，不会重发）。
         * 若只清包不清表，断言就会看到"没有 spawn" —— 那不是缺陷，而是观测时机问题。
         * 清表后的一次 tick 会把视区里所有实体当作"新出现"，于是本条用例的 spawn 是确定性的。
         *
         * <p>先清表再清包：反过来的话，清表那一刻生产链路若正好补发，包会落在清空之后。
         */
        private RemoteEntitySpawnPayload forceSpawn(String scenario) {
            RemoteEntityStreamer.reset();
            observer.connection().packets().clear();
            pump();
            int entityId = observed.player().getId();
            RemoteEntitySpawnPayload spawn = spawnFor(entityId);
            check(spawn != null,
                    scenario + "：tick 之后观察者的连接上没有 " + entityId
                            + " 的 RemoteEntitySpawnPayload —— 服务端没有把出口侧的实体同步给这位订阅者。"
                            + "诊断：" + diagnose());
            return spawn;
        }

        /** 一次完整的推送：先重算订阅表（生产链路同款），再跑实体差分。 */
        private void pump() {
            pumpView();
            RemoteEntityStreamer.tick(server);
        }

        private void pumpView() {
            PortalViewStreamer.tick(server, links.all(), links.frameProvider());
        }

        private RemoteEntitySpawnPayload spawnFor(int entityId) {
            for (Packet<?> packet : observer.connection().packets()) {
                if (packet instanceof ClientboundCustomPayloadPacket custom
                        && custom.payload() instanceof RemoteEntitySpawnPayload spawn
                        && spawn.entityId() == entityId) {
                    return spawn;
                }
            }
            return null;
        }

        private RemoteEntityRemovePayload removeFor(int entityId) {
            for (Packet<?> packet : observer.connection().packets()) {
                if (packet instanceof ClientboundCustomPayloadPacket custom
                        && custom.payload() instanceof RemoteEntityRemovePayload remove
                        && contains(remove.entityIds(), entityId)) {
                    return remove;
                }
            }
            return null;
        }

        private int spawnCount(int entityId) {
            int count = 0;
            for (Packet<?> packet : observer.connection().packets()) {
                if (packet instanceof ClientboundCustomPayloadPacket custom
                        && custom.payload() instanceof RemoteEntitySpawnPayload spawn
                        && spawn.entityId() == entityId) {
                    count++;
                }
            }
            return count;
        }

        private int updateCount(int entityId) {
            int count = 0;
            for (Packet<?> packet : observer.connection().packets()) {
                if (packet instanceof ClientboundCustomPayloadPacket custom
                        && custom.payload() instanceof RemoteEntityUpdatePayload update
                        && update.entityId() == entityId) {
                    count++;
                }
            }
            return count;
        }

        // ---------------------------------------------------------- 阶段推进

        /**
         * 把被观察者挪出视区盒。
         *
         * <p>落点仍在<b>同一维度</b>（不走 changeDimension，理由见用例注释），且落在入口区块周围
         * 已加载的区块带内（观察者视距请求 2 区块 → 5×5），因此这条用例不生成任何新区块。
         * 先清空落点周围的空气再挪：避免玩家卡进实心方块持续掉血，把"离开视区"这条断言
         * 与"被方块挤伤"混在一起。
         */
        private void moveObservedOutOfView() {
            double x = Math.floor(entryOrigin.x) + LEAVE_VIEW_OFFSET_X + 0.5;
            double y = Math.floor(entryOrigin.y);
            double z = Math.floor(entryOrigin.z) + 0.5;
            clearBox(x, y + 1.0, z);
            observed.player().setPos(x, y, z);
            observed.player().setDeltaMovement(Vec3.ZERO);
            observed.player().setNoGravity(true);
        }

        private void beginSecondPhase() {
            this.phase = PHASE_SECOND;
            this.phaseDeadline = helper.getTick() + REMOVE_DEADLINE_TICKS;
        }

        private void beginHeartbeatWindow() {
            // forceSpawn 前置的那条 spawn 已经断言过；清空后窗口计数只认可 80 tick 周期自愈包。
            observer.connection().packets().clear();
            this.windowStart = helper.getTick();
            this.windowAnchor = observed.player().position();
            this.phase = PHASE_SECOND;
        }

        private boolean heartbeatWindowElapsed() {
            return helper.getTick() - this.windowStart >= HEARTBEAT_WINDOW_TICKS;
        }

        private void requireWithinWaitDeadline(String scenario) {
            if (helper.getTick() > this.waitDeadline) {
                throw new GameTestAssertException(
                        "前提未成立（" + scenario + "）：被观察者在 " + VISIBILITY_DEADLINE_TICKS
                                + " tick 内既没有进入出口维度的 AABB 扫描、也没有建立订阅。"
                                + "这是环境前提失败（区块没有跃迁到 TRACKED/TICKING），不是产品判定。"
                                + "诊断：" + diagnose());
            }
        }

        private void requireWithinPhaseDeadline(String scenario, String expected) {
            if (helper.getTick() > this.phaseDeadline) {
                throw new GameTestAssertException(
                        scenario + "：在 " + REMOVE_DEADLINE_TICKS + " tick 内没有收到 " + expected
                                + " —— 差分没有发现实体已离开视区，客户端会留下一个永远不动的幽灵镜像。"
                                + "诊断：" + diagnose());
            }
        }

        // ---------------------------------------------------------- 诊断

        /**
         * 失败诊断串。
         *
         * <p>没有它时"没发包"与"订阅压根没建立"在日志里长得一样。这里把判定链的每一环都打出来：
         * 两侧维度、出口区块是否已加载/是否 entity-ticking、被观察者在两条查询路径下是否可见、
         * 当前订阅（谁、看哪个维度、中心区块、半径）、服务端追踪条目数、以及连接上实际收到的包类型。
         */
        private String diagnose() {
            StringBuilder message = new StringBuilder();
            message.append("入口维度=").append(entryLevel.dimension().location())
                    .append("；出口维度=").append(exitLevel.dimension().location())
                    .append("；出口区块=").append(exitChunk.x).append(',').append(exitChunk.z)
                    .append("（loaded=").append(exitLevel.isLoaded(exitChunk.getWorldPosition()))
                    .append(", entityTicking=")
                    .append(exitLevel.isPositionEntityTicking(exitChunk.getWorldPosition())).append('）');
            if (observed != null) {
                ServerPlayer player = observed.player();
                message.append("；被观察者 id=").append(player.getId())
                        .append(" pos=").append(describe(player.position()))
                        // 两条查询路径分开报：玩家是 always-ticking，byId 恒为 true，
                        // 真正决定 AABB 扫描能否命中它的是区块的 Visibility。
                        .append(" byId可见=").append(exitLevel.getEntities().get(player.getUUID()) != null)
                        .append(" AABB可扫到=").append(observedVisible());
            }
            message.append("；订阅=").append(describeSubscriptions());
            message.append("；tracked=").append(RemoteEntityStreamer.tracked());
            if (observer != null) {
                message.append("；观察者收到的包=").append(describePackets());
            }
            return message.toString();
        }

        private String describeSubscriptions() {
            List<String> found = new ArrayList<>();
            for (PortalViewStreamer.Subscription subscription : PortalViewStreamer.subscriptions()) {
                found.add(subscription.dimension().location()
                        + "@chunk(" + subscription.centerChunkX() + ',' + subscription.centerChunkZ() + ")"
                        + "r" + subscription.radiusChunks()
                        + "/player=" + subscription.player().getName().getString());
            }
            if (found.isEmpty()) {
                return "[]（订阅表为空：玩家不在门口 24 格内，或出口被判为「视距内无需流式」）";
            }
            return found.toString();
        }

        private String describePackets() {
            List<String> names = new ArrayList<>();
            for (Packet<?> packet : observer.connection().packets()) {
                if (packet instanceof ClientboundCustomPayloadPacket custom) {
                    names.add("custom:" + custom.payload().type().id());
                } else {
                    names.add(packet.getClass().getSimpleName());
                }
            }
            return names.toString();
        }

        // ---------------------------------------------------------- 方块与清场

        /** 清出一块 3×3×3 的空气，并记下每格原始状态以便还原。 */
        private void clearBox(double centerX, double centerY, double centerZ) {
            BlockPos center = BlockPos.containing(centerX, centerY, centerZ);
            for (int dx = -1; dx <= 1; dx++) {
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        BlockPos pos = center.offset(dx, dy, dz);
                        if (!touched.containsKey(pos)) {
                            touched.put(pos, exitLevel.getBlockState(pos));
                        }
                        exitLevel.setBlockAndUpdate(pos, Blocks.AIR.defaultBlockState());
                    }
                }
            }
        }

        private void restoreBlocks() {
            for (Map.Entry<BlockPos, BlockState> entry : touched.entrySet()) {
                exitLevel.setBlockAndUpdate(entry.getKey(), entry.getValue());
            }
            touched.clear();
        }

        /** 清场：先停静态表（此时玩家还活着，remove 包能正常发出去），再关玩家、解链、还原方块、撤票。 */
        private void close() {
            if (this.closed) {
                return;
            }
            this.closed = true;
            try {
                RemoteEntityStreamer.reset();
                PortalViewStreamer.reset();
            } finally {
                try {
                    if (observer != null) {
                        observer.close();
                    }
                } finally {
                    try {
                        if (observed != null) {
                            observed.close();
                        }
                    } finally {
                        try {
                            if (pair != null && links != null) {
                                links.removePair(pair.pairId());
                            }
                        } finally {
                            try {
                                restoreBlocks();
                            } finally {
                                if (exitLevel != null) {
                                    exitLevel.getChunkSource()
                                            .removeRegionTicket(EXIT_CHUNK_TICKET, exitChunk, 2, exitChunk);
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * 打开夹具：构建失败时自己收干净再抛（这个工厂在用例的 tick 回调之外被调用，
     * 调用方拿不到半成品夹具，否则失败的用例会把门对与玩家留在世界里）。
     */
    private static Rig open(GameTestHelper helper, boolean crossDimension) {
        Rig rig = new Rig(helper, crossDimension);
        try {
            rig.build();
            return rig;
        } catch (RuntimeException | Error failure) {
            rig.close();
            throw failure;
        }
    }

    /**
     * 一个"够用"的真实 {@link ServerPlayer}：GameTest 里拿不到客户端连接，只能自建。
     *
     * <p>逐行照抄 {@code CrossPortalCrossDimensionGameTest#openPlayer}：
     * {@code ServerPlayer} + {@code EmbeddedChannel} + {@code NetworkRegistry.configureMockConnection}
     * （模拟完成协商的 modded 客户端，否则真实追踪包会在 {@code checkPacket} 处失败）
     * + {@code ServerGamePacketListenerImpl} + {@code addNewPlayer}，然后 {@code listener.tick()}
     * 并清包（丢掉原版那一次隐式位置重置）。
     *
     * <p>站位在<b>建好玩家之后</b>才设：先定眼位、再用 {@code getEyeHeight()} 反推脚位，
     * 这样 {@code getEyePosition()} 逐位等于期望值，而不是依赖"1.62 恰好没变"。
     */
    private static PlayerFixture openPlayer(ServerLevel level, String name, double x, double eyeY, double z) {
        MinecraftServer server = level.getServer();
        GameProfile profile = new GameProfile(UUID.randomUUID(), name);
        ServerPlayer player = null;
        EmbeddedChannel channel = null;
        try {
            player = new ServerPlayer(server, level, profile, ClientInformation.createDefault());
            RecordingConnection connection = new RecordingConnection();
            channel = new EmbeddedChannel(connection);
            NetworkRegistry.configureMockConnection(connection);
            ServerGamePacketListenerImpl listener = new ServerGamePacketListenerImpl(server, connection, player,
                    CommonListenerCookie.createInitial(profile, false));
            level.addNewPlayer(player);
            listener.tick();
            connection.packets.clear();

            player.setPos(x, eyeY - player.getEyeHeight(), z);
            player.setYRot(180.0F);   // yaw 180 = 朝 -Z，正对法向 +Z 的门面（进入侧）
            player.setXRot(0.0F);     // 水平视线
            player.setNoGravity(true);
            player.setDeltaMovement(0.0, 0.0, 0.0);
            check(!player.gameMode.isCreative() && !player.isSpectator(),
                    "夹具前提：这条链路必须在原版生存语义下成立，实际 gameMode="
                            + player.gameMode.getGameModeForPlayer());
            return new PlayerFixture(player, connection, listener, channel);
        } catch (RuntimeException | Error failure) {
            try {
                if (player != null) {
                    player.discard();
                    player.getTextFilter().leave();
                }
            } finally {
                if (channel != null) {
                    channel.finishAndReleaseAll();
                }
            }
            throw failure;
        }
    }

    private record PlayerFixture(ServerPlayer player, RecordingConnection connection,
                                 ServerGamePacketListenerImpl listener, EmbeddedChannel channel) {

        private void close() {
            try {
                player.discard();
                player.getTextFilter().leave();
            } finally {
                channel.finishAndReleaseAll();
            }
        }
    }

    /**
     * 只记录出站包的连接：真实 {@code Connection} 子类，因此监听器、{@code gameMode} 与
     * {@code PacketDistributor} 的发送路径都照常工作。
     *
     * <p>覆盖的是三参 {@code send}：{@code send(Packet)} 与 {@code send(Packet, listener)}
     * 最终都汇到它，所以 {@code PacketDistributor.sendToPlayer} 那条
     * {@code ClientboundCustomPayloadPacket} 一定会落进 {@code packets}。
     */
    private static final class RecordingConnection extends Connection {

        private final List<Packet<?>> packets = new ArrayList<>();

        private RecordingConnection() {
            super(PacketFlow.SERVERBOUND);
        }

        private List<Packet<?>> packets() {
            return this.packets;
        }

        @Override
        public void send(Packet<?> packet, PacketSendListener listener, boolean flush) {
            this.packets.add(packet);
        }
    }

    // ------------------------------------------------------------------ 小工具

    private static boolean contains(int[] values, int expected) {
        for (int value : values) {
            if (value == expected) {
                return true;
            }
        }
        return false;
    }

    private static String describe(Vec3 position) {
        return String.format("(%.3f,%.3f,%.3f)", position.x, position.y, position.z);
    }
}
