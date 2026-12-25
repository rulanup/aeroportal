package com.aeroportal.portal;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.joml.Vector3d;

/**
 * 把 {@link CrossPortalCollision} 接到真实世界：门列表、方块碰撞箱采样、位移裁剪合并。
 *
 * <h2>热路径约定（改这里之前先读）</h2>
 * 这个方法在<b>每个实体每次 {@code Entity#collide}</b> 里被调用，所以入口必须做到
 * <b>零分配快速退出</b>：
 * <ul>
 *   <li>位移过小 / 门列表为空 / 已在查询中（重入）→ 直接返回 {@link List#of()}，不 new 任何东西；</li>
 *   <li>粗筛（距离、朝向、门前带）全部用裸 double 算，不构造 {@link Vector3d}、不 {@code box.getCenter()}；</li>
 *   <li>只有粗筛命中后才解析几何、分配列表。</li>
 * </ul>
 *
 * <h2>重入</h2>
 * 原版 {@code Entity#collideBoundingBox} 可能被其他模组（Sable 的子层级物理等）在内部再次触发
 * 实体碰撞查询。没有重入锁时投影会递归展开，直接 {@link StackOverflowError}。这里用
 * {@link ThreadLocal} 布尔锁，{@code try/finally} 释放。
 */
public final class CrossPortalCollisionQuery {

    /** 门端点与本实体的粗剪枝距离（格）：超过这个距离连几何都不解析。 */
    private static final double LINK_REACH = 8.0;

    /** 小于该平方长度的位移视为"没动"：不投影，也不分配。 */
    private static final double MIN_MOVEMENT_SQR = 1.0e-12;

    /** 重入锁：同一个线程在投影查询内部再次触发查询时直接退出。 */
    private static final ThreadLocal<Boolean> IN_QUERY = ThreadLocal.withInitial(() -> Boolean.FALSE);

    private CrossPortalCollisionQuery() {
    }

    /** 源空间里需要额外参与碰撞的投影盒（已转成 {@link VoxelShape}）。 */
    public static List<VoxelShape> shapesFor(Entity entity, AABB box, Vec3 movement) {
        if (entity == null || box == null || movement == null) {
            return List.of();
        }
        if (!(movement.lengthSqr() > MIN_MOVEMENT_SQR)) {
            return List.of();
        }
        // 保存进入前的重入标志；空门列表在任何 ThreadLocal.set 或对象分配之前提前返回。
        boolean prev = IN_QUERY.get();
        if (prev) {
            return List.of();
        }
        Level level = entity.level();
        boolean clientSide = level.isClientSide();
        Collection<PortalLink> links = CrossPortalCollisionSources.linkView(clientSide);
        if (links == null || links.isEmpty()) {
            return List.of();
        }
        IN_QUERY.set(Boolean.TRUE);
        try {
            PortalFrameProvider provider = CrossPortalCollisionSources.provider(clientSide);
            // 整次查询只建一次采样器（循环与 add 内均不再分配 lambda）。
            CrossPortalCollision.BlockBoxSampler sampler = (pos, sink) -> sampleCollisionBoxes(level, pos, sink);
            return collectShapes(links, provider, sampler, box, movement);
        } finally {
            IN_QUERY.set(prev);
        }
    }

    /**
     * 纯循环投影汇总（包级可见供纯 JUnit 与差分测试直接驱动，无需构造 {@link Entity}/{@link Level}）。
     *
     * <p>遍历顺序、两侧 {@code add} 顺序、{@code MAX_SHAPES} 提前终止位置、采样器调用语义与
     * {@link #shapesFor} 完全一致；只把每条 link 已算好的 {@code coarseHit} 布尔结果传给 {@code add} 复用，
     * 不再在循环或 {@code add} 内重复粗筛或新建 lambda。
     */
    static List<VoxelShape> collectShapes(Collection<PortalLink> links, PortalFrameProvider provider,
                                          CrossPortalCollision.BlockBoxSampler sampler,
                                          AABB box, Vec3 movement) {
        double centerX = (box.minX + box.maxX) * 0.5;
        double centerY = (box.minY + box.maxY) * 0.5;
        double centerZ = (box.minZ + box.maxZ) * 0.5;
        List<VoxelShape> shapes = null;
        for (PortalLink link : links) {
            if (link == null) {
                continue;
            }
            boolean hitA = coarseHit(link.a(), centerX, centerY, centerZ, movement);
            boolean hitB = coarseHit(link.b(), centerX, centerY, centerZ, movement);
            if (!hitA && !hitB) {
                continue;
            }
            if (shapes == null) {
                shapes = new ArrayList<>();
            }
            add(provider, sampler, link.a(), link.b(), hitA, box, shapes);
            add(provider, sampler, link.b(), link.a(), hitB, box, shapes);
            if (shapes.size() >= CrossPortalCollision.MAX_SHAPES) {
                break;
            }
        }
        return shapes == null ? List.of() : shapes;
    }

    /**
     * 零分配粗筛：端点在世界坐标系、距离够近、实体朝门面运动、且处在门前带内。
     *
     * <p>全部用裸 double：{@code axisW}/{@code axisH} 已由 {@link PortalGeometry} 保证正交归一，
     * 叉积即单位法向，这里不必再 normalize（省一次 sqrt 与一次对象分配）。
     */
    static boolean coarseHit(PortalEndpoint endpoint, double centerX, double centerY, double centerZ,
                             Vec3 movement) {
        if (endpoint == null || !(endpoint.space() instanceof FrameSpace.World)) {
            return false;
        }
        Vector3d origin = endpoint.localOrigin();
        double dx = centerX - origin.x;
        double dy = centerY - origin.y;
        double dz = centerZ - origin.z;
        double reach = LINK_REACH + Math.max(endpoint.width(), endpoint.height());
        if (!(dx * dx + dy * dy + dz * dz <= reach * reach)) {
            return false;
        }
        Vector3d w = endpoint.axisW();
        Vector3d h = endpoint.axisH();
        double nx = w.y * h.z - w.z * h.y;
        double ny = w.z * h.x - w.x * h.z;
        double nz = w.x * h.y - w.y * h.x;
        if (!(movement.x * nx + movement.y * ny + movement.z * nz < -CrossPortalCollision.MIN_APPROACH_SPEED)) {
            return false;
        }
        double distance = dx * nx + dy * ny + dz * nz;
        return distance > -CrossPortalCollision.BEHIND_TOLERANCE && distance <= CrossPortalCollision.REACH;
    }

    /**
     * 取两份位移里被裁得更短的那一份。
     *
     * <p>三条硬约束，任何一条不满足都退回 {@code base}：
     * <ol>
     *   <li><b>同向</b>：符号相反说明上游算错了（投影不该把位移反向），采纳会造成"被推回去"；</li>
     *   <li><b>更短</b>：{@code |extra| < |base|}，等长没有意义，直接用原值；</li>
     *   <li><b>逐轴独立</b>：X/Y/Z 各自判定，不允许一个轴的变化影响另一个轴。</li>
     * </ol>
     */
    public static Vec3 moreClipped(Vec3 base, Vec3 extra) {
        if (base == null) {
            return extra;
        }
        if (extra == null) {
            return base;
        }
        return new Vec3(closerToZero(base.x, extra.x),
                closerToZero(base.y, extra.y),
                closerToZero(base.z, extra.z));
    }

    private static double closerToZero(double base, double extra) {
        if (Double.isNaN(extra)) {
            return base;
        }
        if (extra == 0.0) {
            return 0.0;
        }
        if (base == 0.0) {
            return 0.0;
        }
        if ((base > 0.0) != (extra > 0.0)) {
            return base;
        }
        return Math.abs(extra) < Math.abs(base) ? extra : base;
    }

    private static void add(PortalFrameProvider provider,
                            CrossPortalCollision.BlockBoxSampler sampler,
                            PortalEndpoint sourceEndpoint, PortalEndpoint targetEndpoint,
                            boolean sourceCoarseHit, AABB box, List<VoxelShape> out) {
        if (!sourceCoarseHit || targetEndpoint == null
                || !(targetEndpoint.space() instanceof FrameSpace.World)) {
            return;
        }
        PortalGeometry source = sourceEndpoint.resolve(provider);
        // 粗筛通过后再做精确孔径带检查（当前补丁版 isWithinEntryBand 零分配），避免为框外实体解析 target。
        if (!CrossPortalCollision.isWithinEntryBand(source, box)) {
            return;
        }
        PortalGeometry target = targetEndpoint.resolve(provider);
        List<AABB> projected = CrossPortalCollision.project(source, target, box, sampler);
        for (int i = 0; i < projected.size(); i++) {
            out.add(Shapes.create(projected.get(i)));
        }
    }

    private static void sampleCollisionBoxes(Level level, BlockPos pos, java.util.function.Consumer<AABB> sink) {
        if (!level.hasChunkAt(pos)) {
            return;
        }
        BlockState state = level.getBlockState(pos);
        if (state.isAir()) {
            return;
        }
        VoxelShape shape = state.getCollisionShape(level, pos);
        if (shape.isEmpty()) {
            return;
        }
        for (AABB local : shape.toAabbs()) {
            sink.accept(local.move(pos.getX(), pos.getY(), pos.getZ()));
        }
    }
}
