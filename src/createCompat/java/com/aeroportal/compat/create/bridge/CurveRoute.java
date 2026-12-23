package com.aeroportal.compat.create.bridge;

import static com.aeroportal.compat.create.PortalRailCurve.*;

import com.aeroportal.compat.create.PortalRailCurve;
import com.aeroportal.compat.create.PortalRailLayout.Crossing;
import com.aeroportal.compat.create.PortalRailLayout.Mouth;
import com.aeroportal.compat.create.PortalRailLayout.RailPosition;
import com.aeroportal.portal.FrameSpace;
import com.aeroportal.portal.PortalLink;
import com.simibubi.create.content.trains.graph.TrackNodeLocation;
import com.simibubi.create.content.trains.graph.TrackNodeLocation.DiscoveredLocation;
import com.simibubi.create.content.trains.track.BezierConnection;
import com.simibubi.create.content.trains.track.TrackShape;
import java.util.Collection;
import java.util.List;
import net.createmod.catnip.data.Couple;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

/** The original pair of block entities stays intact. Discovery substitutes this reversible path. */
record CurveRoute(PortalLink link, RailPosition start, RailPosition originalEnd, RailPosition target,
                  TrackShape shape, BezierConnection original, BezierConnection left,
                  @Nullable BezierConnection right, CurveNode entrance, CurveNode exit, Crossing crossing) {
    static boolean near(PortalLink link, BezierConnection bc) {
        if (!(link.a().space() instanceof FrameSpace.World) || !(link.b().space() instanceof FrameSpace.World)) {
            return false;
        }
        var door = link.a().resolveOrEmpty(null).orElseThrow();
        var corner = point(door.origin());
        var opposite = corner.add(point(door.axisW()).scale(door.width()))
                .add(point(door.axisH()).scale(door.height()));
        return bc.getBounds().intersects(new net.minecraft.world.phys.AABB(corner, opposite).inflate(1e-5));
    }

    @Nullable
    static CurveRoute plan(PortalLink link, BezierConnection bc) {
        if (!(link.a().space() instanceof FrameSpace.World) || !(link.b().space() instanceof FrameSpace.World)
                || bc.smoothing != null) {
            return null;
        }
        var src = link.a().resolveOrEmpty(null).orElseThrow();
        var dst = link.b().resolveOrEmpty(null).orElseThrow();
        if (Math.abs(src.axisH().y - 1) > 1e-7 || Math.abs(dst.axisH().y - 1) > 1e-7) {
            return null;
        }
        Vec3 p = bc.starts.getFirst();
        Vec3 q = bc.starts.getSecond();
        double handle = bc.getHandleLength();
        var curve = new PortalRailCurve(p, p.add(bc.axes.getFirst().normalize().scale(handle)),
                q.add(bc.axes.getSecond().normalize().scale(handle)), q);
        var cut = curve.crossing(src, dst).orElse(null);
        if (cut == null) {
            return null;
        }
        var a = new RailPosition(link.dimA(), bc.bePositions.getFirst());
        var b = new RailPosition(link.dimA(), bc.bePositions.getSecond());
        Vec3 center = map(src, dst, Vec3.atBottomCenterOf(b.pos()));
        BlockPos mapped = BlockPos.containing(center.add(0, 1e-7, 0));
        var out = new RailPosition(link.dimB(), mapped);
        Vec3 axis = rotate(src, dst, bc.axes.getSecond()).normalize();
        var shape = List.of(TrackShape.XO, TrackShape.ZO, TrackShape.PD, TrackShape.ND).stream()
                .filter(s -> Math.abs(s.getAxes().getFirst().normalize().dot(axis)) > .999999)
                .findFirst().orElse(null);
        if (shape == null || a.equals(out) || b.equals(out)
                || center.distanceToSqr(Vec3.atBottomCenterOf(mapped)) > 1e-10) {
            return null;
        }
        Vec3 pivot = cut.before().end();
        Vec3 peer = cut.exit();
        var first = new CurveNode(link.dimA(), pivot, cut.after() == null ? Vec3.ZERO : point(src.normal()));
        var second = new CurveNode(link.dimB(), peer, cut.after() == null ? Vec3.ZERO : point(dst.normal()));
        if (first.equals(second) || first.equals(new TrackNodeLocation(p).in(link.dimA()))
                || cut.after() != null && second.equals(new TrackNodeLocation(cut.after().end()).in(link.dimB()))) {
            return null;
        }
        // Create slerps unequal normals. Signed zero or roundoff between parallel vectors
        // would divide by sin(0) and feed a NaN wheel position to Entity.load().
        Vec3 seam = bc.getNormal(cut.t());
        if (!Double.isFinite(seam.lengthSqr()) || seam.lengthSqr() < 1e-8) {
            return null;
        }
        BezierConnection left = part(bc, a.pos(), cut.before(), bc.normals.getFirst(), seam);
        // Each side renders from its own real track block. The destination primary points
        // back toward the seam. The forward graph edge receives its secondary.
        BezierConnection right = cut.after() == null ? null : part(bc, mapped, cut.after().reverse(),
                rotate(src, dst, bc.normals.getSecond()), rotate(src, dst, seam));
        Vec3 travel = pivot.subtract(cut.before().c2()).normalize();
        Vec3 away = rotate(src, dst, travel).scale(-1);
        Mouth entry = new Mouth(new RailPosition(link.dimA(), BlockPos.containing(pivot)),
                Direction.getNearest(travel.x, 0, travel.z));
        Mouth destination = new Mouth(new RailPosition(link.dimB(), BlockPos.containing(peer)),
                Direction.getNearest(away.x, 0, away.z));
        if (entry.rail().equals(destination.rail())) {
            return null;
        }
        return new CurveRoute(link, a, b, out, shape, bc, left, right, first, second,
                new Crossing(link.pairId(), entry, destination));
    }

    private static BezierConnection part(BezierConnection original, BlockPos anchor, PortalRailCurve c,
                                         Vec3 normal, Vec3 seam) {
        return new BezierConnection(Couple.create(anchor, BlockPos.containing(c.end())),
                Couple.create(c.start(), c.end()), Couple.create(new CurveHandle(c.c1().subtract(c.start())),
                new CurveHandle(c.c2().subtract(c.end()))), Couple.create(normal, normal.distanceToSqr(seam) < 1e-12 ? normal : seam),
                true, original.hasGirder, original.getMaterial());
    }

    TrackNodeLocation sourceNode() {
        return new TrackNodeLocation(left.starts.getFirst()).in(link.dimA());
    }

    TrackNodeLocation targetNode() {
        return right == null ? exit : new TrackNodeLocation(right.starts.getFirst()).in(link.dimB());
    }

    private DiscoveredLocation edge(ResourceKey<Level> level, Vec3 pos, Vec3 up, boolean virtual,
                                    @Nullable BezierConnection turn) {
        DiscoveredLocation node = virtual
                ? new CurveNode(level, pos, pos.equals(entrance.getLocation()) && level.equals(link.dimA())
                        ? entrance.planeNormal : exit.planeNormal)
                : new DiscoveredLocation(level, pos);
        return node.forceNode().withNormal(up).materials(original.getMaterial(), original.getMaterial()).viaTurn(turn);
    }

    void walk(TrackNodeLocation current, Collection<DiscoveredLocation> ends) {
        if (current.equals(entrance)) {
            ends.clear();
            ends.add(edge(link.dimA(), left.starts.getFirst(), left.normals.getFirst(), false, left.secondary()));
            ends.add(edge(link.dimB(), exit.getLocation(), right == null ? new Vec3(0, 1, 0) : right.normals.getSecond(), true, null));
        } else if (current.equals(exit)) {
            if (right != null) {
                ends.clear();
                ends.add(edge(link.dimB(), right.starts.getFirst(), right.normals.getFirst(), false, right.secondary()));
            }
            ends.add(edge(link.dimA(), entrance.getLocation(), left.normals.getSecond(), true, null));
        } else if (current.equals(sourceNode())) {
            ends.add(edge(link.dimA(), entrance.getLocation(), left.normals.getSecond(), true, left));
        } else if (right != null && current.equals(targetNode())) {
            ends.add(edge(link.dimB(), exit.getLocation(), right.normals.getSecond(), true, right));
        }
    }
}
