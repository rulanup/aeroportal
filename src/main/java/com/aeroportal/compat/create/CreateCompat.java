package com.aeroportal.compat.create;

import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.neoforged.neoforge.network.registration.PayloadRegistrar;
import org.jetbrains.annotations.Nullable;

/**
 * Create 兼容层的门面，<b>本类不 import 任何 Create 类型</b>。
 *
 * <h2>为什么必须是这种「桥 + 门面」结构</h2>
 *
 * <p>Sable 有一条可以 JiJ 的 companion 库，所以 {@code SableCompat} 能直接对着真实签名编译。
 * Create 没有这种东西，而 {@code build.gradle} 又要求「没装 Create jar 时照常构建」，
 * 于是把代码切成两半：
 * <ul>
 *   <li>本类 + {@link PortalKineticIndex}：纯 aeroportal/MC 类型，永远参与编译；</li>
 *   <li>{@code com.aeroportal.compat.create.bridge} 包：import Create 类型，只在
 *       {@code libs/create-*.jar} 存在时加入源码目录（见 build.gradle）。</li>
 * </ul>
 *
 * <p>两边通过 {@link Bridge} 通信：bridge 包在 Mixin 插件 {@code onLoad} 里调 {@link #install}
 * 把自己挂上来。没装 Create 时插件不安装，{@link #present()} 恒为 false，所有钩子退化成空操作——
 * <b>主 mod 不会因为 Create 缺失而加载任何 Create 类</b>。
 */
public final class CreateCompat {

    /** 由 bridge 包实现；参数与返回值刻意只用 MC/aeroportal 类型。 */
    public interface Bridge {

        void registerTrainPackets(PayloadRegistrar registrar);

        void serverStarted(MinecraftServer server);

        void serverStopping(MinecraftServer server);

        boolean handlesTrainTeleport(Entity entity);

        boolean handlesLift(Entity entity);

        /**
         * 是否把该实体纳入远端实体镜像流式同步。默认 true（无 Create 时行为与原先完全一致）；
         * Create 桥接层只对远端镜像工厂建出的空壳 contraption（contraption 为 null、渲染器不画任何几何）返回 false。
         * 普通生物、矿车、船与任何乘客实体都必须保持 true。
         */
        default boolean shouldStreamEntityMirror(Entity entity) {
            return true;
        }

        default boolean protectsRail(ServerLevel level, BlockPos pos) {
            return false;
        }

        /** 该格子的跨门对端；没有配对或对端未加载时返回 {@code null}。 */
        @Nullable
        BlockPos partnerOf(Level level, BlockPos pos);

        /** 跨门转速倍率；0 表示「不是门对」或「轴向不匹配」。 */
        float modifier(Level level, BlockPos from, BlockPos to);

        /** 门列表变化后，把受影响格子上的动能重新挂接一遍。 */
        void onLinksChanged(MinecraftServer server, Map<ResourceKey<Level>, Set<BlockPos>> stale);

        /** 门洞方块镜像写入后，等两个方块实体就绪再重挂两侧动能。 */
        void onCavityChanged(ServerLevel level, BlockPos source, BlockPos partner);

        /** 每个服务端 tick 执行已排队的门洞动能重挂。 */
        void tick(MinecraftServer server);
    }

    private static volatile Bridge bridge;

    private CreateCompat() {
    }

    /** 由 {@code CreateMixinPlugin#onLoad} 调用；Create 不在场时永远不会被调用。 */
    public static void install(Bridge installed) {
        bridge = installed;
    }

    public static void registerTrainPackets(PayloadRegistrar registrar) {
        Bridge current = bridge;
        if (current != null) {
            current.registerTrainPackets(registrar);
        }
    }

    public static boolean protectsRail(ServerLevel level, BlockPos pos) {
        return bridge != null && bridge.protectsRail(level, pos);
    }

    public static boolean present() {
        return bridge != null;
    }

    /** 供 RemoteEntityStreamer 调用：无 bridge 时恒 true，否则委托给 Create 桥的精确过滤规则。 */
    public static boolean shouldStreamEntityMirror(net.minecraft.world.entity.Entity entity) {
        Bridge b = bridge;
        return b == null || b.shouldStreamEntityMirror(entity);
    }

    /** Mixin 注入点 1：把对端格子加进候选邻居。 */
    @Nullable
    public static BlockPos partnerOf(Level level, BlockPos pos) {
        Bridge current = bridge;
        if (current == null || level == null || level.isClientSide) {
            return null;
        }
        return current.partnerOf(level, pos);
    }

    /** Mixin 注入点 2：跨门转速倍率。 */
    public static float modifier(Level level, BlockPos from, BlockPos to) {
        Bridge current = bridge;
        if (current == null || level == null || level.isClientSide) {
            return 0.0F;
        }
        return current.modifier(level, from, to);
    }

    /**
     * 门列表变化（建门 / 拆门）后的统一入口。
     *
     * <p>先抓旧格子再作废缓存：拆门时新索引里已经没有那扇门的格子了，
     * 只按新索引刷新会把「刚断开的那一侧」漏掉，留下幽灵转速。
     */
    public static void onLinksChanged(MinecraftServer server) {
        com.aeroportal.compat.pipe.PipeLinks.invalidate();
        Map<ResourceKey<Level>, Set<BlockPos>> stale = PortalKineticIndex.snapshotCached();
        PortalKineticIndex.invalidate();
        Bridge current = bridge;
        if (current != null && server != null) {
            current.onLinksChanged(server, stale);
        }
    }

    /** 门洞方块镜像的延迟动能网络刷新入口。 */
    public static void onCavityChanged(ServerLevel level, BlockPos source, BlockPos partner) {
        Bridge current = bridge;
        if (current != null && level != null && source != null && partner != null) {
            current.onCavityChanged(level, source, partner);
        }
    }

    /** 在服务端 tick 中处理门洞镜像触发的动能网络刷新。 */
    public static void tick(MinecraftServer server) {
        Bridge current = bridge;
        if (current != null && server != null) {
            current.tick(server);
        }
    }

    /** 服务器启动时清一次缓存：上一个世界的 link 集合已经换掉了。 */
    public static void onServerStarted(MinecraftServer server) {
        PortalKineticIndex.invalidate();
        Bridge current = bridge;
        if (current != null) {
            current.serverStarted(server);
        }
    }

    public static void onServerStopping(MinecraftServer server) {
        Bridge current = bridge;
        if (current != null) {
            current.serverStopping(server);
        }
    }

    /** Let Create move the riding tree and finish any standing-player handoff before generic scanning. */
    public static boolean isLiftOrPassenger(Entity entity) {
        Bridge current = bridge;
        if (current == null) return false;
        for (Entity e = entity; e != null; e = e.getVehicle()) {
            if (current.handlesLift(e)) return true;
        }
        return false;
    }

    public static boolean isTrainOrPassenger(Entity entity) {
        Bridge current = bridge;
        if (current == null) {
            return false;
        }
        for (Entity rider = entity; rider != null; rider = rider.getVehicle()) {
            if (current.handlesTrainTeleport(rider)) {
                return true;
            }
        }
        return false;
    }
}
