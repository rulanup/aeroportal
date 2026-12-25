package com.aeroportal.compat.iris;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Pure policy tests for IrisPipelines slot leasing and creation failure backoff. Never touches GL/Iris/Minecraft. */
class Agent2IrisSlotPolicyTest {

    private static final String PROG = "minecraft:overworld";

    @Test
    void outerSameDimensionLinksGetDedicatedSlotsAndNeverResetWhenAlternating() {
        var policy = new IrisPipelines.SlotLeasePolicy(4);
        Object pathA = List.of("linkA");
        Object pathB = List.of("linkB");

        var a1 = policy.acquire(PROG, 1, pathA, 0, 0, 0, 1L, true);
        assertTrue(a1.slotIndex() >= 0);
        assertTrue(a1.createPipeline());
        assertTrue(a1.resetHistory(), "first bind may initialize history");
        int slotA = a1.slotIndex();
        policy.release(slotA);

        var b1 = policy.acquire(PROG, 1, pathB, 20, 0, 0, 1L, true);
        assertTrue(b1.slotIndex() >= 0);
        assertNotEquals(slotA, b1.slotIndex(), "two different outer links must get distinct slots when pool has room");
        int slotB = b1.slotIndex();
        policy.release(slotB);

        for (long frame = 2; frame <= 40; frame++) {
            var a = policy.acquire(PROG, 1, pathA, 0, 0, 0, frame, true);
            assertEquals(slotA, a.slotIndex());
            assertFalse(a.createPipeline(), "cached outer slot must not recreate pipeline");
            assertFalse(a.resetHistory(), "link A alternating with link B on its own slot must keep TAA history");
            policy.release(a.slotIndex());

            var b = policy.acquire(PROG, 1, pathB, 20, 0, 0, frame, true);
            assertEquals(slotB, b.slotIndex());
            assertFalse(b.createPipeline());
            assertFalse(b.resetHistory(), "link B alternating with link A on its own slot must keep TAA history");
            policy.release(b.slotIndex());
            assertTrue(policy.size() <= 4);
        }
    }

    @Test
    void continuityResetOnlyOnDiscontinuityOwnershipChangeOrLargeJump() {
        var policy = new IrisPipelines.SlotLeasePolicy(4);
        Object path = List.of("linkA");

        var first = policy.acquire(PROG, 1, path, 10, 64, 10, 10L, true);
        assertTrue(first.resetHistory());
        policy.release(first.slotIndex());

        // Same frame repeated render with same path/eye is continuous.
        var sameFrame = policy.acquire(PROG, 1, path, 10, 64, 10, 10L, true);
        assertFalse(sameFrame.resetHistory());
        policy.release(sameFrame.slotIndex());

        // Next consecutive frame small movement < 16 blocks: continuous.
        var next = policy.acquire(PROG, 1, path, 15, 64, 10, 11L, true);
        assertFalse(next.resetHistory());
        policy.release(next.slotIndex());

        // > 16 block jump: reset once, then continuous again.
        var jump = policy.acquire(PROG, 1, path, 100, 64, 10, 12L, true);
        assertTrue(jump.resetHistory());
        policy.release(jump.slotIndex());
        var afterJump = policy.acquire(PROG, 1, path, 101, 64, 10, 13L, true);
        assertFalse(afterJump.resetHistory());
        policy.release(afterJump.slotIndex());

        // Skipped frame (gap > 1): reset once.
        var skipped = policy.acquire(PROG, 1, path, 101, 64, 10, 15L, true);
        assertTrue(skipped.resetHistory());
        policy.release(skipped.slotIndex());

        // Path ownership changed on borrowed/reassigned slot: must reset to isolate TAA.
        var otherPath = policy.acquire(PROG, 1, List.of("linkB"), 101, 64, 10, 16L, false);
        assertTrue(otherPath.resetHistory());
        policy.release(otherPath.slotIndex());
    }

    @Test
    void fullPoolLruHandoverResetsNewOwnerOnceAndKeepsOtherOwnersStable() {
        var policy = new IrisPipelines.SlotLeasePolicy(2);
        Object pathA = List.of("A"), pathB = List.of("B"), pathC = List.of("C");

        int slotA = policy.acquire(PROG, 1, pathA, 0, 0, 0, 1L, true).slotIndex();
        policy.release(slotA);
        int slotB = policy.acquire(PROG, 1, pathB, 0, 0, 0, 1L, true).slotIndex();
        policy.release(slotB);

        // Frame 2: C arrives, pool full of frame-1 slots -> LRU evicts A (older lastOrder) onto same program pipeline.
        var c1 = policy.acquire(PROG, 1, pathC, 5, 0, 0, 2L, true);
        assertEquals(slotA, c1.slotIndex(), "LRU should hand over A's slot");
        assertFalse(c1.createPipeline(), "same programKey must reuse physical pipeline without recompiling");
        assertTrue(c1.reassignLease());
        assertTrue(c1.resetHistory(), "new lease on handed-over slot must reset history once");
        policy.release(c1.slotIndex());

        // B still owns its untouched slot and its history from frame 1 is continuous on frame 2.
        var b2 = policy.acquire(PROG, 1, pathB, 0, 0, 0, 2L, true);
        assertEquals(slotB, b2.slotIndex());
        assertFalse(b2.resetHistory());
        policy.release(b2.slotIndex());

        // Frame 3: C on its now-assigned lease slot does not reset again.
        var c2 = policy.acquire(PROG, 1, pathC, 5, 0, 0, 3L, true);
        assertEquals(c1.slotIndex(), c2.slotIndex());
        assertFalse(c2.resetHistory(), "new owner resets once then stays stable");
        policy.release(c2.slotIndex());
    }

    @Test
    void budgetExhaustedBorrowsCompatiblePhysicalSlotWithoutStealingLeaseOrCreating() {
        var policy = new IrisPipelines.SlotLeasePolicy(2);
        int slotA = policy.acquire(PROG, 1, List.of("A"), 0, 0, 0, 1L, true).slotIndex();
        policy.release(slotA);
        int slotB = policy.acquire(PROG, 1, List.of("B"), 0, 0, 0, 1L, true).slotIndex();
        policy.release(slotB);

        // Mark both slots as already used on frame 2 and closed.
        policy.release(policy.acquire(PROG, 1, List.of("A"), 0, 0, 0, 2L, true).slotIndex());
        policy.release(policy.acquire(PROG, 1, List.of("B"), 0, 0, 0, 2L, true).slotIndex());

        // New link C with no creation budget left borrows an existing compatible pipeline (no creation, no lease theft).
        var borrow = policy.acquire(PROG, 1, List.of("C"), 0, 0, 0, 2L, false);
        assertTrue(borrow.slotIndex() >= 0);
        assertFalse(borrow.createPipeline(), "budget exhausted must never plan new pipeline creation");
        assertFalse(borrow.reassignLease(), "temporary borrow must not overwrite pinned lease");
        assertTrue(borrow.resetHistory());
        policy.release(borrow.slotIndex());

        assertEquals(slotA, policy.findLeaseIndex(1, PROG, List.of("A")), "A lease must not be stolen by borrow");
        assertEquals(slotB, policy.findLeaseIndex(1, PROG, List.of("B")), "B lease must not be stolen by borrow");
        assertEquals(2, policy.size());

        // Different programKey with no compatible built pipeline and no creation budget -> cleanly unavailable.
        var throttled = policy.acquire("minecraft:nether", 1, List.of("N"), 0, 0, 0, 2L, false);
        assertEquals(-1, throttled.slotIndex());
        assertEquals("throttled", throttled.unavailableReason());
    }

    @Test
    void activeSlotsAreNeverStolenAndCapacityIsHardBounded() {
        var policy = new IrisPipelines.SlotLeasePolicy(4);
        List<Integer> open = new ArrayList<>();
        Set<Integer> seen = new HashSet<>();
        for (int depth = 1; depth <= 4; depth++) {
            var p = policy.acquire(PROG, depth, List.of("root", "d" + depth), 0, 0, 0, 1L, true);
            assertTrue(p.slotIndex() >= 0);
            assertTrue(seen.add(p.slotIndex()), "two simultaneously active scopes must never share a physical slot");
            open.add(p.slotIndex());
        }
        assertEquals(4, policy.size());
        assertEquals(4, policy.activeCount());

        var fifth = policy.acquire(PROG, 5, List.of("root", "d5"), 0, 0, 0, 1L, true);
        assertEquals(-1, fifth.slotIndex(), "5th nested view while all 4 slots active must be deferred, never steal active slot");
        assertEquals(4, policy.activeCount());

        // Close LIFO like nested scopes.
        for (int i = open.size() - 1; i >= 0; i--) policy.release(open.get(i));
        assertEquals(0, policy.activeCount());
    }

    @Test
    void idleRetirementOnlyAfterIdleFramesAndSkipsActiveEntries() {
        var policy = new IrisPipelines.SlotLeasePolicy(4);
        int s1 = policy.acquire(PROG, 1, List.of("A"), 0, 0, 0, 100L, true).slotIndex();
        policy.release(s1);
        int s2 = policy.acquire(PROG, 1, List.of("B"), 0, 0, 0, 100L, true).slotIndex(); // keep active
        policy.release(policy.acquire(PROG, 1, List.of("C"), 0, 0, 0, 100L, true).slotIndex());

        assertTrue(policy.retireIdle(100L + 2399L, 2400L).isEmpty(), "idle shorter than window must not retire");
        // Keep s2 active while others cross threshold.
        List<Integer> retired = policy.retireIdle(100L + 2400L, 2400L);
        assertEquals(2, retired.size());
        assertTrue(retired.contains(s1));
        assertFalse(retired.contains(s2));
        assertEquals(1, policy.size());
        assertEquals(1, policy.activeCount());
        policy.release(s2);
    }

    @Test
    void randomizedInterleavingsNeverExceedCapacityOrDoubleBookActiveSlots() {
        var policy = new IrisPipelines.SlotLeasePolicy(4);
        Random random = new Random(20261224L);
        List<Integer> openStack = new ArrayList<>();
        for (int step = 0; step < 6000; step++) {
            if (!openStack.isEmpty() && (openStack.size() >= 4 || random.nextInt(3) == 0)) {
                int closeIdx = random.nextBoolean() ? openStack.size() - 1 : random.nextInt(openStack.size());
                policy.release(openStack.remove(closeIdx));
            } else {
                int depth = 1 + random.nextInt(5);
                Object path = List.of("root" + (depth == 1 ? random.nextInt(8) : 0), "p" + random.nextInt(16));
                String prog = random.nextInt(4) == 0 ? "nether" : PROG;
                boolean allowCreate = random.nextBoolean();
                var p = policy.acquire(prog, depth, path, 0, 0, 0, 100L + step, allowCreate);
                if (p.slotIndex() >= 0) {
                    assertFalse(openStack.contains(p.slotIndex()), "policy returned an already-active slot");
                    assertTrue(p.slotIndex() < 4);
                    openStack.add(p.slotIndex());
                } else {
                    assertEquals(-1, p.slotIndex());
                    assertFalse(p.createPipeline());
                }
            }
            assertTrue(policy.size() <= 4, "slot count exceeded hard cap");
            assertEquals(openStack.size(), policy.activeCount());
            for (Integer idx : openStack) assertTrue(policy.isActive(idx));
        }
    }

    @Test
    void failedPassInvalidatesContinuityWithoutForcingPipelineRecreation() {
        var policy = new IrisPipelines.SlotLeasePolicy(4);
        int slot = policy.acquire(PROG, 1, List.of("A"), 10, 64, 10, 1L, true).slotIndex();
        policy.release(slot);
        policy.invalidateContinuity(slot);

        var next = policy.acquire(PROG, 1, List.of("A"), 10, 64, 10, 2L, true);
        assertEquals(slot, next.slotIndex());
        assertFalse(next.createPipeline(), "continuity invalidation must not force recompiling an existing pipeline");
        assertTrue(next.resetHistory(), "after an aborted pass next bind must reset history once");
        policy.release(slot);

        var after = policy.acquire(PROG, 1, List.of("A"), 10, 64, 10, 3L, true);
        assertFalse(after.resetHistory(), "subsequent healthy frame returns to continuous TAA");
        policy.release(slot);
    }

    @Test
    void failureBackoffUsesFiveThirty120SecondLadderThenPausesUntilReset() {
        var backoff = new IrisPipelines.FailureBackoff();
        Object key = "key-1";
        assertTrue(backoff.canAttempt(key, 0L));

        backoff.onFailure(key, 0L); // failure 1 -> 5s delay
        assertEquals(1, backoff.failureCount(key));
        assertFalse(backoff.canAttempt(key, 5_000_000_000L - 1L));
        assertTrue(backoff.canAttempt(key, 5_000_000_000L));

        backoff.onFailure(key, 5_000_000_000L); // failure 2 -> 30s delay
        assertEquals(2, backoff.failureCount(key));
        assertFalse(backoff.canAttempt(key, 35_000_000_000L - 1L));
        assertTrue(backoff.canAttempt(key, 35_000_000_000L));

        backoff.onFailure(key, 35_000_000_000L); // failure 3 -> 120s delay
        assertEquals(3, backoff.failureCount(key));
        assertFalse(backoff.canAttempt(key, 155_000_000_000L - 1L));
        assertTrue(backoff.canAttempt(key, 155_000_000_000L));

        backoff.onFailure(key, 155_000_000_000L); // 3 retries exhausted (4th failure) -> pause until reset
        assertTrue(backoff.isPaused(key));
        assertFalse(backoff.canAttempt(key, 1_000_000_000_000L));

        backoff.onSuccess(key);
        assertFalse(backoff.isPaused(key));
        assertTrue(backoff.canAttempt(key, 0L));

        backoff.onFailure(key, 0L);
        backoff.clear();
        assertTrue(backoff.isEmpty());
        assertTrue(backoff.canAttempt(key, 0L));
    }
}
