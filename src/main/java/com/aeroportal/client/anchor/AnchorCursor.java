package com.aeroportal.client.anchor;

import com.aeroportal.anchor.AnchorFrame;
import com.aeroportal.anchor.AnchorOptions;
import com.aeroportal.anchor.AnchorMath;
import com.aeroportal.anchor.AnchorMath.Issue;
import com.aeroportal.anchor.AnchorMath.Trial;
import com.aeroportal.anchor.AnchorPlan;
import com.aeroportal.anchor.AnchorPlan.Mode;
import com.aeroportal.anchor.AnchorPlan.Side;
import com.aeroportal.anchor.AnchorSteps;
import com.aeroportal.client.ClientPortalCache;
import com.aeroportal.net.AnchorRequest.Aim;
import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalTargeting;
import java.util.Objects;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import static com.aeroportal.anchor.AnchorPlan.vector;

/** One bounded ray per changed camera sample. All editing and snapping happens in the support frame. */
public record AnchorCursor(AnchorPlan plan, Aim aim, Trial trial, AnchorFrame frame, Side highlight,
                           Vec3 eye, Vec3 ray, boolean surface) {
    public Vec3 cursor() { return frame.world(trial.cursor()); }

    public static AnchorCursor sample(LocalPlayer player, AnchorPlan plan, float partial, AnchorCursor last) {
        Vec3 eye = player.getEyePosition(partial), ray = player.getViewVector(partial);
        var level = player.level();
        Mode mode = plan.mode();
        if (!mode.constructs() && (plan.pick() == null || mode == Mode.REMOVE)) {
            return target(player, plan, eye, ray);
        }
        HitResult hit = player.pick(AnchorMath.REACH, partial, false);
        BlockHitResult block = hit.getType() == HitResult.Type.BLOCK ? (BlockHitResult) hit : null;
        BlockPos pos = block == null ? null : block.getBlockPos().immutable();
        Direction face = block == null ? Direction.UP : block.getDirection();
        var work = mode.constructs() ? plan.work() : null;
        if (work != null && !work.dimension().equals(level.dimension())) {
            return invalid(plan, eye, ray, Issue.DIMENSION);
        }
        AnchorFrame support = pos == null ? AnchorFrame.WORLD : AnchorFrame.support(level, Vec3.atCenterOf(pos));
        if (support == null) return invalid(plan, eye, ray, Issue.UNAVAILABLE);
        AnchorFrame frame = work != null ? AnchorFrame.resolve(work.frame()) : support;
        if (frame == null) return invalid(plan, eye, ray, Issue.UNAVAILABLE);
        if (plan.pick() != null) frame = AnchorFrame.WORLD;
        if (block != null && !Objects.equals(frame.id(), support.id()) && support.id() != null) {
            return invalid(plan, eye, ray, Issue.FRAME);
        }
        Vec3 e = frame.local(eye), d = frame.local(eye.add(ray)).subtract(e).normalize();
        Vec3 raw = block == null ? e.add(d.scale(AnchorOptions.distance())) : frame.local(block.getLocation());
        // Some Sable hits expose a plot-space location, others already report a global hit.
        boolean same = block != null && Objects.equals(frame.id(), support.id());
        if (same && frame.id() != null && block.getLocation().distanceToSqr(Vec3.atCenterOf(pos)) < 2) {
            raw = block.getLocation();
        }
        Vec3 normal = block == null ? AnchorMath.cardinal(d.reverse()) : Vec3.atLowerCornerOf(face.getNormal());
        Vec3 axis = null, base = null;
        if (work != null && !work.complete() && !plan.suspended()) {
            base = work.origin();
            axis = work.normal() != null ? work.normal() : work.width() == null ? null : work.width().normalize();
        } else if (mode == Mode.MOVE && plan.pick() != null) {
            base = plan.pick().grab();
            axis = plan.pick().axis();
        }
        if (axis != null) {
            // A ray nearly parallel to the guide plane is ill-conditioned. A surface under
            // the pointer is still a usable depth sample, including when drawing on a wall.
            Vec3 projected = AnchorMath.project(raw, base, axis);
            Vec3 intersection = AnchorMath.onPlane(e, d, base, axis, raw);
            double fromPlane = Math.abs(raw.subtract(base).dot(axis));
            double travel = Math.abs(d.dot(axis));
            double wall = block == null ? 1 : Math.clamp((fromPlane - .35) / .65, 0, 1);
            double weight = wall * Math.clamp((travel - .035) / .1, 0, 1);
            raw = projected.lerp(intersection, weight * weight * (3 - 2 * weight));
        }
        int grid = AnchorOptions.grid();
        Vec3 point = AnchorMath.snap(raw, grid);
        if (same && grid > 0 && raw.distanceToSqr(Vec3.atCenterOf(pos)) < 1.2) {
            var shape = level.getBlockState(pos).getShape(level, pos);
            double best = Double.POSITIVE_INFINITY;
            int visited = 0;
            for (var box : shape.toAabbs()) {
                if (++visited > 32) break;
                Vec3 candidate = AnchorMath.surface(raw, box.move(pos), grid);
                double dist = candidate.distanceToSqr(raw);
                if (dist < best) {
                    best = dist;
                    point = candidate;
                }
            }
        }
        if (axis != null) point = AnchorMath.project(point, base, axis);
        if (grid > 0 && mode == Mode.CREATE && base != null) {
            Vec3 delta = point.subtract(base);
            Vec3 up = new Vec3(0, 1, 0);
            Vec3 vertical = axis == null ? up : AnchorMath.project(up, Vec3.ZERO, axis).normalize();
            double tolerance = Math.min(.125, .4 / grid);
            Vec3 along = vertical.scale(vertical.dot(delta));
            if (along.lengthSqr() > .1 && delta.distanceToSqr(along) < tolerance * tolerance) {
                point = base.add(along);
            }
        }
        if (last != null && last.plan == plan && last.trial.ok() && grid > 0
                && Objects.equals(last.frame.id(), frame.id()) && face == last.aim.face()
                && Objects.equals(pos, last.aim.block()) && raw.distanceTo(last.aim.point()) <
                raw.distanceTo(point) + .10 / grid) point = last.aim.point();
        Aim aim = new Aim(point, normal, frame.id(), pos, face, null);
        Trial trial = AnchorSteps.evaluate(level, plan, aim, e, d);
        if (trial.ok() && eye.distanceToSqr(frame.world(trial.cursor())) > AnchorMath.REACH * AnchorMath.REACH) {
            trial = Trial.invalid(trial.cursor(), Issue.RANGE);
        }
        return new AnchorCursor(plan, aim, trial, frame, null, eye, ray, block != null);
    }

    private static AnchorCursor invalid(AnchorPlan plan, Vec3 eye, Vec3 ray, Issue issue) {
        Vec3 p = eye.add(ray.scale(4));
        return new AnchorCursor(plan, null, Trial.invalid(p, issue), AnchorFrame.WORLD, null, eye, ray, false);
    }

    private static AnchorCursor target(LocalPlayer player, AnchorPlan plan, Vec3 eye, Vec3 ray) {
        double closest = AnchorMath.REACH;
        Side selected = null;
        AnchorFrame selectedFrame = null;
        Aim aim = null;
        var origin = vector(eye);
        var direction = vector(ray);
        for (var link : ClientPortalCache.links()) {
            if (!player.level().dimension().equals(link.dimA())) continue;
            if (plan.pick() != null && !plan.pick().link().equals(link.id())) continue;
            Side s = Side.of(link.dimA(), link.a());
            AnchorFrame f = AnchorFrame.resolve(s.frame());
            if (f == null || !AnchorMath.valid(s)) continue;
            Side world = f.world(s);
            if (world.center().distanceToSqr(eye) > 90 * 90) continue;
            PortalGeometry geometry = new PortalGeometry(vector(world.origin()), vector(world.width().normalize()),
                    vector(world.height().normalize()), world.width().length(), world.height().length());
            double distance = PortalTargeting.rayHitDistance(geometry, origin, direction, closest);
            if (distance < 0 || distance >= closest) continue;
            closest = distance;
            selected = s;
            selectedFrame = f;
            aim = new Aim(f.local(eye.add(ray.scale(distance))), s.facing(), f.id(), null, Direction.UP, link.id());
        }
        if (selected == null) return invalid(plan, eye, ray, Issue.TARGET);
        return new AnchorCursor(plan, aim, new Trial(null, aim.point(), Issue.OK), selectedFrame, selected, eye, ray, false);
    }
}
