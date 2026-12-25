package com.aeroportal.compat.create;

import com.aeroportal.portal.PortalLink;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

/** A single rope, measured from the physical pulley even after multiple crossings. */
public record PortalLiftRoute(List<PortalLiftPath> hops, List<Shaft> shafts) {
    public record Shaft(ResourceKey<Level> dimension, BlockPos motor, BlockPos top, int angle,
                        double bottomY, double ceilingY) {
        public int rise() { return top.getY() - motor.getY(); }

        public BlockPos mapBlock(BlockPos pos) {
            return top.offset(PortalLiftPath.rotateLocal(pos.subtract(motor), angle));
        }

        public Direction rotate(Direction side) {
            return PortalLiftPath.rotate(side, angle);
        }
    }

    private static PortalLiftRoute of(List<PortalLiftPath> hops) {
        var motor = hops.getFirst().motor();
        var top = motor;
        var dim = hops.getFirst().sourceDimension();
        double ceiling = Double.POSITIVE_INFINITY;
        int angle = 0;
        var shafts = new ArrayList<Shaft>();
        for (var hop : hops) {
            // Slice boundaries stay in the original pulley's coordinate system.
            double bottom = motor.getY() - hop.ropeCut();
            shafts.add(new Shaft(dim, motor, top, angle, bottom, ceiling));
            ceiling = bottom;
            top = hop.projected();
            dim = hop.targetDimension();
            angle = (angle + hop.angle()) % 360;
        }
        shafts.add(new Shaft(dim, motor, top, angle, Double.NEGATIVE_INFINITY, ceiling));
        return new PortalLiftRoute(List.copyOf(hops), List.copyOf(shafts));
    }

    public static Optional<PortalLiftRoute> find(Collection<PortalLink> links, ResourceKey<Level> level,
                                                 BlockPos motor) {
        return find(links, level, motor, Integer.MAX_VALUE);
    }

    public static Optional<PortalLiftRoute> find(Collection<PortalLink> links, ResourceKey<Level> level,
                                                 BlockPos motor, int maxLength) {
        if (links == null || links.isEmpty()) return Optional.empty();
        var hops = new ArrayList<PortalLiftPath>();
        var visited = new HashSet<UUID>();
        double ceiling = Double.POSITIVE_INFINITY;
        while (true) {
            var next = PortalLiftPath.findBelow(links, level, motor, ceiling).orElse(null);
            if (next == null || next.ropeCut() > maxLength + .5 || !visited.add(next.link().pairId())) break;
            hops.add(next);
            // Never turn back through the exit or intercept a gate above it.
            ceiling = next.plane() + next.rise();
            motor = next.projected();
            level = next.targetDimension();
        }
        return hops.isEmpty() ? Optional.empty() : Optional.of(of(hops));
    }

    public PortalLiftRoute prefix(int count) {
        return count == hops.size() ? this : of(hops.subList(0, count));
    }

    /** Preserve the original first-gate stop for oversized cars. A later small gate
     * cannot invalidate earlier landings. */
    public PortalLiftRoute fitting(Collection<BlockPos> blocks) {
        for (int i = 1; i < hops.size(); i++) {
            int angle = shafts.get(i).angle();
            List<BlockPos> rotated = new ArrayList<>(blocks.size());
            for (BlockPos p : blocks) rotated.add(PortalLiftPath.rotateLocal(p, angle));
            if (!hops.get(i).fits(rotated)) {
                return prefix(i);
            }
        }
        return this;
    }

    public BlockPos motor() { return hops.getFirst().motor(); }
    public ResourceKey<Level> sourceDimension() { return hops.getFirst().sourceDimension(); }
    public boolean crossDimension() { return hops.stream().anyMatch(PortalLiftPath::crossDimension); }
    public boolean remote(double offset) { return hops.getFirst().remote(offset); }

    public int index(double offset) {
        int i = 0;
        while (i < hops.size() && hops.get(i).remote(offset)) i++;
        return i;
    }

    public Shaft segment(double ropeOffset) {
        return shafts.get(index(ropeOffset - 1));
    }

    /**
     * A one-block belt model occupies [offset - 1, offset] measured down from the motor.
     * When it straddles a portal, the ordinary centre assignment only supplies one of the
     * two clipped views. At an exact segment boundary both neighbours already exist.
     */
    @Nullable
    public Shaft otherBeltShaft(double offset) {
        int owner = index(offset - 1);
        if (!shafts.get(owner).dimension().equals(sourceDimension())) return null;
        if (owner > 0) {
            var previous = hops.get(owner - 1);
            if (offset < previous.ropeCut() + 1 && !previous.crossDimension()) return shafts.get(owner - 1);
        }
        if (owner < hops.size()) {
            var next = hops.get(owner);
            if (offset > next.ropeCut() && !next.crossDimension()) return shafts.get(owner + 1);
        }
        return null;
    }

    public Vec3 anchor(double offset) {
        return Vec3.atLowerCornerOf(shafts.get(index(offset)).top()).subtract(0, offset + 1, 0);
    }

    public double firstDimensionCut() {
        for (var hop : hops) if (hop.crossDimension()) return hop.ropeCut();
        return Double.POSITIVE_INFINITY;
    }
}
