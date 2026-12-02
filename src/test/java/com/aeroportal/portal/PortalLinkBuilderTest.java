package com.aeroportal.portal;

import com.aeroportal.item.PortalConnectorState;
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
}
