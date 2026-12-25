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

    /**
     * 落地豁免窗口（tick）：过门后这段时间内落到<b>另一扇有效门洞</b>，允许无视冷却再次触发。
     *
     * <p>取 6 tick 的理由见 {@link #isLandingExempt} 的说明——够覆盖"落地即被相邻/下方门接住"的
     * 链式过门，又短到不会把玩家自己走回去的正常二次过门也算成落地。
     */
    private static final long LANDING_EXEMPT_TICKS = 6;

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
            if (isOutsideExitBand(signedDistanceTo(guard.exitGeometry(), currentPos.x, currentPos.y, currentPos.z))) {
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
            if (isOutsideExitBand(signedDistanceTo(guard.exitGeometry(), currentPos.x, currentPos.y, currentPos.z))) {
                exitGuards.remove(entityId);
                return false;
            }
        }
        return true;
    }

    /**
     * 冷却判定（跨门洞版本）：仍在冷却期内且<b>不是</b>"落地到另一扇有效门"时返回 {@code true}。
     *
     * <p>语义严格等于 {@code isOnCooldown(id, now) && !isLandingExempt(id, candidate, now)}：
     * 未在冷却期一律返回 {@code false}（与 {@link #isOnCooldown} 一致，不会凭空放宽/收紧），
     * 冷却期内只有在命中落地豁免时才返回 {@code false}。
     *
     * <p>为什么要这个入口：{@link #isOnCooldown} 与门无关，任何一次过门都会把整段冷却写满，
     * 于是"跳进地板门、从下方另一扇门落出去"这条合法链式路径会被时间冷却整段吞掉。需要跨门洞
     * 语义的调用方走这里，其余调用点继续用 {@link #isOnCooldown}，行为逐位不变。
     *
     * @param candidateGeometry 候选（即将穿越的）门洞；{@code null} 视为"无法证明是另一扇门"，不豁免
     */
    public boolean isOnCooldownForCrossing(UUID entityId, PortalGeometry candidateGeometry, long gameTime) {
        if (!isOnCooldown(entityId, gameTime)) {
            return false;
        }
        return !isLandingExempt(entityId, candidateGeometry, gameTime);
    }

    /**
     * 落地豁免：过门后极短时间内落到<b>另一扇有效门洞</b>时返回 {@code true}（只读，不改任何状态）。
     *
     * <p>判定条件三项同时成立：该实体存在出口守卫；{@code gameTime - startTick} 落在
     * {@code [0, }{@value #LANDING_EXEMPT_TICKS}{@code ]} 内；候选门洞与守卫记录的出口门洞<b>不是</b>
     * 同一门洞（{@link #isSamePortalAperture} 取反）。守卫不存在或已超出窗口时一律返回 {@code false}，
     * 即"默认不豁免"——豁免是特权，只由证据证明。
     *
     * <p><b>为什么只有"另一扇门洞"才豁免。</b>与门无关的时间冷却拦不住两种情形：它拦不住真正的
     * 贴面乒乓（同一门洞反复触发），又拦得太死（另一扇门明明是一次全新过门）。而
     * {@link #isBlockedByExitHysteresis} 本来就按门洞粒度工作，不同门洞它根本不拦；所以缺的只是
     * 时间冷却这一层的门洞意识。于是把豁免的口子只开在"另一扇门洞"上：同一门洞（含双面翻转等效）
     * 必须继续被冷却拦住，否则贴面乒乓与门角抖动立刻回来，那是本类冷却存在的理由。用
     * {@link #isSamePortalAperture} 取反而不是另写一套几何比较，是为了复用同一门洞同一性口径，
     * 避免两处判定漂移。
     *
     * <p><b>为什么是 {@value #LANDING_EXEMPT_TICKS} tick。</b>一次穿门的落点在同一 tick 内就已结算
     * 完成（权威传送与落点吸附同 tick），跨 tick 的部分只可能来自下落/滑行。6 tick（0.3 秒）足以覆盖
     * "落地后立刻被相邻或下方门接住"的合法链式过门，又短到不会把玩家自己走回去的正常二次过门
     * 也算成落地——超过该窗口的再次过门应当照常受冷却约束。
     *
     * <p><b>为什么不直接改 {@link #isOnCooldown}。</b>它的语义是"该实体处于过门冷却期"，被
     * {@link #tryConsume} 等既有调用点当成唯一权威；把门洞信息塞进去需要额外参数，会改变既有
     * public 方法的签名与语义（墙↔墙 / 地板↔地板路径被测试逐位钉死）。因此豁免做成独立只读入口，
     * 由需要该特定语义的调用方显式选用。
     */
    public boolean isLandingExempt(UUID entityId, PortalGeometry candidateGeometry, long gameTime) {
        if (candidateGeometry == null) {
            return false;
        }
        ExitGuard guard = exitGuards.get(entityId);
        if (guard == null) {
            return false;
        }
        long elapsed = gameTime - guard.startTick();
        // 负 elapsed 说明时钟回退/参数异常，此时不豁免（保守方向，绝不多放行）。
        if (elapsed < 0 || elapsed > LANDING_EXEMPT_TICKS) {
            return false;
        }
        return !isSamePortalAperture(guard.exitGeometry(), candidateGeometry);
    }

    /** 判断两个几何体是否指代同一物理门洞（含双面翻转等效）。 */
    public static boolean isSamePortalAperture(PortalGeometry a, PortalGeometry b) {
        if (a == null || b == null) {
            return false;
        }
        if (centerDistanceSquared(a, b) > 0.25 * 0.25) {
            return false;
        }
        return normalDotAbs(a, b) > 0.99;
    }

    // 以下三个私有标量 helper 只读几何分量、全部用原始 double 计算，0 堆分配。
    // 原实现每次 isSamePortalAperture 分配 ca/cb 两个向量 + a/b 两次 normal() 共 6 个 Vector3d，
    // 且该判据在 observePosition/isBlockedByExitHysteresis 中被门前每个实体每 tick 调用。

    private static double centerDistanceSquared(PortalGeometry a, PortalGeometry b) {
        Vector3d ao = a.origin(), aw = a.axisW(), ah = a.axisH();
        double awScale = a.width() * 0.5, ahScale = a.height() * 0.5;
        double cax = Math.fma(awScale, aw.x, ao.x);
        cax = Math.fma(ahScale, ah.x, cax);
        double cay = Math.fma(awScale, aw.y, ao.y);
        cay = Math.fma(ahScale, ah.y, cay);
        double caz = Math.fma(awScale, aw.z, ao.z);
        caz = Math.fma(ahScale, ah.z, caz);

        Vector3d bo = b.origin(), bw = b.axisW(), bh = b.axisH();
        double bwScale = b.width() * 0.5, bhScale = b.height() * 0.5;
        double cbx = Math.fma(bwScale, bw.x, bo.x);
        cbx = Math.fma(bhScale, bh.x, cbx);
        double cby = Math.fma(bwScale, bw.y, bo.y);
        cby = Math.fma(bhScale, bh.y, cby);
        double cbz = Math.fma(bwScale, bw.z, bo.z);
        cbz = Math.fma(bhScale, bh.z, cbz);

        double dx = cax - cbx, dy = cay - cby, dz = caz - cbz;
        return Math.fma(dx, dx, Math.fma(dy, dy, dz * dz));
    }

    private static double normalDotAbs(PortalGeometry a, PortalGeometry b) {
        Vector3d aw = a.axisW(), ah = a.axisH(), bw = b.axisW(), bh = b.axisH();
        double anx = Math.fma(aw.y, ah.z, -(aw.z * ah.y));
        double any = Math.fma(aw.z, ah.x, -(aw.x * ah.z));
        double anz = Math.fma(aw.x, ah.y, -(aw.y * ah.x));
        double ainv = 1.0 / Math.sqrt(Math.fma(anx, anx, Math.fma(any, any, anz * anz)));
        double bnx = Math.fma(bw.y, bh.z, -(bw.z * bh.y));
        double bny = Math.fma(bw.z, bh.x, -(bw.x * bh.z));
        double bnz = Math.fma(bw.x, bh.y, -(bw.y * bh.x));
        double binv = 1.0 / Math.sqrt(Math.fma(bnx, bnx, Math.fma(bny, bny, bnz * bnz)));
        double ux = anx * ainv, uy = any * ainv, uz = anz * ainv;
        double vx = bnx * binv, vy = bny * binv, vz = bnz * binv;
        return Math.abs(Math.fma(ux, vx, Math.fma(uy, vy, uz * vz)));
    }

    private static double signedDistanceTo(PortalGeometry g, double px, double py, double pz) {
        Vector3d w = g.axisW(), h = g.axisH(), o = g.origin();
        double nx = Math.fma(w.y, h.z, -(w.z * h.y));
        double ny = Math.fma(w.z, h.x, -(w.x * h.z));
        double nz = Math.fma(w.x, h.y, -(w.y * h.x));
        double inv = 1.0 / Math.sqrt(Math.fma(nx, nx, Math.fma(ny, ny, nz * nz)));
        double unx = nx * inv, uny = ny * inv, unz = nz * inv;
        double dx = px - o.x, dy = py - o.y, dz = pz - o.z;
        return Math.fma(dx, unx, Math.fma(dy, uny, dz * unz));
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
