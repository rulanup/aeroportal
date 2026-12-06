package com.aeroportal.portal;

import java.util.ArrayList;
import java.util.List;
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
 * <p>只处理世界坐标系的端点；子层级（Sable）端点的 {@code localOrigin} 不在世界坐标里，
 * 距离剪枝会失效，直接跳过——宁可没有跨门碰撞，也不要在错误坐标上凭空造墙。
 */
public final class CrossPortalCollisionQuery {

    /** 门端点与本实体的粗剪枝距离（格）：超过这个距离连几何都不解析。 */
    private static final double LINK_REACH = 8.0;

    private CrossPortalCollisionQuery() {
    }

    /** 源空间里需要额外参与碰撞的投影盒（已转成 {@link VoxelShape}）。 */
    public static List<VoxelShape> shapesFor(Entity entity, AABB box, Vec3 movement) {
        if (entity == null || box == null || movement == null) {
            return List.of();
        }
        Level level = entity.level();
        boolean clientSide = level.isClientSide();
        List<PortalLink> links = CrossPortalCollisionSources.links(clientSide);
        if (links.isEmpty()) {
            return List.of();
        }
        PortalFrameProvider provider = CrossPortalCollisionSources.provider(clientSide);
        Vector3d motion = new Vector3d(movement.x, movement.y, movement.z);
        Vec3 centerVec = box.getCenter();
        Vector3d center = new Vector3d(centerVec.x, centerVec.y, centerVec.z);
        List<VoxelShape> shapes = new ArrayList<>();
        for (PortalLink link : links) {
            if (link == null) {
                continue;
            }
            add(level, provider, link.a(), link.b(), box, center, motion, shapes);
            add(level, provider, link.b(), link.a(), box, center, motion, shapes);
            if (shapes.size() >= CrossPortalCollision.MAX_SHAPES) {
                break;
            }
        }
        return shapes;
    }

    /** 取两份位移里被裁得更短的那一份（逐轴，符号相同）。 */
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
        return Math.abs(extra) < Math.abs(base) ? extra : base;
    }

    private static void add(Level level, PortalFrameProvider provider,
                            PortalEndpoint sourceEndpoint, PortalEndpoint targetEndpoint,
                            AABB box, Vector3d center, Vector3d motion, List<VoxelShape> out) {
        if (!(sourceEndpoint.space() instanceof FrameSpace.World)
                || !(targetEndpoint.space() instanceof FrameSpace.World)) {
            return;
        }
        Vector3d origin = sourceEndpoint.localOrigin();
        double reach = LINK_REACH + Math.max(sourceEndpoint.width(), sourceEndpoint.height());
        if (!(origin.distanceSquared(center) <= reach * reach)) {
            return;
        }
        PortalGeometry source = sourceEndpoint.resolve(provider);
        if (!CrossPortalCollision.isApproaching(source, motion)
                || !CrossPortalCollision.isWithinEntryBand(source, box)) {
            return;
        }
        PortalGeometry target = targetEndpoint.resolve(provider);
        List<AABB> projected = CrossPortalCollision.project(source, target, box,
                (pos, sink) -> sampleCollisionBoxes(level, pos, sink));
        for (AABB shape : projected) {
            out.add(Shapes.create(shape));
        }
    }

    private static void sampleCollisionBoxes(Level level, net.minecraft.core.BlockPos pos,
                                             java.util.function.Consumer<AABB> sink) {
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
