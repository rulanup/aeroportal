package com.aeroportal.portal;

import com.aeroportal.data.PortalSavedData;
import com.aeroportal.item.PortalConnectorState;
import java.util.UUID;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.Level;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 回归测试：无黑曜石边框纯二维门的同维/跨维自动配对决策（锁定第 1 扇 -> 第 2 扇直接建门）。
 */
class PortalLinkBuilderTest {

    @Test
    void framelessTwoDimensionalPortalsAutoPairInSameAndCrossDimension() {
        DoorPlane planeA = PortalPlaneMath.fromDiagonalOnPlane(
                new Vector3d(0.0, 64.0, 0.0),
                new Vector3d(2.0, 67.0, 0.0),
                new Vector3d(0.0, 0.0, 1.0)).plane();
        PortalDoorGeometry doorA = PortalDoorGeometry.fromPlane(Level.OVERWORLD, planeA);

        PortalLinkBuilder.AutoPairDecision step1 = PortalLinkBuilder.evaluateAutoPair(PortalConnectorState.EMPTY, doorA);
        assertTrue(step1.lockFirst(), "第 1 扇无框二维门应直接锁定为门 A");
        assertFalse(step1.sameDoor());
        assertEquals(doorA, step1.nextState().awaiting());
        assertTrue(step1.nextState().allowSameDimension(), "无框自由门第 1 扇锁定时必须允许同维配对");

        // 同维度第 2 扇纯二维门：绝不覆盖门 A，必须直接触发双向建门
        DoorPlane planeB = PortalPlaneMath.fromDiagonalOnPlane(
                new Vector3d(8.0, 64.0, 5.0),
                new Vector3d(10.0, 67.0, 5.0),
                new Vector3d(0.0, 0.0, -1.0)).plane();
        PortalDoorGeometry doorBSameDim = PortalDoorGeometry.fromPlane(Level.OVERWORLD, planeB);

        PortalLinkBuilder.AutoPairDecision step2 = PortalLinkBuilder.evaluateAutoPair(step1.nextState(), doorBSameDim);
        assertFalse(step2.lockFirst());
        assertFalse(step2.sameDoor(), "同维不同位置的第 2 扇无框门必须立即建门");
        assertTrue(step2.nextState().isEmpty());

        // 同维同中心重复点击应拦截
        PortalLinkBuilder.AutoPairDecision duplicate = PortalLinkBuilder.evaluateAutoPair(step1.nextState(), doorA);
        assertFalse(duplicate.lockFirst());
        assertTrue(duplicate.sameDoor());

        // 跨维同坐标第 2 扇也必须直接建门
        PortalDoorGeometry doorBNether = PortalDoorGeometry.fromPlane(Level.NETHER, planeA);
        PortalLinkBuilder.AutoPairDecision crossDim = PortalLinkBuilder.evaluateAutoPair(step1.nextState(), doorBNether);
        assertFalse(crossDim.lockFirst());
        assertFalse(crossDim.sameDoor());
    }

    @Test
    void obsidianActivatedPortalPersistsAsZeroThickness2dWindowWithoutFrameBlocks() {
        // 模拟用黑曜石门框扫描点亮后生成的门几何：底层 PortalEndpoint 仅保存纯二维几何参数，不绑定实体方块位置，
        // 即使敲掉所有黑曜石边框并在空世界重载存档，门对依然完整保留可直接使用。
        PortalDoorGeometry obsidianDoorA = new PortalDoorGeometry(
                Level.OVERWORLD,
                new net.minecraft.core.BlockPos(-1, 63, 10),
                new net.minecraft.core.BlockPos(2, 67, 10),
                new Vector3d(0.0, 64.0, 10.5),
                new Vector3d(1.0, 0.0, 0.0),
                new Vector3d(0.0, 1.0, 0.0),
                2.0, 3.0);
        PortalDoorGeometry obsidianDoorB = new PortalDoorGeometry(
                Level.OVERWORLD,
                new net.minecraft.core.BlockPos(19, 63, 10),
                new net.minecraft.core.BlockPos(22, 67, 10),
                new Vector3d(20.0, 64.0, 10.5),
                new Vector3d(-1.0, 0.0, 0.0),
                new Vector3d(0.0, 1.0, 0.0),
                2.0, 3.0);

        PortalEndpoint epA = PortalEndpoint.world(
                obsidianDoorA.origin(), obsidianDoorA.axisW(), obsidianDoorA.axisH(),
                obsidianDoorA.width(), obsidianDoorA.height());
        PortalEndpoint epB = PortalEndpoint.world(
                obsidianDoorB.origin(), obsidianDoorB.axisW(), obsidianDoorB.axisH(),
                obsidianDoorB.width(), obsidianDoorB.height());

        PortalSavedData data = new PortalSavedData();
        UUID pairId = UUID.randomUUID();
        PortalLink link = new PortalLink(UUID.randomUUID(), pairId, epA, epB, Level.OVERWORLD, Level.OVERWORLD);
        data.put(link);

        CompoundTag saved = data.save(new CompoundTag(), null);
        PortalSavedData reloaded = PortalSavedData.load(saved, null);
        assertEquals(1, reloaded.links().size());
        PortalLink restored = reloaded.links().get(link.id());
        PortalGeometry geomA = restored.a().resolve(space -> java.util.Optional.empty());
        assertEquals(10.5, geomA.origin().z, 1e-9);
        assertEquals(2.0, geomA.width(), 1e-9);
        assertEquals(3.0, geomA.height(), 1e-9);
    }
}
