package com.aeroportal.anchor;

import com.aeroportal.anchor.AnchorMath.Issue;
import com.aeroportal.anchor.AnchorMath.Trial;
import com.aeroportal.anchor.AnchorPlan.Mode;
import com.aeroportal.anchor.AnchorPlan.Side;
import com.aeroportal.block.PortalFrameBlock;
import com.aeroportal.net.AnchorRequest.Aim;
import com.aeroportal.portal.ObsidianFrameScanner;
import java.util.Objects;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

import static com.aeroportal.anchor.AnchorPlan.vector;

/** The preview and server call the exact same shape constructor, including the frame inset. */
public final class AnchorSteps {
    private AnchorSteps() {}

    public static Trial evaluate(Level level, AnchorPlan plan, Aim aim, Vec3 eye, Vec3 look) {
        if (!AnchorMath.finite(aim.point()) || !AnchorMath.finite(aim.normal())) {
            return Trial.invalid(aim.point(), Issue.INVALID);
        }
        if (plan.mode().constructs()) {
            if (plan.suspended()) return Trial.invalid(aim.point(), Issue.SUSPENDED);
            if (plan.work() != null && plan.work().complete()) {
                return AnchorMath.checked(plan.first(), plan.work(), plan.work().origin());
            }
            if (plan.mode() == Mode.FRAME) return frame(level, plan, aim, eye, look);
            Trial proposal = AnchorMath.propose(plan, level.dimension(), aim.frame(), aim.point(), aim.normal());
            if (proposal.side() == null || !proposal.side().complete()) return proposal;
            return fitSurface(level, plan.first(), proposal, eye);
        }
        if (plan.pick() == null) {
            return new Trial(null, aim.point(), aim.target() == null ? Issue.TARGET : Issue.OK);
        }
        var pick = plan.pick();
        Side old = pick.source();
        if (plan.mode() == Mode.MOVE) {
            if (!old.dimension().equals(level.dimension())) return Trial.invalid(aim.point(), Issue.DIMENSION);
            Vec3 p = AnchorMath.project(aim.point(), pick.grab(), pick.axis());
            Side moved = Side.start(level.dimension(), null, old.origin().add(p.subtract(pick.grab())))
                    .shape(old.width(), old.height());
            return new Trial(moved, p, p.distanceToSqr(pick.grab()) < 1e-6 ? Issue.REPEAT : Issue.OK);
        }
        Vec3 normal = AnchorMath.cardinal(aim.normal());
        Vec3 up = Math.abs(normal.y) > .5 ? AnchorMath.cardinal(new Vec3(look.x, 0, look.z)) : new Vec3(0, 1, 0);
        Vec3 u = up.cross(normal).scale(old.width().length());
        Vec3 v = up.scale(old.height().length());
        Vec3 o = aim.point().subtract(u.scale(.5));
        if (normal.y != 0) o = o.subtract(v.scale(.5));
        return fitSurface(level, null, new Trial(Side.start(level.dimension(), null, o).shape(u, v),
                aim.point(), Issue.OK), eye);
    }

    /**
     * Boundary portals sample the cell behind the plane; that would completely hide a portal
     * drawn against a solid wall. Put it at the centre of the adjacent air layer instead.
     * Do this only for axis-aligned block boundaries, never for free tilted planes or frames.
     */
    private static Trial fitSurface(Level level, Side a, Trial raw, Vec3 eye) {
        Side s = raw.side();
        Vec3 n = s.facing();
        if (Math.abs(AnchorMath.cardinal(n).dot(n)) < 1 - 1e-9) return raw;
        double depth = s.origin().dot(n);
        if (Math.abs(depth - Math.rint(depth)) > 1e-7) return raw;
        Vec3 front = n.scale(eye.subtract(s.origin()).dot(n) >= 0 ? .5 : -.5);
        Vec3 center = s.center();
        BlockPos back = BlockPos.containing(center.subtract(front));
        BlockPos face = BlockPos.containing(center.add(front));
        if (!level.isLoaded(back) || !level.isLoaded(face)) return Trial.invalid(raw.cursor(), Issue.UNAVAILABLE);
        if (!level.getBlockState(back).isSolidRender(level, back)) return raw;
        if (level.getBlockState(face).isSolidRender(level, face)) return Trial.invalid(raw.cursor(), Issue.OCCUPIED);
        Side mounted = new Side(s.dimension(), s.frame(), s.origin().add(front), s.width(), s.height(),
                s.normal(), null, false, s.origin());
        return AnchorMath.checked(a, mounted, raw.cursor().add(front));
    }

    private static Trial frame(Level level, AnchorPlan plan, Aim aim, Vec3 eye, Vec3 look) {
        BlockPos pos = aim.block();
        if (pos == null || !level.isLoaded(pos)) return Trial.invalid(aim.point(), Issue.NO_FRAME);
        var block = level.getBlockState(pos).getBlock();
        Side work = plan.work();
        if (work != null && (!work.dimension().equals(level.dimension()) ||
                !Objects.equals(work.frame(), aim.frame()))) return Trial.invalid(aim.point(), Issue.FRAME);
        if (block instanceof PortalFrameBlock) {
            if (work == null) {
                return new Trial(new Side(level.dimension(), aim.frame(), Vec3.atCenterOf(pos), null, null, null,
                        pos.immutable(), false), Vec3.atCenterOf(pos), Issue.OK);
            }
            BlockPos a = work.corner();
            if (a == null || !level.isLoaded(a) || !(level.getBlockState(a).getBlock() instanceof PortalFrameBlock)) {
                return Trial.invalid(aim.point(), Issue.NO_FRAME);
            }
            int dx = Math.abs(a.getX() - pos.getX()), dz = Math.abs(a.getZ() - pos.getZ());
            int width = Math.max(dx, dz) + 1, height = Math.abs(a.getY() - pos.getY()) + 1;
            if (a.equals(pos)) return Trial.invalid(aim.point(), Issue.REPEAT);
            if (dx != 0 && dz != 0) return Trial.invalid(aim.point(), Issue.FRAME);
            if (width < 3 || width > PortalFrameBlock.MAX_WIDTH || height < 4 || height > PortalFrameBlock.MAX_HEIGHT) {
                return Trial.invalid(aim.point(), Issue.SIZE);
            }
            Side s = Side.of(PortalFrameBlock.geometryFor(level.dimension(), a, pos, vector(eye), look));
            return AnchorMath.checked(plan.first(), new Side(level.dimension(), aim.frame(), s.origin(),
                    s.width(), s.height(), null, a, false), Vec3.atCenterOf(pos));
        }
        if (work == null && block == net.minecraft.world.level.block.Blocks.OBSIDIAN) {
            var match = ObsidianFrameScanner.scan(level, level.dimension(), pos, aim.face(), vector(eye), vector(look));
            if (match.isPresent()) {
                var s = Side.of(match.get().door());
                return AnchorMath.checked(plan.first(), new Side(level.dimension(), aim.frame(), s.origin(),
                        s.width(), s.height(), null, null, true), Vec3.atCenterOf(pos));
            }
        }
        return Trial.invalid(aim.point(), Issue.NO_FRAME);
    }

    public static AnchorPlan advance(AnchorPlan plan, Trial trial) {
        if (!trial.ok()) return plan;
        Side step = trial.side();
        if (step == null) throw new IllegalArgumentException("No side");
        if (!step.complete()) return new AnchorPlan(plan.revision(), plan.mode(), plan.first(), step, null);
        if (plan.first() == null) return new AnchorPlan(plan.revision(), plan.mode(), step, null, null);
        return plan.clear();
    }
}
