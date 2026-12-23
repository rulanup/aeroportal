package com.aeroportal.client;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelAccessor;
import net.neoforged.bus.api.BusBuilder;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.event.level.LevelEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 订阅时机的单元测试。
 *
 * <p>同时通过真实事件总线验证客户端世界生命周期会清理实际的远端缓存。
 */
class ClientPortalSubscriptionTest {

    private static final UUID GATE_A = UUID.fromString("00000000-0000-0000-0000-00000000000a");
    private static final UUID GATE_B = UUID.fromString("00000000-0000-0000-0000-00000000000b");
    private static final UUID GATE_C = UUID.fromString("00000000-0000-0000-0000-00000000000c");
    private static IEventBus events;

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        events = BusBuilder.builder().build();
        events.register(ClientPortalSubscription.class);
    }

    @BeforeEach
    @AfterEach
    void clearLifecycleState() throws ReflectiveOperationException {
        RemoteChunkStorage.clear();
        RemoteBlockUpdates.reset();
        RemoteTerrainCache.clear();
        RemoteDimensionStateCache.clear();
        RemoteTerrainRenderer.reset();
        subscriptionField("previousIds").set(null, Set.of());
        subscribedIds().clear();
    }

    @Test
    void replacingClientWorldDoesNotCarryOverLowFpsFromPreviousWorld() throws ReflectiveOperationException {
        Field field = PortalRenderHook.class.getDeclaredField("ADAPTIVE_RECURSION");
        field.setAccessible(true);
        var controller = (AdaptiveRecursionController) field.get(null);
        try {
            for (int i = 0; i < 30; i++) controller.sample(4, 3, 8);
            assertEquals(1, controller.currentDepth());
            events.post(new LevelEvent.Unload(level(false)));
            assertEquals(1, controller.sample(4, 30, 8), "Server level unload cannot change the client view");
            events.post(new LevelEvent.Unload(level(true)));
            assertEquals(4, controller.sample(4, 30, 8), "The new level must start with its configured depth");
        } finally {
            controller.reset();
        }
    }

    @Test
    void clientLevelChangeDiscardsBlockDeltasWaitingForThePreviousSnapshot() {
        RemoteBlockUpdates.apply(Level.NETHER, 2, 70, 2, 1);
        events.post(new LevelEvent.Unload(level(false)));
        assertEquals(1, RemoteBlockUpdates.pendingCount());
        events.post(new LevelEvent.Unload(level(true)));
        assertEquals(0, RemoteBlockUpdates.pendingCount());
    }

    @Test
    void clientWorldUnloadClearsRemoteCachesAndSubscriptionHistory() throws ReflectiveOperationException {
        RemoteChunkMesh oldLocalMesh = populateRemoteCaches();
        rememberSubscriptions();

        events.post(new LevelEvent.Unload(level(true)));

        assertRemoteCachesCleared(oldLocalMesh);
        assertTrue(previousIds().isEmpty());
        assertTrue(subscribedIds().isEmpty());
    }

    @Test
    void integratedServerWorldUnloadPreservesClientCachesAndSubscriptionHistory()
            throws ReflectiveOperationException {
        RemoteChunkMesh oldLocalMesh = populateRemoteCaches();
        RemoteChunkData oldChunk = RemoteChunkStorage.get(Level.NETHER, 0, 0);
        RemoteDimensionState oldState = RemoteDimensionStateCache.get(Level.NETHER);
        rememberSubscriptions();

        events.post(new LevelEvent.Unload(level(false)));

        assertEquals(2, RemoteChunkStorage.size());
        assertEquals(2, RemoteTerrainCache.size());
        assertSame(oldChunk, RemoteChunkStorage.get(Level.NETHER, 0, 0));
        assertSame(oldState, RemoteDimensionStateCache.get(Level.NETHER));
        assertEquals(2, RemoteMeshCache.size());
        assertSame(oldLocalMesh, localMesh());
        assertEquals(Set.of(GATE_A), previousIds());
        assertEquals(Set.of(GATE_A, GATE_B), subscribedIds());
    }

    @Test
    void logoutClearsTheSameRemoteCachesAndSubscriptionHistory() throws ReflectiveOperationException {
        RemoteChunkMesh oldLocalMesh = populateRemoteCaches();
        rememberSubscriptions();

        events.post(new ClientPlayerNetworkEvent.LoggingOut(null, null, null));

        assertRemoteCachesCleared(oldLocalMesh);
        assertTrue(previousIds().isEmpty());
        assertTrue(subscribedIds().isEmpty());
    }

    @Test
    void subscriptionResetPreservesFreshDataReceivedAfterWorldReplacement()
            throws ReflectiveOperationException {
        populateRemoteCaches();
        events.post(new LevelEvent.Unload(level(true)));
        RemoteChunkMesh freshLocalMesh = populateRemoteCaches();
        RemoteChunkData freshChunk = RemoteChunkStorage.get(Level.NETHER, 0, 0);
        RemoteDimensionState freshState = RemoteDimensionStateCache.get(Level.NETHER);
        rememberSubscriptions();

        // Tick 的无门/无玩家分支只重置订阅；新世界的流式数据可能先于门列表到达。
        var reset = ClientPortalSubscription.class.getDeclaredMethod("reset");
        reset.setAccessible(true);
        reset.invoke(null);

        assertSame(freshChunk, RemoteChunkStorage.get(Level.NETHER, 0, 0));
        assertSame(freshState, RemoteDimensionStateCache.get(Level.NETHER));
        assertEquals(2, RemoteMeshCache.size());
        assertSame(freshLocalMesh, localMesh());
        assertTrue(previousIds().isEmpty());
        assertTrue(subscribedIds().isEmpty());
    }

    private static RemoteChunkMesh populateRemoteCaches() {
        RemoteMeshCache.beginFrame();
        for (ResourceKey<Level> dimension : List.of(Level.OVERWORLD, Level.NETHER)) {
            RemoteDimensionStateCache.put(new RemoteDimensionState(dimension, 0, 16,
                    dimension.location(), ResourceLocation.withDefaultNamespace("overworld"),
                    true, false, false, 0.0F, 10L, 10L, 0.0F, 0.0F));
            // 空气区块仍会生成真实 CPU 网格缓存项，不需要模型、Minecraft 实例或 GL 上下文。
            RemoteChunkStorage.put(dimension, 0, 0, new CompoundTag());
            RemoteTerrainCache.put(new com.aeroportal.net.PortalTerrainPayload(
                    dimension.location().toString(), 0, 0, 0, 1, new byte[]{1}));
            RemoteMeshCache.meshFor(dimension, RemoteChunkStorage.get(dimension, 0, 0),
                    null, 0, 16, null, 0, 0, 0);
        }
        assertEquals(2, RemoteChunkStorage.size());
        assertEquals(2, RemoteMeshCache.size());
        return localMesh();
    }

    private static RemoteChunkMesh localMesh() {
        return RemoteMeshCache.localMeshFor(Level.NETHER, 0, 0, null,
                0, 0, null, 0, 0, 0, 10L);
    }

    private static void assertRemoteCachesCleared(RemoteChunkMesh oldLocalMesh) {
        assertEquals(0, RemoteChunkStorage.size(), "world teardown must discard remote chunks");
        assertEquals(0, RemoteTerrainCache.size(), "world teardown must discard legacy terrain too");
        assertNull(RemoteDimensionStateCache.get(Level.OVERWORLD));
        assertNull(RemoteDimensionStateCache.get(Level.NETHER));
        assertEquals(0, RemoteMeshCache.size(), "world teardown must discard streamed meshes");
        assertNotSame(oldLocalMesh, localMesh(), "world teardown must discard local meshes too");
    }

    private static LevelAccessor level(boolean clientSide) {
        // 只替代庞大的世界接口；被测事件、缓存写入/读取/清理和网格烘焙全部使用真实实现。
        return (LevelAccessor) Proxy.newProxyInstance(LevelAccessor.class.getClassLoader(),
                new Class<?>[]{LevelAccessor.class}, (proxy, method, args) -> {
                    if (method.getName().equals("isClientSide")) {
                        return clientSide;
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
    }

    private static void rememberSubscriptions() throws ReflectiveOperationException {
        subscriptionField("previousIds").set(null, Set.of(GATE_A));
        subscribedIds().addAll(Set.of(GATE_A, GATE_B));
    }

    private static Field subscriptionField(String name) throws NoSuchFieldException {
        Field field = ClientPortalSubscription.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    @SuppressWarnings("unchecked")
    private static Set<UUID> previousIds() throws ReflectiveOperationException {
        return (Set<UUID>) subscriptionField("previousIds").get(null);
    }

    @SuppressWarnings("unchecked")
    private static Set<UUID> subscribedIds() throws ReflectiveOperationException {
        return (Set<UUID>) subscriptionField("subscribedIds").get(null);
    }

    @Test
    void emptyToSinglePortalSubscribes() {
        // 首次同步到一扇门：必须返回它，否则普通玩家永远拿不到目标侧数据
        List<UUID> fresh = ClientPortalSubscription.newIds(Set.of(), List.of(GATE_A));
        assertEquals(List.of(GATE_A), fresh);
    }

    @Test
    void samePortalIsNotResubscribed() {
        // 同一扇门持续存在：不返回，避免每 tick 刷包
        List<UUID> fresh = ClientPortalSubscription.newIds(Set.of(GATE_A), List.of(GATE_A));
        assertTrue(fresh.isEmpty(), "同一扇门不应重复订阅，实际: " + fresh);
    }

    @Test
    void onlyTheAddedPortalIsReturned() {
        // 已有一扇，又来一扇：只订阅新的那扇
        List<UUID> fresh = ClientPortalSubscription.newIds(Set.of(GATE_A), List.of(GATE_A, GATE_B));
        assertEquals(List.of(GATE_B), fresh);
    }

    @Test
    void removedPortalIsNotReturned() {
        // 门被删除（服务端全量同步后消失）：当前集合里没有它，不该订阅；
        // 也不能因为"上一帧有、这一帧没有"就误发
        List<UUID> fresh = ClientPortalSubscription.newIds(Set.of(GATE_A, GATE_B), List.of(GATE_A));
        assertTrue(fresh.isEmpty(), "删掉的门不应被订阅，实际: " + fresh);
        // 反过来：全删光（空集合）也必须是空的
        assertTrue(ClientPortalSubscription.newIds(Set.of(GATE_A), List.of()).isEmpty());
    }

    @Test
    void currentOrderIsPreservedAndDuplicatesCollapse() {
        // 同一帧里出现重复 id（理论上不该有）只算一条；顺序按当前列表，便于日志比对
        List<UUID> fresh = ClientPortalSubscription.newIds(Set.of(), List.of(GATE_B, GATE_A, GATE_B));
        assertEquals(List.of(GATE_B, GATE_A), fresh);
    }

    @Test
    void nullInputsAreTolerated() {
        // tick 里任何一处 NPE 都会打断整帧；纯函数对 null 宽容，行为退化为"没有新门"
        assertTrue(ClientPortalSubscription.newIds(null, null).isEmpty());
        assertTrue(ClientPortalSubscription.newIds(null, List.of()).isEmpty());
        assertEquals(List.of(GATE_C), ClientPortalSubscription.newIds(null, List.of(GATE_C)));
    }
}
