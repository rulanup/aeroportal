package com.aeroportal.portal;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.AABB;
import org.joml.Vector3d;

/**
 * 跨门碰撞投影（Destination-to-Source Collision Projection）。
 *
 * <p>为什么需要它：门内画的是对侧世界，但碰撞箱只有源侧真实方块。竖直门对着水平草地门时，
 * 门里那堵"竖起来的草方块"在物理上是空的，玩家会直接穿过去。IP 的做法是把目标侧地形的
 * {@code CollisionShape} 经门变换回源空间，一起参与碰撞求解。
 *
 * <p>这里做的是同一件事的轻量版：
 * <ol>
 *   <li>实体包围盒接近源门平面（{@link #REACH} 内）且与孔径矩形有重叠时才采样；</li>
 *   <li>把实体盒映射到目标门空间，按膨胀后的范围取有限个小方块（{@link #MAX_BLOCKS} 上限）；</li>
 *   <li>每个方块碰撞箱的 8 个角经 {@link PortalTransform#mapPosition} 变换回源空间，取包围盒
 *       —— 门对齐方块轴时该包围盒是精确的，斜置门是保守近似；</li>
 *   <li>结果裁剪到孔径矩形：门旁不该出现隐形墙（{@link #MAX_SHAPES} 上限）。</li>
 * </ol>
 *
 * <p>投影只在实体<b>朝门面运动</b>时生效（{@link #isApproaching}）：刚穿门出来时速度朝外，
 * 若仍投影就会把玩家卡在出口——那是"死锁"而不是碰撞。
 */
public final class CrossPortalCollision {

    /** 门前触发距离（格）：脚踩在平面上时 d=0，迈一步就进范围。 */
    public static final double REACH = 1.75;

    /** 允许略微在平面之后仍参与投影（贴着门面站立时的浮点抖动）。 */
    public static final double BEHIND_TOLERANCE = 0.10;

    /** 单次投影最多访问的方块数。 */
    public static final int MAX_BLOCKS = 512;

    /** 单次投影最多产出的碰撞箱数。 */
    public static final int MAX_SHAPES = 256;

    private static final double MIN_EXTENT = 1.0e-4;

    /**
     * 判定"朝门面运动"的最小法向速度（格/tick）。
     *
     * <p>必须与粗筛用同一个常量：粗筛放行、{@link #isApproaching} 又否掉，等于白做一次几何解析；
     * 反过来则会让纯噪声级别的抖动触发采样。1e-6 远低于任何真实移动（玩家约 0.1~0.3 格/tick）。
     */
    public static final double MIN_APPROACH_SPEED = 1.0e-6;

    /** 取某个方块位置上的碰撞箱；由调用方决定用哪个 Level / 视图。 */
    @FunctionalInterface
    public interface BlockBoxSampler {
        void forEachCollisionBox(BlockPos pos, Consumer<AABB> sink);
    }

    private CrossPortalCollision() {
    }

    /**
     * 把 {@code from} 空间里的轴对齐盒映射到 {@code to} 空间。
     *
     * <p>8 个角逐一变换后取包围盒：门与方块轴对齐（竖直门↔水平门这种 90° 情形）时结果精确，
     * 斜置门是保守近似——宁可多挡一点，也不让玩家穿模。
     */
    public static AABB mapBox(PortalGeometry from, PortalGeometry to, AABB box) {
        double minX = Double.POSITIVE_INFINITY;
        double minY = Double.POSITIVE_INFINITY;
        double minZ = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY;
        double maxY = Double.NEGATIVE_INFINITY;
        double maxZ = Double.NEGATIVE_INFINITY;
        Vector3d corner = new Vector3d(), mapped = new Vector3d();
        for (int i = 0; i < 8; i++) {
            corner.set((i & 1) == 0 ? box.minX : box.maxX,
                    (i & 2) == 0 ? box.minY : box.maxY,
                    (i & 4) == 0 ? box.minZ : box.maxZ);
            PortalTransform.mapPosition(from, to, corner, mapped);
            minX = Math.min(minX, mapped.x);
            minY = Math.min(minY, mapped.y);
            minZ = Math.min(minZ, mapped.z);
            maxX = Math.max(maxX, mapped.x);
            maxY = Math.max(maxY, mapped.y);
            maxZ = Math.max(maxZ, mapped.z);
        }
        return new AABB(minX, minY, minZ, maxX, maxY, maxZ);
    }

    /** 运动是否朝着门面（法向反方向）。刚穿门离开时速度沿法向，必须返回 false。 */
    public static boolean isApproaching(PortalGeometry src, Vector3d movement) {
        if (src == null || movement == null) {
            return false;
        }
        return movement.dot(src.normal()) < -MIN_APPROACH_SPEED;
    }

    /** 实体是否处在"门前触发带"内：平面附近 + 孔径矩形有重叠。 */
    public static boolean isWithinEntryBand(PortalGeometry src, AABB entityBox) {
        if (src == null || entityBox == null || entityBox.hasNaN()) {
            return false;
        }
        double cx = (entityBox.minX + entityBox.maxX) * 0.5;
        double cy = (entityBox.minY + entityBox.maxY) * 0.5;
        double cz = (entityBox.minZ + entityBox.maxZ) * 0.5;
        double distance = src.normalRef().dot(cx - src.origin().x, cy - src.origin().y, cz - src.origin().z);
        if (!(distance > -BEHIND_TOLERANCE && distance <= REACH)) {
            return false;
        }
        double uMin = Double.POSITIVE_INFINITY, uMax = Double.NEGATIVE_INFINITY;
        double vMin = Double.POSITIVE_INFINITY, vMax = Double.NEGATIVE_INFINITY;
        Vector3d ox = src.origin(), aw = src.axisW(), ah = src.axisH();
        for (int i = 0; i < 8; i++) {
            double dx = ((i & 1) == 0 ? entityBox.minX : entityBox.maxX) - ox.x;
            double dy = ((i & 2) == 0 ? entityBox.minY : entityBox.maxY) - ox.y;
            double dz = ((i & 4) == 0 ? entityBox.minZ : entityBox.maxZ) - ox.z;
            double u = aw.dot(dx, dy, dz);
            double v = ah.dot(dx, dy, dz);
            if (u < uMin) uMin = u;
            if (u > uMax) uMax = u;
            if (v < vMin) vMin = v;
            if (v > vMax) vMax = v;
        }
        return uMax > 0.0 && uMin < src.width()
                && vMax > 0.0 && vMin < src.height();
    }

    /** 采样目标侧地形并把碰撞箱投影回源空间（已裁剪到孔径矩形）。 */
    public static List<AABB> project(PortalGeometry src, PortalGeometry dst, AABB entityBox,
                                     BlockBoxSampler sampler) {
        List<AABB> shapes = new ArrayList<>();
        if (src == null || dst == null || sampler == null || !isWithinEntryBand(src, entityBox)) {
            return shapes;
        }
        AABB destinationBox = mapBox(src, dst, entityBox).inflate(REACH);
        if (destinationBox.hasNaN()) {
            return shapes;
        }
        int minX = Mth.floor(destinationBox.minX);
        int minY = Mth.floor(destinationBox.minY);
        int minZ = Mth.floor(destinationBox.minZ);
        int maxX = Mth.floor(destinationBox.maxX);
        int maxY = Mth.floor(destinationBox.maxY);
        int maxZ = Mth.floor(destinationBox.maxZ);
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        double[] scratchExtents = new double[6];
        Consumer<AABB> sink = destinationShape -> {
            // 上限判断必须在 sink 内：单个方块可能吐出多个碰撞盒，仅在方块循环外层检查会让总数越过 MAX_SHAPES。
            if (shapes.size() >= MAX_SHAPES) {
                return;
            }
            AABB clipped = clipToAperture(src, mapBox(dst, src, destinationShape), scratchExtents);
            if (clipped != null) {
                shapes.add(clipped);
            }
        };
        int budget = MAX_BLOCKS;
        outer:
        for (int x = minX; x <= maxX; x++) {
            for (int y = minY; y <= maxY; y++) {
                for (int z = minZ; z <= maxZ; z++) {
                    if (budget-- <= 0 || shapes.size() >= MAX_SHAPES) {
                        break outer;
                    }
                    cursor.set(x, y, z);
                    sampler.forEachCollisionBox(cursor, sink);
                }
            }
        }
        return shapes;
    }

    /** 用中心映射 + 3 个局部基方向极值求映射后 AABB：数学上等于 8 角 min/max（误差仅浮点舍入级）。 */
    public static AABB mapBoxBasis(PortalGeometry from, PortalGeometry to, AABB box) {
        double cx = (box.minX + box.maxX) * 0.5, cy = (box.minY + box.maxY) * 0.5, cz = (box.minZ + box.maxZ) * 0.5;
        Vector3d centerLocal = from.toLocal(new Vector3d(cx, cy, cz));
        Vector3d t = to.fromLocal(to.width() - centerLocal.x, centerLocal.y, -centerLocal.z);
        Vector3d r0 = rowOfM(to, from, 0), r1 = rowOfM(to, from, 1), r2 = rowOfM(to, from, 2);
        double halfX = (box.maxX - box.minX) * 0.5, halfY = (box.maxY - box.minY) * 0.5, halfZ = (box.maxZ - box.minZ) * 0.5;
        double ex = Math.abs(r0.x) * halfX + Math.abs(r0.y) * halfY + Math.abs(r0.z) * halfZ;
        double ey = Math.abs(r1.x) * halfX + Math.abs(r1.y) * halfY + Math.abs(r1.z) * halfZ;
        double ez = Math.abs(r2.x) * halfX + Math.abs(r2.y) * halfY + Math.abs(r2.z) * halfZ;
        return new AABB(t.x - ex, t.y - ey, t.z - ez, t.x + ex, t.y + ey, t.z + ez);
    }

    private static Vector3d rowOfM(PortalGeometry to, PortalGeometry from, int row) {
        Vector3d wa = to.axisW(), ha = to.axisH(), na = to.normalRef();
        double tw, th, tn;
        if (row == 0) { tw = wa.x; th = ha.x; tn = na.x; }
        else if (row == 1) { tw = wa.y; th = ha.y; tn = na.y; }
        else { tw = wa.z; th = ha.z; tn = na.z; }
        Vector3d sw = from.axisW(), sh = from.axisH(), sn = from.normalRef();
        return new Vector3d(
                -tw * sw.x + th * sh.x - tn * sn.x,
                -tw * sw.y + th * sh.y - tn * sn.y,
                -tw * sw.z + th * sh.z - tn * sn.z);
    }

    /** 把投影盒裁剪到孔径矩形（法向不裁）：门旁不该出现隐形墙。 */
    private static AABB clipToAperture(PortalGeometry src, AABB box, double[] extents) {
        if (box == null || box.hasNaN()) {
            return null;
        }
        localExtents(src, box, extents);
        double u0 = Math.max(extents[0], 0.0);
        double u1 = Math.min(extents[1], src.width());
        double v0 = Math.max(extents[2], 0.0);
        double v1 = Math.min(extents[3], src.height());
        if (u1 - u0 <= MIN_EXTENT || v1 - v0 <= MIN_EXTENT) {
            return null;
        }
        double d0 = extents[4];
        double d1 = extents[5];
        if (d1 - d0 <= MIN_EXTENT) {
            return null;
        }
        return aabbOfLocalBox(src, u0, u1, v0, v1, d0, d1);
    }

    /** 盒的 8 个角在门局部坐标里的 {@code [uMin,uMax,vMin,vMax,dMin,dMax]}，写入调用方 scratch。 */
    private static void localExtents(PortalGeometry geometry, AABB box, double[] out) {
        double uMin = Double.POSITIVE_INFINITY;
        double uMax = Double.NEGATIVE_INFINITY;
        double vMin = Double.POSITIVE_INFINITY;
        double vMax = Double.NEGATIVE_INFINITY;
        double dMin = Double.POSITIVE_INFINITY;
        double dMax = Double.NEGATIVE_INFINITY;
        Vector3d origin = geometry.origin(), aw = geometry.axisW(), ah = geometry.axisH(), an = geometry.normalRef();
        for (int i = 0; i < 8; i++) {
            double dx = ((i & 1) == 0 ? box.minX : box.maxX) - origin.x;
            double dy = ((i & 2) == 0 ? box.minY : box.maxY) - origin.y;
            double dz = ((i & 4) == 0 ? box.minZ : box.maxZ) - origin.z;
            double ux = aw.dot(dx, dy, dz), vy = ah.dot(dx, dy, dz), dz2 = an.dot(dx, dy, dz);
            if (ux < uMin) uMin = ux;
            if (ux > uMax) uMax = ux;
            if (vy < vMin) vMin = vy;
            if (vy > vMax) vMax = vy;
            if (dz2 < dMin) dMin = dz2;
            if (dz2 > dMax) dMax = dz2;
        }
        out[0] = uMin; out[1] = uMax; out[2] = vMin; out[3] = vMax; out[4] = dMin; out[5] = dMax;
    }

    private static AABB aabbOfLocalBox(PortalGeometry geometry, double u0, double u1,
                                       double v0, double v1, double d0, double d1) {
        double minX = Double.POSITIVE_INFINITY;
        double minY = Double.POSITIVE_INFINITY;
        double minZ = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY;
        double maxY = Double.NEGATIVE_INFINITY;
        double maxZ = Double.NEGATIVE_INFINITY;
        Vector3d corner = new Vector3d();
        for (int i = 0; i < 8; i++) {
            geometry.fromLocal((i & 1) == 0 ? u0 : u1, (i & 2) == 0 ? v0 : v1, (i & 4) == 0 ? d0 : d1, corner);
            minX = Math.min(minX, corner.x);
            minY = Math.min(minY, corner.y);
            minZ = Math.min(minZ, corner.z);
            maxX = Math.max(maxX, corner.x);
            maxY = Math.max(maxY, corner.y);
            maxZ = Math.max(maxZ, corner.z);
        }
        return new AABB(minX, minY, minZ, maxX, maxY, maxZ);
    }
}
