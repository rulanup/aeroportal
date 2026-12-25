package com.aeroportal.client;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Random;
import net.minecraft.SharedConstants;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** 纯无头 JUnit：远端存储同内容保留实例、待补更新去重/TTL/卸载清理与网格缓存预算/阴影规则。 */
class Agent3ClientRemoteCacheTest {

    private static final ResourceKey<Level> OVERWORLD =
            ResourceKey.create(Registries.DIMENSION, ResourceLocation.withDefaultNamespace("overworld"));

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @AfterEach
    void clean() {
        RemoteChunkStorage.clear();
        RemoteBlockUpdates.reset();
        RemoteMeshCache.clear();
        RemoteDimensionStateCache.clear();
    }

    @Test
    void identicalSnapshotKeepsInstanceAndLightChangeReplacesInstance() {
        RemoteChunkStorage.put(OVERWORLD, 0, 0, chunkTagWithSkyLight(4));
        RemoteChunkData first = RemoteChunkStorage.get(OVERWORLD, 0, 0);
        assertNotNull(first);
        long revBefore = RemoteChunkStorage.revision();

        RemoteChunkStorage.put(OVERWORLD, 0, 0, chunkTagWithSkyLight(4));
        RemoteChunkData second = RemoteChunkStorage.get(OVERWORLD, 0, 0);
        assertSame(first, second, "内容相同的重复快照必须复用原 RemoteChunkData 实例");
        assertEquals(revBefore, RemoteChunkStorage.revision(), "内容未变不得触发缓存失效 revision");

        RemoteChunkStorage.put(OVERWORLD, 0, 0, chunkTagWithSkyLight(11));
        RemoteChunkData lightChanged = RemoteChunkStorage.get(OVERWORLD, 0, 0);
        assertNotSame(first, lightChanged, "光照变化必须换实例使网格重烘");
        assertEquals(11, lightChanged.skyLightAt(0, 0, 0));
        assertTrue(RemoteChunkStorage.revision() > revBefore);

        CompoundTag blockChanged = chunkTagWithSkyLight(11);
        blockChanged.getList("sections", Tag.TAG_COMPOUND).getCompound(0)
                .getCompound("block_states").getList("palette", Tag.TAG_COMPOUND)
                .getCompound(0).putString("Name", "minecraft:dirt");
        RemoteChunkStorage.put(OVERWORLD, 0, 0, blockChanged);
        RemoteChunkData blockUpdated = RemoteChunkStorage.get(OVERWORLD, 0, 0);
        assertNotSame(lightChanged, blockUpdated);
        assertTrue(blockUpdated.stateAt(0, 0, 0).is(Blocks.DIRT));
    }

    @Test
    void pendingUpdatesDeduplicateByPositionAndReplayBatchOnce() {
        int stoneId = Block.getId(Blocks.STONE.defaultBlockState());
        int dirtId = Block.getId(Blocks.DIRT.defaultBlockState());

        // Chunk (2, 0) not in RemoteChunkStorage yet -> updates enqueue (baseline applyIfCached runs first).
        RemoteBlockUpdates.apply(OVERWORLD, 32 + 1, 10, 1, stoneId);
        RemoteBlockUpdates.apply(OVERWORLD, 32 + 1, 10, 1, dirtId);
        assertEquals(1, RemoteBlockUpdates.pendingCount(), "同坐标待补更新合并只留最新一条");

        RemoteBlockUpdates.apply(OVERWORLD, 32 + 2, 10, 2, stoneId);
        RemoteBlockUpdates.apply(OVERWORLD, 32 + 3, 10, 3, dirtId);
        assertEquals(3, RemoteBlockUpdates.pendingCount(), "三个不同坐标的待补更新各自保留");

        int appliedBefore = RemoteBlockUpdates.applied();
        RemoteChunkStorage.put(OVERWORLD, 2, 0, airChunkTag());
        RemoteBlockUpdates.onChunkArrived(OVERWORLD, 2, 0);
        assertEquals(0, RemoteBlockUpdates.pendingCount());
        assertEquals(appliedBefore + 3, RemoteBlockUpdates.applied(), "三个不同位置各自计入 applied");
        assertTrue(RemoteChunkStorage.get(OVERWORLD, 2, 0).stateAt(1, 10, 1).is(Blocks.DIRT),
                "重放必须应用最后一次写入的状态");
        assertTrue(RemoteChunkStorage.get(OVERWORLD, 2, 0).stateAt(2, 10, 2).is(Blocks.STONE));
        assertTrue(RemoteChunkStorage.get(OVERWORLD, 2, 0).stateAt(3, 10, 3).is(Blocks.DIRT));

        // Once chunk is cached, apply writes through immediately without enqueueing (baseline behavior).
        int appliedCachedBefore = RemoteBlockUpdates.applied();
        RemoteBlockUpdates.apply(OVERWORLD, 32 + 4, 10, 4, dirtId);
        assertEquals(0, RemoteBlockUpdates.pendingCount(), "区块已在缓存时更新直接写回不进待补表");
        assertEquals(appliedCachedBefore + 1, RemoteBlockUpdates.applied(), "缓存内直接写回计入 applied");
        assertTrue(RemoteChunkStorage.get(OVERWORLD, 2, 0).stateAt(4, 10, 4).is(Blocks.DIRT));
    }

    @Test
    void expiredPendingUpdatesAreNotReplayedOverNewSnapshot() {
        int dirtId = Block.getId(Blocks.DIRT.defaultBlockState());
        RemoteBlockUpdates.apply(OVERWORLD, 4, 20, 4, dirtId);
        assertEquals(1, RemoteBlockUpdates.pendingCount());

        RemoteChunkStorage.put(OVERWORLD, 0, 0, airChunkTag());
        long futureNow = System.nanoTime() + RemoteBlockUpdates.PENDING_TTL_NANOS + 60_000_000_000L;
        RemoteBlockUpdates.onChunkArrivedAt(OVERWORLD, 0, 0, futureNow);
        assertEquals(0, RemoteBlockUpdates.pendingCount(), "过期桶照样清账，不得残留");
        assertEquals(0, RemoteBlockUpdates.applied(), "过期旧状态不得应用到新快照");
        assertTrue(RemoteChunkStorage.get(OVERWORLD, 0, 0).stateAt(4, 20, 4).is(Blocks.AIR));
    }

    @Test
    void regionUnloadClearsPendingForThatRegionOnly() {
        RemoteBlockUpdates.apply(OVERWORLD, 1, 30, 1, Block.getId(Blocks.DIRT.defaultBlockState()));
        RemoteBlockUpdates.apply(OVERWORLD, 5 * 16 + 1, 30, 5 * 16 + 1, Block.getId(Blocks.DIRT.defaultBlockState()));
        assertEquals(2, RemoteBlockUpdates.pendingCount());

        RemoteChunkStorage.clearRegion(OVERWORLD, 0, 0, 0);
        assertEquals(1, RemoteBlockUpdates.pendingCount(), "被卸载区域的待补更新被清除，另一区域保留");

        RemoteChunkStorage.put(OVERWORLD, 0, 0, airChunkTag());
        RemoteBlockUpdates.onChunkArrived(OVERWORLD, 0, 0);
        assertTrue(RemoteChunkStorage.get(OVERWORLD, 0, 0).stateAt(1, 30, 1).is(Blocks.AIR));
    }

    @Test
    void shadowPassDoesNotConsumeBakeBudgetAndOldMeshFallbackAvoidsHoles() {
        RemoteMeshCache.beginFrame();
        RemoteChunkStorage.put(OVERWORLD, 0, 0, airChunkTag());
        RemoteChunkData airData = RemoteChunkStorage.get(OVERWORLD, 0, 0);

        var baked = RemoteMeshCache.meshFor(OVERWORLD, airData, null, 0, 16, null, 0, 0, 0, true);
        assertNotNull(baked);
        assertEquals(1, RemoteMeshCache.bakedThisFrame());

        RemoteChunkStorage.put(OVERWORLD, 5, 0, airChunkTag());
        RemoteChunkData otherAir = RemoteChunkStorage.get(OVERWORLD, 5, 0);
        var shadowNew = RemoteMeshCache.meshFor(OVERWORLD, otherAir, null, 0, 16, null, 0, 0, 0, false);
        assertNull(shadowNew, "阴影 pass 不得为新窗口触发烘焙");
        assertEquals(1, RemoteMeshCache.bakedThisFrame(), "阴影 pass 不消耗烘焙预算");

        var shadowExisting = RemoteMeshCache.meshFor(OVERWORLD, airData, null, 0, 16, null, 0, 0, 0, false);
        assertSame(baked, shadowExisting, "阴影 pass 正常回放已烘缓存网格");

        int remainingBudget = RemoteMeshCache.MAX_BAKES_PER_FRAME - RemoteMeshCache.bakedThisFrame();
        for (int i = 0; i < remainingBudget; i++) {
            int chunkX = 20 + i;
            RemoteChunkStorage.put(OVERWORLD, chunkX, 40, airChunkTag());
            RemoteChunkData d = RemoteChunkStorage.get(OVERWORLD, chunkX, 40);
            RemoteMeshCache.meshFor(OVERWORLD, d, null, 0, 16, null, 0, 0, 0, true);
        }
        assertEquals(RemoteMeshCache.MAX_BAKES_PER_FRAME, RemoteMeshCache.bakedThisFrame());

        RemoteChunkData changedSource = airData.withBlockState(0, 0, 0, Blocks.STONE.defaultBlockState());
        var fallback = RemoteMeshCache.meshFor(OVERWORLD, changedSource, null, 0, 16, null, 0, 0, 0, true);
        assertSame(baked, fallback, "预算满时有旧网格应回退旧网格过渡而非返回 null");
        assertEquals(RemoteMeshCache.MAX_BAKES_PER_FRAME, RemoteMeshCache.bakedThisFrame(), "回退不增加烘焙计数");

        var brandNew = RemoteMeshCache.meshFor(OVERWORLD, otherAir, null, 32, 48, null, 0, 0, 0, true);
        assertNull(brandNew, "新窗口预算满仍返回 null");
    }

    @Test
    void inlineBitUnpackMatchesReferenceUnpackIndices() {
        int paletteSize = 18;
        int bits = RemoteChunkData.bitsFor(paletteSize);
        assertEquals(5, bits);
        int perLong = 64 / bits;
        long[] packed = new long[(4096 + perLong - 1) / perLong];
        int[] rawIndices = new int[4096];
        Random random = new Random(20261224L);
        for (int i = 0; i < 4096; i++) {
            int v = random.nextInt(paletteSize);
            rawIndices[i] = v;
            packed[i / perLong] |= ((long) v & ((1L << bits) - 1L)) << ((i % perLong) * bits);
        }
        int[] reference = RemoteChunkData.unpackIndices(packed, bits, 4096);
        assertArrayEquals(rawIndices, reference);

        CompoundTag chunkTag = packedPaletteTag(paletteSize, packed);
        RemoteChunkData decoded = RemoteChunkData.decode(0, 0, chunkTag, -64, 384);
        for (int i = 0; i < 4096; i += 37) {
            int localY = i >> 8;
            int localZ = (i >> 4) & 15;
            int localX = i & 15;
            boolean expectedStone = reference[i] % 2 == 0;
            assertEquals(expectedStone, decoded.stateAt(localX, localY, localZ).is(Blocks.STONE),
                    "inline 解包与参考 unpackIndices 在索引 " + i + " 结果不一致");
        }
    }

    private static CompoundTag packedPaletteTag(int size, long[] packed) {
        ListTag palette = new ListTag();
        for (int i = 0; i < size; i++) {
            CompoundTag e = new CompoundTag();
            e.putString("Name", i % 2 == 0 ? "minecraft:stone" : "minecraft:dirt");
            palette.add(e);
        }
        CompoundTag bs = new CompoundTag();
        bs.put("palette", palette);
        bs.put("data", new LongArrayTag(packed));
        CompoundTag s = new CompoundTag();
        s.putByte("Y", (byte) 0);
        s.put("block_states", bs);
        ListTag sections = new ListTag();
        sections.add(s);
        CompoundTag root = new CompoundTag();
        root.put("sections", sections);
        return root;
    }

    private static CompoundTag chunkTagWithSkyLight(int skyNibble) {
        CompoundTag s = sectionWithBlock("minecraft:stone");
        byte[] sky = new byte[2048];
        sky[0] = (byte) (skyNibble & 15);
        s.putByteArray("SkyLight", sky);
        ListTag sections = new ListTag();
        sections.add(s);
        CompoundTag root = new CompoundTag();
        root.put("sections", sections);
        return root;
    }

    private static CompoundTag airChunkTag() {
        CompoundTag s = sectionWithBlock("minecraft:air");
        ListTag sections = new ListTag();
        sections.add(s);
        CompoundTag root = new CompoundTag();
        root.put("sections", sections);
        return root;
    }

    private static CompoundTag sectionWithBlock(String blockId) {
        CompoundTag e = new CompoundTag();
        e.putString("Name", blockId);
        ListTag palette = new ListTag();
        palette.add(e);
        CompoundTag bs = new CompoundTag();
        bs.put("palette", palette);
        CompoundTag s = new CompoundTag();
        s.putByte("Y", (byte) 0);
        s.put("block_states", bs);
        s.putByteArray("BlockLight", new byte[2048]);
        s.putByteArray("SkyLight", new byte[2048]);
        return s;
    }
}
