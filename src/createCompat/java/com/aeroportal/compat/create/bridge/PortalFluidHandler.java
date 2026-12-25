package com.aeroportal.compat.create.bridge;

import com.aeroportal.compat.pipe.PipeLinks;
import com.aeroportal.compat.pipe.PipeLinks.Face;
import com.aeroportal.compat.pipe.PipeLinks.Kind;
import com.simibubi.create.content.fluids.FluidPropagator;
import com.simibubi.create.content.fluids.pump.PumpBlock;
import com.simibubi.create.content.fluids.pump.PumpBlockEntity;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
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

    /**
     * 目标句柄缓存的是拓扑路由与定位信息，而不是永久绑定旧 BlockEntity：
     * 每次真正读写字段前经 {@link #resolve()} 重新向当前世界解析活的目标 handler，
     * 避免同 tick 内拆罐/改管后写入已移除 BlockEntity 的旧 capability 实例。
     */
    private record Target(Face face, int mode, PipeLinks.Adapter adapter, Step route) {
        IFluidHandler resolve() {
            return switch (mode) {
                case 0 -> {
                    // 跨门直连的 FLUID 对端：先确认 portal peer 关系仍然有效，再经对端 adapter 现取当前 capability
                    var peer = PipeLinks.peer(face);
                    yield peer != null ? adapter.fluid(face) : null;
                }
                case 1 -> face.level().getCapability(Capabilities.FluidHandler.BLOCK, face.pos(), face.side());
                default -> {
                    // 远端开口 outlet：重新确认承载管道方块仍在同一格且仍为 Outlet
                    BlockEntity tile = face.tile();
                    var pipe = CreatePipes.pipe(tile);
                    if (pipe != null && pipe.getConnection(face.side()) instanceof CreatePipes.Outlet outlet) {
                        yield outlet.aeroportal$openOutlet();
                    }
                    yield null;
                }
            };
        }
    }

    private record CacheKey(Face origin, boolean filling) {}

    /** 同一 server tick 内共享的拓扑搜索结果（供本 tick 内新建的 handler 实例复用），跨 tick 即清空重算。 */
    private static final Map<CacheKey, List<Target>> TICK_TARGETS = new HashMap<>();
    private static long tickTargetsTick = Long.MIN_VALUE;

    private final Face origin;
    private long instanceTick = Long.MIN_VALUE;
    private List<Target> instanceFill = List.of();
    private List<Target> instanceDrain = List.of();

    PortalFluidHandler(Face origin) { this.origin = origin; }

    private List<Target> targets(boolean filling) {
        var server = origin.level().getServer();
        if (server == null || !server.isSameThread()) {
            return computeTargets(filling);
        }
        long now = server.getTickCount();
        if (now == instanceTick) {
            return filling ? instanceFill : instanceDrain;
        }
        if (tickTargetsTick != now) {
            TICK_TARGETS.clear();
            tickTargetsTick = now;
        }
        CacheKey key = new CacheKey(origin, filling);
        List<Target> cached = TICK_TARGETS.get(key);
        if (cached == null) {
            cached = List.copyOf(computeTargets(filling));
            TICK_TARGETS.put(key, cached);
        }
        instanceTick = now;
        if (filling) instanceFill = cached;
        else instanceDrain = cached;
        return cached;
    }

    private List<Target> computeTargets(boolean filling) {
        var first = PipeLinks.peer(origin);
        if (first == null) return List.of();
        if (first.kind() == Kind.FLUID) {
            var handler = first.adapter().fluid(first.face());
            return handler == null ? List.of()
                    : List.of(new Target(first.face(), 0, first.adapter(), new Step(first.face(), 0, null)));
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
                    if (handler != null && !seen.contains(remote.tile())) {
                        result.add(new Target(remote.face(), 0, remote.adapter(), route));
                    }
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
                        if (handler != null) result.add(new Target(exit, 2, null, route));
                    }
                    continue;
                }
                if (adjacent.isRemoved() || seen.contains(adjacent)) continue;
                if (CreatePipes.pipe(adjacent) != null) {
                    if (step.distance() < range) queue.addLast(new Step(next, step.distance() + 1, step));
                } else {
                    var handler = next.level().getCapability(Capabilities.FluidHandler.BLOCK, next.pos(), next.side());
                    if (handler != null) result.add(new Target(next, 1, null, route));
                }
            }
        }
        return result;
    }

    @Override public int getTanks() {
        int count = 0;
        for (var t : targets(false)) {
            IFluidHandler h = t.resolve();
            if (h != null) count += h.getTanks();
        }
        return count;
    }

    @Override public FluidStack getFluidInTank(int tank) {
        for (var t : targets(false)) {
            IFluidHandler h = t.resolve();
            if (h == null) continue;
            int count = h.getTanks();
            if (tank < count) {
                var fluid = h.getFluidInTank(tank);
                return t.route.allows(fluid, false) ? fluid : FluidStack.EMPTY;
            }
            tank -= count;
        }
        return FluidStack.EMPTY;
    }

    @Override public int getTankCapacity(int tank) {
        for (var t : targets(true)) {
            IFluidHandler h = t.resolve();
            if (h == null) continue;
            int count = h.getTanks();
            if (tank < count) return h.getTankCapacity(tank);
            tank -= count;
        }
        return 0;
    }

    @Override public boolean isFluidValid(int tank, FluidStack stack) {
        for (var t : targets(true)) {
            IFluidHandler h = t.resolve();
            if (h == null) continue;
            int count = h.getTanks();
            if (tank < count) return t.route.allows(stack, true) && h.isFluidValid(tank, stack);
            tank -= count;
        }
        return false;
    }

    @Override public int fill(FluidStack resource, FluidAction action) {
        if (resource.isEmpty()) return 0;
        for (var t : targets(true)) {
            if (!t.route.allows(resource, true)) continue;
            IFluidHandler h = t.resolve();
            if (h == null) continue;
            int accepted = h.fill(resource.copy(), action);
            if (accepted > 0) return accepted;
        }
        return 0;
    }

    @Override public FluidStack drain(FluidStack resource, FluidAction action) {
        if (resource.isEmpty()) return FluidStack.EMPTY;
        for (var t : targets(false)) {
            if (!t.route.allows(resource, false)) continue;
            IFluidHandler h = t.resolve();
            if (h == null) continue;
            var drained = h.drain(resource.copy(), action);
            if (!drained.isEmpty()) return drained;
        }
        return FluidStack.EMPTY;
    }

    @Override public FluidStack drain(int max, FluidAction action) {
        if (max <= 0) return FluidStack.EMPTY;
        for (var t : targets(false)) {
            IFluidHandler h = t.resolve();
            if (h == null) continue;
            var fluid = h.drain(max, FluidAction.SIMULATE);
            if (!fluid.isEmpty() && t.route.allows(fluid, false)) {
                if (!action.simulate()) {
                    h = t.resolve();
                    if (h == null) return FluidStack.EMPTY;
                }
                return action.simulate() ? fluid : h.drain(fluid, action);
            }
        }
        return FluidStack.EMPTY;
    }
}
