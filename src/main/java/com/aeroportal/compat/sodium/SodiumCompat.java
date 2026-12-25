package com.aeroportal.compat.sodium;

import java.util.HashSet;
import java.util.NoSuchElementException;
import java.util.Set;

/** Lightweight flag shared with the client. Resolving this class must never load Sodium. */
public final class SodiumCompat {
    private static SodiumVersion selected = SodiumVersion.ABSENT;

    private SodiumCompat() {}

    static void select(SodiumVersion version) {
        selected = version;
    }

    public static boolean installed() {
        return selected != SodiumVersion.ABSENT;
    }

    public static boolean supported() {
        return selected.supported();
    }

    static boolean modern() {
        return selected == SodiumVersion.MODERN;
    }

    /** Pure-JDK bounded FIFO of section-position keys with deduplication and oldest-first overflow eviction.
     * Lives here (Sodium-free class) so headless JUnit can test it without Sodium on the test runtime classpath. */
    public static final class HintQueue {
        private final long[] ring;
        private final Set<Long> keys = new HashSet<>();
        private final int perFrameLimit;
        private int head;
        private int size;

        public HintQueue(int capacity, int perFrameLimit) {
            if (capacity < 1 || perFrameLimit < 1) throw new IllegalArgumentException("capacity and perFrameLimit must be >= 1");
            this.ring = new long[capacity];
            this.perFrameLimit = perFrameLimit;
        }

        /** Registers a hint once (deduplicated). On full overflow, drops ONLY the oldest unprocessed entry
         * to make room for the newest hint — never clears the whole queue. */
        public void offer(long key) {
            if (keys.contains(key)) return;
            if (size == ring.length) {
                long evicted = ring[head];
                head = (head + 1) % ring.length;
                size--;
                keys.remove(evicted);
            }
            int tail = (head + size) % ring.length;
            ring[tail] = key;
            size++;
            keys.add(key);
        }

        /** Polls the oldest registered hint for this frame's processing attempt. */
        public long poll() {
            if (size == 0) throw new NoSuchElementException("HintQueue empty");
            long key = ring[head];
            head = (head + 1) % ring.length;
            size--;
            keys.remove(key);
            return key;
        }

        /** Returns a hint that could not be submitted right now back to the tail for a later frame. */
        public void requeue(long key) {
            offer(key);
        }

        public int size() { return size; }
        public boolean isEmpty() { return size == 0; }
        public int perFrameLimit() { return perFrameLimit; }

        public void clear() {
            head = 0;
            size = 0;
            keys.clear();
        }
    }
}
