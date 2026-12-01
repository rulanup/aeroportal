package com.aeroportal;

import com.aeroportal.client.ClientPortalCache;
import com.aeroportal.net.PortalChunkPayload;
import com.aeroportal.net.PortalTerrainPayload;
import com.aeroportal.client.RemoteTerrainCache;
import com.aeroportal.net.PortalLinkSyncPayload;
import com.aeroportal.net.PortalViewSubscribePayload;
import com.aeroportal.client.RemoteChunkStorage;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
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

    @SubscribeEvent
    public static void register(RegisterPayloadHandlersEvent event) {
        PayloadRegistrar registrar = event.registrar("1").optional();
        registrar.playToClient(PortalLinkSyncPayload.TYPE, PortalLinkSyncPayload.STREAM_CODEC,
                (payload, context) -> context.enqueueWork(
                        () -> ClientPortalCache.setSynced(payload.links())));

        registrar.playToClient(PortalChunkPayload.TYPE, PortalChunkPayload.STREAM_CODEC,
                (payload, context) -> context.enqueueWork(() -> {
                    RemoteChunkStorage.put(payload.dimension(), payload.chunkX(), payload.chunkZ(), payload.data());
                }));

        registrar.playToClient(PortalTerrainPayload.TYPE, PortalTerrainPayload.STREAM_CODEC,
                (payload, context) -> context.enqueueWork(() -> RemoteTerrainCache.put(payload)));

        registrar.playToServer(PortalViewSubscribePayload.TYPE, PortalViewSubscribePayload.STREAM_CODEC,
                (payload, context) -> context.enqueueWork(() -> {
                    if (context.player() instanceof net.minecraft.server.level.ServerPlayer serverPlayer) {
                        handleSubscribe(payload, serverPlayer);
                    }
                }));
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
        // 跨维度时客户端没有对应的 ClientLevel，区块 NBT 收下来也用不上；
        // 而且生成目标维度区块是同步的、很慢，只会拖长整条链路。跨维度只发地形。
        boolean sameDimension = link.dimB().equals(player.level().dimension());
        int sent = 0;
        for (int dx = -radius; dx <= radius && sameDimension; dx++) {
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

    /** 把当前所有门同步给一名玩家。 */
    public static void syncTo(ServerPlayer player) {
        var links = AeroPortals.links();
        if (links == null) {
            return;
        }
        PacketDistributor.sendToPlayer(player, new PortalLinkSyncPayload(java.util.List.copyOf(links.all())));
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
}