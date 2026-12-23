package com.aeroportal.compat.create;

import com.aeroportal.portal.FrameSpace;
import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.portal.PortalTransform;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import org.joml.Vector3d;

/** Maps horizontal straight track mouths onto the same block grid on opposite sides of a link. */
public final class PortalRailLayout {
    private static final double EPSILON = 1.0e-6;
    private static final Vector3d UP = new Vector3d(0, 1, 0);

    public record RailPosition(ResourceKey<Level> dimension, BlockPos pos) {
    }

    public record Mouth(RailPosition rail, Direction towardPortal) {
    }

    public record Crossing(UUID pairId, Mouth first, Mouth second) {
        public Mouth at(RailPosition position) {
            return first.rail().equals(position) ? first : second;
        }

        public Mouth other(RailPosition position) {
            return first.rail().equals(position) ? second : first;
        }
    }

    private PortalRailLayout() {
    }

    public static List<Crossing> between(PortalLink link) {
        // Same-level virtual edges need separate train and graph semantics.
        // Only use Create's native inter-dimensional edges here.
        if (link.dimA().equals(link.dimB())
                || !(link.a().space() instanceof FrameSpace.World)
                || !(link.b().space() instanceof FrameSpace.World)) {
            return List.of();
        }
        PortalGeometry source = link.a().resolveOrEmpty(null).orElseThrow();
        PortalGeometry target = link.b().resolveOrEmpty(null).orElseThrow();
        if (!isRailPlane(source) || !isRailPlane(target)
                || PortalTransform.rotateDirection(source, target, UP).distanceSquared(UP) > EPSILON * EPSILON) {
            return List.of();
        }

        Direction front = cardinal(source.normal());
        List<Crossing> crossings = new ArrayList<>();
        double firstU = firstBlockCenter(source.origin().dot(source.axisW()));
        double firstV = firstBlockCenter(source.origin().dot(source.axisH()));
        for (double u = firstU; u < source.width() - EPSILON; u += 1.0) {
            for (double v = firstV; v < source.height() - EPSILON; v += 1.0) {
                Vector3d point = source.fromLocal(new Vector3d(u, v, 0));
                Vector3d mapped = PortalTransform.mapPosition(source, target, point);
                if (PortalTransform.mapPosition(target, source, mapped).distanceSquared(point) > EPSILON * EPSILON) {
                    continue;
                }
                Vector3d targetLocal = target.toLocal(mapped);
                if (targetLocal.x <= EPSILON || targetLocal.x >= target.width() - EPSILON
                        || targetLocal.y <= EPSILON || targetLocal.y >= target.height() - EPSILON) {
                    continue;
                }
                for (Direction out : List.of(front, front.getOpposite())) {
                    Direction targetOut = cardinal(PortalTransform.rotateDirection(
                            source, target, vector(out.getOpposite())));
                    BlockPos a = outside(point, out);
                    BlockPos b = outside(mapped, targetOut);
                    if (!centeredTangentially(point, a, out) || !centeredTangentially(mapped, b, targetOut)) {
                        continue;
                    }
                    Mouth first = new Mouth(new RailPosition(link.dimA(), a), out.getOpposite());
                    Mouth second = new Mouth(new RailPosition(link.dimB(), b), targetOut.getOpposite());
                    crossings.add(new Crossing(link.pairId(), first, second));
                }
            }
        }
        return crossings;
    }

    private static boolean isRailPlane(PortalGeometry geometry) {
        Vector3d normal = geometry.normal();
        Direction axis = cardinal(normal);
        if (!axis.getAxis().isHorizontal() || normal.distanceSquared(vector(axis)) > EPSILON * EPSILON) {
            return false;
        }
        // Native portal tracks are adjacent to a block face or to a centered block aperture.
        double plane = geometry.origin().dot(normal) * 2.0;
        return Double.isFinite(geometry.width()) && Double.isFinite(geometry.height())
                && Math.abs(plane - Math.rint(plane)) < EPSILON
                && Math.abs(Math.abs(geometry.axisH().y) - 1.0) < EPSILON;
    }

    private static double firstBlockCenter(double start) {
        return Math.ceil(start - 0.5 + EPSILON) + 0.5 - start;
    }

    private static BlockPos outside(Vector3d planePoint, Direction out) {
        Vector3d center = new Vector3d(planePoint).fma(0.5 + EPSILON, vector(out));
        return BlockPos.containing(center.x, center.y, center.z);
    }

    private static boolean centeredTangentially(Vector3d point, BlockPos rail, Direction direction) {
        Vector3d offset = new Vector3d(rail.getX() + 0.5, rail.getY() + 0.5, rail.getZ() + 0.5).sub(point);
        Vector3d normal = vector(direction);
        return offset.fma(-offset.dot(normal), normal).lengthSquared() < EPSILON * EPSILON;
    }

    private static Direction cardinal(Vector3d vector) {
        return Direction.getNearest(vector.x, vector.y, vector.z);
    }

    private static Vector3d vector(Direction direction) {
        return new Vector3d(direction.getStepX(), direction.getStepY(), direction.getStepZ());
    }
}
