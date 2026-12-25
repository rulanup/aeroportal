package com.aeroportal.compat.create;

import com.aeroportal.portal.FrameSpace;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.portal.PortalTransform;
import java.util.Collection;
import java.util.Optional;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3d;

/** Logical rope distance is measured at the original pulley. The second shaft is a
 * rigid translation and yaw of its continuation, with gravity kept vertical. */
public record PortalLiftPath(PortalLink link, BlockPos motor, BlockPos projected, double plane, int angle,
                             boolean sourceB) {
    private static final double EPS = 1e-6;

    public static Optional<PortalLiftPath> find(Collection<PortalLink> links, ResourceKey<Level> level, BlockPos motor) {
        return findBelow(links, level, motor, Double.POSITIVE_INFINITY);
    }

    static Optional<PortalLiftPath> findBelow(Collection<PortalLink> links, ResourceKey<Level> level,
                                              BlockPos motor, double ceiling) {
        PortalLiftPath best = null;
        for (var link : links) {
            if (!(link.a().space() instanceof FrameSpace.World)
                    || !(link.b().space() instanceof FrameSpace.World)) {
                continue;
            }
            var fromA = level.equals(link.dimA()) ? findFrom(link, motor, false) : null;
            if (nearerThan(fromA, best) && fromA.plane < ceiling - EPS) best = fromA;
            var fromB = level.equals(link.dimB()) ? findFrom(link, motor, true) : null;
            if (nearerThan(fromB, best) && fromB.plane < ceiling - EPS) best = fromB;
        }
        return Optional.ofNullable(best);
    }

    private static boolean nearerThan(PortalLiftPath candidate, PortalLiftPath best) {
        // A pair is normally stored twice. Prefer the directed link on ties so a reload
        // or a hash-map resize cannot make a moving elevator switch routes.
        if (candidate == null) return false;
        if (best == null || candidate.plane != best.plane) return best == null || candidate.plane > best.plane;
        if (candidate.sourceB != best.sourceB) return !candidate.sourceB;
        return candidate.link.id().compareTo(best.link.id()) < 0;
    }

    public ResourceKey<Level> sourceDimension() {
        return sourceB ? link.dimB() : link.dimA();
    }

    public ResourceKey<Level> targetDimension() {
        return sourceB ? link.dimA() : link.dimB();
    }

    public boolean crossDimension() {
        return !sourceDimension().equals(targetDimension());
    }

    public PortalLink directed(boolean returning) {
        // The clicked faces may have the same normal. Use the very same upright
        // transform as the car for the player's view in both directions.
        var from = endpoint(sourceGeometry());
        var to = endpoint(targetGeometry());
        return returning ? PortalLink.of(link.id(), link.pairId(), to, from, targetDimension(), sourceDimension())
                : PortalLink.of(link.id(), link.pairId(), from, to, sourceDimension(), targetDimension());
    }

    private static PortalEndpoint endpoint(PortalGeometry face) {
        return PortalEndpoint.world(face.origin(), face.axisW(), face.axisH(), face.width(), face.height());
    }

    /** 纯数值预筛法向 y 分量：与 PortalGeometry 的 axisW × axisH 再 normalize 同一数学式，零对象分配。 */
    private static double normalYOf(Vector3d w, Vector3d h) {
        double cx = w.y * h.z - w.z * h.y;
        double cy = w.z * h.x - w.x * h.z;
        double cz = w.x * h.y - w.y * h.x;
        double len = Math.sqrt(cx * cx + cy * cy + cz * cz);
        return len == 0.0 ? 0.0 : cy / len;
    }

    private static PortalLiftPath findFrom(PortalLink link, BlockPos motor, boolean sourceB) {
        var sourceEndpoint = sourceB ? link.b() : link.a();
        var targetEndpoint = sourceB ? link.a() : link.b();
        // 绝大多数门是竖直门（|normal.y| ≈ 0）。先用 PortalEndpoint 自带的 axisW/axisH 做纯数值法向预筛，
        // 不为不满足水平条件的门构造 Optional、PortalGeometry、法线 Vector3d 与翻转对象。
        double sourceNy = normalYOf(sourceEndpoint.axisW(), sourceEndpoint.axisH());
        if (Math.abs(sourceNy) < 1 - EPS) return null;
        double targetNy = normalYOf(targetEndpoint.axisW(), targetEndpoint.axisH());
        if (Math.abs(targetNy) < 1 - EPS) return null;

        var source = sourceEndpoint.resolveOrEmpty(null).orElseThrow();
        var target = targetEndpoint.resolveOrEmpty(null).orElseThrow();
        // A descending rope enters from above the source and exits below the target.
        if (sourceNy < 0) source = source.flipped();
        if (targetNy > 0) target = target.flipped();
        if (source.origin().y >= motor.getY() - .5) return null;

        var point = new Vector3d(motor.getX() + .5, motor.getY() + .5, motor.getZ() + .5);
        var local = new Vector3d();
        if (!inside(source, point, local)) return null;
        Vector3d mapped = PortalTransform.mapPosition(source, target, point, new Vector3d());
        BlockPos exit = BlockPos.containing(mapped.x, mapped.y, mapped.z);
        if (!inside(target, mapped, local)
                || mapped.distanceSquared(exit.getX() + .5, exit.getY() + .5, exit.getZ() + .5) > EPS * EPS
                || PortalTransform.mapPosition(target, source, mapped, local).distanceSquared(point) > EPS * EPS) {
            return null;
        }
        Vector3d east = PortalTransform.rotateDirection(source, target, new Vector3d(1, 0, 0));
        if (Math.max(Math.abs(east.x), Math.abs(east.z)) < 1 - EPS) return null;
        int yaw = (int) Math.round(Math.atan2(-east.z, east.x) / (Math.PI / 2)) * 90;
        return new PortalLiftPath(link, motor.immutable(), exit, source.origin().y, yaw, sourceB);
    }

    private static boolean inside(PortalGeometry aperture, Vector3d point, Vector3d localDest) {
        Vector3d local = aperture.toLocal(point, localDest);
        return local.x >= .5 - EPS && local.x <= aperture.width() - .5 + EPS
                && local.y >= .5 - EPS && local.y <= aperture.height() - .5 + EPS;
    }

    public boolean fits(Collection<BlockPos> blocks) {
        var source = sourceGeometry();
        var target = targetGeometry();
        var point = new Vector3d();
        var local = new Vector3d();
        double targetY = target.origin().y;
        for (BlockPos p : blocks) {
            BlockPos first = motor.offset(p);
            BlockPos second = mapBlock(first);
            point.set(first.getX() + .5, plane, first.getZ() + .5);
            if (!inside(source, point, local)) return false;
            point.set(second.getX() + .5, targetY, second.getZ() + .5);
            if (!inside(target, point, local)) return false;
        }
        return true;
    }

    private PortalGeometry sourceGeometry() {
        var source = (sourceB ? link.b() : link.a()).resolveOrEmpty(null).orElseThrow();
        return source.normal().y < 0 ? source.flipped() : source;
    }

    private PortalGeometry targetGeometry() {
        var target = (sourceB ? link.a() : link.b()).resolveOrEmpty(null).orElseThrow();
        return target.normal().y > 0 ? target.flipped() : target;
    }

    public double ropeCut() {
        return motor.getY() - plane;
    }

    public boolean remote(double offset) {
        return offset > ropeCut() - .5;
    }

    /** Rope and belt origins are one block above the cabin anchor. */
    public boolean remoteSegment(double offset) {
        return offset > ropeCut() + .5;
    }

    public int rise() {
        return projected.getY() - motor.getY();
    }

    public int logicalY(int y) {
        return y - rise();
    }

    public int range(int bottom, int limit) {
        return Math.max(0, Math.min(limit, projected.getY() - 1 - bottom));
    }

    public Vec3 anchor(double offset) {
        BlockPos column = remote(offset) ? projected : motor;
        return Vec3.atLowerCornerOf(column).subtract(0, offset + 1, 0);
    }

    public BlockPos mapBlock(BlockPos pos) {
        return projected.offset(rotateLocal(pos.subtract(motor)));
    }

    public BlockPos rotateLocal(BlockPos p) {
        return rotateLocal(p, angle);
    }

    static BlockPos rotateLocal(BlockPos p, int angle) {
        return switch (Math.floorMod(angle, 360)) {
            case 90 -> new BlockPos(p.getZ(), p.getY(), -p.getX());
            case 180 -> new BlockPos(-p.getX(), p.getY(), -p.getZ());
            case 270 -> new BlockPos(-p.getZ(), p.getY(), p.getX());
            default -> p;
        };
    }

    public Direction rotate(Direction direction) {
        return rotate(direction, angle);
    }

    static Direction rotate(Direction direction, int angle) {
        if (!direction.getAxis().isHorizontal()) return direction;
        return switch (Math.floorMod(angle, 360)) {
            case 90 -> direction.getCounterClockWise();
            case 180 -> direction.getOpposite();
            case 270 -> direction.getClockWise();
            default -> direction;
        };
    }
}
