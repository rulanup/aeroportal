package com.aeroportal.teleport;

import com.aeroportal.portal.PortalGeometry;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.joml.Vector3d;

/** 纯逻辑的过门冷却与出口滞回守卫：同一实体在冷却期内或未脱离出口门平面滞回区前不重复触发，防止贴面与拐角乒乓。 */
public final class TeleportCooldown {

    /** 出口门平面脱离滞回阈值（格）：过门后沿出口方向跨过该距离才视为完全离开出口门区。 */
    public static final double EXIT_HYSTERESIS_DISTANCE = 0.35;

    /** 出口滞回最长生效 tick 数（兜底上限，防止实体停在门口不动时永久锁死）。 */
    public static final int HYSTERESIS_MAX_TICKS = 20;

    /** 传送后的最短强防反弹窗口（tick），即使配置较小冷却也可防止即刻同处反弹。 */
    public static final int MIN_ANTI_BOUNCE_TICKS = 3;

    private record ExitGuard(PortalGeometry exitGeometry, double exitSign, long startTick) {
    }

    private final int cooldownTicks;
    private final Map<UUID, Long> lastTeleport = new HashMap<>();
    private final Map<UUID, ExitGuard> exitGuards = new HashMap<>();

    public TeleportCooldown(int cooldownTicks) {
        if (cooldownTicks < 0) {
            throw new IllegalArgumentException("cooldownTicks must be >= 0");
        }
        this.cooldownTicks = cooldownTicks;
    }

    /** 是否正处于冷却期内（不修改状态）。 */
    public boolean isOnCooldown(UUID entityId, long gameTime) {
        Long previous = lastTeleport.get(entityId);
        return previous != null && gameTime - previous < cooldownTicks;
    }

    /** 在传送完成后记录本轮冷却起点。 */
    public void record(UUID entityId, long gameTime) {
        lastTeleport.put(entityId, gameTime);
    }

    /** 记录本次传送落地后的出口门平面与穿过方向，用于门角微动防二次反穿滞回。 */
    public void recordExit(UUID entityId, PortalGeometry exitGeometry, double exitSign, long gameTime) {
        if (entityId == null || exitGeometry == null) {
            return;
        }
        double sign = exitSign >= 0.0 ? 1.0 : -1.0;
        exitGuards.put(entityId, new ExitGuard(exitGeometry, sign, gameTime));
    }

    /**
     * 是否已真正离开出口门平面附近的滞回带（两侧都算）。
     *
     * <p><b>必须用绝对距离，不能用带符号距离。</b>出口滞回只该拦住"贴着出口门面还没走开"的
     * 抖动；一旦实体已经退到门的另一侧（例如从出口往回走进门里 1.5 格），那是**新的主动过面**，
     * 必须放行。用带符号距离时，"内侧"永远算作"还没脱离"，锁定会一直持续到
     * {@link #HYSTERESIS_MAX_TICKS} 超时；而这段时间里 {@code handleSide} 每 tick 都在清采样，
     * 恰好落在这段窗口内的合法过面就被整段吞掉（实机表现为：从出口走回去却径直穿过、不传送）。
     */
    public static boolean isOutsideExitBand(double signedDistanceToExitPlane) {
        return Math.abs(signedDistanceToExitPlane) > EXIT_HYSTERESIS_DISTANCE;
    }

    /** 冷却或滞回期间观察实体位置：一旦脱离出口滞回带（两侧任一方向 > {@value #EXIT_HYSTERESIS_DISTANCE} 格），立即解除出口锁定。 */
    public void observePosition(UUID entityId, Vector3d currentPos, long gameTime) {
        ExitGuard guard = exitGuards.get(entityId);
        if (guard == null || currentPos == null) {
            return;
        }
        long elapsed = gameTime - guard.startTick();
        if (elapsed >= HYSTERESIS_MAX_TICKS) {
            exitGuards.remove(entityId);
            return;
        }
        if (elapsed >= MIN_ANTI_BOUNCE_TICKS) {
            if (isOutsideExitBand(guard.exitGeometry().signedDistance(currentPos))) {
                exitGuards.remove(entityId);
            }
        }
    }

    /** 判断实体是否仍处于刚穿出的那扇门的防反弹滞回锁定中。 */
    public boolean isBlockedByExitHysteresis(UUID entityId, PortalGeometry candidateGeometry,
                                             Vector3d currentPos, long gameTime) {
        ExitGuard guard = exitGuards.get(entityId);
        if (guard == null || candidateGeometry == null) {
            return false;
        }
        long elapsed = gameTime - guard.startTick();
        if (elapsed >= HYSTERESIS_MAX_TICKS) {
            exitGuards.remove(entityId);
            return false;
        }
        if (!isSamePortalAperture(guard.exitGeometry(), candidateGeometry)) {
            return false;
        }
        if (elapsed < MIN_ANTI_BOUNCE_TICKS) {
            return true;
        }
        if (currentPos != null) {
            if (isOutsideExitBand(guard.exitGeometry().signedDistance(currentPos))) {
                exitGuards.remove(entityId);
                return false;
            }
        }
        return true;
    }

    /** 判断两个几何体是否指代同一物理门洞（含双面翻转等效）。 */
    public static boolean isSamePortalAperture(PortalGeometry a, PortalGeometry b) {
        if (a == null || b == null) {
            return false;
        }
        Vector3d ca = new Vector3d(a.origin()).fma(a.width() * 0.5, a.axisW()).fma(a.height() * 0.5, a.axisH());
        Vector3d cb = new Vector3d(b.origin()).fma(b.width() * 0.5, b.axisW()).fma(b.height() * 0.5, b.axisH());
        if (ca.distanceSquared(cb) > 0.25 * 0.25) {
            return false;
        }
        return Math.abs(a.normal().dot(b.normal())) > 0.99;
    }

    /** 冷却已过则记录本次并返回 true；仍在冷却期返回 false。 */
    public boolean tryConsume(UUID entityId, long gameTime) {
        if (isOnCooldown(entityId, gameTime)) {
            return false;
        }
        record(entityId, gameTime);
        return true;
    }

    public void forget(UUID entityId) {
        lastTeleport.remove(entityId);
        exitGuards.remove(entityId);
    }

    /** 清理已过期的冷却记录，防止实体销毁/离开后映射表无限增长。 */
    public void prune(long gameTime) {
        lastTeleport.entrySet().removeIf(entry -> gameTime - entry.getValue() >= cooldownTicks);
        exitGuards.entrySet().removeIf(entry -> gameTime - entry.getValue().startTick() >= HYSTERESIS_MAX_TICKS);
    }

    public void clear() {
        lastTeleport.clear();
        exitGuards.clear();
    }

    public int size() {
        return lastTeleport.size();
    }
}
