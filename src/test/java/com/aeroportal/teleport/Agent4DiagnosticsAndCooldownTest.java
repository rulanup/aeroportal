package com.aeroportal.teleport;

import com.aeroportal.portal.PortalGeometry;
import java.util.Map;
import java.util.UUID;
import org.joml.Quaterniond;
import org.joml.Vector3d;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 诊断开关动态性/关闭态零副作用与冷却标量计算边界的无头测试。
 * 全部用显式 tick 参数，不使用 sleep；与 PortalPerformanceDiagnosticsTest 共用同一 ResourceLock。
 */
@ResourceLock("aeroportal.traversalDiagnostics")
class Agent4DiagnosticsAndCooldownTest {

    private static final String PROP = "aeroportal.traversalDiagnostics";
    private String savedProperty;

    @BeforeEach
    void saveProperty() {
        savedProperty = System.getProperty(PROP);
    }

    @AfterEach
    void restoreProperty() {
        if (savedProperty == null) {
            System.clearProperty(PROP);
        } else {
            System.setProperty(PROP, savedProperty);
        }
    }

    @Test
    void performanceDiagnosticsReadsPropertyEveryCallAndKeepsSnapshotShape() {
        Assumptions.assumeFalse("1".equals(System.getenv("AEROPORTAL_TRAVERSAL")), "env switch forces diagnostics on");

        System.clearProperty(PROP);
        assertFalse(PortalPerformanceDiagnostics.enabled());
        assertFalse(PortalPerformanceDiagnostics.enabled(), "null 引用缓存命中路径也必须返回 false");
        long offToken = PortalPerformanceDiagnostics.begin();
        assertEquals(0L, offToken);
        PortalPerformanceDiagnostics.end(PortalPerformanceDiagnostics.CLIENT_SET_POS, offToken);

        Map<String, ?> offSnapshot = PortalPerformanceDiagnostics.snapshot();

        // new String 强制每次给不同引用，验证缓存引用失效立即跟随新属性值
        System.setProperty(PROP, new String("true"));
        assertTrue(PortalPerformanceDiagnostics.enabled());
        assertTrue(PortalPerformanceDiagnostics.enabled(), "非 null 引用缓存命中路径也必须返回 true");

        long onToken = PortalPerformanceDiagnostics.begin();
        assertNotEquals(0L, onToken);
        PortalPerformanceDiagnostics.end(PortalPerformanceDiagnostics.CLIENT_SET_POS, onToken);
        long countAfter = metric(PortalPerformanceDiagnostics.snapshot(), PortalPerformanceDiagnostics.CLIENT_SET_POS, "count");
        assertEquals(metric(offSnapshot, PortalPerformanceDiagnostics.CLIENT_SET_POS, "count") + 1L, countAfter,
                "开启窗口内确实记录一次，关闭窗口不计数");

        Map<String, ?> onSnapshot = PortalPerformanceDiagnostics.snapshot();
        assertEquals(offSnapshot.keySet(), onSnapshot.keySet(), "开关切换不得改变 snapshot 顶层 key 集合");
        assertTrue(onSnapshot.containsKey("_meta"));

        System.setProperty(PROP, new String("false"));
        assertFalse(PortalPerformanceDiagnostics.enabled());
        assertFalse(PortalPerformanceDiagnostics.enabled());

        // true -> clear(null) -> true -> clear(null) 往返必须每次都立即生效
        System.clearProperty(PROP);
        assertFalse(PortalPerformanceDiagnostics.enabled());
        System.setProperty(PROP, new String("true"));
        assertTrue(PortalPerformanceDiagnostics.enabled());
        System.clearProperty(PROP);
        assertFalse(PortalPerformanceDiagnostics.enabled());
        assertFalse(PortalPerformanceDiagnostics.enabled());
    }

    @Test
    void traversalDiagnosticsDisabledEventIsEarliestLineNoop() {
        Assumptions.assumeFalse("1".equals(System.getenv("AEROPORTAL_TRAVERSAL")), "env switch forces diagnostics on");
        System.clearProperty(PROP);
        assertFalse(PortalTraversalDiagnostics.enabled());

        Map<String, Long> beforeCounts = PortalTraversalDiagnostics.snapshot();
        int beforeEmitted = PortalTraversalDiagnostics.emitted();
        PortalTraversalDiagnostics.event("agent4_disabled_only", 99L, "k", 1.5d, true);

        assertFalse(PortalTraversalDiagnostics.enabled());
        assertEquals(beforeCounts, PortalTraversalDiagnostics.snapshot(), "关闭时 event 不得写入 counts/latest");
        assertEquals(beforeEmitted, PortalTraversalDiagnostics.emitted());
        assertEquals(0L, PortalTraversalDiagnostics.count("agent4_disabled_only"));
    }

    private static long metric(Map<String, ?> snapshot, String phase, String key) {
        return ((Number) ((Map<?, ?>) snapshot.get(phase)).get(key)).longValue();
    }

    private static PortalGeometry baseDoor() {
        return new PortalGeometry(new Vector3d(10, 64, 0), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 4.0, 4.0);
    }

    /** 绕门自身 axisH 旋转指定角度并平移原点使门中心保持不变，用于独立验证法向夹角判据。 */
    private static PortalGeometry rotatedAroundH(PortalGeometry door, double degrees) {
        Quaterniond q = new Quaterniond().rotationAxis(Math.toRadians(degrees),
                door.axisH().x, door.axisH().y, door.axisH().z);
        Vector3d w = q.transform(new Vector3d(door.axisW()));
        Vector3d h = q.transform(new Vector3d(door.axisH()));
        Vector3d center = new Vector3d(door.origin())
                .fma(door.width() * 0.5, door.axisW())
                .fma(door.height() * 0.5, door.axisH());
        Vector3d origin = new Vector3d(center)
                .fma(-door.width() * 0.5, w)
                .fma(-door.height() * 0.5, h);
        return new PortalGeometry(origin, w, h, door.width(), door.height());
    }

    @Test
    void samePortalApertureChecksCenterAndAbsNormalDotWithoutAllocations() {
        PortalGeometry base = baseDoor();
        assertTrue(TeleportCooldown.isSamePortalAperture(base, base));
        assertTrue(TeleportCooldown.isSamePortalAperture(base, base.flipped()), "翻转门法向相反但同一门洞（abs dot）");

        // Baseline threshold is radius 0.25 (ca.distanceSquared(cb) > 0.25*0.25), not 0.5.
        PortalGeometry closeParallel = new PortalGeometry(new Vector3d(10, 64, 0.2),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 4.0, 4.0);
        PortalGeometry farParallel = new PortalGeometry(new Vector3d(10, 64, 0.3),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 4.0, 4.0);
        assertTrue(TeleportCooldown.isSamePortalAperture(base, closeParallel), "中心距 0.2 < 0.25 基线阈值应算同一门洞");
        assertFalse(TeleportCooldown.isSamePortalAperture(base, farParallel), "中心距 0.3 > 0.25 基线阈值不算同一门洞");

        PortalGeometry tilt8 = rotatedAroundH(base, 8.0);   // cos(8°) ≈ 0.990268 > 0.99
        PortalGeometry tilt10 = rotatedAroundH(base, 10.0); // cos(10°) ≈ 0.984808 < 0.99
        assertTrue(TeleportCooldown.isSamePortalAperture(base, tilt8));
        assertFalse(TeleportCooldown.isSamePortalAperture(base, tilt10));

        assertFalse(TeleportCooldown.isSamePortalAperture(null, base));
        assertFalse(TeleportCooldown.isSamePortalAperture(base, null));
        assertFalse(TeleportCooldown.isSamePortalAperture(null, null));
    }

    @Test
    void cooldownHysteresisTimeBoundariesUnchangedWithExplicitTicks() {
        PortalGeometry door = baseDoor();
        UUID id = new UUID(77, 1);
        TeleportCooldown cooldown = new TeleportCooldown(4);

        cooldown.record(id, 100L);
        assertTrue(cooldown.isOnCooldown(id, 103L));
        assertFalse(cooldown.isOnCooldown(id, 104L));
        cooldown.prune(104L);
        assertEquals(0, cooldown.size());

        Vector3d far = door.fromLocal(new Vector3d(2.0, 2.0, 2.0));   // 距平面 d=2.0 > 0.35
        Vector3d near = door.fromLocal(new Vector3d(2.0, 2.0, 0.1));  // 距平面 d=0.1 < 0.35

        cooldown.recordExit(id, door, 1.0, 200L);
        // elapsed < MIN_ANTI_BOUNCE_TICKS(3)：即使位置已脱离滞回带也仍拦截
        cooldown.observePosition(id, far, 202L);
        assertTrue(cooldown.isBlockedByExitHysteresis(id, door, far, 202L));
        // elapsed == 3：位置脱离滞回带立即解除
        assertFalse(cooldown.isBlockedByExitHysteresis(id, door, far, 203L));
        cooldown.observePosition(id, far, 204L);
        assertFalse(cooldown.isBlockedByExitHysteresis(id, door, near, 204L));

        // 贴着门面不动最长锁到 HYSTERESIS_MAX_TICKS(20)，第 20 tick 边界解除
        UUID id2 = new UUID(77, 2);
        cooldown.recordExit(id2, door, 1.0, 300L);
        assertTrue(cooldown.isBlockedByExitHysteresis(id2, door, near, 319L));
        assertFalse(cooldown.isBlockedByExitHysteresis(id2, door, near, 320L));

        // observePosition 在第 20 tick 同样清理过期守卫
        UUID id3 = new UUID(77, 3);
        cooldown.recordExit(id3, door, 1.0, 400L);
        cooldown.observePosition(id3, near, 420L);
        assertFalse(cooldown.isBlockedByExitHysteresis(id3, door, near, 420L));
    }
}
