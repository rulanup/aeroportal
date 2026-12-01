package com.aeroportal.portal;

import com.aeroportal.client.PortalCameraMath;
import com.aeroportal.data.PortalSavedData;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import org.joml.Quaterniond;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P4 双向返回门：{@code pairId} 成对持久化/清理、旧存档兼容与反向几何朝向测试。
 */
class PortalBidirectionalPairTest {

    private static final ResourceKey<Level> OVERWORLD =
            ResourceKey.create(Registries.DIMENSION, ResourceLocation.parse("minecraft:overworld"));
    private static final ResourceKey<Level> NETHER =
            ResourceKey.create(Registries.DIMENSION, ResourceLocation.parse("minecraft:the_nether"));
    private static final PortalFrameProvider WORLD_FRAMES = space -> Optional.of(Pose.IDENTITY);

    private static PortalEndpoint door(double x, double y, double z, Vector3d axisW) {
        return PortalEndpoint.world(new Vector3d(x, y, z), axisW, new Vector3d(0, 1, 0), 2.0, 3.0);
    }

    @Test
    void pairIdSharesAcrossForwardAndReverseAndRemovesBothEnds() {
        UUID pairId = UUID.fromString("aaaaaaaa-1111-2222-3333-000000000001");
        UUID fwdId = UUID.fromString("bbbbbbbb-1111-2222-3333-000000000001");
        UUID revId = UUID.fromString("cccccccc-1111-2222-3333-000000000001");
        UUID otherPairId = UUID.fromString("dddddddd-1111-2222-3333-000000000002");
        UUID otherId = UUID.fromString("eeeeeeee-1111-2222-3333-000000000002");

        PortalEndpoint a = door(0.5, 64.0, 0.5, new Vector3d(1, 0, 0));
        PortalEndpoint b = door(10.5, 70.0, 0.5, new Vector3d(-1, 0, 0));

        PortalLink forward = PortalLink.of(fwdId, pairId, a, b, OVERWORLD, NETHER);
        PortalLink reverse = PortalLink.of(revId, pairId, b, a, NETHER, OVERWORLD);
        PortalLink unrelated = PortalLink.of(otherId, otherPairId, a, b, OVERWORLD, OVERWORLD);

        assertNotEquals(forward.id(), reverse.id());
        assertEquals(forward.pairId(), reverse.pairId());

        PortalSavedData store = new PortalSavedData();
        store.put(forward);
        store.put(reverse);
        store.put(unrelated);

        // 存档往返保留 pairId
        CompoundTag saved = store.save(new CompoundTag(), null);
        PortalSavedData loaded = PortalSavedData.load(saved, null);
        assertEquals(3, loaded.links().size());
        assertEquals(pairId, loaded.links().get(fwdId).pairId());
        assertEquals(pairId, loaded.links().get(revId).pairId());

        // 通过反向 Link ID 删除时，正向 Link 也必须一起被移除，且不影响无关门
        loaded.setDirty(false);
        int removed = loaded.removePairByLinkOrPairId(revId);
        assertEquals(2, removed);
        assertTrue(loaded.isDirty());
        assertNull(loaded.links().get(fwdId));
        assertNull(loaded.links().get(revId));
        assertNotNull(loaded.links().get(otherId));
    }

    @Test
    void removeByPairIdDirectlyClearsBothSides() {
        UUID pairId = UUID.fromString("12345678-0000-0000-0000-000000000001");
        PortalEndpoint a = door(0, 64, 0, new Vector3d(1, 0, 0));
        PortalEndpoint b = door(8, 64, 0, new Vector3d(1, 0, 0));

        PortalSavedData store = new PortalSavedData();
        store.put(PortalLink.of(UUID.randomUUID(), pairId, a, b, OVERWORLD, OVERWORLD));
        store.put(PortalLink.of(UUID.randomUUID(), pairId, b, a, OVERWORLD, OVERWORLD));

        assertEquals(2, store.removePairByLinkOrPairId(pairId));
        assertTrue(store.links().isEmpty());
        assertEquals(0, store.removeByPairId(pairId));
    }

    @Test
    void legacyNbtWithoutPairIdFallsBackToLinkId() {
        UUID id = UUID.fromString("99999999-0000-0000-0000-000000000001");
        PortalLink link = PortalLink.of(id, door(0, 64, 0, new Vector3d(1, 0, 0)),
                door(10, 64, 0, new Vector3d(1, 0, 0)), OVERWORLD, NETHER);
        CompoundTag tag = link.toTag();
        tag.remove("pairId");

        PortalLink decoded = PortalLink.fromTag(tag);
        assertEquals(id, decoded.id());
        assertEquals(id, decoded.pairId());
    }

    @Test
    void reverseLinkGeometryRendersFromSideBAndExitsOutwardBackToSideA() {
        // A 面向 +Z（axisW=+X），B 面向 +X（axisW=-Z）—— 互相垂直的两个入口朝向
        PortalEndpoint epA = door(0.0, 64.0, 0.0, new Vector3d(1, 0, 0));
        PortalEndpoint epB = door(20.0, 70.0, 0.0, new Vector3d(0, 0, -1));
        UUID pairId = UUID.randomUUID();
        PortalLink forward = PortalLink.of(UUID.randomUUID(), pairId, epA, epB, OVERWORLD, NETHER);
        PortalLink reverse = PortalLink.of(UUID.randomUUID(), pairId, epB, epA, NETHER, OVERWORLD);

        PortalGeometry geomA = forward.a().resolve(WORLD_FRAMES);
        PortalGeometry geomB = reverse.a().resolve(WORLD_FRAMES); // 即 dimA == NETHER 时的渲染门面

        // 1. 正向 A -> B：站在 A 进入侧 (+Z) 往 -Z 走入
        Vector3d enterA = new Vector3d(1.0, 65.0, -0.2);
        Vector3d arrivedAtB = PortalTransform.mapPosition(geomA, geomB, enterA);
        Vector3d exitDirAtB = PortalTransform.rotateDirection(geomA, geomB, new Vector3d(0, 0, -1));
        assertTrue(geomB.signedDistance(arrivedAtB) > 0.0, "落地应在 B 的进入外侧 (+normal_B)");
        assertEquals(1.0, exitDirAtB.dot(geomB.normal()), 1e-9, "出口朝向应沿着 B 的外法线");

        // 2. 在 B 的外侧回看 B：reverseLink.dimA() == NETHER，虚拟相机必须非空（可透视渲染）
        Pose camAtB = new Pose(new Vector3d(23.0, 71.0, -1.0), new Quaterniond());
        assertNotNull(PortalCameraMath.virtualCamera(geomB, geomA, camAtB),
                "站在 B 的出口外侧应能通过反向 Link 渲染出透视");

        // 3. 反向 B -> A：转身往 -normal_B (-X) 走入 B
        Vector3d enterB = geomB.fromLocal(new Vector3d(1.0, 1.0, -0.2));
        Vector3d returnedToA = PortalTransform.mapPosition(geomB, geomA, enterB);
        Vector3d exitDirAtA = PortalTransform.rotateDirection(geomB, geomA,
                new Vector3d(geomB.normal()).negate());
        assertTrue(geomA.signedDistance(returnedToA) > 0.0, "返回落点应在 A 的进入外侧 (+normal_A)");
        assertEquals(1.0, exitDirAtA.dot(geomA.normal()), 1e-9, "返回出口朝向应沿着 A 的外法线，不能背对出口");
    }
}
