package com.aeroportal.compat;

import com.aeroportal.frame.PoseDiffVelocityTracker;
import com.aeroportal.portal.FrameVelocity;
import com.aeroportal.portal.Pose;
import dev.ryanhcode.sable.companion.SableCompanion;
import dev.ryanhcode.sable.companion.SubLevelAccess;
import dev.ryanhcode.sable.companion.math.BoundingBox3d;
import dev.ryanhcode.sable.companion.math.Pose3dc;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.world.level.Level;
import org.joml.Quaterniond;
import org.joml.Vector3d;

/**
 * Sable（Create Aeronautics 的物理库）子层级姿态接入层。
 *
 * <p><b>为什么从反射改成编译期依赖：</b>早期没有官方文档，只能靠 {@code Class.forName}
 * 猜类名，猜不到就永久降级。后来确认 Sable 官方提供了 <b>sable-companion</b>——
 * 一个可以 JiJ 的兼容库，自带全部方法的"安全默认实现"，装了 Sable 时由 Sable 覆盖。
 * 于是这里可以直接对着真实签名编译，不用再猜。
 *
 * <p><b>失败行为：</b>仍然一律降级为"不在场"（返回 empty）。兼容层不许因为另一个 mod
 * 的类加载问题把主 mod 带崩，这条约束没变。
 */
public final class SableCompat {

    /**
     * 覆盖整个世界的包围盒。
     *
     * <p>Sable Companion 没有"按 UUID 查子层级"的入口，只有
     * {@code getContaining(位置)} 与 {@code getAllIntersecting(包围盒)}。
     * 我们的模型以 UUID 为键（门对要跨维度、跨会话持久化），所以只能整份枚举一遍建索引。
     * 子层级数量是个位数（几艘船），一次枚举的成本可以忽略，因此按 tick 缓存。
     */
    private static final BoundingBox3d EVERYTHING =
            new BoundingBox3d(-3.0e7, -1.0e5, -3.0e7, 3.0e7, 1.0e5, 3.0e7);

    /**
     * 索引与速度缓存必须线程安全。
     *
     * <p>两个刷新点分别跑在**服务端线程**（{@code AeroPortals#onServerTick}）与
     * **渲染线程**（{@code PortalRenderHook#onRenderLevel}）；单机集成服务器上两者同时存在，
     * 会并发读写同一份状态。用 ConcurrentHashMap 而不是在调用点加锁：
     * 这里是纯查询热点，锁会把渲染帧和服务端 tick 串起来。
     */
    private static final java.util.concurrent.ConcurrentMap<UUID, SubLevelAccess> CACHE =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 把姿态采样喂给它，就能得到参考系速度。
     *
     * <p>Sable 只提供姿态（位置+朝向），没有速度。差分是唯一可行的来源，
     * 而差分的正确性（dt 处理、四元数相对旋转、容量上限）全部在这个纯类里有单测。
     */
    private static final PoseDiffVelocityTracker VELOCITY = new PoseDiffVelocityTracker();

    /**
     * 每个调用方上次刷新的 tick。
     *
     * <p>为什么按调用方分开记：服务端用 {@code getTickCount()}、客户端用 {@code level.getGameTime()}，
     * 两个计数器彼此独立。共用一个去重键的话，在单机集成服务器上两边几乎永远不会相等，
     * 等于去重完全失效——每帧都整份枚举一次。
     */
    private static final java.util.concurrent.ConcurrentMap<String, Long> REFRESHED_AT =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** 两个刷新点的名字，用作 {@link #REFRESHED_AT} 的键。 */
    private static final String CLIENT = "client";
    private static final String SERVER = "server";

    private SableCompat() {
    }

    /**
     * Sable 是否在场。
     *
     * <p>不能只看 companion 类是否存在——companion 会作为 JiJ 依赖永远在场。
     * 真正要看的是 Sable 本体有没有装。
     */
    public static boolean isAvailable() {
        try {
            return net.neoforged.fml.ModList.get().isLoaded("sable");
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 刷新 UUID -&gt; 子层级 的索引。
     *
     * <p>每个游戏 tick 最多做一次。调用点应当放在已经拿得到 {@link Level} 的地方
     * （客户端渲染帧、服务端 tick）。
     */
    public static void refresh(Level level, long gameTime) {
        if (level == null) {
            return;
        }
        String side = level.isClientSide() ? CLIENT : SERVER;
        if (Long.valueOf(gameTime).equals(REFRESHED_AT.get(side))) {
            return;
        }
        REFRESHED_AT.put(side, gameTime);
        if (!isAvailable()) {
            CACHE.clear();
            return;
        }
        try {
            CACHE.clear();
            for (SubLevelAccess access : SableCompanion.INSTANCE.getAllIntersecting(level, EVERYTHING)) {
                UUID id = access.getUniqueId();
                CACHE.put(id, access);
                // 同一 tick 只采样一次：PoseDiffVelocityTracker 对 dt<=0 返回零速度且不覆盖基准，
                // 但重复采样也是白算，这里用 gameTime 去重后本来就每 tick 一次。
                VELOCITY.observe(id, toPose(access.logicalPose()), gameTime);
            }
        } catch (Throwable t) {
            // 枚举失败就当作"这一 tick 不知道任何子层级"：上层退回恒等姿态，画面只是不跟着船动
            CACHE.clear();
        }
    }

    /**
     * 取某个子层级当前（logical）姿态。
     *
     * @return 索引里没有该 UUID、或 Sable 不在场时返回 empty（上层按恒等姿态处理）
     */
    public static Optional<Pose> poseOfSubLevel(UUID subLevelId) {
        // ConcurrentHashMap 不接受 null 键（HashMap 接受），这里必须显式挡一下：
        // 端点 id 可能来自损坏的存档，渲染/传送路径不该因此抛异常。
        if (subLevelId == null) {
            return Optional.empty();
        }
        SubLevelAccess access = CACHE.get(subLevelId);
        if (access == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(toPose(access.logicalPose()));
        } catch (Throwable t) {
            return Optional.empty();
        }
    }

    /**
     * 把 Sable 的姿态换算成我们的 {@link Pose}。
     *
     * <p>两者的变换公式不同，这一步不能省：
     * <ul>
     *   <li>我们的：{@code p' = R*p + position}</li>
     *   <li>Sable 的：{@code p' = pos + R*(p - rp) + rp}</li>
     * </ul>
     * 后者绕 {@code rotationPoint} 旋转。两者等价的充要条件是
     * {@code position = pos + rp - R*rp}。多数载具的 rotationPoint 是零，
     * 但把它显式折进去，才能保证"绕非原点旋转"的载具也不会错位。
     */
    private static Pose toPose(Pose3dc pose) {
        // 换算逻辑放在 Pose.fromRotatedAbout 里，那样才能纯数学单测（这里拿不到 Pose3dc 的实现）
        return Pose.fromRotatedAbout(
                new Vector3d(pose.position()),
                new Quaterniond(pose.orientation()),
                new Vector3d(pose.rotationPoint()));
    }

    /**
     * 查某个世界坐标属于哪个子层级（不在任何子层级里则返回 empty）。
     *
     * <p>建门时用它决定这扇门是"世界门"还是"船载门"。Sable 的子层级方块位于 plot 网格里
     * 的极远坐标，所以玩家在船上点出来的 {@code BlockPos} 其实是 plot 坐标——
     * 这正是为什么不能一律按世界坐标记录。
     */
    public static java.util.Optional<UUID> subLevelAt(Level level, Vector3d worldPos) {
        if (level == null || worldPos == null || !isAvailable()) {
            return java.util.Optional.empty();
        }
        try {
            SubLevelAccess access = SableCompanion.INSTANCE.getContaining(level, worldPos);
            return access == null ? java.util.Optional.empty() : java.util.Optional.of(access.getUniqueId());
        } catch (Throwable t) {
            return java.util.Optional.empty();
        }
    }

    /**
     * 把世界坐标换算成子层级局部坐标。
     *
     * <p>为什么必须换算：{@code PortalEndpoint} 对 SubLevel 存的是**局部**原点，
     * 由 {@code resolve()} 用姿态变换回世界。直接把 plot 坐标存进 localOrigin，
     * 就会变成"局部坐标是几百万"的荒谬值，传送和渲染都会当场崩。
     */
    public static java.util.Optional<Vector3d> toSubLevelLocal(UUID subLevelId, Vector3d worldPos) {
        SubLevelAccess access = subLevelId == null ? null : CACHE.get(subLevelId);
        if (access == null || worldPos == null) {
            return java.util.Optional.empty();
        }
        try {
            net.minecraft.world.phys.Vec3 local = access.logicalPose().transformPositionInverse(
                    new net.minecraft.world.phys.Vec3(worldPos.x, worldPos.y, worldPos.z));
            return java.util.Optional.of(new Vector3d(local.x, local.y, local.z));
        } catch (Throwable t) {
            return java.util.Optional.empty();
        }
    }

    /**
     * 取某个子层级当前的速度场。
     *
     * <p><b>取不到的语义是"零速度"，不是失败</b>：调用方不需要分支，直接
     * {@code orElse(FrameVelocity.ZERO)}。首次采样、刚出现、Sable 不在场都属于这种情况。
     */
    public static java.util.Optional<FrameVelocity> velocityOfSubLevel(UUID subLevelId) {
        if (!isAvailable() || !CACHE.containsKey(subLevelId)) {
            return java.util.Optional.empty();
        }
        return java.util.Optional.of(VELOCITY.lastKnown(subLevelId));
    }

    /** 探测结果的人类可读描述，供日志与调试叠加层显示。保证非空。 */
    public static String describe() {
        if (!isAvailable()) {
            return "absent";
        }
        try {
            return "sable=present indexed=" + CACHE.size();
        } catch (Throwable t) {
            return "sable=present (describe failed: " + t.getClass().getSimpleName() + ")";
        }
    }
}