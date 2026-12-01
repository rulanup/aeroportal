package com.aeroportal.compat;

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

    private static final Map<UUID, SubLevelAccess> CACHE = new HashMap<>();

    /** 上次刷新时的游戏时间；用以把刷新限制到每 tick 一次。 */
    private static long refreshedAt = Long.MIN_VALUE;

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
        if (level == null || gameTime == refreshedAt) {
            return;
        }
        refreshedAt = gameTime;
        if (!isAvailable()) {
            CACHE.clear();
            return;
        }
        try {
            CACHE.clear();
            for (SubLevelAccess access : SableCompanion.INSTANCE.getAllIntersecting(level, EVERYTHING)) {
                CACHE.put(access.getUniqueId(), access);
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
        Quaterniond rotation = new Quaterniond(pose.orientation());
        Vector3d rotationPoint = new Vector3d(pose.rotationPoint());
        Vector3d position = new Vector3d(pose.position())
                .add(rotationPoint)
                .sub(rotation.transform(new Vector3d(rotationPoint)));
        return new Pose(position, rotation);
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
