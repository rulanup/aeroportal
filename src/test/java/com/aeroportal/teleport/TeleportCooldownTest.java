package com.aeroportal.teleport;

import com.aeroportal.portal.PortalGeometry;
import java.util.UUID;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class TeleportCooldownTest {

    @Test
    void testCooldownBlocksPingPong() {
        UUID id = UUID.randomUUID();
        TeleportCooldown cooldown = new TeleportCooldown(10);
        assertTrue(cooldown.tryConsume(id, 100L));
        assertFalse(cooldown.tryConsume(id, 105L));
        assertTrue(cooldown.tryConsume(id, 111L));
    }

    @Test
    void testDifferentEntitiesAreIndependent() {
        TeleportCooldown cooldown = new TeleportCooldown(10);
        assertTrue(cooldown.tryConsume(UUID.randomUUID(), 0L));
        assertTrue(cooldown.tryConsume(UUID.randomUUID(), 0L));
    }

    @Test
    void testForgetClearsCooldown() {
        UUID id = UUID.randomUUID();
        TeleportCooldown cooldown = new TeleportCooldown(10);
        assertTrue(cooldown.tryConsume(id, 0L));
        cooldown.forget(id);
        assertTrue(cooldown.tryConsume(id, 1L));
    }

    @Test
    void testRecordIsOnCooldownAndPruneExpiredEntries() {
        UUID active = UUID.randomUUID();
        UUID expired = UUID.randomUUID();
        TeleportCooldown cooldown = new TeleportCooldown(10);

        cooldown.record(expired, 100L);
        cooldown.record(active, 106L);

        assertTrue(cooldown.isOnCooldown(expired, 109L));
        assertFalse(cooldown.isOnCooldown(expired, 110L));
        assertTrue(cooldown.isOnCooldown(active, 110L));

        cooldown.prune(110L);
        assertEquals(1, cooldown.size(), "过期记录应被清理，未到期记录保留");
        assertFalse(cooldown.isOnCooldown(expired, 110L));
        assertTrue(cooldown.isOnCooldown(active, 110L));

        cooldown.clear();
        assertEquals(0, cooldown.size());
    }

    @Test
    void testExitHysteresisBlocksCornerMicroOscillationUntilClear() {
        UUID entityId = UUID.randomUUID();
        PortalGeometry exitDoor = new PortalGeometry(
                new Vector3d(10, 64, 0.5), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        PortalGeometry otherDoor = new PortalGeometry(
                new Vector3d(30, 64, 0.5), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        // 故意用较短时间冷却（2 tick），验证即使冷却已过，只要仍在门口角点滞回区内（<= 0.35 格）仍不触发二次反穿
        TeleportCooldown cooldown = new TeleportCooldown(2);
        cooldown.record(entityId, 100L);
        cooldown.recordExit(entityId, exitDoor, 1.0, 100L);

        // 落地在 +0.28 格处并在门角微幅来回抖动（+0.28 -> -0.03 -> +0.10 -> -0.05），未离开 0.35 滞回区前全程拦截
        Vector3d[] cornerJitter = {
                exitDoor.fromLocal(new Vector3d(1.98, 0.0, 0.28)),
                exitDoor.fromLocal(new Vector3d(2.00, 0.0, -0.03)),
                exitDoor.fromLocal(new Vector3d(1.95, 0.0, 0.10)),
                exitDoor.fromLocal(new Vector3d(1.99, 0.0, -0.05))
        };
        for (int i = 0; i < cornerJitter.length; i++) {
            long tick = 101L + i * 2L; // tick 103..107 已超过 2-tick 短冷却
            cooldown.observePosition(entityId, cornerJitter[i], tick);
            assertTrue(cooldown.isBlockedByExitHysteresis(entityId, exitDoor, cornerJitter[i], tick),
                    "tick=" + tick + " 未脱离出口滞回区前不得发生拐角二次反穿");
            assertFalse(cooldown.isBlockedByExitHysteresis(entityId, otherDoor, cornerJitter[i], tick),
                    "无关的第三扇门不应被该出口滞回阻塞");
        }

        // 一旦沿出口正常走出超过 EXIT_HYSTERESIS_DISTANCE（0.45 > 0.35），滞回立即解除
        Vector3d steppedClear = exitDoor.fromLocal(new Vector3d(1.5, 0.0, 0.45));
        cooldown.observePosition(entityId, steppedClear, 108L);
        assertFalse(cooldown.isBlockedByExitHysteresis(entityId, exitDoor, steppedClear, 108L));
    }

    @Test
    void exitBandIsSymmetricAroundThePlane() {
        // 滞回带按"到门平面的绝对距离"判定：出口那一侧与门内侧同等对待。
        assertFalse(TeleportCooldown.isOutsideExitBand(0.0));
        assertFalse(TeleportCooldown.isOutsideExitBand(0.35));
        assertFalse(TeleportCooldown.isOutsideExitBand(-0.35));
        assertTrue(TeleportCooldown.isOutsideExitBand(0.351));
        assertTrue(TeleportCooldown.isOutsideExitBand(-0.351));
    }

    @Test
    void returningInsideThePortalReleasesTheExitLockSoTheNextCrossingIsNotSwallowed() {
        UUID entityId = UUID.randomUUID();
        PortalGeometry exitDoor = new PortalGeometry(
                new Vector3d(10, 64, 0.5), new Vector3d(-1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        TeleportCooldown cooldown = new TeleportCooldown(10);
        cooldown.record(entityId, 100L);
        // 出口法向为 -Z，exitSign=-1：穿出后被放在局部 d=-0.32（出口侧）。
        cooldown.recordExit(entityId, exitDoor, -1.0, 100L);

        // 退回门内侧 1.5 格。这是"下一次主动过面"的起点，必须立刻解除锁定——
        // 否则锁定会持续到 HYSTERESIS_MAX_TICKS 超时，而这段时间里服务端每 tick 都在清采样，
        // 紧随其后的合法过面会被整段吞掉（实机表现：从出口走回去却径直穿过、不传送）。
        Vector3d inside = exitDoor.fromLocal(new Vector3d(1.0, 1.0, 1.5));
        cooldown.observePosition(entityId, inside, 104L);
        assertFalse(cooldown.isBlockedByExitHysteresis(entityId, exitDoor, inside, 104L),
                "退回门内侧后必须解除出口锁定");

        // 反例对照：仍贴着出口门面（|d| <= 0.35）时保持锁定，防抖行为不变。
        TeleportCooldown stillNear = new TeleportCooldown(10);
        stillNear.record(entityId, 100L);
        stillNear.recordExit(entityId, exitDoor, -1.0, 100L);
        Vector3d hugging = exitDoor.fromLocal(new Vector3d(1.0, 1.0, -0.2));
        stillNear.observePosition(entityId, hugging, 104L);
        assertTrue(stillNear.isBlockedByExitHysteresis(entityId, exitDoor, hugging, 104L),
                "贴着出口门面时仍须拦截");
    }
}
