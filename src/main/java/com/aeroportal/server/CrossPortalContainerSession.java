package com.aeroportal.server;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;

/**
 * 「隔门打开的容器」会话表：把一次跨门右键登记的远端容器位置记下来，
 * 让原版的距离判定放行，从而不会在下一 tick 被强制关掉。
 *
 * <h2>为什么必须存在这张表</h2>
 * <p>原版每个菜单的 {@code stillValid(Player)} 最终都落到
 * {@code AbstractContainerMenu#stillValid(ContainerLevelAccess, Player, Block)}，
 * 而那句判定的实质是「玩家离这个方块不超过 4 格」。跨门交互时玩家物理上站在
 * <b>另一侧</b>（常常是另一个维度），这个距离必然超限：
 * {@code ServerPlayer#tick} 里那句
 * {@code if (!this.level().isClientSide && !this.containerMenu.stillValid(this))}
 * 会在<b>下一 tick</b> 直接 {@code closeContainer()} 并把菜单换回 {@code inventoryMenu}。
 * 玩家看到的现象就是「箱子刚打开就自己关了」——没有任何报错，也看不出是谁关的。
 *
 * <p>所以这里只做一件事：记住「这个玩家、在这个维度、对着这一格、刚刚合法地交互过」，
 * 由 {@code AbstractContainerMenuMixin} 在同一个 helper 上精确放行<b>这一次</b>。
 * 表里没有记录的玩家、位置或维度一律走原版判定，其它玩法完全不受影响。
 *
 * <h2>为什么按 UUID 而不是实体 id</h2>
 * <p>跨维度后实体 id 会变，UUID 不会（与 {@code CrossPortalDiggingService} 同一取舍）。
 *
 * <h2>线程模型</h2>
 * <p><b>只在服务端主线程访问</b>：写入来自网络包处理（已 enqueue 到主线程），
 * 读取来自 {@code ServerPlayer#tick} 里的菜单判定。因此 {@link #SESSIONS} 用普通
 * {@link HashMap} 即可，不加锁、不换并发容器。若将来要在别的线程读这张表，
 * 必须先把结构换成带同步的实现，否则会读到撕裂的会话。
 */
public final class CrossPortalContainerSession {

    /**
     * 会话默认存活 tick 数（400 tick ≈ 20 秒）。
     *
     * <p>为什么要给一个有限期限而不是「打开就一直有效」：玩家关掉菜单后我们收不到任何通知
     * （{@code closeContainer} 不回调本模组），若不做超时，这条记录会永久留着，
     * 于是同一格方块在<b>任何</b>距离下都能被重新打开。20 秒足够覆盖"打开箱子后翻背包再取东西"
     * 这类正常操作，又短到让泄漏记录自然过期。
     */
    public static final int DEFAULT_TICKS = 400;

    /** 一次远端容器会话：维度 + 方块坐标 + 过期 tick。 */
    private record Session(ResourceKey<Level> dimension, BlockPos pos, long expiresAtTick) {
    }

    /** 每个玩家最多一条会话（同时只会开着一个容器菜单）。 */
    private static final Map<UUID, Session> SESSIONS = new HashMap<>();

    private CrossPortalContainerSession() {
    }

    /**
     * 登记（或续期）一次远端容器会话。
     *
     * <p>{@code ticks <= 0} 时退回 {@link #DEFAULT_TICKS}：调用方传 0 只可能是笔误，
     * 而"0 tick 会话"等于什么都没登记，会让这次交互静默失效。
     */
    public static void remember(ServerPlayer player, ResourceKey<Level> dimension, BlockPos pos, int ticks) {
        if (player == null || dimension == null || pos == null) {
            return;
        }
        int duration = ticks > 0 ? ticks : DEFAULT_TICKS;
        // 坐标存不可变副本：调用方手里的 BlockPos 可能是可变引用（BlockPos.MutableBlockPos 会一路传进来）。
        SESSIONS.put(player.getUUID(), new Session(dimension, pos.immutable(),
                player.level().getGameTime() + duration));
    }

    /**
     * 该玩家是否正对着「刚登记过的那一格」。
     *
     * <p>命中即续期：原版每 tick 都会问一次，只要玩家还开着这个菜单，
     * 会话就应该一直活着；不续期的话，20 秒后正在使用的箱子会被原版关掉。
     *
     * <p>过期判定用 {@code >} 而不是 {@code >=}：到期那一 tick 仍然放行，
     * 让「续期」有机会发生，避免边界上出现一 tick 的空档把菜单踢掉。
     */
    public static boolean matches(Player player, Level level, BlockPos pos) {
        if (player == null || level == null || pos == null || SESSIONS.isEmpty()) {
            return false;
        }
        Session session = SESSIONS.get(player.getUUID());
        if (session == null) {
            return false;
        }
        long now = player.level().getGameTime();
        if (now > session.expiresAtTick()) {
            // 过期即摘除：留着只会让下一次「碰巧同格」的交互被误放行。
            SESSIONS.remove(player.getUUID());
            return false;
        }
        if (!session.dimension().equals(level.dimension()) || !session.pos().equals(pos)) {
            return false;
        }
        SESSIONS.put(player.getUUID(), new Session(session.dimension(), session.pos(), now + DEFAULT_TICKS));
        return true;
    }

    /** 玩家登出/换维度时丢弃会话（当前实现里调用方可以省略：{@link #matches} 的维度比对已能兜住）。 */
    public static void forget(Player player) {
        if (player != null) {
            SESSIONS.remove(player.getUUID());
        }
    }

    /** 服务端停止时清空（进程内唯一状态，没有需要持久化的东西）。 */
    public static void reset() {
        SESSIONS.clear();
    }

    /** 诊断/测试：当前登记了多少条会话。 */
    public static int activeSessions() {
        return SESSIONS.size();
    }
}
