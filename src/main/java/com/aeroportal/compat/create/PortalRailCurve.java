package com.aeroportal.compat.create;

import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalTransform;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Optional;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3d;

public record PortalRailCurve(Vec3 start, Vec3 c1, Vec3 c2, Vec3 end) {
    public record Cut(double t, PortalRailCurve before, PortalRailCurve after, Vec3 exit) {}

    public Vec3 at(double t) {
        return start.lerp(c1, t).lerp(c1.lerp(c2, t), t)
                .lerp(c1.lerp(c2, t).lerp(c2.lerp(end, t), t), t);
    }

    public Vec3 derivative(double t) {
        Vec3 a = c1.subtract(start);
        Vec3 b = c2.subtract(c1);
        Vec3 c = end.subtract(c2);
        return a.lerp(b, t).lerp(b.lerp(c, t), t).scale(3);
    }

    private static final double EPS = 1e-8;

    public PortalRailCurve reverse() {
        return new PortalRailCurve(end, c2, c1, start);
    }

    public static Vector3d vector(Vec3 p) {
        return new Vector3d(p.x, p.y, p.z);
    }

    public static Vec3 point(Vector3d p) {
        return new Vec3(p.x, p.y, p.z);
    }

    public static Vec3 map(PortalGeometry a, PortalGeometry b, Vec3 p) {
        return point(PortalTransform.mapPosition(a, b, vector(p)));
    }

    public static Vec3 rotate(PortalGeometry a, PortalGeometry b, Vec3 v) {
        return point(PortalTransform.rotateDirection(a, b, vector(v)));
    }

    /** Partition the signed cubic at its derivative roots before bracketing each crossing.
     * A tangent at the terminal is a socket. An interior touch is not a crossing. */
    public Optional<Cut> crossing(PortalGeometry source, PortalGeometry target) {
        double a = source.signedDistance(vector(start));
        double b = source.signedDistance(vector(c1));
        double c = source.signedDistance(vector(c2));
        double d = source.signedDistance(vector(end));
        if (Math.abs(a) < EPS || !Double.isFinite(a + b + c + d)) {
            return Optional.empty();
        }
        double t;
        if (Math.abs(d) < EPS) {
            if (Math.abs(c) > EPS || a * b < -EPS || end.distanceToSqr(c2) < EPS) {
                return Optional.empty();
            }
            t = 1;
        } else {
            double u = b - a;
            double v = a - 2 * b + c;
            double w = d - 3 * c + 3 * b - a;
            var limits = new ArrayList<Double>();
            limits.add(0.0);
            limits.add(1.0);
            double disc = v * v - w * u;
            if (Math.abs(w) < 1e-12) {
                if (Math.abs(v) > 1e-12) {
                    addInterior(limits, -u / (2 * v));
                }
            } else if (disc >= 0) {
                addInterior(limits, (-v - Math.sqrt(disc)) / w);
                addInterior(limits, (-v + Math.sqrt(disc)) / w);
            }
            Collections.sort(limits);
            t = -1;
            for (int i = 1; i < limits.size(); i++) {
                double lo = limits.get(i - 1);
                double hi = limits.get(i);
                double left = source.signedDistance(vector(at(lo)));
                double right = source.signedDistance(vector(at(hi)));
                if (Math.abs(left) < EPS || Math.abs(right) < EPS) {
                    return Optional.empty();
                }
                if (left * right > 0) {
                    continue;
                }
                if (t >= 0) {
                    return Optional.empty();
                }
                for (int step = 0; step < 55; step++) {
                    double mid = (lo + hi) / 2;
                    if (left * source.signedDistance(vector(at(mid))) > 0) {
                        lo = mid;
                    } else {
                        hi = mid;
                    }
                }
                t = (lo + hi) / 2;
            }
            if (t < 0) {
                return Optional.empty();
            }
        }
        Vec3 p = start.lerp(c1, t);
        Vec3 q = c1.lerp(c2, t);
        Vec3 r = c2.lerp(end, t);
        Vec3 s = p.lerp(q, t);
        Vec3 h = q.lerp(r, t);
        Vec3 hit = s.lerp(h, t);
        Vector3d uv = source.toLocal(vector(hit));
        Vec3 out = map(source, target, hit);
        Vector3d dest = target.toLocal(vector(out));
        if (!source.containsLocal(uv.x, uv.y) || !target.containsLocal(dest.x, dest.y)
                || map(target, source, out).distanceToSqr(hit) > EPS * EPS) {
            return Optional.empty();
        }
        PortalRailCurve tail = t == 1 ? null : new PortalRailCurve(out, map(source, target, h),
                map(source, target, r), map(source, target, end));
        return Optional.of(new Cut(t, t == 1 ? this : new PortalRailCurve(start, p, s, hit), tail, out));
    }

    private static void addInterior(ArrayList<Double> roots, double t) {
        if (t > 0 && t < 1) {
            roots.add(t);
        }
    }
}
