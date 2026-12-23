package com.aeroportal.anchor;

import com.aeroportal.anchor.AnchorPlan.Mode;
import com.aeroportal.anchor.AnchorPlan.Side;
import com.aeroportal.portal.PortalPlaneMath;
import java.util.Objects;
import java.util.UUID;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3d;

/** Shared, double-precision construction in the selected frame. Never uses camera roll or world-up to set the third point. */
public final class AnchorMath {
    public static final double MIN = PortalPlaneMath.MIN_SPAN;
    public static final double MAX = PortalPlaneMath.MAX_SPAN;
    public static final double REACH = 64;
    private static final double EPS = 1e-6;

    private AnchorMath() {}

    public enum Issue {
        OK, REPEAT, WIDTH, HEIGHT, PARALLEL, SIZE, OVERLAP, DIMENSION, FRAME, UNAVAILABLE,
        RANGE, INVALID, DENIED, STALE, TARGET, OCCUPIED, SUSPENDED, NO_FRAME, EMPTY, BUSY, UNSUPPORTED, NO_DELETION, MISSING_SUPPORT;
        public String key() { return "anchor.aeroportal.error." + name().toLowerCase(java.util.Locale.ROOT); }
    }

    public record Trial(Side side, Vec3 cursor, Issue issue) {
        public boolean ok() { return issue == Issue.OK; }
        public static Trial invalid(Vec3 point, Issue issue) { return new Trial(null, point, issue); }
    }

    public static boolean finite(Vec3 p) {
        return p != null && Double.isFinite(p.x) && Double.isFinite(p.y) && Double.isFinite(p.z)
                && Math.abs(p.x) <= 3.2e7 && Math.abs(p.y) <= 3.2e7 && Math.abs(p.z) <= 3.2e7;
    }
    public static boolean unit(Vec3 v) { return finite(v) && Math.abs(v.lengthSqr() - 1) < EPS; }
    private static boolean span(Vec3 d) {
        return finite(d) && d.lengthSqr() >= (MIN-EPS)*(MIN-EPS) && d.lengthSqr() <= (MAX+EPS)*(MAX+EPS);
    }

    public static boolean validPartial(Side s) {
        return s != null && s.dimension() != null && finite(s.origin())
                && (s.pickedOrigin() == null || (finite(s.pickedOrigin()) && s.complete()
                && s.origin().distanceToSqr(s.pickedOrigin()) <= .250001))
                && (s.normal() == null || unit(s.normal()))
                && (s.width() == null ? s.height() == null : span(s.width()))
                && (s.height() == null || (span(s.height())
                && Math.abs(s.width().normalize().dot(s.height().normalize())) < EPS));
    }

    public static boolean valid(Side s) { return validPartial(s) && s.complete(); }

    public static Vec3 project(Vec3 p, Vec3 origin, Vec3 axis) {
        return p.subtract(axis.scale(p.subtract(origin).dot(axis)));
    }

    /** Prefer the actual ray/plane intersection. Near-parallel rays use the aim depth, not a point at infinity. */
    public static Vec3 onPlane(Vec3 eye, Vec3 ray, Vec3 origin, Vec3 axis, Vec3 fallback) {
        double dot = ray.dot(axis);
        double t = Math.abs(dot) < EPS ? -1 : origin.subtract(eye).dot(axis) / dot;
        Vec3 flat = project(fallback, origin, axis);
        if (t <= .05 || t >= REACH) return flat;
        double blend = Math.min(1, Math.min((t - .05) / .45, (REACH - t) / 8));
        return flat.lerp(eye.add(ray.scale(t)), blend * blend * (3 - 2 * blend));
    }

    public static double snap(double v, int grid) {
        return grid > 0 ? Math.rint(v * grid) / grid : v;
    }

    public static Vec3 snap(Vec3 p, int grid) {
        return grid == 0 ? p : new Vec3(snap(p.x, grid), snap(p.y, grid), snap(p.z, grid));
    }

    private static double band(double v, double lo, double hi, int grid) {
        double radius = Math.min(.11, .32 / grid);
        if (Math.abs(v - lo) < radius) return lo;
        if (Math.abs(v - hi) < radius) return hi;
        return Math.max(lo, Math.min(hi, lo + snap(v - lo, grid)));
    }

    /** Snap relative to the actual outline, including thin/slab shapes and negative coordinates. */
    public static Vec3 surface(Vec3 point, AABB box, int grid) {
        if (grid <= 0) return point;
        double x = band(point.x, box.minX, box.maxX, grid);
        double y = band(point.y, box.minY, box.maxY, grid);
        double z = band(point.z, box.minZ, box.maxZ, grid);
        double dx = Math.min(Math.abs(point.x-box.minX), Math.abs(point.x-box.maxX));
        double dy = Math.min(Math.abs(point.y-box.minY), Math.abs(point.y-box.maxY));
        double dz = Math.min(Math.abs(point.z-box.minZ), Math.abs(point.z-box.maxZ));
        if (dx <= dy && dx <= dz) x = point.x < (box.minX+box.maxX)*.5 ? box.minX : box.maxX;
        else if (dy <= dz) y = point.y < (box.minY+box.maxY)*.5 ? box.minY : box.maxY;
        else z = point.z < (box.minZ+box.maxZ)*.5 ? box.minZ : box.maxZ;
        return new Vec3(x, y, z);
    }

    public static Vec3 cardinal(Vec3 d) {
        double x = Math.abs(d.x), y = Math.abs(d.y), z = Math.abs(d.z);
        if (x >= y && x >= z) return new Vec3(Math.copySign(1, d.x), 0, 0);
        if (y >= z) return new Vec3(0, Math.copySign(1, d.y), 0);
        return new Vec3(0, 0, Math.copySign(1, d.z));
    }

    public static Trial propose(AnchorPlan plan, ResourceKey<Level> dim, UUID frame, Vec3 point, Vec3 normal) {
        if (!finite(point) || dim == null) return Trial.invalid(point, Issue.INVALID);
        if (plan.suspended()) return Trial.invalid(point, Issue.SUSPENDED);
        Side b = plan.work(), a = plan.first();
        if (b == null) {
            if (plan.mode() == Mode.QUICK && !unit(normal)) return Trial.invalid(point, Issue.INVALID);
            return new Trial(new Side(dim, frame, point, null, null,
                    plan.mode() == Mode.QUICK ? normal : null, null, false), point, Issue.OK);
        }
        if (!dim.equals(b.dimension())) return Trial.invalid(point, Issue.DIMENSION);
        if (!Objects.equals(frame, b.frame())) return Trial.invalid(point, Issue.FRAME);
        if (b.complete()) return checked(a, b, point);
        Vec3 delta = point.subtract(b.origin());
        if (delta.lengthSqr() < EPS) return Trial.invalid(point, Issue.REPEAT);
        if (plan.mode() == Mode.QUICK) {
            if (!unit(b.normal())) return Trial.invalid(point, Issue.INVALID);
            var u = new Vector3d();
            var v = new Vector3d();
            PortalPlaneMath.tangentBasis(AnchorPlan.vector(b.normal()), u, v);
            Vec3 x = AnchorPlan.vec(u), y = AnchorPlan.vec(v);
            double w = delta.dot(x), h = delta.dot(y);
            if (Math.abs(w) < EPS || Math.abs(h) < EPS) return Trial.invalid(point, Issue.PARALLEL);
            if (a != null) {
                w = Math.copySign(a.width().length(), w);
                h = Math.copySign(a.height().length(), h);
            }
            Side result = b.shape(x.scale(w), y.scale(h));
            return checked(a, result, b.origin().add(result.width()).add(result.height()));
        }
        if (b.width() == null) {
            Vec3 w = a == null ? delta : delta.normalize().scale(a.width().length());
            return !span(w) ? Trial.invalid(point, Issue.WIDTH) :
                    new Trial(b.shape(w, null), b.origin().add(w), Issue.OK);
        }
        Vec3 h = project(point, b.origin(), b.width().normalize()).subtract(b.origin());
        if (h.lengthSqr() < EPS) return Trial.invalid(point, Issue.PARALLEL);
        if (a != null) h = h.normalize().scale(a.height().length());
        return checked(a, b.shape(b.width(), h), b.origin().add(h));
    }

    public static Trial checked(Side a, Side b, Vec3 cursor) {
        if (!span(b.width())) return Trial.invalid(cursor, Issue.WIDTH);
        if (!span(b.height())) return Trial.invalid(cursor, Issue.HEIGHT);
        if (!valid(b) || (a != null && !valid(a))) return Trial.invalid(cursor, Issue.INVALID);
        if (a != null) {
            if (Math.abs(a.width().length()-b.width().length()) > EPS ||
                    Math.abs(a.height().length()-b.height().length()) > EPS) {
                return new Trial(b, cursor, Issue.SIZE);
            }
            if (overlaps(a, b)) return new Trial(b, cursor, Issue.OVERLAP);
        }
        return new Trial(b, cursor, Issue.OK);
    }

    /** Four separating axes are necessary when the two coplanar rectangles are rotated. Edge contact is allowed. */
    public static boolean overlaps(Side a, Side b) {
        if (!a.dimension().equals(b.dimension()) || !Objects.equals(a.frame(), b.frame())) return false;
        Vec3 d = b.center().subtract(a.center());
        if (Math.abs(a.facing().dot(b.facing())) < 1 - EPS || Math.abs(d.dot(a.facing())) > .001) return false;
        return !separated(a, b, d, a.width()) && !separated(a, b, d, a.height())
                && !separated(a, b, d, b.width()) && !separated(a, b, d, b.height());
    }

    private static boolean separated(Side a, Side b, Vec3 d, Vec3 direction) {
        Vec3 axis = direction.normalize();
        double extents = Math.abs(a.width().dot(axis)) + Math.abs(a.height().dot(axis))
                + Math.abs(b.width().dot(axis)) + Math.abs(b.height().dot(axis));
        return Math.abs(d.dot(axis))*2 >= extents - EPS;
    }
}
