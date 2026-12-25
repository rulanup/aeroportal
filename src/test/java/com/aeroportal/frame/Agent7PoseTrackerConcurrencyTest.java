package com.aeroportal.frame;

import com.aeroportal.portal.FrameVelocity;
import com.aeroportal.portal.Pose;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.joml.Quaterniond;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * {@link PoseDiffVelocityTracker} 实例级并发安全与容量裁剪不变量测试（纯无头 JUnit，不启动 Minecraft）。
 */
class Agent7PoseTrackerConcurrencyTest {

    private static Pose pose(double x, double y, double z, double yawRad) {
        return new Pose(new Vector3d(x, y, z), new Quaterniond().rotateY(yawRad));
    }

    @Test
    void concurrentObserveForgetPruneAndLastKnownDoNotCorruptMapsOrDeadlock() throws Exception {
        final int capacityCap = 48;
        final PoseDiffVelocityTracker tracker = new PoseDiffVelocityTracker(capacityCap);
        final UUID[] ids = new UUID[64];
        for (int i = 0; i < ids.length; i++) {
            ids[i] = new UUID(0xA7L, i + 1);
        }

        int threadCount = 6; // 4 writers + 2 cleaner/readers
        ExecutorService pool = Executors.newFixedThreadPool(threadCount);
        CountDownLatch ready = new CountDownLatch(threadCount);
        CountDownLatch start = new CountDownLatch(1);
        ConcurrentLinkedQueue<Throwable> failures = new ConcurrentLinkedQueue<>();
        AtomicLong tickCounter = new AtomicLong(1L);
        List<Future<?>> futures = new ArrayList<>();

        try {
            for (int t = 0; t < 4; t++) {
                final int writerIndex = t;
                futures.add(pool.submit((Runnable) () -> {
                    ready.countDown();
                    try {
                        if (!start.await(5, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("start latch timed out");
                        }
                        for (int i = 0; i < 6_000; i++) {
                            UUID id = ids[(i * 7 + writerIndex * 13) & 63];
                            long tick = tickCounter.getAndIncrement();
                            double offset = (i % 17) * 0.25;
                            tracker.observe(id, pose(offset, 64.0 + writerIndex, -offset, i * 0.01), tick);
                            if ((i & 511) == 511) {
                                // 容量始终在 [24, 48] 之间，绝不超过初始上限
                                tracker.prune(24 + ((i >> 9) & 23));
                            }
                        }
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        failures.add(ie);
                        throw new IllegalStateException(ie);
                    } catch (Throwable err) {
                        failures.add(err);
                        if (err instanceof RuntimeException re) throw re;
                        if (err instanceof Error e) throw e;
                        throw new AssertionError(err);
                    }
                }));
            }
            for (int r = 0; r < 2; r++) {
                final int readerIndex = r;
                futures.add(pool.submit((Runnable) () -> {
                    ready.countDown();
                    try {
                        if (!start.await(5, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("start latch timed out");
                        }
                        for (int i = 0; i < 5_000; i++) {
                            UUID id = ids[(i * 11 + readerIndex * 5) & 63];
                            if ((i & 63) == 0) {
                                tracker.forget(id);
                            } else if ((i & 1023) == 1023) {
                                tracker.prune(capacityCap);
                            } else {
                                FrameVelocity v = tracker.lastKnown(id);
                                assertNotNull(v);
                                assertTrue(v.linear().isFinite() && v.angular().isFinite() && v.center().isFinite(),
                                        "并发读取到非有限速度场");
                            }
                        }
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        failures.add(ie);
                        throw new IllegalStateException(ie);
                    } catch (Throwable err) {
                        failures.add(err);
                        if (err instanceof RuntimeException re) throw re;
                        if (err instanceof Error e) throw e;
                        throw new AssertionError(err);
                    }
                }));
            }

            assertTrue(ready.await(5, TimeUnit.SECONDS), "所有线程必须在 5 秒内就绪");
            start.countDown();
            for (Future<?> f : futures) {
                try {
                    f.get(10, TimeUnit.SECONDS);
                } catch (Exception e) {
                    Throwable cause = e.getCause() != null ? e.getCause() : e;
                    fail("并发线程执行失败: " + cause, cause);
                }
            }
            assertTrue(failures.isEmpty(), "并发队列收集到异常: " + failures);
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS), "线程池必须在 5 秒内终止（无死锁）");
        }

        // 收敛一次 prune 后检查内部 Map 结构一致（在实例监视器下读取，与 synchronized 方法互斥）
        tracker.prune(capacityCap);
        synchronized (tracker) {
            Field samplesField = PoseDiffVelocityTracker.class.getDeclaredField("samples");
            samplesField.setAccessible(true);
            Field velField = PoseDiffVelocityTracker.class.getDeclaredField("lastVelocity");
            velField.setAccessible(true);
            Map<?, ?> samples = (Map<?, ?>) samplesField.get(tracker);
            Map<?, ?> lastVelocity = (Map<?, ?>) velField.get(tracker);

            assertTrue(samples.size() <= capacityCap,
                    "samples 大小不得超过容量上限，实际 " + samples.size());
            for (Map.Entry<?, ?> entry : samples.entrySet()) {
                assertNotNull(entry.getKey());
                assertNotNull(entry.getValue());
            }
            for (Object key : lastVelocity.keySet()) {
                assertTrue(samples.containsKey(key),
                        "prune 收敛后 lastVelocity 不应残留 samples 中已不存在的参考系键");
            }
        }
    }

    @Test
    void trimAndPruneRespectZeroCapacityAndEvictedVelocityCleanup() {
        // maxEntries = 0：不保留任何基准样本，连续 observe 均按首次采样返回 ZERO
        PoseDiffVelocityTracker zeroCap = new PoseDiffVelocityTracker(0);
        UUID id = new UUID(7, 7);
        assertEquals(0.0, zeroCap.observe(id, pose(0, 64, 0, 0), 10L).linear().length(), 0.0);
        assertEquals(0.0, zeroCap.observe(id, pose(5, 64, 0, 0), 11L).linear().length(), 0.0,
                "容量为 0 时不保留基准样本，第二次也不应算出位移速度");
        // prune 扩容后 lastKnown 仍为零（被淘汰键不残留 lastVelocity）
        zeroCap.prune(4);
        assertEquals(0.0, zeroCap.lastKnown(id).linear().length(), 0.0);
        zeroCap.prune(-10); // 负数容量按 0 处理，不抛异常

        // 正常容量下 prune 淘汰的参考系立即清除其 lastKnown 速度，保留的参考系不受影响
        PoseDiffVelocityTracker normal = new PoseDiffVelocityTracker(3);
        UUID a = new UUID(1, 1), b = new UUID(2, 2), c = new UUID(3, 3);
        normal.observe(a, pose(0, 0, 0, 0), 1L);
        normal.observe(b, pose(0, 0, 0, 0), 1L);
        normal.observe(c, pose(0, 0, 0, 0), 1L);
        assertEquals(2.0, normal.observe(a, pose(2, 0, 0, 0), 2L).linear().x, 1e-12);
        assertEquals(2.0, normal.lastKnown(a).linear().x, 1e-12);
        // LRU 顺序在 observe(a, tick=2) 后为 [b, c, a] -> prune(2) 确定性淘汰队首 b，保留 c 与 a
        normal.prune(2);
        assertEquals(0.0, normal.lastKnown(b).linear().length(), 0.0, "被淘汰的 b 不应残留 lastKnown 速度");
        assertEquals(2.0, normal.lastKnown(a).linear().x, 1e-12, "保留的 a 的 lastKnown 速度不应被误清");
        // 继续采样所有 id 验证不超过容量且不抛异常
        normal.observe(a, pose(4, 0, 0, 0), 3L);
        normal.observe(b, pose(4, 0, 0, 0), 3L);
        normal.observe(c, pose(4, 0, 0, 0), 3L);
        assertNotNull(normal.lastKnown(a));
        assertNotNull(normal.lastKnown(b));
        assertNotNull(normal.lastKnown(c));
        normal.clear();
        assertEquals(0.0, normal.lastKnown(a).linear().length(), 0.0, "clear 后 lastKnown 归零");
    }
}
