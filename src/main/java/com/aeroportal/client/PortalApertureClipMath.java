package com.aeroportal.client;

import com.aeroportal.portal.PortalApertureCells;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalFrameProvider;
import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalLink;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import org.joml.Vector3d;

/** Geometry helpers and a per-frame snapshot of centered portal apertures. */
public final class PortalApertureClipMath {

    private static final double PLANE_EPSILON = 1.0e-9;

    private PortalApertureClipMath() {
    }

    /** An oriented portal plane whose positive half-space is the entering/front side. */
    public record Plane(double nx, double ny, double nz, double w) {

        public static Plane from(PortalGeometry geometry) {
            Vector3d normal = geometry.normal();
            Vector3d origin = geometry.origin();
            return new Plane(normal.x, normal.y, normal.z,
                    -(normal.x * origin.x + normal.y * origin.y + normal.z * origin.z));
        }

        public double signedDistance(Vector3d position) {
            return nx * position.x + ny * position.y + nz * position.z + w;
        }

        private boolean sameOrientedPlane(Plane other) {
            return Math.abs(nx - other.nx) <= PLANE_EPSILON
                    && Math.abs(ny - other.ny) <= PLANE_EPSILON
                    && Math.abs(nz - other.nz) <= PLANE_EPSILON
                    && Math.abs(w - other.w) <= PLANE_EPSILON;
        }

        private boolean sameGeometricPlane(Plane other) {
            return sameOrientedPlane(other)
                    || (Math.abs(nx + other.nx) <= PLANE_EPSILON
                    && Math.abs(ny + other.ny) <= PLANE_EPSILON
                    && Math.abs(nz + other.nz) <= PLANE_EPSILON
                    && Math.abs(w + other.w) <= PLANE_EPSILON);
        }

        public Plane flipped() {
            return new Plane(-nx, -ny, -nz, -w);
        }
    }

    /** A clipped vertex and its location on the original polygon edge. */
    public record ClipVertex(Vector3d position, int edgeStart, int edgeEnd, double interpolation) {

        public ClipVertex {
            position = new Vector3d(position);
        }

        @Override
        public Vector3d position() {
            return new Vector3d(position);
        }
    }

    /** Positive-kept shaft geometry for one render pass; seamOnly is the zero-volume intersection. */
    public record ShaftClip(Plane plane, boolean seamOnly) {
    }

    /** Immutable lookup data for one render-frame snapshot. */
    public record BuildResult(Map<BlockPos, Plane> planes, Set<BlockPos> ambiguousPositions) {

        public BuildResult {
            Map<BlockPos, Plane> copiedPlanes = new HashMap<>();
            planes.forEach((position, plane) -> copiedPlanes.put(copyPosition(position), plane));
            planes = Map.copyOf(copiedPlanes);

            Set<BlockPos> copiedAmbiguousPositions = new HashSet<>();
            for (BlockPos position : ambiguousPositions) {
                copiedAmbiguousPositions.add(copyPosition(position));
            }
            ambiguousPositions = Set.copyOf(copiedAmbiguousPositions);
        }

        /** Returns null for cells without a unique, compatible clipping plane. */
        public Plane planeAt(BlockPos position) {
            return ambiguousPositions.contains(position) ? null : planes.get(position);
        }

    }

    /**
     * Builds the centered-aperture snapshot for same-dimension links. Each endpoint is resolved
     * and sampled independently, so opposite endpoint orientations keep their own cell mapping.
     */
    public static BuildResult build(Collection<PortalLink> links, ResourceKey<Level> dimension,
                                    PortalFrameProvider frames) {
        Map<BlockPos, Plane> planes = new HashMap<>();
        Set<BlockPos> ambiguousPositions = new HashSet<>();

        for (PortalLink link : links) {
            if (!link.dimA().equals(dimension) || !link.dimB().equals(dimension)) {
                continue;
            }
            addEndpoint(link.a(), frames, planes, ambiguousPositions);
            addEndpoint(link.b(), frames, planes, ambiguousPositions);
        }

        return new BuildResult(planes, ambiguousPositions);
    }

    /** Clips a polygon to the positive half-space, retaining vertices on the plane. */
    public static List<ClipVertex> clipPolygon(Plane plane, List<Vector3d> polygon) {
        if (polygon.size() < 3) {
            return List.of();
        }

        List<ClipVertex> clipped = new ArrayList<>(polygon.size() + 2);
        int previousIndex = polygon.size() - 1;
        Vector3d previous = polygon.get(previousIndex);
        double previousDistance = plane.signedDistance(previous);
        boolean previousInside = previousDistance >= 0.0;

        for (int currentIndex = 0; currentIndex < polygon.size(); currentIndex++) {
            Vector3d current = polygon.get(currentIndex);
            double currentDistance = plane.signedDistance(current);
            boolean currentInside = currentDistance >= 0.0;

            if (currentInside) {
                if (!previousInside && currentDistance != 0.0) {
                    clipped.add(intersection(previous, current, previousIndex, currentIndex,
                            previousDistance, currentDistance));
                }
                clipped.add(new ClipVertex(current, currentIndex, currentIndex, 0.0));
            } else if (previousInside && previousDistance != 0.0) {
                clipped.add(intersection(previous, current, previousIndex, currentIndex,
                        previousDistance, currentDistance));
            }

            previous = current;
            previousDistance = currentDistance;
            previousInside = currentInside;
            previousIndex = currentIndex;
        }

        return List.copyOf(clipped);
    }

    /**
     * Dynamic kinetic instances are culled only while rendering a same-dimension portal view.
     * The active destination geometry owns the plane; other links in the same level are irrelevant.
     */
    public static boolean shouldRenderDynamicInPortalPass(boolean portalPass, boolean sameDimension,
                                                           PortalGeometry destination, BlockPos position,
                                                           Vector3d cameraPosition) {
        if (!portalPass || !sameDimension || destination == null || position == null || cameraPosition == null
                || !PortalApertureCells.isCenteredOnBlockLayer(destination)
                || !isApertureCell(destination, position)) {
            return true;
        }
        return Plane.from(destination).signedDistance(cameraPosition) >= 0.0;
    }

    /**
     * Selects positive-kept clipping plane(s) for Create shaft geometry. Main/local scenes keep raw
     * d<=0 via a flipped plane; active exits intersect raw d<=0 with the directed exit's d>=0.
     */
    public static ShaftClip shaftClip(PortalRenderContext.Layer pass,
                                      Plane localPlane, BlockPos position) {
        if (position == null) {
            return null;
        }
        if (pass == null) {
            return localPlane == null ? null : new ShaftClip(localPlane.flipped(), false);
        }
        if (!pass.sameDimension()) {
            return null;
        }
        if (!isCenteredApertureCell(pass.destination(), position)) {
            return localPlane == null ? null : new ShaftClip(localPlane.flipped(), false);
        }

        Plane directedExitPlane = Plane.from(pass.destination());
        if (localPlane == null || !localPlane.sameGeometricPlane(directedExitPlane)) {
            // Snapshot orientation may be ambiguous or stale during join/motion; preserve the
            // existing directed exit clipping rather than guessing which raw half overlaps it.
            return new ShaftClip(directedExitPlane, false);
        }
        // Raw d<=0 is the flipped raw plane's positive half-space. If that retained half-space
        // opposes the directed exit's d>=0 plane, their common volume is only the d=0 seam.
        return new ShaftClip(directedExitPlane,
                !localPlane.flipped().sameOrientedPlane(directedExitPlane));
    }

    /** A real block cell in a centered active aperture; boundary-plane geometry remains fail-open. */
    public static boolean isCenteredApertureCell(PortalGeometry geometry, BlockPos position) {
        return geometry != null && position != null
                && PortalApertureCells.isCenteredOnBlockLayer(geometry)
                && isApertureCell(geometry, position);
    }

    /** True when {@code position} is one of the centered destination's aperture blocks. */
    public static boolean isApertureCell(PortalGeometry geometry, BlockPos position) {
        int width = (int) Math.round(geometry.width());
        int height = (int) Math.round(geometry.height());
        for (int u = 0; u < width; u++) {
            for (int v = 0; v < height; v++) {
                if (position.equals(PortalApertureCells.blockAt(geometry, u, v))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void addEndpoint(PortalEndpoint endpoint, PortalFrameProvider frames,
                                    Map<BlockPos, Plane> planes, Set<BlockPos> ambiguousPositions) {
        PortalGeometry geometry = endpoint.resolveOrEmpty(frames).orElse(null);
        if (geometry == null || !PortalApertureCells.isCenteredOnBlockLayer(geometry)) {
            return;
        }

        Plane plane = Plane.from(geometry);
        int width = (int) Math.round(geometry.width());
        int height = (int) Math.round(geometry.height());
        for (int u = 0; u < width; u++) {
            for (int v = 0; v < height; v++) {
                BlockPos position = PortalApertureCells.blockAt(geometry, u, v);
                if (ambiguousPositions.contains(position)) {
                    continue;
                }

                Plane existing = planes.putIfAbsent(position, plane);
                if (existing != null && !existing.sameOrientedPlane(plane)) {
                    planes.remove(position);
                    ambiguousPositions.add(position);
                }
            }
        }
    }

    private static ClipVertex intersection(Vector3d start, Vector3d end,
                                           int edgeStart, int edgeEnd,
                                           double startDistance, double endDistance) {
        double interpolation = startDistance / (startDistance - endDistance);
        Vector3d position = new Vector3d(start).lerp(end, interpolation);
        return new ClipVertex(position, edgeStart, edgeEnd, interpolation);
    }

    private static BlockPos copyPosition(BlockPos position) {
        return new BlockPos(position.getX(), position.getY(), position.getZ());
    }
}
