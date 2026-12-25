package com.aeroportal.portal;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import org.joml.Vector3d;

/**
 * 「哪一扇门该被清除」的全部几何判定（纯函数，可单测）。
 *
 * <h2>为什么单独一个类</h2>
 * <p>清除功能有四个入口（指令 {@code remove}、指令 {@code clear}、连接器手势、拆门框方块），
 * 它们唯一的共同点就是"先认出目标门"。把认出目标这件事写四遍，第一次"准星判定放宽了但只改了一处"
 * 就会让四个入口删掉不同的门——而删门是不可撤销的副作用，这类分歧没法靠肉眼发现。
 *
 * <h2>为什么按"有向记录"而不是"双向对"来认门</h2>
 * <p>存档里一扇物理门只对应<b>一条</b>以它为源端点的记录：正向记录 {@code A→B} 的源是 A 门，
 * 反向记录 {@code B→A} 的源是 B 门。因此"目标门"唯一决定一条记录，
 * 级联与否只是在 {@link PortalRemovalService} 里决定要不要顺带删同 {@code pairId} 的另一条。
 *
 * <h2>坐标语义</h2>
 * <p>端点可能挂在 Sable 子层级上（{@code localOrigin} 是船体局部坐标），
 * 所以一律先 {@link PortalEndpoint#resolve} 成世界几何再判定，绝不直接比较 {@code localOrigin}。
 */
public final class PortalTargeting {

    /** 准星判定距离（格）：比 {@code blockInteractionRange} 略长，玩家不必贴着门才能拆。 */
    public static final double DEFAULT_REACH = 8.0;

    /**
     * "脚下最近"的搜索半径（格）。
     *
     * <p>6 格是刻意的：门面是零厚度薄片，玩家站在门框正下方时脚位到门面中心还有 1~2 格，
     * 半径给 4 会在贴边站立时判成"附近没有门"，而给到 16 又会误删隔壁房间的门。
     */
    public static final double DEFAULT_NEAREST_RADIUS = 6.0;

    /** 门是零厚度薄片，和方块求交时必须外扩，否则永远判不到"门贴在这一格里"。 */
    public static final double BLOCK_MARGIN = 0.5;

    private static final double EPS = 1e-9;

    /**
     * 一扇物理门（有向记录的源侧）。
     *
     * @param linkId   该门对应的有向记录 id（清除时的最小操作单位）
     * @param pairId   双向对的 id（级联清除时用它找对侧）
     * @param dimension 门所在维度
     * @param geometry 已解析成世界坐标的门面矩形
     */
    public record Gate(UUID linkId, UUID pairId, ResourceKey<Level> dimension, PortalGeometry geometry) {

        /** 门面中心（不是 origin 角点：origin 在门框下沿，脚位到它的距离会被门高放大）。 */
        public Vector3d center() {
            return new Vector3d(geometry.origin())
                    .fma(geometry.width() * 0.5, geometry.axisW())
                    .fma(geometry.height() * 0.5, geometry.axisH());
        }

        /** 门面四角围出的包围盒，外扩 {@code margin} 后用于"这一格是不是门框"的判定。 */
        public AABB bounds(double margin) {
            double minX = Double.MAX_VALUE;
            double minY = Double.MAX_VALUE;
            double minZ = Double.MAX_VALUE;
            double maxX = -Double.MAX_VALUE;
            double maxY = -Double.MAX_VALUE;
            double maxZ = -Double.MAX_VALUE;
            for (int i = 0; i < 4; i++) {
                double u = (i & 1) == 0 ? 0.0 : geometry.width();
                double v = (i & 2) == 0 ? 0.0 : geometry.height();
                Vector3d corner = new Vector3d(geometry.origin())
                        .fma(u, geometry.axisW())
                        .fma(v, geometry.axisH());
                minX = Math.min(minX, corner.x);
                minY = Math.min(minY, corner.y);
                minZ = Math.min(minZ, corner.z);
                maxX = Math.max(maxX, corner.x);
                maxY = Math.max(maxY, corner.y);
                maxZ = Math.max(maxZ, corner.z);
            }
            return new AABB(minX, minY, minZ, maxX, maxY, maxZ).inflate(Math.max(0.0, margin));
        }
    }

    private PortalTargeting() {
    }

    /**
     * 把门列表展开成"物理门"列表。
     *
     * <p>单条记录解析失败（坏存档、缺子层级姿态）只跳过这一条：清除是排障手段，
     * 一条坏记录不该让整条链路抛异常——那会让玩家连"删掉坏门"这件事都做不到。
     */
    public static List<Gate> gates(Collection<PortalLink> links, PortalFrameProvider frames) {
        List<Gate> gates = new ArrayList<>();
        if (links == null) {
            return gates;
        }
        for (PortalLink link : links) {
            if (link == null || link.id() == null || link.a() == null || link.dimA() == null) {
                continue;
            }
            try {
                gates.add(new Gate(link.id(), link.pairId(), link.dimA(), link.a().resolve(frames)));
            } catch (RuntimeException broken) {
                com.aeroportal.AeroPortals.LOGGER.warn("skipping unresolvable portal gate {}: {}",
                        link.id(), broken.toString());
            }
        }
        return gates;
    }

    /**
     * 准星命中距离：{@code -1} 表示没命中。
     *
     * <p>先与门面所在的无限平面求交，再把交点转成局部 {@code (u, v)} 判矩形。
     * 不做"先算 AABB 再射线求交"：门是零厚度薄片，AABB 求交会把门框外的一整条边也算命中。
     */
    public static double rayHitDistance(PortalGeometry geometry, Vector3d eye, Vector3d look, double reach) {
        if (geometry == null || eye == null || look == null || !(reach > 0.0)) {
            return -1.0;
        }
        if (!isFinite(eye) || !isFinite(look)) {
            return -1.0;
        }
        double length = look.length();
        if (!(length > EPS)) {
            return -1.0;
        }
        Vector3d direction = new Vector3d(look).div(length);
        Vector3d normal = geometry.normalRef();
        double denominator = direction.dot(normal);
        // 视线与门面平行：要么永远打不到，要么整条射线都在平面内——两种都不该判成命中
        if (Math.abs(denominator) < 1e-7) {
            return -1.0;
        }
        double distance = new Vector3d(geometry.origin()).sub(eye).dot(normal) / denominator;
        if (!(distance >= 0.0) || distance > reach) {
            return -1.0;
        }
        Vector3d hit = new Vector3d(eye).fma(distance, direction);
        Vector3d local = geometry.toLocal(hit);
        return geometry.containsLocal(local.x, local.y) ? distance : -1.0;
    }

    /** 准星命中：同维度里距离最近的那扇门。 */
    public static Optional<Gate> raycast(Collection<Gate> gates, ResourceKey<Level> dimension,
                                         Vector3d eye, Vector3d look, double reach) {
        Gate best = null;
        double bestDistance = Double.MAX_VALUE;
        for (Gate gate : gates) {
            if (!sameDimension(gate, dimension)) {
                continue;
            }
            double distance = rayHitDistance(gate.geometry(), eye, look, reach);
            if (distance >= 0.0 && distance < bestDistance) {
                bestDistance = distance;
                best = gate;
            }
        }
        return Optional.ofNullable(best);
    }

    /** 脚下最近：门面中心到 {@code point} 的直线距离最近且在 {@code radius} 内。 */
    public static Optional<Gate> nearest(Collection<Gate> gates, ResourceKey<Level> dimension,
                                         Vector3d point, double radius) {
        if (point == null || !(radius >= 0.0)) {
            return Optional.empty();
        }
        Gate best = null;
        double bestDistance = radius;
        for (Gate gate : gates) {
            if (!sameDimension(gate, dimension)) {
                continue;
            }
            double distance = gate.center().distance(point);
            if (distance <= bestDistance) {
                bestDistance = distance;
                best = gate;
            }
        }
        return Optional.ofNullable(best);
    }

    /**
     * 先准星、后脚下：{@code remove} 与连接器手势共用同一条选择顺序。
     *
     * <p>顺序不能反过来：玩家明确用准星指着某扇门时，脚边恰好还有另一扇门是完全可能的
     * （门对两端落在同一格里），此时"最近"会删错。
     */
    public static Optional<Gate> pick(Collection<Gate> gates, ResourceKey<Level> dimension,
                                      Vector3d eye, Vector3d look, Vector3d feet,
                                      double reach, double nearestRadius) {
        Optional<Gate> aimed = raycast(gates, dimension, eye, look, reach);
        return aimed.isPresent() ? aimed : nearest(gates, dimension, feet, nearestRadius);
    }

    /**
     * 半径内的门；{@code radius < 0} 表示"整个维度"。
     *
     * <p>用门面中心而不是 origin 角点做距离：门高 3 格时 origin 在脚下，
     * 以 origin 为圆心会让"半径 3 的 clear"把旁边 5 格外的门也算进来。
     */
    public static List<Gate> withinRadius(Collection<Gate> gates, ResourceKey<Level> dimension,
                                          Vector3d center, double radius) {
        List<Gate> matches = new ArrayList<>();
        if (gates == null) {
            return matches;
        }
        for (Gate gate : gates) {
            if (!sameDimension(gate, dimension)) {
                continue;
            }
            if (radius < 0.0 || (center != null && gate.center().distance(center) <= radius)) {
                matches.add(gate);
            }
        }
        return matches;
    }

    /**
     * 方块是否落在门面（外扩 {@code margin}）的范围内。
     *
     * <p>用于"拆掉门框方块 → 注销传送门"。判定用<b>包含式</b>比较而不是 {@link AABB#intersects}：
     * 后者是严格不等式，门面正好贴在方块边界上时（门框路径的常态）会判成不重叠。
     */
    public static boolean touchesBlock(Gate gate, BlockPos pos, double margin) {
        if (gate == null || pos == null) {
            return false;
        }
        AABB bounds = gate.bounds(margin);
        double minX = pos.getX();
        double minY = pos.getY();
        double minZ = pos.getZ();
        return bounds.minX <= minX + 1.0 + EPS && bounds.maxX >= minX - EPS
                && bounds.minY <= minY + 1.0 + EPS && bounds.maxY >= minY - EPS
                && bounds.minZ <= minZ + 1.0 + EPS && bounds.maxZ >= minZ - EPS;
    }

    private static boolean sameDimension(Gate gate, ResourceKey<Level> dimension) {
        return gate.dimension() != null && gate.dimension().equals(dimension);
    }

    private static boolean isFinite(Vector3d vector) {
        return Double.isFinite(vector.x) && Double.isFinite(vector.y) && Double.isFinite(vector.z);
    }
}
