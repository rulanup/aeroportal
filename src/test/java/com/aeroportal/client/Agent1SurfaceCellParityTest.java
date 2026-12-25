package com.aeroportal.client;

import com.aeroportal.portal.PortalApertureCells;
import com.aeroportal.portal.PortalGeometry;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import net.minecraft.core.BlockPos;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 纯无头 JUnit：对拍标量化后的 sampleCell / cellCorners 与基线 Vector3d fma 实现。
 * 只测纯几何与 BlockPos 值，不触碰 World、Minecraft 单例或 GL。
 */
class Agent1SurfaceCellParityTest {

    @Test
    void sampleCellMatchesBaselineBlockPosAcrossFractionalAndCenteredStrips() {
        Random rnd = new Random(0x5A11C311L);
        List<PortalGeometry> geometries = new ArrayList<>();
        // 与 AnchorSurfaceTest 同类的非整数宽高原型 + 居中/非居中平面门
        geometries.add(new PortalGeometry(new Vector3d(100.6, 7, 2.5),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2.25, 2.5));
        geometries.add(new PortalGeometry(new Vector3d(10.5, 64.0, 3.5),
                new Vector3d(0, 0, -1), new Vector3d(0, 1, 0), 3.0, 2.0));
        geometries.add(new PortalGeometry(new Vector3d(10.0, 64.0, 3.5),
                new Vector3d(0, 0, -1), new Vector3d(0, 1, 0), 3.0, 2.0));
        geometries.add(new PortalGeometry(new Vector3d(0, 0.5, 0),
                new Vector3d(1, 0, 0), new Vector3d(0, 0, -1), 1.5, 4.5));
        for (int i = 0; i < 1000; i++) {
            geometries.add(randomGeometry(rnd, i % 3 == 0));
        }

        double[] offsets = {0.0, 0.0, 0.0, 0.49, -0.25, 1.0};
        long sampleChecks = 0;
        long cornerChecks = 0;
        for (PortalGeometry g : geometries) {
            int uMax = (int) Math.ceil(g.width()) + 2;
            int vMax = (int) Math.ceil(g.height()) + 2;
            for (int u = 0; u <= uMax; u++) {
                for (int v = 0; v <= vMax; v++) {
                    BlockPos expectedCell = referenceSampleCell(g, u, v);
                    BlockPos actualCell = PortalSurfaceRenderer.sampleCell(g, u, v);
                    assertEquals(expectedCell, actualCell,
                            "sampleCell 对拍失败 g=" + g + " u=" + u + " v=" + v);
                    sampleChecks++;

                    for (double offset : offsets) {
                        Vector3d[] expectedC = referenceCellCorners(g, u, v, offset);
                        Vector3d[] actualC = PortalSurfaceRenderer.cellCorners(g, u, v, offset);
                        assertEquals(4, actualC.length);
                        for (int k = 0; k < 4; k++) {
                            assertEquals(expectedC[k].x, actualC[k].x, 1e-12);
                            assertEquals(expectedC[k].y, actualC[k].y, 1e-12);
                            assertEquals(expectedC[k].z, actualC[k].z, 1e-12);
                        }
                        cornerChecks++;
                    }
                }
            }
        }
        // 每个几何 u/v 循环次数保证 >= 4 次（ceil(w)>=1 时 uMax>=3 含两端），1004 个几何保证 >= 16,064 组对拍。
        assertEquals(true, sampleChecks > 10_000 && cornerChecks > 60_000,
                "覆盖样本量足够大（sample=" + sampleChecks + ", corner=" + cornerChecks + "）");
    }

    @Test
    void knownAnchorStripCoordinatesRemainExact() {
        PortalGeometry g = new PortalGeometry(new Vector3d(100.6, 7, 2.5),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2.25, 2.5);
        Vector3d[] q = PortalSurfaceRenderer.cellCorners(g, 2, 2, 0);
        assertEquals(102.85, q[2].x, 1e-8);
        assertEquals(9.5, q[2].y, 1e-8);
        assertEquals(new BlockPos(102, 9, 2), PortalSurfaceRenderer.sampleCell(g, 2, 2));
    }

    private static PortalGeometry randomGeometry(Random rnd, boolean axisAligned) {
        Vector3d origin = new Vector3d(rnd.nextDouble() * 60 - 30, rnd.nextDouble() * 40 + 10,
                rnd.nextDouble() * 60 - 30);
        if (rnd.nextBoolean()) {
            origin.x = Math.rint(origin.x) + (rnd.nextBoolean() ? 0.5 : 0.0);
        }
        if (rnd.nextBoolean()) {
            origin.y = Math.rint(origin.y) + (rnd.nextBoolean() ? 0.5 : 0.0);
        }
        if (rnd.nextBoolean()) {
            origin.z = Math.rint(origin.z) + (rnd.nextBoolean() ? 0.5 : 0.0);
        }
        Vector3d w;
        Vector3d h;
        if (axisAligned) {
            int axis = rnd.nextInt(3);
            if (axis == 0) {
                w = new Vector3d(0, 1, 0);
                h = new Vector3d(0, 0, 1);
            } else if (axis == 1) {
                w = new Vector3d(1, 0, 0);
                h = new Vector3d(0, 0, 1);
            } else {
                w = new Vector3d(1, 0, 0);
                h = new Vector3d(0, 1, 0);
            }
            if (rnd.nextBoolean()) {
                w.negate();
            }
        } else {
            w = new Vector3d(rnd.nextDouble() - 0.5, rnd.nextDouble() - 0.5, rnd.nextDouble() - 0.5);
            if (w.lengthSquared() < 1.0e-6) {
                w.set(1.0, 0.0, 0.0);
            }
            w.normalize();
            Vector3d helper = Math.abs(w.y) < 0.9 ? new Vector3d(0, 1, 0) : new Vector3d(1, 0, 0);
            h = new Vector3d(helper).sub(new Vector3d(w).mul(helper.dot(w))).normalize();
        }
        double width = 0.4 + rnd.nextDouble() * 7.0;
        double height = 0.4 + rnd.nextDouble() * 6.0;
        if (axisAligned && rnd.nextBoolean()) {
            width = 1 + rnd.nextInt(5);
            height = 1 + rnd.nextInt(5);
        }
        return new PortalGeometry(origin, w, h, width, height);
    }

    /** 基线 PortalSurfaceRenderer.sampleCell 原样参考实现。 */
    private static BlockPos referenceSampleCell(PortalGeometry geometry, int u, int v) {
        if (u + 1 <= geometry.width() && v + 1 <= geometry.height()) {
            return PortalApertureCells.blockAt(geometry, u, v);
        }
        double depth = PortalApertureCells.isCenteredOnBlockLayer(geometry) ? 0 : -.5;
        var p = geometry.fromLocal(new Vector3d((u + Math.min(u + 1, geometry.width())) / 2,
                (v + Math.min(v + 1, geometry.height())) / 2, depth));
        return BlockPos.containing(p.x, p.y, p.z);
    }

    /** 基线 PortalSurfaceRenderer.cellCorners 原样参考实现。 */
    private static Vector3d[] referenceCellCorners(PortalGeometry geometry, int u, int v, double normalOffset) {
        Vector3d origin = geometry.origin();
        Vector3d w = geometry.axisW();
        Vector3d h = geometry.axisH();
        Vector3d lift = new Vector3d(geometry.normal()).mul(normalOffset);
        return new Vector3d[]{
                new Vector3d(origin).fma(u, w).fma(v, h).add(lift),
                new Vector3d(origin).fma(Math.min(u + 1, geometry.width()), w).fma(v, h).add(lift),
                new Vector3d(origin).fma(Math.min(u + 1, geometry.width()), w)
                        .fma(Math.min(v + 1, geometry.height()), h).add(lift),
                new Vector3d(origin).fma(u, w).fma(Math.min(v + 1, geometry.height()), h).add(lift)
        };
    }
}
