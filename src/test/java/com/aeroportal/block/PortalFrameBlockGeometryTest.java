package com.aeroportal.block;

import com.aeroportal.portal.PortalDoorGeometry;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link PortalFrameBlock#geometryFor} 的门平面落面判据。
 *
 * <p><b>这里钉的是哪条性质：</b>门框层沿法向轴占据 {@code [min, min+1]}，门平面必须贴在
 * <b>靠近玩家</b>的那一面，于是门框整体永远落在 {@code d ∈ [-1, 0]}（背面）。渲染侧
 * （{@code PortalRenderHook} 的斜裁剪前推量推导）与几何侧都按这条前提写。
 *
 * <p><b>为什么必须两端都测：</b>旧实现把平面无条件放在 {@code min}，只有玩家站负侧时满足
 * 上述不变式；站正侧时门框整体落在 {@code d ∈ [0, +1]} —— 观察者与门平面之间多出整整
 * 一格厚的门洞内壁，斜看时挡在门面之前。那是"门框厚重"的几何根因，而它在<b>单侧</b>
 * 建门时才会出现，只测一侧等于没测。
 */
class PortalFrameBlockGeometryTest {

    private static final ResourceKey<Level> DIM = Level.OVERWORLD;

    /** 沿 X 铺开的门框：4x4 外沿、2x2 内腔，位于 z=0 那一层。 */
    private static final BlockPos A_X = new BlockPos(0, 0, 0);
    private static final BlockPos B_X = new BlockPos(3, 3, 0);

    /** 沿 Z 铺开的门框：4x4 外沿、2x2 内腔，位于 x=0 那一层。 */
    private static final BlockPos A_Z = new BlockPos(0, 0, 0);
    private static final BlockPos B_Z = new BlockPos(0, 3, 3);

    private static Vector3d player(double x, double y, double z) {
        return new Vector3d(x, y, z);
    }

    /** 门框环上的方块（外沿矩形去掉内腔矩形），返回方块中心。 */
    private static List<Vector3d> ringCenters(BlockPos a, BlockPos b) {
        int minX = Math.min(a.getX(), b.getX());
        int minY = Math.min(a.getY(), b.getY());
        int minZ = Math.min(a.getZ(), b.getZ());
        int maxX = Math.max(a.getX(), b.getX());
        int maxY = Math.max(a.getY(), b.getY());
        int maxZ = Math.max(a.getZ(), b.getZ());
        List<Vector3d> centers = new ArrayList<>();
        for (int x = minX; x <= maxX; x++) {
            for (int y = minY; y <= maxY; y++) {
                for (int z = minZ; z <= maxZ; z++) {
                    boolean onPerimeter = x == minX || x == maxX || y == minY || y == maxY || z == minZ || z == maxZ;
                    if (onPerimeter) {
                        centers.add(new Vector3d(x + 0.5, y + 0.5, z + 0.5));
                    }
                }
            }
        }
        return centers;
    }

    /**
     * 两端建门都必须满足 {@code 门框 ⊂ d ∈ [-1, 0]}，且法向指向玩家一侧。
     *
     * <p>{@code d} 是相对门平面的有符号距离，正方向沿法向。法向按约定指向"进入侧"，
     * 也就是玩家站的那一侧；门框在背面，所以 d 必须为负、且不小于 -1（不超过一层方块）。
     */
    private void assertFrameBehindPlane(BlockPos a, BlockPos b, Vector3d playerPos, String orientation) {
        PortalDoorGeometry door = PortalFrameBlock.geometryFor(DIM, a, b, playerPos, null);

        Vector3d origin = door.origin();
        Vector3d normal = new Vector3d(door.axisW()).cross(door.axisH()).normalize();

        // 法向必须指向玩家：否则"进入侧"判反，渲染端的虚拟相机与斜裁剪都会选错边
        double side = normal.dot(new Vector3d(playerPos).sub(origin));
        assertTrue(side > 0.0, orientation + ": 法向必须指向玩家一侧，实际 dot=" + side);

        for (Vector3d center : ringCenters(a, b)) {
            double d = normal.dot(new Vector3d(center).sub(origin));
            assertTrue(d <= 1.0e-9, orientation + ": 门框不得越过门平面（观察者一侧），方块中心 d=" + d);
            assertTrue(d >= -1.0 - 1.0e-9, orientation + ": 门框不得深于一层方块，方块中心 d=" + d);
        }
    }

    @Test
    void frameStaysBehindPlaneWhenPlayerIsOnNegativeSide() {
        assertFrameBehindPlane(A_X, B_X, player(1.5, 1.5, -5.0), "沿X/负侧");
        assertFrameBehindPlane(A_Z, B_Z, player(-5.0, 1.5, 1.5), "沿Z/负侧");
    }

    @Test
    void frameStaysBehindPlaneWhenPlayerIsOnPositiveSide() {
        // 旧实现在这两个朝向下把门平面留在 min 面，门框整体落在观察者一侧（d ∈ [0, 1]）
        assertFrameBehindPlane(A_X, B_X, player(1.5, 1.5, 5.0), "沿X/正侧");
        assertFrameBehindPlane(A_Z, B_Z, player(5.0, 1.5, 1.5), "沿Z/正侧");
    }

    /**
     * 修正落面不得改变内腔在门平面上的投影。
     *
     * <p>把平面推到另一面，只允许沿法向平移 1 格；内腔覆盖的 {@code (u, v)} 范围必须逐位不变。
     * 若这条不成立，说明"换落面"顺手把内腔也挪了——那会让已经建好的门对不上门框，
     * 属于比原缺陷更严重的回归。
     *
     * <p><b>比的是投影而不是角点世界坐标：</b>平面沿法向移动，角点当然会跟着移动
     * （法向那一维差 1 格），拿世界坐标逐点比必然失败——那是预期行为，不是回归。
     */
    @Test
    void planePlacementDoesNotMoveTheApertureRectangle() {
        assertSameAperture(A_X, B_X, player(1.5, 1.5, -5.0), player(1.5, 1.5, 5.0), "沿X");
        assertSameAperture(A_Z, B_Z, player(-5.0, 1.5, 1.5), player(5.0, 1.5, 1.5), "沿Z");
    }

    private void assertSameAperture(BlockPos a, BlockPos b, Vector3d negativeSide, Vector3d positiveSide,
                                    String orientation) {
        PortalDoorGeometry fromNegative = PortalFrameBlock.geometryFor(DIM, a, b, negativeSide, null);
        PortalDoorGeometry fromPositive = PortalFrameBlock.geometryFor(DIM, a, b, positiveSide, null);

        assertEquals(fromNegative.width(), fromPositive.width(), 1.0e-9, orientation + ": 内腔宽度必须一致");
        assertEquals(fromNegative.height(), fromPositive.height(), 1.0e-9, orientation + ": 内腔高度必须一致");

        Vector3d normal = new Vector3d(fromNegative.axisW()).cross(fromNegative.axisH()).normalize();
        assertSameProjection(corners(fromNegative), corners(fromPositive), normal, orientation);

        // 两种朝向在法向上的差别必须**恰好是 1 格**（平面贴到靠近玩家的那一面）。
        // 平面内的差别不参与断言：翻转朝向时锚点合法地换到另一端（差一个门宽），
        // 内腔是否真的没动，由上面对投影包围盒的比对来钉。
        Vector3d originDelta = new Vector3d(fromPositive.origin()).sub(fromNegative.origin());
        assertEquals(1.0, Math.abs(normal.dot(originDelta)), 1.0e-9,
                orientation + ": 门平面沿法向只应平移 1 格");
    }

    /** 逐轴比较两组角点在**非法向轴**上的轴对齐包围盒（法向那一维差 1 格属预期）。 */
    private static void assertSameProjection(Vector3d[] left, Vector3d[] right, Vector3d normal,
                                             String orientation) {
        for (int axis = 0; axis < 3; axis++) {
            if (Math.abs(component(normal, axis)) > 0.5) {
                continue;
            }
            assertEquals(minOnAxis(left, axis), minOnAxis(right, axis), 1.0e-9,
                    orientation + ": 内腔沿轴 " + axis + " 的最小端被挪动了");
            assertEquals(maxOnAxis(left, axis), maxOnAxis(right, axis), 1.0e-9,
                    orientation + ": 内腔沿轴 " + axis + " 的最大端被挪动了");
        }
    }

    private static double component(Vector3d v, int axis) {
        return axis == 0 ? v.x : axis == 1 ? v.y : v.z;
    }

    private static double minOnAxis(Vector3d[] points, int axis) {
        double min = Double.POSITIVE_INFINITY;
        for (Vector3d p : points) {
            min = Math.min(min, component(p, axis));
        }
        return min;
    }

    private static double maxOnAxis(Vector3d[] points, int axis) {
        double max = Double.NEGATIVE_INFINITY;
        for (Vector3d p : points) {
            max = Math.max(max, component(p, axis));
        }
        return max;
    }

    private static Vector3d[] corners(PortalDoorGeometry door) {
        Vector3d origin = door.origin();
        Vector3d w = new Vector3d(door.axisW()).mul(door.width());
        Vector3d h = new Vector3d(door.axisH()).mul(door.height());
        return new Vector3d[]{
                new Vector3d(origin),
                new Vector3d(origin).add(w),
                new Vector3d(origin).add(w).add(h),
                new Vector3d(origin).add(h)
        };
    }
}
