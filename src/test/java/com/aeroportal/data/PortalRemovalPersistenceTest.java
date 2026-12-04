package com.aeroportal.data;

import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.portal.PortalRemovalService;
import java.util.List;
import java.util.UUID;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 清除功能的存档语义：删一条 vs 删整组、脏标记、存档往返。
 *
 * <p>为什么这些必须在纯 JUnit 里钉住：{@code PortalLinkManager} 需要 {@code MinecraftServer}，
 * 而"删一条记录之后另一条还在不在"恰恰是清除功能最容易写错、又最不可逆的一步
 * （删多了玩家的对侧门凭空消失，删少了留下一条通往空气的单向通道）。
 * 选择逻辑 {@link PortalRemovalService#recordsToRemove} 是纯函数，可以直接在这里跑。
 */
class PortalRemovalPersistenceTest {

    private static final ResourceKey<Level> OVERWORLD =
            ResourceKey.create(Registries.DIMENSION, ResourceLocation.withDefaultNamespace("overworld"));
    private static final ResourceKey<Level> NETHER =
            ResourceKey.create(Registries.DIMENSION, ResourceLocation.withDefaultNamespace("the_nether"));

    private static PortalEndpoint door(double x, double y, double z) {
        return PortalEndpoint.world(new Vector3d(x, y, z), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2.0, 3.0);
    }

    /** 一组双向门（正 A→B、反 B→A）加一组无关门，模拟真实存档。 */
    private static final class Fixture {
        final UUID pairId = UUID.randomUUID();
        final PortalLink forward;
        final PortalLink reverse;
        final PortalLink unrelated;
        final PortalSavedData store = new PortalSavedData();

        Fixture() {
            PortalEndpoint a = door(0.5, 64, 0.5);
            PortalEndpoint b = door(20.5, 64, 0.5);
            forward = PortalLink.of(UUID.randomUUID(), pairId, a, b, OVERWORLD, NETHER);
            reverse = PortalLink.of(UUID.randomUUID(), pairId, b, a, NETHER, OVERWORLD);
            unrelated = PortalLink.of(UUID.randomUUID(), door(100.5, 64, 0.5), door(200.5, 64, 0.5),
                    OVERWORLD, OVERWORLD);
            store.put(forward);
            store.put(reverse);
            store.put(unrelated);
        }

        List<PortalLink> all() {
            return List.copyOf(store.links().values());
        }
    }

    @Test
    void unbindRemovesOnlyTheSourceRecordOfTheTargetedGate() {
        Fixture fixture = new Fixture();
        List<UUID> ids = PortalRemovalService.recordsToRemove(fixture.forward, fixture.all(), false);
        assertEquals(List.of(fixture.forward.id()), ids, "解绑只应删目标门自己的那条记录");
        assertTrue(PortalRemovalService.leavesCounterpart(fixture.forward, fixture.all(), false),
                "对侧记录仍在 → 必须报告为'留下单向通道'");
    }

    @Test
    void cascadeRemovesBothDirectionsAndNothingElse() {
        Fixture fixture = new Fixture();
        List<UUID> ids = PortalRemovalService.recordsToRemove(fixture.forward, fixture.all(), true);
        assertEquals(2, ids.size());
        assertTrue(ids.contains(fixture.forward.id()));
        assertTrue(ids.contains(fixture.reverse.id()));
        assertFalse(ids.contains(fixture.unrelated.id()), "级联只按 pairId 展开，不能碰无关门");
        assertFalse(PortalRemovalService.leavesCounterpart(fixture.forward, fixture.all(), true));
    }

    @Test
    void removingTheReverseSideTargetsTheOtherPhysicalGate() {
        Fixture fixture = new Fixture();
        // 玩家瞄准的是 B 侧那扇门：它的"源记录"是反向记录
        List<UUID> ids = PortalRemovalService.recordsToRemove(fixture.reverse, fixture.all(), false);
        assertEquals(List.of(fixture.reverse.id()), ids);
        assertEquals(fixture.forward.id(), PortalRemovalService.samePair(fixture.reverse, fixture.all()).stream()
                .filter(id -> !id.equals(fixture.reverse.id())).findFirst().orElseThrow());
    }

    @Test
    void unbindPersistsAndKeepsTheOppositeRecordReadable() {
        Fixture fixture = new Fixture();
        List<UUID> ids = PortalRemovalService.recordsToRemove(fixture.forward, fixture.all(), false);
        fixture.store.setDirty(false);
        for (UUID id : ids) {
            assertTrue(fixture.store.remove(id));
        }
        assertTrue(fixture.store.isDirty(), "删记录必须标脏，否则重启后门又回来了");
        assertNull(fixture.store.links().get(fixture.forward.id()));
        assertNotNull(fixture.store.links().get(fixture.reverse.id()), "解绑后对侧记录必须还在");
        assertNotNull(fixture.store.links().get(fixture.unrelated.id()));

        // 存档往返：解绑结果必须真的落盘
        CompoundTag saved = fixture.store.save(new CompoundTag(), null);
        PortalSavedData loaded = PortalSavedData.load(saved, null);
        assertEquals(2, loaded.links().size());
        assertNull(loaded.links().get(fixture.forward.id()));
        assertNotNull(loaded.links().get(fixture.reverse.id()));
    }

    @Test
    void cascadePersistsAsAnEmptyPair() {
        Fixture fixture = new Fixture();
        for (UUID id : PortalRemovalService.recordsToRemove(fixture.forward, fixture.all(), true)) {
            fixture.store.remove(id);
        }
        assertEquals(1, fixture.store.links().size(), "只应剩下那组无关门");
        assertNotNull(fixture.store.links().get(fixture.unrelated.id()));
    }

    @Test
    void expandToPairsTurnsTargetedGatesIntoWholeGroups() {
        Fixture fixture = new Fixture();
        List<UUID> expanded = PortalRemovalService.expandToPairs(
                List.of(fixture.forward.id()), fixture.all());
        assertEquals(2, expanded.size());
        assertTrue(expanded.contains(fixture.forward.id()));
        assertTrue(expanded.contains(fixture.reverse.id()));
        assertFalse(expanded.contains(fixture.unrelated.id()));
    }

    @Test
    void expandToPairsIsIdempotentForRepeatedInputs() {
        Fixture fixture = new Fixture();
        List<UUID> expanded = PortalRemovalService.expandToPairs(
                List.of(fixture.forward.id(), fixture.forward.id()), fixture.all());
        assertEquals(2, expanded.size(), "重复的目标门不能把同一组门算两次");
    }

    @Test
    void nullTargetRemovesNothing() {
        Fixture fixture = new Fixture();
        assertTrue(PortalRemovalService.recordsToRemove(null, fixture.all(), false).isEmpty());
        assertTrue(PortalRemovalService.recordsToRemove(null, fixture.all(), true).isEmpty());
        assertFalse(PortalRemovalService.leavesCounterpart(null, fixture.all(), false));
    }
}
