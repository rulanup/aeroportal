package com.aeroportal.client;

import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalLink;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import org.joml.Vector3d;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ClientPortalCache 不可变快照与原子替换的无头回归测试。
 * 不启动 Minecraft、不调用 GL；通过公开 API 直接驱动缓存读写。
 */
@ResourceLock("ClientPortalCache")
class Agent4ClientPortalCacheAtomicTest {

    private static final ResourceKey<Level> OVERWORLD =
            ResourceKey.create(Registries.DIMENSION, ResourceLocation.withDefaultNamespace("overworld"));

    @BeforeEach
    @AfterEach
    void resetCache() {
        ClientPortalCache.disconnect();
    }

    private static PortalLink link(long tag, double x) {
        UUID id = new UUID(0xA4L, tag);
        PortalEndpoint a = PortalEndpoint.world(new Vector3d(x, 64, 0),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2.0, 3.0);
        PortalEndpoint b = PortalEndpoint.world(new Vector3d(x + 40.0, 64, 0),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2.0, 3.0);
        return PortalLink.of(id, a, b, OVERWORLD, OVERWORLD);
    }

    private static void assertUnmodifiable(List<PortalLink> list, PortalLink sample) {
        assertThrows(UnsupportedOperationException.class, () -> list.add(sample));
        assertThrows(UnsupportedOperationException.class, () -> list.remove(0));
        assertThrows(UnsupportedOperationException.class, list::clear);
        assertThrows(UnsupportedOperationException.class, () -> list.set(0, sample));
    }

    @Test
    void linksReturnsImmutableCombinedSnapshotsAndOldSnapshotsSurviveLaterWrites() {
        PortalLink a = link(1L, 0), b = link(2L, 10), local = link(3L, 20), extra = link(4L, 30);

        ClientPortalCache.setSynced(List.of(a, b));
        List<PortalLink> syncedOnly = ClientPortalCache.links();
        assertEquals(List.of(a, b), syncedOnly);
        assertUnmodifiable(syncedOnly, extra);

        ClientPortalCache.addLocal(local);
        List<PortalLink> withLocal = ClientPortalCache.links();
        assertEquals(List.of(a, b, local), withLocal);
        assertUnmodifiable(withLocal, extra);
        // 旧快照不被后续写入改写：immutable snapshot 语义
        assertEquals(List.of(a, b), syncedOnly);

        ClientPortalCache.addLocal(extra);
        assertEquals(List.of(a, b, local), withLocal);
        assertEquals(List.of(a, b, local, extra), ClientPortalCache.links());

        ClientPortalCache.clearLocal();
        assertEquals(List.of(a, b), ClientPortalCache.links());
        // 再补一次纯 synced 不可修改断言
        assertUnmodifiable(ClientPortalCache.links(), extra);
    }

    @Test
    void setSyncedSkipsAssignmentAndRefreshWhenContentIsValueEqual() {
        PortalLink a = link(11L, 0), b = link(12L, 10);
        ClientPortalCache.setSynced(List.of(a, b));
        List<PortalLink> first = ClientPortalCache.links();

        // 不同 PortalLink 实例、字段值相等（record equals）→ 幂等跳过
        PortalLink aCopy = new PortalLink(a.id(), a.pairId(), a.a(), a.b(), a.dimA(), a.dimB());
        PortalLink bCopy = new PortalLink(b.id(), b.pairId(), b.a(), b.b(), b.dimA(), b.dimB());
        assertNotSame(a, aCopy);
        assertEquals(a, aCopy);

        ClientPortalCache.setSynced(List.of(aCopy, bCopy));
        assertSame(first, ClientPortalCache.links(), "内容相等时应保留原不可变列表引用");

        PortalLink c = link(13L, 50);
        ClientPortalCache.setSynced(List.of(c));
        assertEquals(List.of(c), ClientPortalCache.links());
        assertEquals(List.of(a, b), first, "替换列表后旧快照仍保持原内容");
        assertNotSame(first, ClientPortalCache.links());
    }

    @Test
    void removeSyncedCountsAndDisconnectIdempotenceMatchOriginalContract() {
        PortalLink a = link(21L, 0), b = link(22L, 10), local = link(23L, 20);
        assertEquals(0, ClientPortalCache.removeSynced(null));
        assertEquals(0, ClientPortalCache.removeSynced(List.of()));

        ClientPortalCache.setSynced(List.of(a, b));
        ClientPortalCache.addLocal(local);
        assertEquals(0, ClientPortalCache.removeSynced(Set.of(UUID.randomUUID())), "无匹配 id 返回 0");

        List<PortalLink> beforeRemove = ClientPortalCache.links();
        assertEquals(1, ClientPortalCache.removeSynced(Set.of(a.id())));
        assertEquals(List.of(b, local), ClientPortalCache.links());
        List<PortalLink> afterRemove = ClientPortalCache.links();
        assertNotSame(beforeRemove, afterRemove);
        assertEquals(0, ClientPortalCache.removeSynced(Set.of(a.id())), "重复移除同一 id 幂等返回 0");
        assertSame(afterRemove, ClientPortalCache.links(), "0 条移除不改列表引用");

        ClientPortalCache.clearLocal();
        List<PortalLink> noLocal = ClientPortalCache.links();
        ClientPortalCache.clearLocal();
        assertSame(noLocal, ClientPortalCache.links(), "local 已空时 clearLocal 幂等");

        ClientPortalCache.disconnect();
        assertEquals(0, ClientPortalCache.syncedCount());
        assertTrue(ClientPortalCache.links().isEmpty());
        assertEquals(List.of(b, local), afterRemove, "旧快照不受 disconnect 影响");
    }

    @Test
    void concurrentReadersNeverObserveHalfClearedOrMixedLists() throws Exception {
        PortalLink a = link(31L, 0), b = link(32L, 10), c = link(33L, 20), local = link(34L, 30);
        List<PortalLink> sync1 = List.of(a, b), sync2 = List.of(c), sync3 = List.of(a, b, c), sync4 = List.of();
        List<PortalLink> exp1 = List.of(a, b, local), exp2 = List.of(c, local),
                exp3 = List.of(a, b, c, local), exp4 = List.of(local);

        ClientPortalCache.setSynced(sync1);
        ClientPortalCache.addLocal(local);

        AtomicBoolean done = new AtomicBoolean(false);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        long deadline = System.nanoTime() + 5_000_000_000L;
        Thread reader = new Thread(() -> {
            try {
                while (!done.get() && System.nanoTime() < deadline) {
                    List<PortalLink> view = ClientPortalCache.links();
                    boolean ok = view.equals(exp1) || view.equals(exp2) || view.equals(exp3) || view.equals(exp4);
                    if (!ok) {
                        throw new AssertionError("读到非完整发布快照（半空或撕裂列表）: " + view);
                    }
                    for (PortalLink link : view) {
                        if (link == null) throw new AssertionError("快照中出现 null 元素");
                    }
                }
            } catch (Throwable t) {
                failure.compareAndSet(null, t);
            }
        }, "agent4-cache-reader");
        reader.setDaemon(true);
        reader.start();

        try {
            for (int i = 0; i < 2_000; i++) {
                ClientPortalCache.setSynced(sync2);
                ClientPortalCache.setSynced(sync3);
                ClientPortalCache.setSynced(sync4);
                ClientPortalCache.setSynced(sync1);
            }
        } finally {
            done.set(true);
            reader.join(10_000L);
        }
        assertFalse(reader.isAlive(), "读者线程应在限期内退出");
        if (failure.get() != null) {
            throw new AssertionError("读者线程断言失败", failure.get());
        }
    }

    @Test
    void concurrentLocalAppendsAndSyncedWritesDoNotLoseUpdates() throws Exception {
        PortalLink s1 = link(41L, 0), s2 = link(42L, 40);
        List<PortalLink> localLinks = new ArrayList<>();
        for (int i = 0; i < 200; i++) localLinks.add(link(1000L + i, 100 + i * 5));

        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread localWriter = new Thread(() -> {
            try {
                for (PortalLink l : localLinks) ClientPortalCache.addLocal(l);
            } catch (Throwable t) {
                failure.compareAndSet(null, t);
            }
        }, "agent4-local-writer");
        Thread syncWriter = new Thread(() -> {
            try {
                for (int i = 0; i < 300; i++) {
                    ClientPortalCache.setSynced(i % 2 == 0 ? List.of(s1, s2) : List.of(s2));
                }
                ClientPortalCache.setSynced(List.of(s1));
            } catch (Throwable t) {
                failure.compareAndSet(null, t);
            }
        }, "agent4-sync-writer");
        localWriter.setDaemon(true);
        syncWriter.setDaemon(true);
        localWriter.start();
        syncWriter.start();
        localWriter.join(10_000L);
        syncWriter.join(10_000L);

        assertFalse(localWriter.isAlive());
        assertFalse(syncWriter.isAlive());
        if (failure.get() != null) {
            throw new AssertionError("写线程执行失败", failure.get());
        }

        List<PortalLink> expected = new ArrayList<>();
        expected.add(s1);
        expected.addAll(localLinks);
        assertEquals(expected, ClientPortalCache.links(), "并发 local 追加与 synced 替换不得丢失 local 更新");
        assertEquals(1, ClientPortalCache.syncedCount());
    }
}
