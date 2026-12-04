package com.aeroportal.client;

import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalFrameProvider;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.portal.Pose;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import org.joml.Vector3d;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 远端缓存的<b>引用计数释放</b>：删一扇门不能把另一扇门还在用的区块一起挖掉。
 *
 * <p>这是清除功能里最隐蔽的一处：{@link RemoteChunkStorage} 的键是 {@code (维度, 区块)}，
 * 不带门 id。若按"被删门的半径"整片清，共享区域会被挖掉，
 * 实机表现是"删了一扇门，旁边那扇门里出现一条虚空裂缝"——而服务端下一 tick 只补发它认为
 * 该发的区块，能不能补上取决于玩家站哪，所以这条缺陷极难复现、也极难归因。
 *
 * <p>这里用真实的 {@link RemoteChunkStorage}（不是仿制品）：它的 {@code put} 对空 NBT
 * 会解出一块全空气区块，足够当"这片区块还在"的占位证据，又不需要 Bootstrap 或客户端世界。
 */
class PortalRemovalCleanupTest {

    private static final ResourceKey<Level> NETHER =
            ResourceKey.create(Registries.DIMENSION, ResourceLocation.withDefaultNamespace("the_nether"));
    private static final ResourceKey<Level> OVERWORLD =
            ResourceKey.create(Registries.DIMENSION, ResourceLocation.withDefaultNamespace("overworld"));

    private static final PortalFrameProvider FRAMES = space -> Optional.of(Pose.IDENTITY);

    /** 门对的目标侧端点：局部坐标就是世界坐标。 */
    private static PortalLink linkAt(double exitX, double exitZ, ResourceKey<Level> target) {
        PortalEndpoint entry = PortalEndpoint.world(new Vector3d(0, 64, 0), new Vector3d(1, 0, 0),
                new Vector3d(0, 1, 0), 2.0, 3.0);
        PortalEndpoint exit = PortalEndpoint.world(new Vector3d(exitX, 64, exitZ), new Vector3d(1, 0, 0),
                new Vector3d(0, 1, 0), 2.0, 3.0);
        return PortalLink.of(UUID.randomUUID(), entry, exit, OVERWORLD, target);
    }

    @AfterEach
    void clearCaches() {
        RemoteChunkStorage.clear();
    }

    private static void putChunk(ResourceKey<Level> dimension, int chunkX, int chunkZ) {
        RemoteChunkStorage.put(dimension, chunkX, chunkZ, new CompoundTag());
    }

    @Test
    void retainedKeysFollowTheRemainingPortalsExitRegion() {
        // 出口在区块 (1, 0)，半径 1 → 覆盖 x∈[0,2]、z∈[-1,1]
        PortalLink remaining = linkAt(16.5, 0.5, NETHER);
        Set<Long> keep = PortalRemovalCleanup.retainedChunkKeys(List.of(remaining), NETHER, FRAMES, 1);
        assertTrue(keep.contains(RemoteChunkStorage.chunkKey(1, 0)));
        assertTrue(keep.contains(RemoteChunkStorage.chunkKey(0, 0)), "重叠的那一块必须被保留");
        assertFalse(keep.contains(RemoteChunkStorage.chunkKey(5, 5)));
        assertEquals(9, keep.size(), "半径 1 是 3×3");
    }

    @Test
    void sharedChunksSurviveWhenOnlyOnePortalIsRemoved() {
        // 两扇门的出口在相邻区块，半径 1 时共享 (0,0)~(1,1) 这一片
        PortalLink removed = linkAt(0.5, 0.5, NETHER);   // 区块 (0,0)
        PortalLink remaining = linkAt(16.5, 0.5, NETHER); // 区块 (1,0)
        putChunk(NETHER, 0, 0);
        putChunk(NETHER, 1, 0);
        putChunk(NETHER, 40, 40); // 只有被删的门那片之外
        assertEquals(3, RemoteChunkStorage.size(NETHER));

        int released = PortalRemovalCleanup.releaseRemoteData(List.of(removed), List.of(remaining),
                FRAMES, 1);

        assertEquals(1, released, "只有 (40,40) 该被释放");
        assertNotNull(RemoteChunkStorage.get(NETHER, 0, 0), "另一扇门仍在使用这一块，不能释放");
        assertNotNull(RemoteChunkStorage.get(NETHER, 1, 0));
        assertNull(RemoteChunkStorage.get(NETHER, 40, 40));
    }

    @Test
    void removingTheLastPortalReleasesEverythingInThatDimension() {
        PortalLink removed = linkAt(0.5, 0.5, NETHER);
        putChunk(NETHER, 0, 0);
        putChunk(NETHER, 0, 1);

        int released = PortalRemovalCleanup.releaseRemoteData(List.of(removed), List.of(), FRAMES, 1);

        assertEquals(2, released);
        assertEquals(0, RemoteChunkStorage.size(NETHER));
    }

    @Test
    void releasingOneDimensionLeavesOtherDimensionsAlone() {
        PortalLink removed = linkAt(0.5, 0.5, NETHER);
        PortalLink overworldPortal = linkAt(0.5, 0.5, OVERWORLD);
        putChunk(NETHER, 0, 0);
        putChunk(OVERWORLD, 0, 0);

        PortalRemovalCleanup.releaseRemoteData(List.of(removed), List.of(overworldPortal), FRAMES, 1);

        assertEquals(0, RemoteChunkStorage.size(NETHER));
        assertEquals(1, RemoteChunkStorage.size(OVERWORLD), "同维度的门与这次移除无关，缓存必须原样保留");
    }

    @Test
    void dimensionStateIsKeptWhileAnotherPortalStillTargetsIt() {
        PortalLink removed = linkAt(0.5, 0.5, NETHER);
        PortalLink remaining = linkAt(64.5, 0.5, NETHER);
        assertTrue(PortalRemovalCleanup.dimensionStillReferenced(List.of(remaining), NETHER));
        assertFalse(PortalRemovalCleanup.dimensionStillReferenced(List.of(remaining), OVERWORLD));
        // 只剩被删的那扇门时，维度状态必须判成"没人要了"
        assertFalse(PortalRemovalCleanup.dimensionStillReferenced(List.of(), NETHER));
        // 被删的门自己在 remaining 里时仍然算"有人要"——所以调用方必须先把它摘掉再算
        assertTrue(PortalRemovalCleanup.dimensionStillReferenced(List.of(removed), NETHER));
    }

    @Test
    void clearExceptKeepsOnlyTheGivenKeys() {
        putChunk(NETHER, 0, 0);
        putChunk(NETHER, 1, 0);
        putChunk(NETHER, 2, 0);
        int removed = RemoteChunkStorage.clearExcept(NETHER,
                Set.of(RemoteChunkStorage.chunkKey(0, 0), RemoteChunkStorage.chunkKey(2, 0)));
        assertEquals(1, removed);
        assertNotNull(RemoteChunkStorage.get(NETHER, 0, 0));
        assertNull(RemoteChunkStorage.get(NETHER, 1, 0));
        assertNotNull(RemoteChunkStorage.get(NETHER, 2, 0));
    }

    @Test
    void clearExceptBumpsRevisionSoMeshesRebuild() {
        putChunk(NETHER, 0, 0);
        long before = RemoteChunkStorage.revision();
        RemoteChunkStorage.clearExcept(NETHER, Set.of());
        assertTrue(RemoteChunkStorage.revision() > before,
                "释放必须自增 revision，否则渲染侧会继续用已释放区块的网格");
    }
}
