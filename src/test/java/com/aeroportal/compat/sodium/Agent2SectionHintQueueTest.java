package com.aeroportal.compat.sodium;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Pure JUnit tests for SodiumCompat.HintQueue: FIFO order, dedup, overflow eviction (not wipe), requeue no-loss. */
class Agent2SectionHintQueueTest {

    @Test
    void fifoOrderAndDeduplication() {
        var q = new SodiumCompat.HintQueue(16, 4);
        q.offer(10L);
        q.offer(20L);
        q.offer(10L); // duplicate ignored
        q.offer(30L);
        q.offer(20L); // duplicate ignored
        assertEquals(3, q.size());
        assertEquals(4, q.perFrameLimit());

        List<Long> drained = new ArrayList<>();
        while (!q.isEmpty()) drained.add(q.poll());
        assertEquals(List.of(10L, 20L, 30L), drained);
        assertEquals(0, q.size());
        assertTrue(q.isEmpty());
    }

    @Test
    void overflowEvictsOldestOnlyNeverClearsWholeQueue() {
        var q = new SodiumCompat.HintQueue(8, 3);
        for (long i = 0; i < 20; i++) q.offer(i); // 20 offers into capacity 8
        assertEquals(8, q.size());

        List<Long> drained = new ArrayList<>();
        while (!q.isEmpty()) drained.add(q.poll());
        assertEquals(List.of(12L, 13L, 14L, 15L, 16L, 17L, 18L, 19L), drained,
                "oldest 12 evicted one by one; newest 8 retained (never clear-all)");
    }

    @Test
    void congestedQueueNeverLosesRegisteredHintsWhenRequeued() {
        var q = new SodiumCompat.HintQueue(64, 16);
        boolean[] delivered = new boolean[100];
        int totalExpected = 0;
        for (int i = 0; i < 60; i++) {
            q.offer(1000L + i);
            totalExpected++;
        }

        // Simulate 50 frames where the target Sodium queue is persistently over the safety rail -> every poll requeues.
        for (int frame = 0; frame < 50; frame++) {
            int steps = q.perFrameLimit();
            for (int s = 0; s < steps && !q.isEmpty(); s++) {
                long key = q.poll();
                q.requeue(key); // congested -> must go back, never dropped
            }
            assertEquals(60, q.size(), "requeueing congested hints must conserve all pending hints");
        }

        // Now queue uncongests -> every one of the 60 hints gets delivered exactly once over ceil(60/16)=4 frames.
        int deliveredCount = 0;
        int rounds = 0;
        while (!q.isEmpty() && rounds < 10) {
            int steps = q.perFrameLimit();
            for (int s = 0; s < steps && !q.isEmpty(); s++) {
                long key = q.poll() - 1000L;
                assertTrue(key >= 0 && key < 60);
                assertFalse(delivered[(int) key], "duplicate delivery of key " + key);
                delivered[(int) key] = true;
                deliveredCount++;
            }
            rounds++;
        }
        assertTrue(q.isEmpty(), "all retained hints must eventually drain");
        assertEquals(totalExpected, deliveredCount);
    }

    @Test
    void clearEmptiesCompletelyForLifecycleReset() {
        var q = new SodiumCompat.HintQueue(8, 4);
        q.offer(1L);
        q.offer(2L);
        q.clear();
        assertTrue(q.isEmpty());
        assertEquals(0, q.size());
        q.offer(3L);
        assertEquals(1, q.size());
        assertEquals(3L, q.poll());
    }
}
