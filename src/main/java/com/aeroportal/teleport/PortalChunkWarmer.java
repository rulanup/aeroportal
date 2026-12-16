package com.aeroportal.teleport;

import com.aeroportal.portal.FrameSpace;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalFrameProvider;
import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalLink;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

/**
 * 有界的「对侧门口区块预热」。
 *
 * <p><b>它解决的是超远门对的穿门失败：</b>两扇已配对的门相距超过服务端模拟距离时，
 * 目标区块平时根本不在内存里。穿门那一刻才去判定落点，{@code hasChunkAt} 必然为 false，
 * 落点校验失败——玩家被源侧恢复，表现为「站进门里什么也没发生」。
 *
 * <p><b>为什么提前预热而不是只在穿门瞬间加载：</b>穿门瞬间加载会同步生成目标区块，
 * 一次 5×5 的冷生成足以吃掉几十毫秒，正是要避免的顿挫。玩家走到门口（≤ {@link #ACTIVATION_RANGE} 格）
 * 时就把对侧区块挂上票据，等真正跨过去时区块已经就绪，只需校验净空。
 *
 * <p><b>为什么用自定义票据而不是 {@code setChunkForced}：</b>后者会把区块写进
 * {@code ForcedChunksSavedData} 并落盘，重启后仍然强制加载，属于"永久"语义；
 * 这里需要的是"玩家在门口时才保持加载"，因此用只在内存生效的 region ticket，
 * 票据会定期续期；玩家走远、解链或停服时，本类仍会显式释放。
 *
 * <p><b>等级算术：</b>{@code addRegionTicket(type, pos, distance, key)} 的票据等级是
 * {@code byStatus(FULL) - distance = 33 - distance}；{@code distance=2} → 31 = entity-ticking，
 * 与 {@code ChunkLevel.isEntityTicking} 的阈值一致，落点实体因此能正常参与 tick 与查询。
 */
public final class PortalChunkWarmer {

    /** 玩家到门框原点（门平面中心）多近开始预热对侧（格）。 */
    public static final double ACTIVATION_RANGE = 24.0;

    /** 票据覆盖半径（区块）：2 → 以对侧门所在区块为中心的 5×5。 */
    public static final int TICKET_RADIUS = 2;

    /**
     * 预热票据的有效期（tick）。
     *
     * <p><b>不能是 0（永不过期）：</b>{@code MinecraftServer#stopServer} 在存世界前有一个
     * {@code while (...hasWork())} 循环，而 {@code ChunkMap#hasWork()} 包含
     * {@code distanceManager.hasTickets()}；{@code removeTicketsOnClosing()} 只清
     * UNKNOWN/POST_TELEPORT。于是"永不过期"的票据会让停服循环永远转下去（实测挂死 20 分钟）。
     * 这里给一个有界有效期，由 {@link #REFRESH_INTERVAL_TICKS} 定期续期。
     */
    static final int TICKET_TIMEOUT_TICKS = 60;

    /** 续期间隔：必须明显小于 {@link #TICKET_TIMEOUT_TICKS}，留出掉帧余量。 */
    static final int REFRESH_INTERVAL_TICKS = 20;

    // 三参 create 的第三个参数是 timeout（tick），不是等级：等级由 addRegionTicket 的 distance 决定。
    private static final TicketType<ChunkPos> WARM =
            TicketType.create("aeroportal_portal_warm", Comparator.comparingLong(ChunkPos::toLong),
                    TICKET_TIMEOUT_TICKS);

    /** 上次续期的服务器 tick；释放所有票据时同时清除。 */
    private static long lastRefreshTick = Long.MIN_VALUE;

    private record Key(ResourceKey<Level> dimension, ChunkPos chunk) {
    }

    /** 当前已挂出、尚未释放的区块票据。仅服务端线程访问。 */
    private static final Set<Key> HELD = new LinkedHashSet<>();

    private PortalChunkWarmer() {
    }

    /**
     * 每 tick 调用：按「玩家是否站在某扇门门口」重算期望集合，与已挂票据求差集后增删。
     *
     * <p>预热的是<b>对侧</b>门所在区块——站在 A 门口时预热 B，反之亦然；
     * 同侧区块本来就在玩家加载范围内，重复挂票据只是噪声。
     */
    public static void tick(MinecraftServer server, Collection<PortalLink> links, PortalFrameProvider frames) {
        if (server == null) {
            return;
        }
        Set<Key> desired = new HashSet<>();
        for (PortalLink link : links) {
            collectWarmTargets(server, link, true, frames, desired);
            collectWarmTargets(server, link, false, frames, desired);
        }
        // 先释放再新增：解链/走远后立刻还回去，避免票据无限累积。
        for (Key held : new ArrayList<>(HELD)) {
            if (desired.contains(held)) {
                continue;
            }
            release(server, held);
            HELD.remove(held);
        }
        long now = server.getTickCount();
        boolean refresh = shouldRefreshTickets(lastRefreshTick, now);
        if (refresh) {
            lastRefreshTick = now;
        }
        for (Key wanted : desired) {
            ServerLevel level = server.getLevel(wanted.dimension());
            if (level == null) {
                continue;
            }
            if (!HELD.contains(wanted)) {
                level.getChunkSource().addRegionTicket(WARM, wanted.chunk(), TICKET_RADIUS, wanted.chunk());
                HELD.add(wanted);
            } else if (refresh) {
                // 先移除再加回：addTicket 对同一 (类型, 等级, key) 不会刷新 createdTick，
                // 只 add 的话票据会在 60 tick 后自己过期，玩家还站在门口区块却已卸载。
                level.getChunkSource().removeRegionTicket(WARM, wanted.chunk(), TICKET_RADIUS, wanted.chunk());
                level.getChunkSource().addRegionTicket(WARM, wanted.chunk(), TICKET_RADIUS, wanted.chunk());
            }
        }
    }

    static boolean shouldRefreshTickets(long lastRefresh, long now) {
        // First use must not subtract Long.MIN_VALUE. Re-arm if the server tick counter wraps or restarts.
        return lastRefresh == Long.MIN_VALUE || now < lastRefresh
                || now - lastRefresh >= REFRESH_INTERVAL_TICKS;
    }

    /** 站在 {@code sideA} 这扇门口时，把另一侧门所在区块加进期望集合。 */
    private static void collectWarmTargets(MinecraftServer server, PortalLink link, boolean sideA,
                                           PortalFrameProvider frames, Set<Key> desired) {
        PortalEndpoint near = sideA ? link.a() : link.b();
        PortalEndpoint far = sideA ? link.b() : link.a();
        ResourceKey<Level> nearDim = sideA ? link.dimA() : link.dimB();
        ResourceKey<Level> farDim = sideA ? link.dimB() : link.dimA();
        ServerLevel nearLevel = server.getLevel(nearDim);
        ServerLevel farLevel = server.getLevel(farDim);
        if (nearLevel == null || farLevel == null) {
            return;
        }
        // 船载门的 localOrigin 是船体局部坐标：姿态取不到时不要拿它算区块，否则会去几百万格外挂票据。
        if (!(near.space() instanceof FrameSpace.World) && frames.poseOf(near.space()).isEmpty()) {
            return;
        }
        PortalGeometry nearGeometry = near.resolve(frames);
        if (!hasPlayerNear(nearLevel, nearGeometry.origin())) {
            return;
        }
        if (!(far.space() instanceof FrameSpace.World) && frames.poseOf(far.space()).isEmpty()) {
            return;
        }
        PortalGeometry farGeometry = far.resolve(frames);
        ChunkPos center = new ChunkPos(BlockPos.containing(farGeometry.origin().x,
                farGeometry.origin().y, farGeometry.origin().z));
        for (int dx = -TICKET_RADIUS; dx <= TICKET_RADIUS; dx++) {
            for (int dz = -TICKET_RADIUS; dz <= TICKET_RADIUS; dz++) {
                desired.add(new Key(farDim, new ChunkPos(center.x + dx, center.z + dz)));
            }
        }
    }

    private static boolean hasPlayerNear(ServerLevel level, org.joml.Vector3d origin) {
        List<ServerPlayer> players = level.players();
        Vec3 center = new Vec3(origin.x, origin.y, origin.z);
        for (ServerPlayer player : players) {
            if (player.isRemoved() || player.isSpectator()) {
                continue;
            }
            if (player.position().distanceToSqr(center) <= ACTIVATION_RANGE * ACTIVATION_RANGE) {
                return true;
            }
        }
        return false;
    }

    /** 解链、门被移除、服务端停止时调用：立刻归还全部票据。 */
    public static void releaseAll(MinecraftServer server) {
        if (server != null) {
            for (Key held : HELD) {
                release(server, held);
            }
        }
        HELD.clear();
        lastRefreshTick = Long.MIN_VALUE;
    }

    private static void release(MinecraftServer server, Key key) {
        ServerLevel level = server.getLevel(key.dimension());
        if (level == null) {
            return;
        }
        level.getChunkSource().removeRegionTicket(WARM, key.chunk(), TICKET_RADIUS, key.chunk());
    }

    /** 诊断/回归用：当前挂出的票据数（全部维度合计）。 */
    public static int heldCount() {
        return HELD.size();
    }

    /** 诊断/回归用：当前在某维度挂出的区块快照。 */
    public static Set<ChunkPos> heldChunks(ResourceKey<Level> dimension) {
        Set<ChunkPos> chunks = new HashSet<>();
        for (Key key : HELD) {
            if (key.dimension().equals(dimension)) {
                chunks.add(key.chunk());
            }
        }
        return chunks;
    }
}
