package com.aeroportal;

import com.aeroportal.client.ClientPortalCache;
import com.aeroportal.client.LoadingScreenSuppression;
import com.aeroportal.client.RemoteDimensionState;
import com.aeroportal.client.RemoteDimensionStateCache;
import com.aeroportal.item.PortalConnectorItem;
import com.aeroportal.item.PortalConnectorState;
import com.aeroportal.item.PortalPointSelection;
import com.aeroportal.net.CrossPortalDigPayload;
import com.aeroportal.net.CrossPortalInteractPayload;
import com.aeroportal.net.RemoteBlockUpdatePayload;
import com.aeroportal.net.PortalChunkPayload;
import com.aeroportal.net.PortalChunkUnloadPayload;
import com.aeroportal.net.PortalConnectorActionPayload;
import com.aeroportal.net.PortalSelectPointPayload;
import com.aeroportal.net.PortalSuppressLoadingPayload;
import com.aeroportal.net.PortalDimensionStatePayload;
import com.aeroportal.net.PortalTerrainPayload;
import com.aeroportal.client.RemoteTerrainCache;
import com.aeroportal.net.PortalLinkSyncPayload;
import com.aeroportal.net.PortalRemovalPayload;
import com.aeroportal.client.PortalRemovalCleanup;
import com.aeroportal.portal.PortalRemovalService;
import com.aeroportal.net.PortalPredictTeleportPayload;
import com.aeroportal.net.PortalPredictSweepPayload;
import com.aeroportal.net.PortalPredictionResultPayload;
import com.aeroportal.teleport.PortalTeleportService;
import java.util.UUID;
import com.aeroportal.net.PortalViewSubscribePayload;
import com.aeroportal.client.RemoteChunkStorage;
import com.aeroportal.portal.ObsidianFrameScanner;
import com.aeroportal.portal.PortalLinkBuilder;
import net.minecraft.ChatFormatting;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import org.joml.Vector3d;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.storage.ChunkSerializer;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.api.distmarker.Dist;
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

    @SubscribeEvent
    public static void register(RegisterPayloadHandlersEvent event) {
        PayloadRegistrar registrar = event.registrar("1").optional();
        registrar.playToClient(PortalLinkSyncPayload.TYPE, PortalLinkSyncPayload.STREAM_CODEC,
                (payload, context) -> context.enqueueWork(
                        () -> ClientPortalCache.setSynced(payload.links())));

        // 门被移除：客户端摘列表 + 按引用计数释放远端区块/网格/维度状态 + 作废渲染宽限期。
        // 与全量列表同步包并存，理由见 PortalRemovalPayload 的类注释。
        registrar.playToClient(PortalRemovalPayload.TYPE, PortalRemovalPayload.STREAM_CODEC,
                (payload, context) -> context.enqueueWork(
                        () -> PortalRemovalCleanup.apply(payload.linkIds())));

        registrar.playToClient(PortalSuppressLoadingPayload.TYPE, PortalSuppressLoadingPayload.STREAM_CODEC,
                (payload, context) -> context.enqueueWork(
                        () -> LoadingScreenSuppression.GLOBAL.activate(payload.durationTicks())));

        registrar.playToClient(PortalChunkPayload.TYPE, PortalChunkPayload.STREAM_CODEC,
                (payload, context) -> context.enqueueWork(() -> {
                    RemoteChunkStorage.put(dimensionKey(payload.dimension()), payload.chunkX(),
                            payload.chunkZ(), payload.data());
                }));

        registrar.playToClient(PortalChunkUnloadPayload.TYPE, PortalChunkUnloadPayload.STREAM_CODEC,
                (payload, context) -> context.enqueueWork(() ->
                        RemoteChunkStorage.clearRegion(dimensionKey(payload.dimension()), payload.centerChunkX(),
                                payload.centerChunkZ(), payload.radiusChunks())));
        registrar.playToClient(PortalTerrainPayload.TYPE, PortalTerrainPayload.STREAM_CODEC,
                (payload, context) -> context.enqueueWork(() -> RemoteTerrainCache.put(payload)));
        registrar.playToClient(PortalDimensionStatePayload.TYPE, PortalDimensionStatePayload.STREAM_CODEC,
                (payload, context) -> context.enqueueWork(() ->
                        RemoteDimensionStateCache.put(RemoteDimensionState.fromPayload(payload))));

        // 跨门交互：客户端把"透过门看到的对侧方块 + 命中点"报给服务端，由服务端用自己的
        // 门几何再校验一次（不信任客户端坐标）。place 区分"使用方块"与"贴面放置"。
        registrar.playToServer(CrossPortalInteractPayload.TYPE, CrossPortalInteractPayload.STREAM_CODEC,
                (payload, context) -> context.enqueueWork(() -> {
                    if (context.player() instanceof ServerPlayer sp) {
                        com.aeroportal.server.CrossPortalInteractionService.handle(sp, payload);
                    }
                }));

        // 跨门挖掘：START/PROGRESS/ABORT/FINISH 四阶段，sequence 用于丢弃乱序的旧进度包。
        registrar.playToServer(CrossPortalDigPayload.TYPE, CrossPortalDigPayload.STREAM_CODEC,
                (payload, context) -> context.enqueueWork(() -> {
                    if (context.player() instanceof ServerPlayer sp) {
                        com.aeroportal.server.CrossPortalDiggingService.handle(sp, payload);
                    }
                }));

        // 远端方块更新：只改客户端缓存里"另一个维度"的状态，不碰当前 ClientLevel。
        registrar.playToClient(RemoteBlockUpdatePayload.TYPE, RemoteBlockUpdatePayload.STREAM_CODEC,
                (payload, context) -> context.enqueueWork(() -> {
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
                }));

        registrar.playToServer(PortalViewSubscribePayload.TYPE, PortalViewSubscribePayload.STREAM_CODEC,
                (payload, context) -> context.enqueueWork(() -> {
                    if (context.player() instanceof net.minecraft.server.level.ServerPlayer serverPlayer) {
                        handleSubscribe(payload, serverPlayer);
                    }
                }));

        // 自由点建门的唯一服务端入口：选点与"确认配对"都走这一个包。
        // 为什么不像方块那样分成 useOn/use 两条路：右键空气时服务端拿不到命中点，
        // 而两条路各自判断潜行/维度会让"一次点击走了两步"或"什么都没发生"这类分歧
        // 出现在两端的条件判断里，很难在代码里看出全貌。收成一个入口之后，
        // 服务端只有 PortalPointSelection（选点）与 PortalLinkBuilder（配对）两件事。
        registrar.playToServer(PortalSelectPointPayload.TYPE, PortalSelectPointPayload.STREAM_CODEC,
                (payload, context) -> context.enqueueWork(() -> handleSelectPoint(payload, context.player())));

        registrar.playToServer(PortalConnectorActionPayload.TYPE, PortalConnectorActionPayload.STREAM_CODEC,
                (payload, context) -> context.enqueueWork(() -> handleConnectorAction(payload, context.player())));

        // Version 2 is isolated to prediction: older peers do not negotiate this codec and retain
        // the server-authoritative crossing path. PayloadRegistrar defaults handlers to MAIN;
        // its MainThreadPayloadHandler runs enqueueWork inline when already on the server thread.
        PayloadRegistrar sweepRegistrar = event.registrar("3").optional();
        sweepRegistrar.playToServer(PortalPredictSweepPayload.TYPE, PortalPredictSweepPayload.STREAM_CODEC,
                (payload, context) -> context.enqueueWork(() -> {
                    if (context.player() instanceof ServerPlayer player) {
                        PortalTeleportService service = PortalTeleportService.instance();
                        if (service != null && player.connection.hasChannel(PortalPredictionResultPayload.TYPE)) {
                            PortalPredictionResultPayload result = service.handleClientSweep(player,payload);
                            PacketDistributor.sendToPlayer(player,result);
                        }
                    }
                }));
        sweepRegistrar.playToClient(PortalPredictionResultPayload.TYPE, PortalPredictionResultPayload.STREAM_CODEC,
                (payload, context) -> context.enqueueWork(() ->
                        com.aeroportal.client.ClientPortalTeleportPrediction.acceptPredictionResult(payload)));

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
     * 客户端送达的一次选点/确认。
     *
     * <p>这里做三道校验，全部是"信任但有边界"，不是安全边界（坐标本来就由客户端算）：
     * 手里那只手必须真的是连接器（防止别的物品被误发状态）、
     * 连接器必须还在（包在按键与到达之间可能已经被丢弃/切换）、
     * 以及选点距离由 {@link PortalPointSelection} 再把一次关。
     */
    private static void handleSelectPoint(PortalSelectPointPayload payload, Player player) {
        if (!(player instanceof ServerPlayer serverPlayer)) {
            return;
        }
        InteractionHand hand = payload.offhand() ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND;
        ItemStack stack = serverPlayer.getItemInHand(hand);
        if (!(stack.getItem() instanceof PortalConnectorItem)) {
            return;
        }
        if (payload.confirm()) {
            PortalLinkBuilder.confirm(serverPlayer.server, serverPlayer, stack,
                    PortalConnectorItem.stateOf(stack));
        } else {
            PortalPointSelection.selectPoint(serverPlayer, stack,
                    new Vector3d(payload.x(), payload.y(), payload.z()));
        }
    }

    /**
     * 把准星算出来的世界点发给服务端。**只允许在客户端调用**。
     *
     * <p>放在这里而不是 {@code PortalConnectorItem} 里：物品是两端共用的类，
     * 而"发包"只在客户端发生；集中到网络类，物品那边只需要一行
     * {@code if (level.isClientSide) send...}，不必引入 {@code PacketDistributor}。
     */
    public static void sendSelection(Player player, InteractionHand hand, Vector3d point, boolean confirm) {
        PacketDistributor.sendToServer(new PortalSelectPointPayload(confirm,
                hand == InteractionHand.OFF_HAND, point.x, point.y, point.z));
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

    /** 发送连接器双模式建门与空中撤销包（仅客户端调用）。 */
    public static void sendConnectorAction(PortalConnectorActionPayload payload) {
        PacketDistributor.sendToServer(payload);
    }

    private static void handleConnectorAction(PortalConnectorActionPayload payload, Player player) {
        if (!(player instanceof ServerPlayer serverPlayer)) {
            return;
        }
        InteractionHand hand = payload.offhand() ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND;
        ItemStack stack = serverPlayer.getItemInHand(hand);
        if (!(stack.getItem() instanceof PortalConnectorItem)) {
            return;
        }
        switch (payload.action()) {
            case START_DRAG -> PortalPointSelection.startDrag(serverPlayer, stack,
                    new Vector3d(payload.x(), payload.y(), payload.z()),
                    new Vector3d(payload.nx(), payload.ny(), payload.nz()));
            case COMMIT_DRAG -> PortalPointSelection.commitDrag(serverPlayer, stack,
                    new Vector3d(payload.x(), payload.y(), payload.z()));
            case ACTIVATE_OBSIDIAN -> {
                ServerLevel level = serverPlayer.serverLevel();
                if (!level.isLoaded(payload.blockPos())) {
                    return;
                }
                net.minecraft.world.phys.Vec3 eye = serverPlayer.getEyePosition();
                net.minecraft.world.phys.Vec3 look = serverPlayer.getLookAngle();
                var match = ObsidianFrameScanner.scan(
                        level, level.dimension(), payload.blockPos(), payload.face(),
                        new Vector3d(eye.x, eye.y, eye.z), new Vector3d(look.x, look.y, look.z));
                if (match.isPresent()) {
                    PortalLinkBuilder.activateObsidianFrame(
                            serverPlayer.server, serverPlayer, stack, match.get().door());
                } else {
                    PortalLinkBuilder.tellActionBar(serverPlayer, ChatFormatting.RED,
                            "message.aeroportal.obsidian.not_closed");
                }
            }
            case UNDO -> {
                PortalConnectorState state = PortalConnectorItem.stateOf(stack);
                if (!state.isEmpty()) {
                    PortalConnectorItem.setState(stack, state.undo());
                    PortalLinkBuilder.tellActionBar(serverPlayer, ChatFormatting.GRAY,
                            "message.aeroportal.connector.undo");
                }
            }
            case CLEAR -> {
                PortalConnectorState state = PortalConnectorItem.stateOf(stack);
                if (!state.isEmpty()) {
                    PortalConnectorItem.setState(stack, PortalConnectorState.EMPTY);
                    PortalLinkBuilder.tellActionBar(serverPlayer, ChatFormatting.GREEN,
                            "message.aeroportal.connector.cleared");
                }
            }
            case REMOVE_TARGET -> {
                // 有选点时这个手势仍然是"确认配对"：客户端只在状态为空时才发 REMOVE_TARGET，
                // 这里再判一次是为了防旧客户端/手改包把一次确认变成一次删门。
                if (!PortalConnectorItem.stateOf(stack).isEmpty()) {
                    return;
                }
                PortalRemovalService.removeTargeted(serverPlayer, false).ifPresentOrElse(
                        outcome -> {
                            if (outcome.unboundCounterpart()) {
                                PortalLinkBuilder.tellActionBar(serverPlayer, ChatFormatting.YELLOW,
                                        "message.aeroportal.remove.unbound");
                            } else {
                                PortalLinkBuilder.tellActionBar(serverPlayer, ChatFormatting.GREEN,
                                        "message.aeroportal.remove.removed", outcome.removedCount());
                            }
                        },
                        () -> PortalLinkBuilder.tellActionBar(serverPlayer, ChatFormatting.GRAY,
                                "message.aeroportal.remove.none"));
            }
        }
    }

    /** 客户端订阅某扇门的目标侧区块：把目标维度半径内的区块序列化发过去。 */
    private static void handleSubscribe(PortalViewSubscribePayload payload, net.minecraft.server.level.ServerPlayer player) {
        var links = AeroPortals.links();
        if (links == null) {
            return;
        }
        var maybeLink = links.get(payload.portalId());
        if (maybeLink.isEmpty()) {
            return;
        }
        var link = maybeLink.get();
        ServerLevel target = player.server.getLevel(link.dimB());
        if (target == null) {
            return;
        }
        // 目标端点的中心位置。
        // 必须 resolve 成**世界几何**再取区块：localOrigin 是端点自己坐标系里的值，
        // 对世界门恰好等价，但对船载门（SubLevel）它是船体局部坐标——
        // 直接拿它算 ChunkPos 会去几百万格外找区块，高度场也会全 0。
        var endpoint = link.b();
        var origin = endpoint.resolve(links.frameProvider()).origin();
        ChunkPos center = new ChunkPos(
                net.minecraft.util.Mth.floor(origin.x) >> 4,
                net.minecraft.util.Mth.floor(origin.z) >> 4);
        int radius = Math.max(1, Math.min(16, payload.radiusChunks()));
        boolean sameDimension = link.dimB().equals(player.level().dimension());
        if (!sameDimension) {
            // 跨维度完整区块按门口激活状态分批推送；客户端主动订阅不再触发大范围同步生成。
            return;
        }
        int sent = 0;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                ChunkAccess chunk = target.getChunk(center.x + dx, center.z + dz, ChunkStatus.FULL, true);
                if (chunk == null) {
                    continue;
                }
                CompoundTag tag = ChunkSerializer.write(target, chunk);
                PacketDistributor.sendToPlayer(player, new PortalChunkPayload(
                        link.dimB().location().toString(), center.x + dx, center.z + dz, tag));
                sent++;
            }
        }
        // 高度场：客户端用它把对侧地形画成网格（没有 ClientLevel 也能出画面）
        int size = 16;
        int baseX = (int) Math.floor(origin.x) - size / 2;
        int baseZ = (int) Math.floor(origin.z) - size / 2;
        // 先把整片地形的原始高度采下来，再以**中位数**为基准居中。
        // 只做"相对门 Y + 夹到 ±16"是不够的：若整片地形都比门低 20 格，夹完全落在 -16，
        // 于是整片地形贴在门框下沿、只有一丝重叠，画面里几乎看不见。
        // 减去中位数能让地形跨在门平面上（一半在上、一半在下），高度差也原样保留。
        int[] raw = new int[size * size];
        for (int i = 0; i < size; i++) {
            for (int j = 0; j < size; j++) {
                raw[i * size + j] = surfaceYAt(target, baseX + i, baseZ + j);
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
                link.dimB().location().toString(), baseX, (int) Math.floor(origin.y), baseZ, size, heights));

        com.aeroportal.AeroPortals.LOGGER.info("sent {} chunks + terrain for portal {} in {}",
                sent, link.id(), link.dimB().location());
    }


    /**
     * 取某列的地表高度。
     *
     * <p><b>不能用 {@code getHeight(WORLD_SURFACE)}</b>：在下界它返回基岩顶（127/128），
     * 于是整片"地形"其实是屋顶，映射到主世界后必然落在门框之外。这里从 {@code y=70}
     * 往下扫第一块非空气方块——下界的洞穴地面基本都在 70 以下，而洞顶岩架在 70 以上。
     */
    private static int surfaceYAt(ServerLevel level, int x, int z) {
        for (int y = 70; y > 0; y--) {
            if (!level.getBlockState(new net.minecraft.core.BlockPos(x, y, z)).isAir()) {
                return y + 1;
            }
        }
        return 32;
    }

    /** 通知客户端在接下来的 {@code durationTicks} 内隐藏跨维度加载界面。 */
    public static void sendSuppressLoading(ServerPlayer player, int durationTicks) {
        if (player == null || player.connection == null) {
            return;
        }
        PacketDistributor.sendToPlayer(player, new PortalSuppressLoadingPayload(durationTicks));
    }

    /** 把当前所有门同步给一名玩家。 */
    public static void syncTo(ServerPlayer player) {
        var links = AeroPortals.links();
        if (links == null) {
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
        PortalRemovalPayload payload = new PortalRemovalPayload(java.util.List.copyOf(linkIds));
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            PacketDistributor.sendToPlayer(player, payload);
        }
    }

    /** 把当前所有门广播给全部玩家。 */
    public static void broadcast(MinecraftServer server) {
        var links = AeroPortals.links();
        if (links == null) {
            return;
        }
        PortalLinkSyncPayload payload = new PortalLinkSyncPayload(java.util.List.copyOf(links.all()));
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            PacketDistributor.sendToPlayer(player, payload);
        }
    }

    /**
     * 把一次跨门右键交互发给服务端（**只允许在客户端调用**）。
     *
     * <p>与 {@link #sendConnectorAction} 同一套做法：客户端那边只依赖本类，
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
