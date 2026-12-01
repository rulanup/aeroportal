package com.aeroportal.teleport;

import java.util.UUID;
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
}
