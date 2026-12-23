package com.aeroportal.anchor;

import com.aeroportal.anchor.AnchorPlan.Side;
import com.aeroportal.block.PortalFrameBlock;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalLinkManager;
import java.util.Objects;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

/** Integer bounds in the support's chart. The selected face remains fixed when the player moves. */
record IgnitionFrame(BlockPos min, BlockPos max, Side side) {
    enum Error { INCOMPLETE, BLOCKED, DENIED, UNAVAILABLE, OVERLAP, SIZE }
    record Scan(IgnitionFrame frame, Error error) {}

    static Scan scan(ServerPlayer player, BlockPos hit, Direction face) {
        ServerLevel level = player.serverLevel();
        AnchorFrame support = AnchorFrame.support(level, Vec3.atCenterOf(hit));
        if (support == null) return new Scan(null, Error.UNAVAILABLE);
        BlockPos seed = hit.relative(face);
        if (!level.isLoaded(seed)) return new Scan(null, Error.UNAVAILABLE);
        if (!level.getBlockState(seed).isAir()) return new Scan(null, Error.BLOCKED);
        Vec3 eye = support.local(player.getEyePosition());
        Vec3 look = support.local(player.getEyePosition().add(player.getLookAngle())).subtract(eye);
        // Top and bottom hits can belong to either plane. Try the one facing the player first.
        Direction first = Math.abs(look.z) >= Math.abs(look.x) ? Direction.EAST : Direction.SOUTH;
        Direction[] axes = face.getAxis().isVertical() ? new Direction[]{first, first.getClockWise()}
                : new Direction[]{face.getAxis() == Direction.Axis.X ? Direction.EAST : Direction.SOUTH};
        Error reason = Error.INCOMPLETE;
        BlockPos low = wall(level, seed, Direction.DOWN), high = wall(level, seed, Direction.UP);
        if (low == null || high == null) return new Scan(null, reason);
        int height = high.getY() - low.getY() + 1;
        if (height < 4 || height > PortalFrameBlock.MAX_HEIGHT) return new Scan(null, Error.SIZE);
        for (Direction axis : axes) {
            BlockPos left = wall(level, seed, axis.getOpposite()), right = wall(level, seed, axis);
            if (left == null || right == null) continue;
            if (left.distManhattan(right) + 1 > PortalFrameBlock.MAX_WIDTH) {
                reason = Error.SIZE;
                continue;
            }
            BlockPos a = new BlockPos(Math.min(left.getX(), right.getX()), low.getY(), Math.min(left.getZ(), right.getZ()));
            BlockPos b = new BlockPos(Math.max(left.getX(), right.getX()), high.getY(), Math.max(left.getZ(), right.getZ()));
            Side shape = Side.of(PortalFrameBlock.geometryFor(level.dimension(), a, b, AnchorPlan.vector(eye), look));
            Side side = Side.start(level.dimension(), support.id(), shape.origin()).shape(shape.width(), shape.height());
            var frame = new IgnitionFrame(a, b, side);
            reason = frame.validate(player, false);
            if (reason == null) return new Scan(frame, null);
        }
        return new Scan(null, reason);
    }

    private static BlockPos wall(ServerLevel level, BlockPos seed, Direction direction) {
        int limit = direction.getAxis().isVertical() ? PortalFrameBlock.MAX_HEIGHT : PortalFrameBlock.MAX_WIDTH;
        for (int i = 1; i < limit; i++) {
            BlockPos pos = seed.relative(direction, i);
            if (!level.isLoaded(pos)) break;
            if (level.getBlockState(pos).getBlock() instanceof PortalFrameBlock) return pos;
        }
        return null;
    }

    private boolean rim(BlockPos p) {
        return p.getY() == min.getY() || p.getY() == max.getY()
                || (min.getX() != max.getX() ? p.getX() == min.getX() || p.getX() == max.getX()
                                             : p.getZ() == min.getZ() || p.getZ() == max.getZ());
    }

    boolean touches(ServerLevel level, BlockPos p) {
        return level.dimension().equals(side.dimension()) && p.getX() >= min.getX() && p.getX() <= max.getX()
                && p.getY() >= min.getY() && p.getY() <= max.getY()
                && p.getZ() >= min.getZ() && p.getZ() <= max.getZ() && rim(p);
    }

    Error validate(ServerPlayer player, boolean revisit) {
        var level = player.server.getLevel(side.dimension());
        if (level == null) return Error.UNAVAILABLE;
        // Re-open only the previously inspected chunks on an explicit pairing attempt.
        // The first gate may have unloaded while the player travelled between dimensions.
        if (revisit && side.frame() == null) {
            for (int x = min.getX() >> 4; x <= max.getX() >> 4; x++)
                for (int z = min.getZ() >> 4; z <= max.getZ() >> 4; z++) level.getChunk(x, z);
        }
        var support = AnchorFrame.support(level, Vec3.atCenterOf(min));
        if (support == null || !Objects.equals(support.id(), side.frame())) return Error.UNAVAILABLE;
        if (!player.isAlive() || player.isSpectator() || !player.mayBuild()
                || !AnchorServer.legal(level, support.world(side))) return Error.DENIED;
        for (BlockPos p : BlockPos.betweenClosed(min, max)) {
            if (!level.isLoaded(p)) return Error.UNAVAILABLE;
            boolean border = rim(p);
            var state = level.getBlockState(p);
            if (border && !(state.getBlock() instanceof PortalFrameBlock)) return Error.INCOMPLETE;
            if (!border && !state.isAir()) return Error.BLOCKED;
            Vec3 center = Vec3.atCenterOf(p);
            if (border) {
                var part = AnchorFrame.support(level, center);
                if (part == null || !Objects.equals(part.id(), side.frame())) return Error.UNAVAILABLE;
            }
            BlockPos world = support.id() == null ? p : BlockPos.containing(support.world(center));
            if (!level.mayInteract(player, world) || !level.getWorldBorder().isWithinBounds(world)) return Error.DENIED;
        }
        return null;
    }

    boolean occupied(PortalLinkManager links) {
        for (var link : links.all()) {
            if (conflicts(link.dimA(), link.a()) || conflicts(link.dimB(), link.b())) return true;
        }
        return false;
    }

    private boolean conflicts(ResourceKey<Level> dim, PortalEndpoint end) {
        return side.dimension().equals(dim) && conflicts(Side.of(dim, end));
    }

    boolean conflicts(Side other) {
        return conflicts(side, other, 1);
    }

    static boolean conflicts(Side side, Side other, double thickness) {
        if (!side.dimension().equals(other.dimension())) return false;
        Side a = side, b = other;
        if (!Objects.equals(a.frame(), b.frame())) {
            var left = AnchorFrame.resolve(a.frame());
            var right = AnchorFrame.resolve(b.frame());
            if (left == null || right == null) return false;
            a = left.world(a);
            b = right.world(b);
        }
        if (AnchorMath.overlaps(a, b)) return true;
        // A frame occupies the entire block behind its front face. Test the aperture prism
        // against the other plane, including reverse clicks and perpendicular crossings.
        Vec3 depth = a.facing().scale(-thickness);
        Vec3 delta = b.center().subtract(a.center().add(depth.scale(.5)));
        Vec3[] box = {a.width(), a.height(), depth};
        Vec3[] plane = {b.width(), b.height()};
        if (separated(delta, b.facing(), box, plane)) return false;
        for (Vec3 axis : box) {
            if (separated(delta, axis, box, plane)) return false;
            for (Vec3 edge : plane)
                if (separated(delta, axis.cross(edge), box, plane)) return false;
        }
        return true;
    }

    private static boolean separated(Vec3 delta, Vec3 axis, Vec3[] box, Vec3[] plane) {
        if (axis.lengthSqr() < 1e-12) return false;
        Vec3 n = axis.normalize();
        double span = 0;
        for (Vec3 v : box) span += Math.abs(v.dot(n));
        double projected = Math.abs(plane[0].dot(n)) + Math.abs(plane[1].dot(n));
        // A flush face counts, but two apertures sharing only a rim do not.
        return 2 * Math.abs(delta.dot(n)) > span + projected + (projected < 1e-6 ? 1e-6 : -1e-6);
    }
}
