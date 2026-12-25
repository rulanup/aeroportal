package com.aeroportal.client;

import com.aeroportal.portal.PortalGeometry;
import java.util.Random;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 纯无头 JUnit：对拍优化后的 AABB 支撑点半空间判定与基线 8 角 signedDistance 参考公式。
 * 只使用纯数学类（PortalGeometry/Vector3d/AABB/Vec3），不触碰 Minecraft 单例或 GL。
 */
class Agent1EntityClipMathTest {

    @Test
    void randomizedPortalsMatchEightCornerReferenceAcrossThirtyThousandCases() {
        Random rnd = new Random(0xA1E4717L);
        double[] epsilons = {0.05, 0.5, 0.0, 0.13, 2.5};
        int mismatches = 0;
        for (int i = 0; i < 30_000; i++) {
            PortalGeometry dst = randomGeometry(rnd, 150.0);
            double epsilon = epsilons[i % epsilons.length];
            AABB box;
            Vec3 pos;
            if (i % 13 == 0) {
                box = null;
            } else {
                // 一半箱体跨门或靠近门面边界（提高阈值边界命中率），一半随机散布。
                double centerD = (i % 2 == 0)
                        ? -epsilon + (rnd.nextDouble() - 0.5) * 0.4
                        : (rnd.nextDouble() - 0.5) * 12.0;
                box = boxAroundLocal(dst, rnd.nextDouble() * dst.width(),
                        rnd.nextDouble() * dst.height(), centerD,
                        0.2 + rnd.nextDouble() * 3.0, 0.2 + rnd.nextDouble() * 4.0);
            }
            pos = i % 7 == 0 ? null : randomPointNear(dst, rnd, epsilon);
            boolean expected = referenceShouldRenderEntityWithEpsilon(dst, box, pos, epsilon);
            boolean actual = PortalRenderContext.shouldRenderEntityWithEpsilon(dst, box, pos, epsilon);
            if (expected != actual) {
                mismatches++;
            }
        }
        assertEquals(0, mismatches, "30000 组随机门/AABB 裁剪判定必须与基线 8 角公式 0 差异");
    }

    @Test
    void exactEpsilonBoundaryAndLargeWorldCoordinatesMatchReference() {
        Random rnd = new Random(0xBEEF551L);
        double[] epsilons = {0.05, 0.5, 0.0};
        double[] offsets = {0.0, 1.0e-16, -1.0e-16, 1.0e-12, -1.0e-12, 5.0e-5, -5.0e-5, 2.0e-4, -2.0e-4};
        int mismatches = 0;
        int cases = 0;
        double[] centers = {0.0, 2.5e7, -2.5e7, 6.4e6, -6.4e6};

        for (double cx : centers) {
            for (int k = 0; k < 600; k++) {
                PortalGeometry dst = k % 3 == 0
                        ? new PortalGeometry(new Vector3d(cx, 64.5, cx * 0.5),
                                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 4.0, 6.0)
                        : (k % 3 == 1 ? new PortalGeometry(new Vector3d(cx, 64.0, cx * 0.5),
                                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 4.0, 6.0).flipped()
                        : randomGeometry(rnd, Math.min(200.0, Math.abs(cx))));
                for (double eps : epsilons) {
                    for (double off : offsets) {
                        // 沿门法向精确落在 -eps + off 的位置构造箱体最大支撑点
                        Vector3d n = dst.normal();
                        Vector3d o = dst.origin();
                        Vector3d anchor = new Vector3d(o).fma(0.4, n); // 门面附近一点
                        // 用平移法向得到目标平面，再围绕它构造非退化 AABB
                        Vector3d planePoint = new Vector3d(anchor).fma(-eps + off, n);
                        AABB box = new AABB(
                                planePoint.x - 0.3, planePoint.y - 0.5, planePoint.z - 0.3,
                                planePoint.x + 0.3, planePoint.y + 0.5, planePoint.z + 0.3);
                        Vec3 pos = new Vec3(planePoint.x, planePoint.y, planePoint.z);
                        boolean expected = referenceShouldRenderEntityWithEpsilon(dst, box, pos, eps);
                        boolean actual = PortalRenderContext.shouldRenderEntityWithEpsilon(dst, box, pos, eps);
                        if (expected != actual) {
                            mismatches++;
                        }
                        cases++;
                    }
                }
            }
        }
        assertEquals(0, mismatches, "精确 epsilon 边界与超大坐标下也必须 0 差异（实际对拍组数 " + cases + "）");
    }

    @Test
    void publicWrappersAndNullDestinationSemanticsUnchanged() {
        PortalGeometry dst = new PortalGeometry(new Vector3d(0.0, 0.0, 0.5),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2.0, 3.0);
        assertEquals(true, PortalRenderContext.shouldRenderEntityWithEpsilon(null, null, null, 0.05));
        assertEquals(true, PortalRenderContext.shouldRenderEntityInPortal(
                dst, new AABB(0.5, 0.5, 0.1, 1.5, 2.0, 0.9), new Vec3(1.0, 0.5, 0.5)));
        assertEquals(false, PortalRenderContext.shouldRenderEntityInPortal(
                dst, new AABB(0.5, 0.5, -1.5, 1.5, 2.0, -0.2), new Vec3(1.0, 0.5, -0.8)));
        assertEquals(false, PortalRenderContext.shouldRenderLocalPlayerInPortal(
                dst, null, new Vec3(1.0, 0.5, -1.0)));
    }

    private static PortalGeometry randomGeometry(Random rnd, double spread) {
        Vector3d w = new Vector3d(rnd.nextDouble() - 0.5, rnd.nextDouble() - 0.5, rnd.nextDouble() - 0.5);
        if (w.lengthSquared() < 1.0e-6) {
            w.set(1, 0, 0);
        }
        w.normalize();
        Vector3d helper = Math.abs(w.y) < 0.9 ? new Vector3d(0, 1, 0) : new Vector3d(1, 0, 0);
        Vector3d h = new Vector3d(helper).sub(new Vector3d(w).mul(helper.dot(w))).normalize();
        Vector3d origin = new Vector3d((rnd.nextDouble() - 0.5) * spread,
                (rnd.nextDouble() - 0.5) * spread, (rnd.nextDouble() - 0.5) * spread);
        double width = 0.5 + rnd.nextDouble() * 14.0;
        double height = 0.5 + rnd.nextDouble() * 14.0;
        return new PortalGeometry(origin, w, h, width, height);
    }

    private static AABB boxAroundLocal(PortalGeometry g, double u, double v, double d, double sizeU, double sizeV) {
        Vector3d center = g.fromLocal(new Vector3d(u, v, d));
        double hu = Math.min(sizeU, sizeV) * 0.5 + 0.2;
        double hv = Math.max(sizeU, sizeV) * 0.5 + 0.2;
        return new AABB(center.x - hu, center.y - hv, center.z - hu,
                center.x + hu, center.y + hv, center.z + hu);
    }

    private static Vec3 randomPointNear(PortalGeometry g, Random rnd, double epsilon) {
        Vector3d p = g.fromLocal(new Vector3d(rnd.nextDouble() * g.width(), rnd.nextDouble() * g.height(),
                -epsilon + (rnd.nextDouble() - 0.5) * 1.2));
        return new Vec3(p.x, p.y, p.z);
    }

    /** 基线 PortalRenderContext.shouldRenderEntityWithEpsilon 原样参考实现（独立于被测代码）。 */
    private static boolean referenceShouldRenderEntityWithEpsilon(PortalGeometry destination,
                                                                  AABB entityBox,
                                                                  Vec3 entityPos,
                                                                  double epsilon) {
        if (destination == null) {
            return true;
        }
        if (entityBox != null) {
            double maxSigned = Double.NEGATIVE_INFINITY;
            for (int ix = 0; ix <= 1; ix++) {
                double x = ix == 0 ? entityBox.minX : entityBox.maxX;
                for (int iy = 0; iy <= 1; iy++) {
                    double y = iy == 0 ? entityBox.minY : entityBox.maxY;
                    for (int iz = 0; iz <= 1; iz++) {
                        double z = iz == 0 ? entityBox.minZ : entityBox.maxZ;
                        double d = destination.signedDistance(new Vector3d(x, y, z));
                        if (d > maxSigned) {
                            maxSigned = d;
                        }
                    }
                }
            }
            if (maxSigned >= -epsilon) {
                return true;
            }
        }
        if (entityPos != null) {
            return destination.signedDistance(new Vector3d(entityPos.x, entityPos.y, entityPos.z)) >= -epsilon;
        }
        return false;
    }
}
