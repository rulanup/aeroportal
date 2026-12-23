package com.aeroportal.anchor;

import com.aeroportal.AeroPortals;
import com.aeroportal.anchor.AnchorMath.Issue;
import com.aeroportal.anchor.AnchorPlan.Mode;
import com.aeroportal.anchor.AnchorPlan.Pick;
import com.aeroportal.anchor.AnchorPlan.Side;
import com.aeroportal.compat.IpCompat;
import com.aeroportal.item.PortalConnectorItem;
import com.aeroportal.net.AnchorPulsePayload;
import com.aeroportal.net.AnchorPulsePayload.Pulse;
import com.aeroportal.net.AnchorRequest;
import com.aeroportal.net.AnchorRequest.Aim;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.portal.PortalLinkManager;
import com.aeroportal.portal.PortalTargeting;
import com.aeroportal.registry.ModDataComponents;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.WeakHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.network.PacketDistributor;

/** Main-thread command processor. Clients never send completed portal geometry. */
public final class AnchorServer {
    private static final Map<ServerPlayer, Sequence> SEQUENCES = new WeakHashMap<>();

    private AnchorServer() {}

    public static final class Sequence {
        private int last;
        public boolean accept(int sequence) {
            if (sequence <= last) return false;
            last = sequence;
            return true;
        }
    }

    public static void handle(ServerPlayer player, AnchorRequest request) {
        if (!player.connection.hasChannel(AnchorRequest.Reply.TYPE)) return;
        PacketDistributor.sendToPlayer(player, apply(player, request));
    }

    static AnchorRequest.Reply apply(ServerPlayer player, AnchorRequest request) {
        boolean off = request.slot() == Inventory.SLOT_OFFHAND;
        ItemStack stack = off ? player.getOffhandItem() : player.getMainHandItem();
        if ((!off && request.slot() != player.getInventory().selected)
                || !(stack.getItem() instanceof PortalConnectorItem) || player.isSpectator() || !player.isAlive()) {
            return new AnchorRequest.Reply(request.sequence(), AnchorPlan.NONE, Issue.STALE);
        }
        var plan = AnchorPlan.of(stack);
        if (!SEQUENCES.computeIfAbsent(player, k -> new Sequence()).accept(request.sequence())
                || !plan.revision().equals(request.revision()) || !player.level().dimension().equals(request.dimension())) {
            return new AnchorRequest.Reply(request.sequence(), plan.revision(), Issue.STALE);
        }
        Result result = switch (request.action()) {
            case CLEAR -> Result.next(plan.clear());
            case CYCLE -> Result.next(plan.cycle());
            case UNDO -> plan.undo().equals(plan) ? Result.error(Issue.EMPTY) : Result.next(plan.undo());
            case CONFIRM -> confirm(player, plan, request.aim(), plan.mode() == Mode.REMOVE && player.isShiftKeyDown());
            case REMOVE_ONE -> plan.mode() == Mode.REMOVE && player.isShiftKeyDown()
                    ? confirm(player, plan, request.aim(), true) : Result.error(Issue.INVALID);
            case RESTORE -> restore(player, plan);
        };
        if (result.problem() == Issue.OK) {
            plan = result.plan().committed();
            stack.set(ModDataComponents.ANCHOR_PLAN.get(), plan);
            stack.remove(ModDataComponents.CONNECTOR_STATE.get());
            if (result.pulse() != null) AnchorPulsePayload.send(player, stack, result.pulse());
        } else {
            if (plan.mode() == Mode.REMOVE && player.connection != null)
                player.displayClientMessage(net.minecraft.network.chat.Component.translatable(result.problem().key()), true);
            AnchorPulsePayload.reject(player, stack);
        }
        return new AnchorRequest.Reply(request.sequence(), plan.revision(), result.problem());
    }

    private record Result(AnchorPlan plan, Pulse pulse, Issue problem) {
        static Result next(AnchorPlan plan) { return new Result(plan, null, Issue.OK); }
        static Result error(Issue issue) { return new Result(null, null, issue); }
        static Result success(AnchorPlan plan, Pulse pulse) { return new Result(plan, pulse, Issue.OK); }
    }

    private static Result restore(ServerPlayer player, AnchorPlan plan) {
        if (plan.mode() != Mode.REMOVE || !player.isShiftKeyDown()
                || player.pick(player.blockInteractionRange(), 1, false).getType()
                != net.minecraft.world.phys.HitResult.Type.MISS) return Result.error(Issue.INVALID);
        var links = AeroPortals.links();
        if (links == null || IpCompat.pipelineDelegated()) return Result.error(Issue.UNAVAILABLE);
        if (PortalTargeting.raycast(PortalTargeting.gates(links.all(), links.frameProvider()),
                player.level().dimension(), AnchorPlan.vector(player.getEyePosition()),
                AnchorPlan.vector(player.getLookAngle()), AnchorMath.REACH).isPresent()) return Result.error(Issue.TARGET);
        Issue issue = DeletionHistory.restore(player, links);
        return issue == Issue.OK ? Result.success(plan.select(null), Pulse.LINK) : Result.error(issue);
    }

    private static Result confirm(ServerPlayer player, AnchorPlan plan, Aim aim, boolean single) {
        PortalLinkManager links = AeroPortals.links();
        if (links == null || IpCompat.pipelineDelegated()) return Result.error(Issue.UNAVAILABLE);
        if (!AnchorMath.finite(aim.point()) || !AnchorMath.finite(aim.normal())) return Result.error(Issue.INVALID);
        ServerLevel level = player.serverLevel();
        if (aim.block() != null && (plan.mode() == Mode.FRAME || aim.frame() != null)) {
            AnchorFrame support = AnchorFrame.support(level, Vec3.atCenterOf(aim.block()));
            if (support == null || (!Objects.equals(support.id(), aim.frame())
                    && (plan.mode() == Mode.FRAME || plan.work() == null))) return Result.error(Issue.FRAME);
        }
        AnchorFrame frame = AnchorFrame.resolve(aim.frame());
        if (frame == null) return Result.error(Issue.UNAVAILABLE);
        Vec3 eye = player.getEyePosition();
        Vec3 world = frame.world(aim.point());
        if (!reachable(level, eye, world)) return Result.error(Issue.RANGE);
        if (!plan.mode().constructs()) return edit(player, links, plan, aim, single);
        if (plan.mode() == Mode.FRAME && aim.block() != null &&
                !reachable(level, eye, frame.world(Vec3.atCenterOf(aim.block())))) return Result.error(Issue.RANGE);
        var trial = AnchorSteps.evaluate(level, plan, aim, frame.local(eye),
                frame.local(eye.add(player.getLookAngle())).subtract(frame.local(eye)));
        if (!trial.ok()) return Result.error(trial.issue());
        Side side = trial.side();
        if (!AnchorMath.validPartial(side)) return Result.error(Issue.INVALID);
        if (!side.dimension().equals(level.dimension()) || !Objects.equals(side.frame(), frame.id())) {
            return Result.error(Issue.FRAME);
        }
        if (!reachable(level, eye, frame.world(trial.cursor()))) return Result.error(Issue.RANGE);
        if (!side.complete()) return Result.next(AnchorSteps.advance(plan, trial));
        if (!legal(level, frame.world(side))) return Result.error(Issue.RANGE);
        boolean triple = plan.mode() == Mode.CREATE;
        if (plan.first() == null) {
            return Result.success(AnchorSteps.advance(plan, trial), triple ? Pulse.THIRD : null);
        }
        Side a = plan.first();
        ServerLevel source = player.server.getLevel(a.dimension());
        AnchorFrame support = AnchorFrame.resolve(a.frame());
        if (source == null || support == null) return Result.error(Issue.UNAVAILABLE);
        Side currentA = support.world(a), currentB = frame.world(side);
        if (!legal(source, currentA)) return Result.error(Issue.RANGE);
        if (AnchorMath.overlaps(currentA, currentB)) return Result.error(Issue.OVERLAP);
        try {
            createOwnedPair(links, player.getUUID(), a, side);
            return Result.success(plan.clear(), triple ? Pulse.THIRD_LINK : Pulse.LINK);
        } catch (RuntimeException failure) {
            AeroPortals.LOGGER.error("Anchor pair creation failed", failure);
            return Result.error(Issue.UNAVAILABLE);
        }
    }

    static void createOwnedPair(PortalLinkManager links, UUID owner, Side a, Side b) {
        var pair = links.createPair(a.endpoint(), b.endpoint(), a.dimension(), b.dimension());
        links.data().setOwner(pair.forward().id(), owner);
        links.data().setOwner(pair.reverse().id(), owner);
    }

    public static boolean inReach(Vec3 eye, Vec3 p) {
        return AnchorMath.finite(eye) && AnchorMath.finite(p) && eye.distanceToSqr(p) <= AnchorMath.REACH * AnchorMath.REACH;
    }

    private static boolean reachable(ServerLevel level, Vec3 eye, Vec3 point) {
        return inReach(eye, point) && inside(level, point) && level.isLoaded(BlockPos.containing(point));
    }

    private static boolean inside(ServerLevel level, Vec3 p) {
        return AnchorMath.finite(p) && p.y >= level.getMinBuildHeight() && p.y <= level.getMaxBuildHeight()
                && level.getWorldBorder().isWithinBounds(BlockPos.containing(p));
    }

    static boolean legal(ServerLevel level, Side s) {
        return AnchorMath.valid(s) && inside(level, s.origin()) && inside(level, s.origin().add(s.width()))
                && inside(level, s.origin().add(s.height())) && inside(level, s.origin().add(s.width()).add(s.height()));
    }

    private static Result edit(ServerPlayer player, PortalLinkManager links, AnchorPlan plan, Aim aim, boolean single) {
        ServerLevel level = player.serverLevel();
        UUID id = plan.pick() == null ? aim.target() : plan.pick().link();
        if (id == null) return Result.error(Issue.TARGET);
        PortalLink link = links.get(id).orElse(null);
        if (link == null) return Result.error(Issue.STALE);
        boolean op = player.hasPermissions(2);
        if (!links.data().editable(id, player.getUUID(), op)) return Result.error(Issue.DENIED);
        Side old = Side.of(link.dimA(), link.a());
        if (!AnchorMath.valid(old)) return Result.error(Issue.INVALID);
        if (plan.mode() != Mode.REMOVE && (old.frame() != null || !AnchorMath.valid(Side.of(link.dimB(), link.b())))) {
            return Result.error(Issue.UNSUPPORTED);
        }
        if (plan.pick() == null) {
            if (!link.dimA().equals(level.dimension()) || !Objects.equals(aim.frame(), old.frame())
                    || !onFace(old, aim.point())) return Result.error(Issue.TARGET);
            return Result.next(plan.select(new Pick(id, old, aim.point(), AnchorMath.cardinal(player.getLookAngle()))));
        }
        if (!old.equals(plan.pick().source())) return Result.error(Issue.STALE);
        if (plan.mode() == Mode.REMOVE) {
            if (!id.equals(aim.target()) || !link.dimA().equals(level.dimension())
                    || !Objects.equals(aim.frame(), old.frame()) || !onFace(old, aim.point())) return Result.error(Issue.TARGET);
            Issue issue = DeletionHistory.remove(player, links, link, single);
            return issue == Issue.OK ? Result.success(plan.select(null), Pulse.RELEASE) : Result.error(issue);
        }
        if (aim.frame() != null) return Result.error(Issue.UNSUPPORTED);
        var trial = AnchorSteps.evaluate(level, plan, aim, player.getEyePosition(), player.getLookAngle());
        if (!trial.ok()) return Result.error(trial.issue());
        Side dest = trial.side();
        if (!legal(level, dest) || !reachable(level, player.getEyePosition(), dest.center())) return Result.error(Issue.RANGE);
        for (PortalLink other : links.all()) {
            if (!other.dimA().equals(level.dimension())) continue;
            if (plan.mode() == Mode.MOVE && other.id().equals(id)) continue;
            if (AnchorMath.overlaps(dest, Side.of(other.dimA(), other.a()))) return Result.error(Issue.OVERLAP);
        }
        if (plan.mode() == Mode.MOVE) {
            if (!inReach(player.getEyePosition(), old.center()) || !onFace(old, plan.pick().grab())) return Result.error(Issue.RANGE);
            if (!unoccupied(level, old) || !unoccupied(level, dest)) return Result.error(Issue.OCCUPIED);
            for (PortalLink other : links.all()) {
                if (link.pairId().equals(other.pairId()) && !links.data().editable(other.id(), player.getUUID(), op)) {
                    return Result.error(Issue.DENIED);
                }
            }
            if (!links.moveEntrance(link, dest.endpoint())) return Result.error(Issue.STALE);
        } else {
            if (player.server.getLevel(link.dimB()) == null) return Result.error(Issue.UNAVAILABLE);
            var copy = links.create(dest.endpoint(), link.b(), dest.dimension(), link.dimB());
            links.data().setOwner(copy.id(), player.getUUID());
        }
        return Result.success(plan.select(null), Pulse.LINK);
    }

    static boolean onFace(Side s, Vec3 p) {
        Vec3 rel = p.subtract(s.origin());
        double u = rel.dot(s.width()) / s.width().lengthSqr();
        double v = rel.dot(s.height()) / s.height().lengthSqr();
        return Math.abs(rel.dot(s.facing())) < .005 && u >= -.001 && u <= 1.001 && v >= -.001 && v <= 1.001;
    }

    // No relocation of a working kinetic aperture. Bounded, only on explicit commit.
    private static boolean unoccupied(ServerLevel level, Side s) {
        int cols = (int) Math.ceil(s.width().length()), rows = (int) Math.ceil(s.height().length());
        for (int i = 0; i < cols; i++) for (int j = 0; j < rows; j++) {
            Vec3 p = s.origin().add(s.width().scale((i + .5) / cols)).add(s.height().scale((j + .5) / rows));
            BlockPos pos = BlockPos.containing(p);
            if (!level.isLoaded(pos) || level.getBlockEntity(pos) != null) return false;
        }
        return true;
    }
}
