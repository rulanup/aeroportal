package com.aeroportal.portal;

import java.util.Optional;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link PortalCrossingDetector} 的边界与退化情形：擦角、贴面滑动、极短线段。
 *
 * <p><b>已固化的约定</b>：{@link PortalGeometry#containsLocal} 使用闭区间，因此线段只要穿过
 * 门的矩形（含四角与四条边），就判为跨越；偏出边界哪怕 1e-9 就不算。于是"擦过角点"与"擦边而过"
 * 都算跨越，判定里不存在缝隙——代价是贴面掠过的实体可能触发一次跨越，这由传送冷却与目标点
 * 合法性校验兜住。若日后改成开区间（例如为了让擦角不触发），本文件里的
 * {@code grazeThroughCornerCountsAsCrossing} 就是需要同步修改的那条测试。
 *
 * <p>另外，检测器只用两端点到平面的符号乘积分侧，不假设门是轴对齐的：{@link PortalGeometry}
 * 的法向可任意旋转，所以这里也覆盖一次旋转 45° 的门。
 */
class PortalCrossingEdgeCaseTest {

    private static final double S45 = Math.sqrt(0.5);

    /** 标准单位门：原点 (0,0,0)、法向 +Z、宽 2 高 3。 */
    private static PortalGeometry unit() {
        return new PortalGeometry(new Vector3d(), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
    }

    // ---------------------------------------------------------------- 擦角

    @Test
    void grazeThroughCornerCountsAsCrossing() {
        PortalGeometry g = unit();
        // 交点在 (u=0, v=0)，正好是门的左下角——闭区间包含边界，所以算跨越
        Optional<PortalCrossingDetector.Crossing> hit =
                PortalCrossingDetector.detect(g, new Vector3d(0, 0, 2), new Vector3d(0, 0, -2));

        assertTrue(hit.isPresent(), "穿过角点应在当前约定下判为跨越（containsLocal 是闭区间）");
        assertEquals(0.0, hit.get().point().z, 1e-12);
        assertEquals(0.0, hit.get().point().distance(new Vector3d(0, 0, 0)), 1e-12);
        assertEquals(0.0, hit.get().local().x, 1e-12);
        assertEquals(0.0, hit.get().local().y, 1e-12);
        // 把"为什么算"落到矩形语义上：这个交点确实被 containsLocal 接受
        assertTrue(g.containsLocal(hit.get().local().x, hit.get().local().y));
    }

    @Test
    void grazeThroughFarCornerCountsAsCrossing() {
        PortalGeometry g = unit();
        // 远角 (u=width, v=height)——上边界同样含在矩形内
        Optional<PortalCrossingDetector.Crossing> hit =
                PortalCrossingDetector.detect(g, new Vector3d(2, 3, 2), new Vector3d(2, 3, -2));

        assertTrue(hit.isPresent());
        assertEquals(2.0, hit.get().local().x, 1e-12);
        assertEquals(3.0, hit.get().local().y, 1e-12);
        assertTrue(g.containsLocal(hit.get().local().x, hit.get().local().y));
    }

    @Test
    void grazeJustOutsideCornerDoesNotCross() {
        PortalGeometry g = unit();

        // u 偏出 1e-9：同一段轨迹、同一个 t，但交点已经在矩形外
        assertTrue(PortalCrossingDetector.detect(g,
                new Vector3d(-1e-9, 0, 2), new Vector3d(-1e-9, 0, -2)).isEmpty());

        // v 越过上边界 1e-9
        assertTrue(PortalCrossingDetector.detect(g,
                new Vector3d(1, 3 + 1e-9, 2), new Vector3d(1, 3 + 1e-9, -2)).isEmpty());

        // 越界距离只有 1e-9 也不给余量：这是"紧边界"约定的另一半
        assertEquals(2.0 + 1e-9, g.toLocal(new Vector3d(2 + 1e-9, 3, 0)).x, 1e-15);
        assertFalse(g.containsLocal(2 + 1e-9, 3));
    }

    // -------------------------------------------------------- 平面内滑动

    @Test
    void slidingInsidePlaneNeverCrosses() {
        PortalGeometry g = unit();

        // 两端都在平面上（d0 = d1 = 0）：即便整段轨迹横穿矩形也不能触发，
        // 否则贴面站立的实体会每 tick 判定一次跨越。
        assertTrue(PortalCrossingDetector.detect(g,
                new Vector3d(0.5, 0.5, 0), new Vector3d(1.5, 1.5, 0)).isEmpty());
        assertTrue(PortalCrossingDetector.detect(g,
                new Vector3d(-5, 1, 0), new Vector3d(5, 1, 0)).isEmpty());
        assertTrue(PortalCrossingDetector.detect(g,
                new Vector3d(1, 1, 0), new Vector3d(1, 1, 0)).isEmpty());
    }

    @Test
    void slidingJustOffPlaneNeverCrosses() {
        PortalGeometry g = unit();

        // 两端同侧且距离相同：平面内平移不该被当成跨越
        assertTrue(PortalCrossingDetector.detect(g,
                new Vector3d(0.5, 1, 2), new Vector3d(1.5, 1, 2)).isEmpty());

        // 同侧但极近（1e-12）：符号乘积仍为正，不触发
        assertTrue(PortalCrossingDetector.detect(g,
                new Vector3d(1, 1, 1e-12), new Vector3d(1.1, 1, 1e-12)).isEmpty());
        assertTrue(PortalCrossingDetector.detect(g,
                new Vector3d(1, 1, -1e-12), new Vector3d(1.1, 1, -1e-12)).isEmpty());
    }

    @Test
    void zeroLengthSegmentOffPlaneNeverCrosses() {
        PortalGeometry g = unit();
        // 退化线段（两端同一点）且不在平面上：必须不触发
        assertTrue(PortalCrossingDetector.detect(g,
                new Vector3d(1, 1, 5), new Vector3d(1, 1, 5)).isEmpty());
        assertTrue(PortalCrossingDetector.detect(g,
                new Vector3d(1, 1, -5), new Vector3d(1, 1, -5)).isEmpty());
    }

    // ---------------------------------------------------- 极短线段（精度）

    @Test
    void nanometerSegmentAcrossPlaneStillCrosses() {
        PortalGeometry g = unit();

        Vector3d previous = new Vector3d(1, 1, 5e-10);
        Vector3d current = new Vector3d(1, 1, -5e-10);
        // 这一段的长度就是 1e-9；两端分居平面两侧，任何按"长度大于阈值才算"的实现都会漏掉它
        assertEquals(1e-9, current.distance(previous), 1e-24);

        Optional<PortalCrossingDetector.Crossing> hit = PortalCrossingDetector.detect(g, previous, current);
        assertTrue(hit.isPresent(), "1e-9 长的跨平面线段必须被判为跨越，不能因数值精度漏断");
        assertEquals(0.0, hit.get().point().z, 1e-12);
        assertEquals(1.0, hit.get().local().x, 1e-12);
        assertEquals(1.0, hit.get().local().y, 1e-12);
        assertEquals(0.0, hit.get().local().z, 1e-12);
    }

    @Test
    void nanometerSegmentOnOneSideDoesNotCross() {
        PortalGeometry g = unit();
        Vector3d previous = new Vector3d(1, 1, 1e-9);
        Vector3d current = new Vector3d(1, 1, 2e-9);
        assertEquals(1e-9, current.distance(previous), 1e-24);
        assertTrue(PortalCrossingDetector.detect(g, previous, current).isEmpty());
    }

    @Test
    void nanometerSegmentOutsideRectDoesNotCross() {
        PortalGeometry g = unit();
        // 长度与上一条相同，但交点已经偏出门框：跨越与"落点合法"必须分开判
        assertTrue(PortalCrossingDetector.detect(g,
                new Vector3d(2 + 1e-9, 1, 5e-10), new Vector3d(2 + 1e-9, 1, -5e-10)).isEmpty());
    }

    // -------------------------------------------------------- 旋转后的门

    @Test
    void rotatedPortalCrossesWhereLocalRectSaysItShould() {
        // 偏航 45°：法向 (c,0,c)，局部 u 沿 (c,0,-c)
        PortalGeometry g = new PortalGeometry(new Vector3d(10, 4, -3),
                new Vector3d(S45, 0, -S45), new Vector3d(0, 1, 0), 2, 3);

        Vector3d localHit = new Vector3d(1.0, 1.5, 0.0);
        Vector3d center = g.fromLocal(localHit);

        Optional<PortalCrossingDetector.Crossing> hit = PortalCrossingDetector.detect(g,
                new Vector3d(center).fma(2.0, g.normal()),
                new Vector3d(center).fma(-2.0, g.normal()));

        assertTrue(hit.isPresent());
        assertEquals(0.0, hit.get().point().distance(center), 1e-12);
        assertEquals(1.0, hit.get().local().x, 1e-12);
        assertEquals(1.5, hit.get().local().y, 1e-12);
        assertEquals(0.0, hit.get().local().z, 1e-12);

        // 同一扇门上，u 方向挪到 2 + 1e-9 之外就不再算跨越
        Vector3d outsideLocal = new Vector3d(2.0 + 1e-9, 1.5, 0.0);
        Vector3d outside = g.fromLocal(outsideLocal);
        assertTrue(PortalCrossingDetector.detect(g,
                new Vector3d(outside).fma(2.0, g.normal()),
                new Vector3d(outside).fma(-2.0, g.normal())).isEmpty());
    }

    // ---------------------------------------------------- 门框左右横向贴边防误传

    @Test
    void lateralMovementAlongDoorFrameNeverTriggersApertureCrossing() {
        PortalGeometry g = unit();

        // 1) 纯横向平移（法向位移为 0）：绝不触发
        assertTrue(PortalCrossingDetector.detectApertureCrossing(g,
                new Vector3d(0.3, 0.0, 0.002), new Vector3d(1.7, 0.0, 0.002)).isEmpty());

        // 2) 贴着门面左右横移时伴随碰撞箱微幅法向抖动（du=0.25 格、dd=0.004 格）：绝不触发
        assertTrue(PortalCrossingDetector.detectApertureCrossing(g,
                new Vector3d(0.30, 0.0, 0.002), new Vector3d(0.55, 0.0, -0.002)).isEmpty());

        // 3) 站在左侧实体门柱外（u=-0.35）横向挤过门柱边缘（u=+0.15）伴随微抖：绝不触发“外↔里”误传
        assertTrue(PortalCrossingDetector.detectApertureCrossing(g,
                new Vector3d(-0.35, 0.0, 0.008), new Vector3d(0.15, 0.0, -0.008)).isEmpty());

        // 4) 线段交点落在门洞内孔之外（u=-0.1 或 v=3.1）：绝不触发
        assertTrue(PortalCrossingDetector.detectApertureCrossing(g,
                new Vector3d(-0.1, 1.0, 0.5), new Vector3d(-0.1, 1.0, -0.5)).isEmpty());
        assertTrue(PortalCrossingDetector.detectApertureCrossing(g,
                new Vector3d(1.0, 3.1, 0.5), new Vector3d(1.0, 3.1, -0.5)).isEmpty());

        // 5) 真正正面或合理斜向穿过门洞内孔时稳定触发，且 mapExitPosition 输出“里 → 里”安全落点
        PortalGeometry dst = new PortalGeometry(
                new Vector3d(10, 0, 0), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        Optional<PortalCrossingDetector.Crossing> hit = PortalCrossingDetector.detectApertureCrossing(
                g, new Vector3d(1.0, 0.0, 0.25), new Vector3d(1.0, 0.0, -0.05));
        assertTrue(hit.isPresent(), "正面穿过门洞内孔必须触发");
        Vector3d exitLocal = dst.toLocal(PortalTransform.mapExitPosition(g, dst, new Vector3d(1.0, 0.0, -0.05)));
        assertTrue(dst.containsLocal(exitLocal.x, exitLocal.y), "出口落点必须严格位于门洞内孔");
        assertTrue(exitLocal.z >= PortalTransform.DEFAULT_EXIT_CLEARANCE - 1e-9);
    }

    @Test
    void microJitterAndLateralRimGrazeNearFrameEdgeNeverTriggersApertureCrossing() {
        PortalGeometry g = unit();
        PortalGeometry dst = new PortalGeometry(
                new Vector3d(10, 0, 0), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);

        // 1) 贴面碰撞数值微抖（|prevD| < 1e-3 && |currD| < 1e-3）：哪怕原地/横向移动都不算穿门
        assertTrue(PortalCrossingDetector.detectApertureCrossing(g,
                new Vector3d(1.0, 0.0, 0.0004), new Vector3d(1.0, 0.0, -0.0005)).isEmpty(),
                "两端距门平面均小于 1mm 的贴面微抖不得触发穿门");

        // 2) 距左右边框不足半宽 0.30 格时的侧向蹭框滑动（du=0.25 >> dd=0.05）：绝不触发“里 ↔ 外”误传
        assertTrue(PortalCrossingDetector.detectApertureCrossing(g,
                new Vector3d(0.05, 0.0, 0.025), new Vector3d(0.30, 0.0, -0.025)).isEmpty(),
                "左门柱半宽内的高横向比蹭框滑动不得触发穿门");
        assertTrue(PortalCrossingDetector.detectApertureCrossing(g,
                new Vector3d(1.95, 0.0, 0.025), new Vector3d(1.70, 0.0, -0.025)).isEmpty(),
                "右门柱半宽内的高横向比蹭框滑动不得触发穿门");

        // 3) 玩家（宽 0.6 格）从靠近边缘 u=0.08 / u=1.92 处正面真正穿门时仍能触发，
        // 且带尺寸的 mapExitPosition 将出口中心安全内缩至 [0.32, width - 0.32]
        Vector3d crossSrcPos = new Vector3d(1.92, 0.0, -0.05);
        Optional<PortalCrossingDetector.Crossing> edgePass = PortalCrossingDetector.detectApertureCrossing(
                g, new Vector3d(1.92, 0.0, 0.25), crossSrcPos);
        assertTrue(edgePass.isPresent(), "边缘正面主动穿过门面必须正常触发");
        Vector3d safePlayerExit = dst.toLocal(PortalTransform.mapExitPosition(
                g, dst, crossSrcPos, 1.0, PortalTransform.DEFAULT_EXIT_CLEARANCE, 0.6, 1.8));
        assertTrue(safePlayerExit.x >= 0.32 - 1e-9, "u=0.08 处出口中心必须内缩至 >= 0.32，实测 " + safePlayerExit.x);
        assertTrue(safePlayerExit.x <= dst.width() - 0.32 + 1e-9);
    }
}
