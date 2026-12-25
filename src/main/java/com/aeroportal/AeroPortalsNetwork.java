package com.aeroportal;

import com.aeroportal.client.ClientPortalCache;
import com.aeroportal.manager.ManagerProtocol;
import com.aeroportal.manager.ManagerServer;
import com.aeroportal.client.ClientPortalSubscription;
import com.aeroportal.client.LoadingScreenSuppression;
import com.aeroportal.client.RemoteDimensionState;
import com.aeroportal.client.RemoteDimensionStateCache;
import com.aeroportal.anchor.AnchorServer;
import com.aeroportal.net.AnchorRequest;
import com.aeroportal.net.AnchorPulsePayload;
import com.aeroportal.net.CrossPortalDigPayload;
import com.aeroportal.net.CrossPortalInteractPayload;
import com.aeroportal.net.CrossPortalSoundPayload;
import com.aeroportal.net.RemoteBlockUpdatePayload;
import com.aeroportal.net.RemoteEntityRemovePayload;
import com.aeroportal.net.RemoteEntitySpawnPayload;
import com.aeroportal.net.RemoteEntityUpdatePayload;
import com.aeroportal.client.RemoteEntityStore;
import com.aeroportal.net.PortalChunkPayload;
import com.aeroportal.net.PortalChunkUnloadPayload;
import com.aeroportal.net.PortalSuppressLoadingPayload;
import com.aeroportal.net.PortalDimensionStatePayload;
import com.aeroportal.net.PortalTerrainPayload;
import com.aeroportal.client.RemoteTerrainCache;
import com.aeroportal.net.PortalLinkSyncPayload;
import com.aeroportal.net.PortalPosePayload;
import com.aeroportal.net.PortalRemovalPayload;
import com.aeroportal.client.PortalRemovalCleanup;
import com.aeroportal.net.PortalPredictTeleportPayload;
import com.aeroportal.net.PortalPredictSweepPayload;
import com.aeroportal.net.PortalPredictPreflightAbortPayload;
import com.aeroportal.net.PortalPredictionResultPayload;
import com.aeroportal.teleport.PortalTeleportService;
import com.aeroportal.teleport.PortalViewStreamer;
import com.aeroportal.portal.CrossPortalRay;
import com.aeroportal.portal.CrossPortalReach;
import com.aeroportal.portal.PortalFrameProvider;
import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.portal.PortalEndpoint;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import com.aeroportal.net.PortalViewSubscribePayload;
import com.aeroportal.client.RemoteChunkStorage;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import net.minecraft.server.level.ServerLevel;
import org.joml.Vector3d;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.storage.ChunkSerializer;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import net.neoforged.neoforge.network.registration.PayloadRegistrar;

/** 网络注册与服务端广播。 */
@EventBusSubscriber(modid = AeroPortals.MODID, bus = EventBusSubscriber.Bus.MOD)
public final class AeroPortalsNetwork {

    private AeroPortalsNetwork() {
    }

    private static ResourceKey<Level> dimensionKey(String dimension) {
        return ResourceKey.create(Registries.DIMENSION, ResourceLocation.parse(dimension));
    }

    /**
     * 网络来的维度串是不可信输入：{@code null} 哨兵会被编码成空串。
     *
     * <p>远端实体表直接以字符串为键（服务端发的就是 {@code dim.location().toString()}），
     * 所以这里不做解析，只挡住空串/null——它们只可能来自旧版本或手改包，
     * 收下会变成一份永远没人读、也不会被任何清理链路命中的表。
     */
    private static boolean validDimension(String dimension) {
        return dimension != null && !dimension.isEmpty();
    }

    /**
     * 区块区域卸载之后，同步收掉那片区域对应的远端实体。
     *
     * <h2>为什么必须按 {@code radiusChunks} 分两种情形</h2>
     * <p>服务端 {@code PortalViewStreamer#unloadUnused} 有两条出口，半径就是它们的区分信号：
     * <ul>
     *   <li>{@code radius = STREAM_RADIUS_CHUNKS}：<b>整片退休</b>——这名玩家在这个方向上已经
     *       没有任何仍在用的目标，客户端整片区域都不要了；</li>
     *   <li>{@code radius = 0}：<b>逐块差集</b>——同一片区域里还有别的门（或新目标）要保留一部分，
     *       于是只把差集里的单个区块逐个释放。{@link RemoteChunkStorage#clearRegion} 对 0
     *       的处理就是"只删中心那一块"。</li>
     * </ul>
     *
     * <p>实体是按"维度 + 坐标"记账的，不按区块记账，所以只有整片退休才谈得上"这片区域不要了"。
     * 跟着逐块差集去清维度会把另一扇门里还在动的生物一起抹掉，而服务端的追踪表并不知道客户端
     * 清过，要等实体离开再回来才会重发 spawn——实机表现就是"旁边的门里生物集体消失一段时间"。
     *
     * <h2>为什么还要再判一次"这个维度还有没有远端区块"</h2>
     * <p>实体表按维度存，粒度比区块粗一层：整片退休时，同维度完全可能还有另一扇门的区块活着
     * （玩家的两个目标分处不同区域）。此时清维度同样是过度清理。远端区块全部清空是
     * "这个维度对客户端已经没有意义"的充分条件，拿它当闸门比按门 id 记账便宜，
     * 也不需要客户端知道服务端的订阅表。
     */
    private static void clearEntitiesForUnload(PortalChunkUnloadPayload payload, ResourceKey<Level> dimension) {
        if (payload.radiusChunks() <= 0) {
            return;
        }
        if (RemoteChunkStorage.size(dimension) != 0) {
            return;
        }
        if (!validDimension(payload.dimension())) {
            return;
        }
        RemoteEntityStore.clearDimension(payload.dimension());
    }

    @SubscribeEvent
    public static void register(RegisterPayloadHandlersEvent event) {
        PayloadRegistrar registrar = event.registrar("1").optional();
        registrar.playToServer(ManagerProtocol.Request.TYPE, ManagerProtocol.Request.CODEC, (payload, context) -> {
            if (context.player() instanceof ServerPlayer player) ManagerServer.handle(player, payload);
        });
        registrar.playToClient(ManagerProtocol.Reply.TYPE, ManagerProtocol.Reply.CODEC,
                (payload, context) -> com.aeroportal.client.manager.ManagerClient.accept(payload));
        com.aeroportal.compat.create.CreateCompat.registerTrainPackets(registrar);
        registrar.playToClient(com.aeroportal.net.FrameGlow.TYPE, com.aeroportal.net.FrameGlow.CODEC,
                (payload, context) -> com.aeroportal.client.FrameLight.glow(payload));
        registrar.playToClient(com.aeroportal.net.FramePulse.TYPE, com.aeroportal.net.FramePulse.CODEC,
                (payload, context) -> com.aeroportal.client.FrameLight.flash(payload.pair()));
        registrar.playToClient(AnchorPulsePayload.TYPE, AnchorPulsePayload.STREAM_CODEC,
                (payload, context) -> com.aeroportal.client.anchor.AnchorAnimations.accept(payload));
        registrar.playToClient(com.aeroportal.net.PlotDrive.TYPE, com.aeroportal.net.PlotDrive.CODEC,
                (payload, context) -> com.aeroportal.client.PlotRenderer.drive(payload));
        registrar.playToClient(com.aeroportal.net.PlotPayload.TYPE, com.aeroportal.net.PlotPayload.CODEC,
                (payload, context) -> com.aeroportal.client.PlotRenderer.accept(payload));
        registrar.playToClient(PortalPosePayload.TYPE, PortalPosePayload.STREAM_CODEC,
                (payload, context) -> com.aeroportal.client.ClientPortalTeleportPrediction.onPortalPoses(payload));
        registrar.playToClient(PortalLinkSyncPayload.TYPE, PortalLinkSyncPayload.STREAM_CODEC,
                (payload, context) -> ClientPortalCache.setSynced(payload.links()));

        // 门被移除：客户端摘列表 + 按引用计数释放远端区块/网格/维度状态 + 作废渲染宽限期。
        // 与全量列表同步包并存，理由见 PortalRemovalPayload 的类注释。
        registrar.playToClient(PortalRemovalPayload.TYPE, PortalRemovalPayload.STREAM_CODEC,
                (payload, context) -> {
                    // 顺序不能反：RemoteEntityStore 的清理要读"被删的那扇门的 dimB"，
                    // 而 PortalRemovalCleanup.apply 一执行，客户端缓存里就再没有这些门了。
                    // 口径与 PortalRemovalCleanup 完全一致（只按 dimB 收集维度 + 剩余门仍引用就不清），
                    // 理由见 ClientPortalSubscription#onPortalsRemoved 的注释。
                    ClientPortalSubscription.onPortalsRemoved(payload.linkIds());
                    PortalRemovalCleanup.apply(payload.linkIds());
                });

        registrar.playToClient(PortalSuppressLoadingPayload.TYPE, PortalSuppressLoadingPayload.STREAM_CODEC,
                (payload, context) -> LoadingScreenSuppression.GLOBAL.activate(payload.durationTicks()));

        registrar.playToClient(PortalChunkPayload.TYPE, PortalChunkPayload.STREAM_CODEC,
                (payload, context) -> {
                    ResourceKey<Level> dimension = dimensionKey(payload.dimension());
                    RemoteChunkStorage.put(dimension, payload.chunkX(), payload.chunkZ(), payload.data());
                    // 区块一落缓存就把"比区块先到"的方块更新补上。两条包走同一条连接，
                    // 但方块更新是一个 5 字段的小包、区块是几十 KB 的 NBT，后者要过压缩与分片，
                    // 客户端完全可能先拿到更新。旧实现遇到"区块不在缓存里"直接丢弃，那块方块
                    // 就会一直停在改动前，直到整区块重发（可能几分钟）。理由见 RemoteBlockUpdates 的类注释。
                    com.aeroportal.client.RemoteBlockUpdates.onChunkArrived(
                            dimension, payload.chunkX(), payload.chunkZ());
                });

        registrar.playToClient(PortalChunkUnloadPayload.TYPE, PortalChunkUnloadPayload.STREAM_CODEC,
                (payload, context) -> {
                    ResourceKey<Level> dimension = dimensionKey(payload.dimension());
                    RemoteChunkStorage.clearRegion(dimension, payload.centerChunkX(),
                            payload.centerChunkZ(), payload.radiusChunks());
                    clearEntitiesForUnload(payload, dimension);
                });
        registrar.playToClient(PortalTerrainPayload.TYPE, PortalTerrainPayload.STREAM_CODEC,
                (payload, context) -> RemoteTerrainCache.put(payload));
        registrar.playToClient(PortalDimensionStatePayload.TYPE, PortalDimensionStatePayload.STREAM_CODEC,
                (payload, context) ->
                        RemoteDimensionStateCache.put(RemoteDimensionState.fromPayload(payload)));

        // 跨门音效：服务端在**目标维度**播的声音（挖掘敲击、放置、拉杆/按钮/箱子/门）由
        // PlayerList#broadcast 按维度过滤且排除施放者本人，源维度玩家永远收不到；
        // 原版靠客户端预测自己播一遍，而我们把预测取消了。这里由服务端把"该在源侧听到什么"
        // 显式下发，播放逻辑全在客户端（见 CrossPortalSoundClient）。
        //
        // 这个包是本仓第一个用 RegistryFriendlyByteBuf 编解码的包，与同组其它裸 ByteBuf 包混用是合法的：
        // PayloadRegistrar 收的是 StreamCodec<? super RegistryFriendlyByteBuf, T>，
        // 而 StreamCodec<ByteBuf, T> 里的 ByteBuf 正是 RegistryFriendlyByteBuf 的父类型，
        // 因此两种编解码器都能填进同一个类型参数。
        registrar.playToClient(CrossPortalSoundPayload.TYPE, CrossPortalSoundPayload.STREAM_CODEC,
                (payload, context) -> com.aeroportal.client.CrossPortalSoundClient.play(payload));

        // 远端实体：门内可见的对侧生物。三条包与远端区块/方块同一条口径——服务端权威，
        // 客户端只把它们放进 RemoteEntityStore，绝不写回原版实体表（那是玩家真正所在维度的）。
        //
        // 三条 handler 都先判 context.player()：连接建立前与断开后仍可能收到排队中的包，
        // 此时 ClientPacketListener 还没有玩家，写进去的东西会在下一次 clearAll 里被抹掉，
        // 而 spawn 包的解码要过实体类型查表 + 装备物品栈反序列化，白做一次不便宜。
        // 丢掉是安全的：服务端按 tick 差分重发，下一 tick 就会补上。
        registrar.playToClient(RemoteEntitySpawnPayload.TYPE, RemoteEntitySpawnPayload.STREAM_CODEC,
                (payload, context) -> {
                    if (context.player() == null || !validDimension(payload.dimension())) {
                        return;
                    }
                    RemoteEntityStore.onSpawn(payload);
                });

        registrar.playToClient(RemoteEntityUpdatePayload.TYPE, RemoteEntityUpdatePayload.STREAM_CODEC,
                (payload, context) -> {
                    if (context.player() == null || !validDimension(payload.dimension())) {
                        return;
                    }
                    RemoteEntityStore.onUpdate(payload);
                });

        registrar.playToClient(RemoteEntityRemovePayload.TYPE, RemoteEntityRemovePayload.STREAM_CODEC,
                (payload, context) -> {
                    if (context.player() == null || !validDimension(payload.dimension())) {
                        return;
                    }
                    RemoteEntityStore.onRemove(payload);
                });

        // 跨门交互：客户端把"透过门看到的对侧方块 + 命中点"报给服务端，由服务端用自己的
        // 门几何再校验一次（不信任客户端坐标）。place 区分"使用方块"与"贴面放置"。
        registrar.playToServer(CrossPortalInteractPayload.TYPE, CrossPortalInteractPayload.STREAM_CODEC,
                (payload, context) -> {
                    if (context.player() instanceof ServerPlayer sp) {
                        com.aeroportal.server.CrossPortalInteractionService.handle(sp, payload);
                    }
                });

        // 跨门挖掘：START/PROGRESS/ABORT/FINISH 四阶段，sequence 用于丢弃乱序的旧进度包。
        registrar.playToServer(CrossPortalDigPayload.TYPE, CrossPortalDigPayload.STREAM_CODEC,
                (payload, context) -> {
                    if (context.player() instanceof ServerPlayer sp) {
                        com.aeroportal.server.CrossPortalDiggingService.handle(sp, payload);
                    }
                });

        // 远端方块更新：只改客户端缓存里"另一个维度"的状态，不碰当前 ClientLevel。
        registrar.playToClient(RemoteBlockUpdatePayload.TYPE, RemoteBlockUpdatePayload.STREAM_CODEC,
                (payload, context) -> {
                    // 维度串来自网络，必须当作不可信输入：null 哨兵会编码成空串，
                    // 而 ResourceLocation.parse(空串) 抛的是 RuntimeException。
                    // 让它在 enqueueWork 的任务里冒出去，轻则这一包丢失，重则打断客户端 tick。
                    // 增量方块更新本来就是「可丢」的（下一包或整区块重发会补上），直接丢弃最安全。
                    if (payload.dimension() == null || payload.dimension().isEmpty()) {
                        return;
                    }
                    try {
                        com.aeroportal.client.RemoteBlockUpdates.apply(
                                dimensionKey(payload.dimension()), payload.x(), payload.y(), payload.z(),
                                payload.blockStateId());
                    } catch (RuntimeException malformed) {
                        AeroPortals.LOGGER.debug("dropping remote block update with bad dimension '{}': {}",
                                payload.dimension(), malformed.toString());
                    }
                });

        registrar.playToServer(PortalViewSubscribePayload.TYPE, PortalViewSubscribePayload.STREAM_CODEC,
                (payload, context) -> {
                    if (context.player() instanceof net.minecraft.server.level.ServerPlayer serverPlayer) {
                        handleSubscribe(payload, serverPlayer);
                    }
                });

        // Slot + revision checked by the server. Do not also accept legacy coordinate-only writes.
        registrar.playToServer(AnchorRequest.TYPE, AnchorRequest.CODEC, (request, context) -> {
            if (context.player() instanceof ServerPlayer player) AnchorServer.handle(player, request);
        });
        registrar.playToClient(AnchorRequest.Reply.TYPE, AnchorRequest.Reply.CODEC, (reply, context) ->
                com.aeroportal.client.anchor.AnchorInput.reply(reply));

        // Version 2 is isolated to prediction: older peers do not negotiate this codec and retain
        // the server-authoritative crossing path. PayloadRegistrar defaults handlers to MAIN;
        // its MainThreadPayloadHandler runs enqueueWork inline when already on the server thread.
        PayloadRegistrar sweepRegistrar = event.registrar("3").optional();
        sweepRegistrar.playToServer(PortalPredictSweepPayload.TYPE, PortalPredictSweepPayload.STREAM_CODEC,
                (payload, context) -> {
                    if (context.player() instanceof ServerPlayer player) {
                        PortalTeleportService service = PortalTeleportService.instance();
                        if (service != null && player.connection.hasChannel(PortalPredictionResultPayload.TYPE)) {
                            PortalPredictionResultPayload result = service.handleClientSweep(player,payload);
                            PacketDistributor.sendToPlayer(player,result);
                        }
                    }
                });
        sweepRegistrar.playToClient(PortalPredictionResultPayload.TYPE, PortalPredictionResultPayload.STREAM_CODEC,
                (payload, context) ->
                        com.aeroportal.client.ClientPortalTeleportPrediction.acceptPredictionResult(payload));
        sweepRegistrar.playToServer(PortalPredictPreflightAbortPayload.TYPE,
                PortalPredictPreflightAbortPayload.STREAM_CODEC,
                (payload, context) -> {
                    if (context.player() instanceof ServerPlayer player) {
                        PortalTeleportService service = PortalTeleportService.instance();
                        if (service != null) service.handleClientPreflightAbort(player, payload);
                    }
                });

        PayloadRegistrar predictionRegistrar = event.registrar("2").optional();
        predictionRegistrar.playToServer(PortalPredictTeleportPayload.TYPE, PortalPredictTeleportPayload.STREAM_CODEC,
                (payload, context) -> {
                    if (context.player() instanceof ServerPlayer serverPlayer) {
                        PortalTeleportService service = PortalTeleportService.instance();
                        if (service != null) {
                            service.handleClientPrediction(serverPlayer, payload.sequence(), payload.linkId(),
                                    payload.sideA(), new Vector3d(payload.x(), payload.y(), payload.z()),
                                    new Vector3d(payload.exitX(), payload.exitY(), payload.exitZ()));
                        }
                    }
                });
    }

    /**
     * 把一次本地预测穿门上报给服务端（仅客户端调用）。
     *
     * @param feetBefore 穿门<b>之前</b>的脚位。必须是脚位而不是眼位：
     *                   服务端 {@code PortalTeleportService} 的映射是脚位→脚位，
     *                   两侧用不同语义会差一个眼高，表现为过门后回拉一下。
     */
    public static void sendPrediction(long sequence, UUID linkId, boolean sideA,
                                       Vector3d feetBefore, Vector3d claimedExit) {
        PacketDistributor.sendToServer(new PortalPredictTeleportPayload(
                sequence, linkId, sideA,
                feetBefore.x, feetBefore.y, feetBefore.z,
                claimedExit.x, claimedExit.y, claimedExit.z));
    }

    /** Explicitly negotiated v3: v2 keeps its original 73-byte wire layout. */
    public static void sendSweep(PortalPredictSweepPayload payload) {
        PacketDistributor.sendToServer(payload);
    }

    /** Tell the server that local V3 exit preflight refused this verified source crossing. */
    public static void sendPreflightAbort(PortalPredictPreflightAbortPayload payload) {
        PacketDistributor.sendToServer(payload);
    }

    /**
     * 客户端订阅某扇门的目标侧区块：把目标维度半径内的区块序列化发过去。
     *
     * <p><b>跨维度同样生效</b>（此前对跨维度直接 return）：订阅发生在"准星刚对上门口"那一刻，
     * 早于 {@link com.aeroportal.teleport.PortalViewStreamer} 的定时路径；
     * 而 {@code CrossPortalInteraction} 在远端命中数据未就绪时会把右键整个吞掉，
     * 早退的实机表现就是"准星无框 + 右键全废"直到票据与区块都就位。
     */
    private static final long SUBSCRIBE_DEBOUNCE_TICKS = 10L;
    private static final int SYNC_CORE_RADIUS_CHUNKS = 2;
    private static final double SUBSCRIBE_MAX_DISTANCE = 64.0;
    private static final double SUBSCRIBE_MAX_DISTANCE_SQR = SUBSCRIBE_MAX_DISTANCE * SUBSCRIBE_MAX_DISTANCE;

    record SubscribeKey(UUID playerId, UUID linkId) { }

    private static final Map<SubscribeKey, Long> LAST_SUBSCRIBE_TICKS = new HashMap<>();

    static boolean isSubscribeDebounced(Map<SubscribeKey, Long> lastTicks, SubscribeKey key,
                                        long nowTick, long windowTicks) {
        Long previous = lastTicks.get(key);
        return previous != null && nowTick >= previous && nowTick - previous < windowTicks;
    }

    /** 玩家登出/切维度时清理订阅去抖记录（供 AeroPortals 事件钩子调用，避免持有跨维度旧戳）。 */
    static void forgetPlayerSubscribe(UUID playerId) {
        if (playerId != null && !LAST_SUBSCRIBE_TICKS.isEmpty()) {
            LAST_SUBSCRIBE_TICKS.keySet().removeIf(key -> key.playerId().equals(playerId));
        }
    }

    /** 关服时清空订阅去抖静态表（集成服务器重开世界不残留上一局 tick 戳）。 */
    static void resetServerState() {
        LAST_SUBSCRIBE_TICKS.clear();
    }

    /**
     * 求本次订阅应以哪一侧为入口（true = 玩家在 link.a 侧，远端是 link.b，与 CrossPortalPick 的
     * {@code fromSideA} / {@code remoteDimension} 口径一致）。
     *
     * <p>跨维门：玩家当前维度唯一决定站在哪一侧；同维门：优先用与客户端 CrossPortalRay.nearest
     * 完全相同的纯几何射线判定玩家正从哪一侧穿看，避免同维下 dimA==dimB 恒判成 link.b 的问题。
     */
    static boolean resolveSubscribeFromSideA(PortalLink link, ResourceKey<Level> playerDim,
                                             Vector3d eye, Vector3d look, double reach,
                                             PortalFrameProvider frames) {
        if (!link.dimA().equals(link.dimB())) {
            return link.dimA().equals(playerDim);
        }
        try {
            PortalGeometry a = link.a().resolve(frames);
            PortalGeometry b = link.b().resolve(frames);
            double safeReach = CrossPortalReach.clampLimit(reach);
            CrossPortalRay.Hit fromA = CrossPortalRay.find(link, true, a, b, eye, look, safeReach).orElse(null);
            CrossPortalRay.Hit fromB = CrossPortalRay.find(link, false, b, a, eye, look, safeReach).orElse(null);
            if (fromA != null && fromB == null) return true;
            if (fromB != null && fromA == null) return false;
            if (fromA != null) {
                // 与 CrossPortalRay.closer 同序：距离小者胜，等距时偏 fromSideA=true。
                return fromA.entryDistance() <= fromB.entryDistance() + 1.0e-9;
            }
            if (!link.pairId().equals(link.id())) {
                // 成对双向门未命中射线时保持原有 link.b() 远端口径，避免破坏成对门现有行为。
                return true;
            }
            if (eye != null) {
                // 单向门未命中射线：远端取离玩家较远的一端。
                return b.origin().distanceSquared(eye) >= a.origin().distanceSquared(eye);
            }
        } catch (RuntimeException broken) {
            AeroPortals.LOGGER.debug("subscribe side ray probe failed for link {}: {}", link.id(), broken.toString());
        }
        return true;
    }

    private static void handleSubscribe(PortalViewSubscribePayload payload, net.minecraft.server.level.ServerPlayer player) {
        var links = AeroPortals.links();
        if (links == null || !accepts(player, PortalChunkPayload.TYPE)) {
            return;
        }
        var maybeLink = links.get(payload.portalId());
        if (maybeLink.isEmpty()) {
            return;
        }
        PortalLink link = maybeLink.get();
        ResourceKey<Level> playerDim = player.level().dimension();
        // 玩家必须处在该门的两端维度之一：拒绝从无关维度拉取远端区块（防任意伪造跨世界订阅）。
        if (!link.dimA().equals(playerDim) && !link.dimB().equals(playerDim)) {
            return;
        }
        net.minecraft.world.phys.Vec3 eyeVec = player.getEyePosition();
        net.minecraft.world.phys.Vec3 lookVec = player.getLookAngle();
        boolean fromSideA = resolveSubscribeFromSideA(link, playerDim,
                new Vector3d(eyeVec.x, eyeVec.y, eyeVec.z),
                new Vector3d(lookVec.x, lookVec.y, lookVec.z),
                player.blockInteractionRange(), links.frameProvider());
        PortalEndpoint nearEndpoint = fromSideA ? link.a() : link.b();
        PortalGeometry nearGeometry = nearEndpoint.resolve(links.frameProvider());
        // 近端距离门禁：正常 CrossPortalPick 触及上限 ≤8 格，64 格留了充足余量；超远伪造请求直接丢弃。
        Vector3d nearOrigin = nearGeometry.origin();
        double nearCenterX = nearOrigin.x + nearGeometry.axisW().x * (nearGeometry.width() * 0.5)
                + nearGeometry.axisH().x * (nearGeometry.height() * 0.5);
        double nearCenterY = nearOrigin.y + nearGeometry.axisW().y * (nearGeometry.width() * 0.5)
                + nearGeometry.axisH().y * (nearGeometry.height() * 0.5);
        double nearCenterZ = nearOrigin.z + nearGeometry.axisW().z * (nearGeometry.width() * 0.5)
                + nearGeometry.axisH().z * (nearGeometry.height() * 0.5);
        double distX = player.getX() - nearCenterX, distY = player.getY() - nearCenterY, distZ = player.getZ() - nearCenterZ;
        if (distX * distX + distY * distY + distZ * distZ > SUBSCRIBE_MAX_DISTANCE_SQR) {
            return;
        }
        net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level> farDim =
                fromSideA ? link.dimB() : link.dimA();
        ServerLevel target = player.server.getLevel(farDim);
        if (target == null) {
            return;
        }
        // 首次请求立即响应；10 tick 内同一 (玩家, link) 的重复同步直发去抖（小于客户端 20 tick 重试间隔），
        // 去抖期间由 PortalViewStreamer 正常流式继续推，不重复同步序列化。
        SubscribeKey subscribeKey = new SubscribeKey(player.getUUID(), link.id());
        long nowTick = player.server.getTickCount();
        if (isSubscribeDebounced(LAST_SUBSCRIBE_TICKS, subscribeKey, nowTick, SUBSCRIBE_DEBOUNCE_TICKS)) {
            return;
        }
        LAST_SUBSCRIBE_TICKS.put(subscribeKey, nowTick);
        if (LAST_SUBSCRIBE_TICKS.size() > 256) {
            LAST_SUBSCRIBE_TICKS.entrySet().removeIf(e -> nowTick < e.getValue() || nowTick - e.getValue() > 200L);
        }
        // 目标端点的中心位置。
        // 必须 resolve 成**世界几何**再取区块：localOrigin 是端点自己坐标系里的值，
        // 对世界门恰好等价，但对船载门（SubLevel）它是船体局部坐标——
        // 直接拿它算 ChunkPos 会去几百万格外找区块，高度场也会全 0。
        PortalEndpoint endpoint = fromSideA ? link.b() : link.a();
        var origin = endpoint.resolve(links.frameProvider()).origin();
        ChunkPos center = new ChunkPos(
                Mth.floor(origin.x) >> 4,
                Mth.floor(origin.z) >> 4);
        // 半径一律夹到 STREAM_RADIUS_CHUNKS。
        int radius = Math.max(1, Math.min(
                com.aeroportal.teleport.PortalViewStreamer.STREAM_RADIUS_CHUNKS,
                Math.min(16, payload.radiusChunks())));
        boolean sameDimension = farDim.equals(player.level().dimension());
        int sent = 0;
        List<ChunkPos> sentPositions = new ArrayList<>();
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                // 核心 5×5（围绕 center 半径 2，保证覆盖 origin 周围 ±32 格内的出口命中块）始终立即加载下发，
                // 保住 CrossPortalPick 出口区块就绪判据与准星右键即时性；外圈只发已驻留区块，
                // 未驻留的交给 PortalViewStreamer 按预算流式推送，避免单 tick 81 次同步强生成。
                boolean inCore = Math.abs(dx) <= SYNC_CORE_RADIUS_CHUNKS && Math.abs(dz) <= SYNC_CORE_RADIUS_CHUNKS;
                ChunkAccess chunk = inCore
                        ? target.getChunk(center.x + dx, center.z + dz, ChunkStatus.FULL, true)
                        : target.getChunkSource().getChunkNow(center.x + dx, center.z + dz);
                if (chunk == null) {
                    continue;
                }
                CompoundTag tag = ChunkSerializer.write(target, chunk);
                PacketDistributor.sendToPlayer(player, new PortalChunkPayload(
                        farDim.location().toString(), center.x + dx, center.z + dz, tag));
                sentPositions.add(new ChunkPos(center.x + dx, center.z + dz));
                sent++;
            }
        }
        if (!sentPositions.isEmpty()) {
            PortalViewStreamer.markExternallySent(player, farDim, sentPositions);
        }
        if (!sameDimension) {
            // 跨维度到此为止：不发高度场。
            AeroPortals.LOGGER.debug("sent {} chunks for cross-dimension portal {} in {}",
                    sent, link.id(), farDim.location());
            return;
        }
        if (!accepts(player, PortalTerrainPayload.TYPE)) return;
        // 高度场：客户端用它把对侧地形画成网格（没有 ClientLevel 也能出画面）
        int size = 16;
        int baseX = (int) Math.floor(origin.x) - size / 2;
        int baseZ = (int) Math.floor(origin.z) - size / 2;
        // 先把整片地形的原始高度采下来，再以**中位数**为基准居中（算法与数值逐字节不变，仅复用坐标对象）。
        int[] raw = new int[size * size];
        BlockPos.MutableBlockPos scratch = new BlockPos.MutableBlockPos();
        for (int i = 0; i < size; i++) {
            for (int j = 0; j < size; j++) {
                raw[i * size + j] = surfaceYAt(target, baseX + i, baseZ + j, scratch);
            }
        }
        int[] sorted = raw.clone();
        java.util.Arrays.sort(sorted);
        int median = sorted[sorted.length / 2];
        // 还要把地形抬到门的**竖直中心**：门占 origin.y .. origin.y+height，
        // 若只居中到 origin.y，地形只有顶沿那一丝落进门框内，画面上几乎看不见。
        int verticalCenter = (int) Math.round(endpoint.height() / 2.0);
        byte[] heights = new byte[size * size];
        for (int k = 0; k < raw.length; k++) {
            heights[k] = (byte) Math.max(-16, Math.min(16, raw[k] - median + verticalCenter));
        }
        // baseY 用门 B 的 Y：heights 已经是相对它的偏移，客户端还原时不会再错位
        PacketDistributor.sendToPlayer(player, new PortalTerrainPayload(
                farDim.location().toString(), baseX, (int) Math.floor(origin.y), baseZ, size, heights));

        AeroPortals.LOGGER.debug("sent {} chunks + terrain for portal {} in {}",
                sent, link.id(), farDim.location());
    }


    /**
     * 取某列的地表高度。
     *
     * <p><b>不能用 {@code getHeight(WORLD_SURFACE)}</b>：在下界它返回基岩顶（127/128），
     * 于是整片"地形"其实是屋顶，映射到主世界后必然落在门框之外。这里从 {@code y=70}
     * 往下扫第一块非空气方块——下界的洞穴地面基本都在 70 以下，而洞顶岩架在 70 以上。
     */
    private static int surfaceYAt(ServerLevel level, int x, int z, BlockPos.MutableBlockPos scratch) {
        for (int y = 70; y > 0; y--) {
            if (!level.getBlockState(scratch.set(x, y, z)).isAir()) {
                return y + 1;
            }
        }
        return 32;
    }

    /** 通知客户端在接下来的 {@code durationTicks} 内隐藏跨维度加载界面。 */
    public static void sendSuppressLoading(ServerPlayer player, int durationTicks) {
        if (!accepts(player, PortalSuppressLoadingPayload.TYPE)) {
            return;
        }
        PacketDistributor.sendToPlayer(player, new PortalSuppressLoadingPayload(durationTicks));
    }

    /** 可选通道逐个协商。NeoForge 会在服务端发送未协商的包时抛出异常。 */
    public static boolean accepts(ServerPlayer player,
            net.minecraft.network.protocol.common.custom.CustomPacketPayload.Type<?> type) {
        return player != null && player.connection != null && player.connection.getConnection().isConnected()
                && player.connection.hasChannel(type);
    }

    /** 把当前所有门同步给一名玩家。 */
    public static void syncTo(ServerPlayer player) {
        var links = AeroPortals.links();
        if (links == null || !accepts(player, PortalLinkSyncPayload.TYPE)) {
            return;
        }
        PacketDistributor.sendToPlayer(player, new PortalLinkSyncPayload(java.util.List.copyOf(links.all())));
    }

    /**
     * 广播"这些门已经没了"。
     *
     * <p>顺序是先全量列表、后移除通知（{@link com.aeroportal.portal.PortalLinkManager#removeLinks}
     * 已经广播过列表）。客户端两侧都做幂等处理，所以就算两条包在网络层重排也不会出现
     * "门还在列表里但远端数据已释放"的持久状态。
     */
    public static void broadcastRemoval(MinecraftServer server, java.util.Collection<UUID> linkIds) {
        if (server == null || linkIds == null || linkIds.isEmpty()) {
            return;
        }
        // PortalRemovalPayload.decode 上限为 4096 个 ID，发送端必须按 ≤4096 分批，
        // 保证每个包 count == 实际写入 UUID 数、decode 后恰好消费完全部字节，不掉门也不断连。
        for (List<UUID> batch : partitionRemovalIds(linkIds)) {
            PortalRemovalPayload payload = new PortalRemovalPayload(batch);
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                if (accepts(player, payload.type())) PacketDistributor.sendToPlayer(player, payload);
            }
        }
    }

    static final int REMOVAL_BATCH_SIZE = 4096;

    /** 按顺序把移除 ID 切分为每批最多 {@value #REMOVAL_BATCH_SIZE} 个的不可变小批（纯函数，供测试直接钉住）。 */
    static List<List<UUID>> partitionRemovalIds(Collection<UUID> linkIds) {
        if (linkIds == null || linkIds.isEmpty()) {
            return List.of();
        }
        List<UUID> all = List.copyOf(linkIds);
        List<List<UUID>> batches = new ArrayList<>((all.size() + REMOVAL_BATCH_SIZE - 1) / REMOVAL_BATCH_SIZE);
        for (int from = 0; from < all.size(); from += REMOVAL_BATCH_SIZE) {
            int to = Math.min(from + REMOVAL_BATCH_SIZE, all.size());
            batches.add(List.copyOf(all.subList(from, to)));
        }
        return List.copyOf(batches);
    }

    /** 把当前所有门广播给全部玩家。 */
    public static void broadcast(MinecraftServer server) {
        var links = AeroPortals.links();
        if (links == null) {
            return;
        }
        PortalLinkSyncPayload payload = new PortalLinkSyncPayload(java.util.List.copyOf(links.all()));
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (accepts(player, payload.type())) PacketDistributor.sendToPlayer(player, payload);
        }
    }

    /**
     * 把一次跨门右键交互发给服务端（**只允许在客户端调用**）。
     *
     * <p>客户端的跨门操作只依赖本类，
     * 不必自己引入 {@code PacketDistributor}，也就不会在专用服务端上误加载客户端代码。
     */
    public static void sendCrossPortalInteract(CrossPortalInteractPayload payload) {
        PacketDistributor.sendToServer(payload);
    }

    /** 把一次跨门挖掘阶段发给服务端（**只允许在客户端调用**）。 */
    public static void sendCrossPortalDig(CrossPortalDigPayload payload) {
        PacketDistributor.sendToServer(payload);
    }
}
