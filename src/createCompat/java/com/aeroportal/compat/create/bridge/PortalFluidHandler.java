package com.aeroportal.compat.create.bridge;

import com.aeroportal.compat.pipe.PipeLinks;
import com.aeroportal.compat.pipe.PipeLinks.Face;
import com.aeroportal.compat.pipe.PipeLinks.Kind;
import com.simibubi.create.content.fluids.FluidPropagator;
import com.simibubi.create.content.fluids.pump.PumpBlock;
import com.simibubi.create.content.fluids.pump.PumpBlockEntity;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.capability.IFluidHandler;

/** Resolve real downstream storage from the current topology. A cached Create
 * network must never keep writing to a tank after a gate or pipe is removed. */
final class PortalFluidHandler implements IFluidHandler {
    private record Step(Face face, int distance, Step previous) {
        boolean allows(FluidStack fluid, boolean filling) {
            Direction exit = face.side();
            for (Step p = previous; p != null; p = p.previous) {
                var tile = p.face.tile();
                var pipe = CreatePipes.pipe(tile);
                if (pipe == null || !pipe.canPullFluidFrom(fluid, tile.getBlockState(),
                        filling ? p.face.side() : exit)) return false;
                exit = p.face.side().getOpposite();
            }
            return true;
        }
    }
    private record Target(IFluidHandler handler, Step route) {}
    private final Face origin;
    PortalFluidHandler(Face origin) { this.origin = origin; }

    private List<Target> targets(boolean filling) {
        var first = PipeLinks.peer(origin);
        if (first == null) return List.of();
        if (first.kind() == Kind.FLUID) {
            var handler = first.adapter().fluid(first.face());
            return handler == null ? List.of() : List.of(new Target(handler, new Step(first.face(), 0, null)));
        }
        if (first.kind() != Kind.CREATE) return List.of();
        int range = FluidPropagator.getPumpRange();
        var result = new ArrayList<Target>();
        var queue = new ArrayDeque<Step>();
        var seen = new HashSet<BlockEntity>();
        seen.add(origin.tile());
        queue.add(new Step(first.face(), 1, null));
        while (!queue.isEmpty() && seen.size() <= 1024) {
            var step = queue.removeFirst();
            var face = step.face();
            var tile = face.tile();
            if (tile == null || tile.isRemoved() || !seen.add(tile)) continue;
            var pipe = CreatePipes.pipe(tile);
            var state = tile.getBlockState();
            if (pipe == null || !pipe.canHaveFlowToward(state, face.side())) continue;
            if (tile instanceof PumpBlockEntity pump && (pump.getSpeed() == 0
                    || (state.getValue(PumpBlock.FACING) == face.side()) == filling)) continue;
            for (Direction side : Direction.values()) {
                if (side == face.side() || !pipe.canHaveFlowToward(state, side)) continue;
                var exit = new Face(face.level(), face.pos(), side);
                var route = new Step(exit, step.distance(), step);
                var remote = PipeLinks.peer(exit);
                if (remote != null && remote.kind() == Kind.FLUID) {
                    var handler = remote.adapter().fluid(remote.face());
                    if (handler != null && !seen.contains(remote.tile())) result.add(new Target(handler, route));
                    continue;
                }
                if (remote == null && PipeLinks.reserved(face.level(), face.pos(), side)) continue;
                var next = remote == null
                        ? new Face(face.level(), face.pos().relative(side), side.getOpposite()) : remote.face();
                var adjacent = next.tile();
                if (adjacent == null) {
                    if (remote == null && face.level().hasChunkAt(next.pos())
                            && pipe.getConnection(side) instanceof CreatePipes.Outlet outlet) {
                        var handler = outlet.aeroportal$openOutlet();
                        if (handler != null) result.add(new Target(handler, route));
                    }
                    continue;
                }
                if (adjacent.isRemoved() || seen.contains(adjacent)) continue;
                if (CreatePipes.pipe(adjacent) != null) {
                    if (step.distance() < range) queue.addLast(new Step(next, step.distance() + 1, step));
                } else {
                    var handler = next.level().getCapability(Capabilities.FluidHandler.BLOCK, next.pos(), next.side());
                    if (handler != null) result.add(new Target(handler, route));
                }
            }
        }
        return result;
    }

    @Override public int getTanks() {
        int count = 0;
        for (var t : targets(false)) count += t.handler.getTanks();
        return count;
    }

    @Override public FluidStack getFluidInTank(int tank) {
        for (var t : targets(false)) {
            int count = t.handler.getTanks();
            if (tank < count) {
                var fluid = t.handler.getFluidInTank(tank);
                return t.route.allows(fluid, false) ? fluid : FluidStack.EMPTY;
            }
            tank -= count;
        }
        return FluidStack.EMPTY;
    }

    @Override public int getTankCapacity(int tank) {
        for (var t : targets(true)) {
            int count = t.handler.getTanks();
            if (tank < count) return t.handler.getTankCapacity(tank);
            tank -= count;
        }
        return 0;
    }

    @Override public boolean isFluidValid(int tank, FluidStack stack) {
        for (var t : targets(true)) {
            int count = t.handler.getTanks();
            if (tank < count) return t.route.allows(stack, true) && t.handler.isFluidValid(tank, stack);
            tank -= count;
        }
        return false;
    }

    @Override public int fill(FluidStack resource, FluidAction action) {
        if (resource.isEmpty()) return 0;
        for (var t : targets(true)) {
            if (!t.route.allows(resource, true)) continue;
            int accepted = t.handler.fill(resource.copy(), action);
            if (accepted > 0) return accepted;
        }
        return 0;
    }

    @Override public FluidStack drain(FluidStack resource, FluidAction action) {
        if (resource.isEmpty()) return FluidStack.EMPTY;
        for (var t : targets(false)) {
            if (!t.route.allows(resource, false)) continue;
            var drained = t.handler.drain(resource.copy(), action);
            if (!drained.isEmpty()) return drained;
        }
        return FluidStack.EMPTY;
    }

    @Override public FluidStack drain(int max, FluidAction action) {
        if (max <= 0) return FluidStack.EMPTY;
        for (var t : targets(false)) {
            var fluid = t.handler.drain(max, FluidAction.SIMULATE);
            if (!fluid.isEmpty() && t.route.allows(fluid, false)) {
                return action.simulate() ? fluid : t.handler.drain(fluid, action);
            }
        }
        return FluidStack.EMPTY;
    }
}
