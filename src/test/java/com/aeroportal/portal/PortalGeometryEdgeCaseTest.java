package com.aeroportal.portal;

import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link PortalGeometry} 的边界与退化情形：基底不落在世界轴上（门整体被旋转），
 * 以及门竖直放置、局部"H"轴水平时几何是否仍然自洽。
 *
 * <p>这里只覆盖局部坐标换算与有符号距离——它们是纯向量运算，不依赖两侧之间的刚体变换。
 * 两侧映射的边界情形见 {@code PortalTransformRotationTest}，跨越判定见
 * {@code PortalCrossingEdgeCaseTest}。
 */
class PortalGeometryEdgeCaseTest {

    /** 45° 的余弦/正弦。写成常量是为了让断言里的期望值可以直接读懂，而不是一串 0.707…。 */
    private static final double S45 = Math.sqrt(0.5);

    /**
     * 绕世界 Y 偏航 45° 的门：axisW 在 XZ 平面内斜 45°，axisH 仍竖直。
     * 这样法向是 (c, 0, c) 而不是 (0, 0, 1)——任何把法向写死成 +Z 的实现都会在这里露馅。
     */
    private static PortalGeometry yaw45() {
        return new PortalGeometry(new Vector3d(10, 4, -3),
                new Vector3d(S45, 0, -S45), new Vector3d(0, 1, 0), 2, 3);
    }

    @Test
    void yaw45NormalFollowsRotatedAxis() {
        Vector3d n = yaw45().normal();
        assertEquals(S45, n.x, 1e-12);
        assertEquals(0.0, n.y, 1e-12);
        assertEquals(S45, n.z, 1e-12);
        // 旋转不改变法向的长度
        assertEquals(1.0, n.length(), 1e-12);
    }

    @Test
    void yaw45LocalRoundTripIsExact() {
        PortalGeometry g = yaw45();

        Vector3d[] worlds = {
                new Vector3d(g.origin()),
                new Vector3d(g.origin()).fma(1.5, g.axisW()).fma(2.0, g.axisH()),
                new Vector3d(g.origin()).fma(0.25, g.axisW()).fma(0.5, g.axisH()).fma(-0.75, g.normal()),
                new Vector3d(12.3, 1.7, -0.4)
        };
        for (Vector3d p : worlds) {
            assertEquals(0.0, g.fromLocal(g.toLocal(p)).distance(p), 1e-12,
                    "world -> local -> world 必须回到原点位: " + p);
        }

        Vector3d[] locals = {
                new Vector3d(),
                new Vector3d(2, 3, 0),
                new Vector3d(-0.5, -0.5, 0.5),
                new Vector3d(0.7, 1.3, -2.0)
        };
        for (Vector3d l : locals) {
            assertEquals(0.0, g.toLocal(g.fromLocal(l)).distance(l), 1e-12,
                    "local -> world -> local 必须回到原坐标: " + l);
        }
    }

    @Test
    void yaw45SignedDistanceUsesRotatedNormal() {
        PortalGeometry g = yaw45();
        Vector3d n = g.normal();

        assertEquals(5.0, g.signedDistance(new Vector3d(g.origin()).fma(5.0, n)), 1e-12);
        assertEquals(-5.0, g.signedDistance(new Vector3d(g.origin()).fma(-5.0, n)), 1e-12);
        assertEquals(0.0, g.signedDistance(new Vector3d(g.origin())), 1e-12);

        // 关键点：同样"沿世界 +Z 偏移 5 格"的点，到门的距离必须是 5·cos45°，而不是 5。
        // 若有人把 signedDistance 退回成 p.z - origin.z，这里会立刻变成 5.0。
        Vector3d alongWorldZ = new Vector3d(g.origin()).add(new Vector3d(0, 0, 5));
        assertEquals(5.0 * S45, g.signedDistance(alongWorldZ), 1e-12);
    }

    @Test
    void yaw45LocalCoordinatesFollowRotatedBasis() {
        PortalGeometry g = yaw45();

        Vector3d alongW = g.toLocal(new Vector3d(g.origin()).fma(2.0, g.axisW()));
        assertEquals(2.0, alongW.x, 1e-12);
        assertEquals(0.0, alongW.y, 1e-12);
        assertEquals(0.0, alongW.z, 1e-12);

        Vector3d alongH = g.toLocal(new Vector3d(g.origin()).fma(3.0, g.axisH()));
        assertEquals(0.0, alongH.x, 1e-12);
        assertEquals(3.0, alongH.y, 1e-12);

        Vector3d mixed = g.toLocal(new Vector3d(g.origin())
                .fma(0.5, g.axisW()).fma(1.5, g.axisH()).fma(0.25, g.normal()));
        assertEquals(0.5, mixed.x, 1e-12);
        assertEquals(1.5, mixed.y, 1e-12);
        assertEquals(0.25, mixed.z, 1e-12);
    }

    @Test
    void yaw45RectBoundsStayInclusive() {
        PortalGeometry g = yaw45();

        Vector3d inside = g.toLocal(new Vector3d(g.origin()).fma(0.25, g.axisW()).fma(0.25, g.axisH()));
        assertTrue(g.containsLocal(inside.x, inside.y));

        // 旋转后边界仍是闭区间：正好落在 (width, height) 上算"在内"
        Vector3d farCorner = g.toLocal(new Vector3d(g.origin()).fma(2.0, g.axisW()).fma(3.0, g.axisH()));
        assertEquals(2.0, farCorner.x, 1e-12);
        assertEquals(3.0, farCorner.y, 1e-12);
        assertTrue(g.containsLocal(farCorner.x, farCorner.y));

        // 偏出 1e-9 就不在内——边界不含数值余量
        Vector3d justOutside = g.toLocal(new Vector3d(g.origin()).fma(2.0 + 1e-9, g.axisW()).fma(3.0, g.axisH()));
        assertFalse(g.containsLocal(justOutside.x, justOutside.y));
    }

    /** axisH = +X、axisW = +Y：门竖直但"上"方向被卷了 90°，法向因此水平指向 -Z。 */
    private static PortalGeometry verticalRolled90() {
        return new PortalGeometry(new Vector3d(5, 0, 8),
                new Vector3d(0, 1, 0), new Vector3d(1, 0, 0), 2, 3);
    }

    @Test
    void verticalPortalNormalIsHorizontal() {
        Vector3d n = verticalRolled90().normal();
        assertEquals(0.0, n.x, 1e-12);
        assertEquals(0.0, n.y, 1e-12);
        assertEquals(-1.0, n.z, 1e-12);
        assertEquals(1.0, n.length(), 1e-12);
    }

    @Test
    void verticalPortalRoundTripAndDistanceAreSelfConsistent() {
        PortalGeometry g = verticalRolled90();
        Vector3d n = g.normal();

        assertEquals(4.0, g.signedDistance(new Vector3d(g.origin()).fma(4.0, n)), 1e-12);
        assertEquals(-4.0, g.signedDistance(new Vector3d(g.origin()).fma(-4.0, n)), 1e-12);

        Vector3d p = new Vector3d(7.3, 2.1, 3.9);
        assertEquals(0.0, g.fromLocal(g.toLocal(p)).distance(p), 1e-12);
    }

    @Test
    void verticalPortalAxesFollowBasis() {
        PortalGeometry g = verticalRolled90();

        // u 沿 axisW = +Y：竖直方向上的位移体现在 u 上，而不是 v
        Vector3d up = g.toLocal(new Vector3d(g.origin()).add(new Vector3d(0, 1.5, 0)));
        assertEquals(1.5, up.x, 1e-12);
        assertEquals(0.0, up.y, 1e-12);

        // v 沿 axisH = +X
        Vector3d side = g.toLocal(new Vector3d(g.origin()).add(new Vector3d(1.5, 0, 0)));
        assertEquals(0.0, side.x, 1e-12);
        assertEquals(1.5, side.y, 1e-12);

        assertTrue(g.containsLocal(2.0, 3.0));
        assertFalse(g.containsLocal(2.0 + 1e-9, 3.0));
        assertFalse(g.containsLocal(2.0, -1e-9));
    }

    /** axisH 指向水平斜 45°（1/√2, 0, 1/√2），与竖直的 axisW = +Y 仍正交。 */
    @Test
    void verticalPortalWithObliqueHeightAxisStaysConsistent() {
        PortalGeometry g = new PortalGeometry(new Vector3d(-2, 6, 1),
                new Vector3d(0, 1, 0), new Vector3d(S45, 0, S45), 2, 3);

        Vector3d n = g.normal();
        assertEquals(S45, n.x, 1e-12);
        assertEquals(0.0, n.y, 1e-12);
        assertEquals(-S45, n.z, 1e-12);

        Vector3d p = new Vector3d(0.7, 7.2, 3.3);
        assertEquals(0.0, g.fromLocal(g.toLocal(p)).distance(p), 1e-12);
        assertEquals(2.5, g.signedDistance(new Vector3d(g.origin()).fma(2.5, n)), 1e-12);
        assertEquals(-2.5, g.signedDistance(new Vector3d(g.origin()).fma(-2.5, n)), 1e-12);
    }

    /** 绕 axisW 仰起 45°：法向随之离开水平面，符号判定必须跟着法向而不是跟着某个世界轴。 */
    @Test
    void pitchedPortalSignedDistanceFollowsNormal() {
        PortalGeometry g = new PortalGeometry(new Vector3d(0, 5, 0),
                new Vector3d(1, 0, 0), new Vector3d(0, S45, S45), 2, 3);

        Vector3d n = g.normal();
        assertEquals(0.0, n.x, 1e-12);
        assertEquals(-S45, n.y, 1e-12);
        assertEquals(S45, n.z, 1e-12);

        assertEquals(3.0, g.signedDistance(new Vector3d(g.origin()).fma(3.0, n)), 1e-12);
        assertEquals(-3.0, g.signedDistance(new Vector3d(g.origin()).fma(-3.0, n)), 1e-12);

        Vector3d p = new Vector3d(1.4, 5.9, 2.2);
        assertEquals(0.0, g.fromLocal(g.toLocal(p)).distance(p), 1e-12);
    }
}
