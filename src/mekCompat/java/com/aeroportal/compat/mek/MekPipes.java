package com.aeroportal.compat.mek;

import com.aeroportal.compat.pipe.PipeLinks;
import com.aeroportal.compat.pipe.PipeLinks.Edge;
import com.aeroportal.compat.pipe.PipeLinks.Face;
import com.aeroportal.compat.pipe.PipeLinks.Kind;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import mekanism.api.Action;
import mekanism.api.AutomationType;
import mekanism.common.content.network.ChemicalNetwork;
import mekanism.common.content.network.EnergyNetwork;
import mekanism.common.content.network.FluidNetwork;
import mekanism.common.content.network.transmitter.LogisticalTransporterBase;
import mekanism.common.content.network.transmitter.MechanicalPipe;
import mekanism.common.content.network.transmitter.PressurizedTube;
import mekanism.common.content.network.transmitter.ThermodynamicConductor;
import mekanism.common.content.network.transmitter.Transmitter;
import mekanism.common.content.network.transmitter.UniversalCable;
import mekanism.common.lib.transmitter.DynamicNetwork;
import mekanism.common.tile.transmitter.TileEntityTransmitter;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.fluids.capability.IFluidHandler;

public final class MekPipes implements PipeLinks.Adapter {
    @Override
    public Kind kind(BlockEntity tile) {
        if (!(tile instanceof TileEntityTransmitter be)) return null;
        var tx = be.getTransmitter();
        if (tx instanceof MechanicalPipe) return Kind.FLUID;
        if (tx instanceof PressurizedTube) return Kind.CHEMICAL;
        if (tx instanceof UniversalCable) return Kind.ENERGY;
        if (tx instanceof ThermodynamicConductor) return Kind.HEAT;
        if (tx instanceof LogisticalTransporterBase) return Kind.ITEM;
        return null;
    }

    @Override
    public boolean open(BlockEntity tile, Direction side) {
        return tile instanceof TileEntityTransmitter be && be.getTransmitter().canConnect(side);
    }

    @Override
    public void refresh(Face face) {
        if (face.tile() instanceof TileEntityTransmitter tile) {
            var tx = tile.getTransmitter();
            tx.refreshConnections(face.side());
            tx.markDirtyAcceptor(face.side());
        }
    }

    @Override
    public IFluidHandler fluid(Face face) {
        return face.level().getCapability(Capabilities.FluidHandler.BLOCK, face.pos(), face.side());
    }

    public static boolean compatible(Transmitter<?, ?, ?> tx, Direction side) {
        var other = PipeLinks.peer(tx.getLevel(), tx.getBlockPos(), side);
        return compatible(tx, other);
    }

    /** 已由调用方查到 peer 时直接复用，避免 getAcceptor 每侧重复两次 PipeLinks.peer 与 valid() 校验。 */
    public static boolean compatible(Transmitter<?, ?, ?> tx, PipeLinks.End other) {
        if (other == null) return false;
        if (tx instanceof LogisticalTransporterBase source && other.tile() instanceof TileEntityTransmitter target
                && target.getTransmitter() instanceof LogisticalTransporterBase sink) {
            return source.getColor() == null || sink.getColor() == null || source.getColor() == sink.getColor();
        }
        return true;
    }

    // Keep separate networks: Mekanism keys transmitters by packed BlockPos, without
    // a dimension. Never merge across levels, even if the two coordinates differ.
    private record Link(DynamicNetwork<?, ?, ?> a, DynamicNetwork<?, ?, ?> b, boolean forward, boolean reverse) {}

    @Override
    public void tick(List<Edge> edges) {
        var links = new ArrayList<Link>();
        Map<DynamicNetwork<?, ?, ?>, List<DynamicNetwork<?, ?, ?>>> upstream = new HashMap<>();
        for (var edge : edges) {
            if (edge.a().adapter() != this || edge.b().adapter() != this
                    || edge.a().kind() == Kind.ITEM || edge.a().kind() == Kind.HEAT || !edge.live()) continue;
            var a = ((TileEntityTransmitter) edge.a().tile()).getTransmitter();
            var b = ((TileEntityTransmitter) edge.b().tile()).getTransmitter();
            if (!a.hasTransmitterNetwork() || !b.hasTransmitterNetwork()) continue;
            var x = a.getTransmitterNetwork();
            var y = b.getTransmitterNetwork();
            if (x == y) continue;
            var s = a.getConnectionTypeRaw(edge.a().face().side());
            var t = b.getConnectionTypeRaw(edge.b().face().side());
            boolean forward = s.canSendTo() && t.canAccept();
            boolean reverse = t.canSendTo() && s.canAccept();
            if (forward) upstream.computeIfAbsent(y, k -> new ArrayList<>()).add(x);
            if (reverse) upstream.computeIfAbsent(x, k -> new ArrayList<>()).add(y);
            if (forward || reverse) links.add(new Link(x, y, forward, reverse));
        }
        if (links.isEmpty()) return;
        // Direct material towards real outputs. With no output, share by fill ratio
        // instead of bouncing the entire contents back and forth each server tick.
        Map<DynamicNetwork<?, ?, ?>, Integer> distance = new HashMap<>();
        var queue = new ArrayDeque<DynamicNetwork<?, ?, ?>>();
        for (var net : upstream.keySet()) {
            if (net.getAcceptorCount() > 0) {
                distance.put(net, 0);
                queue.add(net);
            }
        }
        while (!queue.isEmpty()) {
            var net = queue.removeFirst();
            for (var prev : upstream.getOrDefault(net, List.of())) {
                if (distance.putIfAbsent(prev, distance.get(net) + 1) == null) queue.addLast(prev);
            }
        }
        for (var link : links) {
            int a = distance.getOrDefault(link.a, Integer.MAX_VALUE);
            int b = distance.getOrDefault(link.b, Integer.MAX_VALUE);
            if (link.forward && (!link.reverse || a > b)) transfer(link.a, link.b, false);
            else if (link.reverse && (!link.forward || b > a)) transfer(link.b, link.a, false);
            else {
                balanceOnce(link.a, link.b);
            }
        }
    }

    /**
     * 双向均衡只按当前库存差计算一次净盈余，并最多向一个方向搬运一次。
     * 原实现先 a→b 再 b→a，第一方向搬完后第二方向立刻按新库存反向搬回，
     * 同一 tick 内两个网络都产生无意义 shrink/insert（Mek 内部 markDirty）甚至负数回搬截断。
     * 仅当对应方向兼容且净盈余 &gt; 0 时才执行该方向，与原 amount(balance=true) 数值口径完全一致。
     */
    private static void balanceOnce(DynamicNetwork<?, ?, ?> a, DynamicNetwork<?, ?, ?> b) {
        if (a instanceof FluidNetwork fa && b instanceof FluidNetwork fb) {
            var sa = fa.fluidTank;
            var sb = fb.fluidTank;
            long ab = amount(true, sa.getFluidAmount(), sa.getCapacity(), sb.getFluidAmount(), sb.getCapacity());
            long ba = amount(true, sb.getFluidAmount(), sb.getCapacity(), sa.getFluidAmount(), sa.getCapacity());
            if (ab >= ba && ab > 0 && fb.isCompatibleWith(fa)) {
                int n = (int) ab;
                int left = sb.insert(sa.getFluid().copyWithAmount(n), Action.EXECUTE, AutomationType.INTERNAL).getAmount();
                sa.shrinkStack(n - left, Action.EXECUTE);
            } else if (ba > 0 && fa.isCompatibleWith(fb)) {
                int n = (int) ba;
                int left = sa.insert(sb.getFluid().copyWithAmount(n), Action.EXECUTE, AutomationType.INTERNAL).getAmount();
                sb.shrinkStack(n - left, Action.EXECUTE);
            }
        } else if (a instanceof ChemicalNetwork ca && b instanceof ChemicalNetwork cb) {
            var sa = ca.chemicalTank;
            var sb = cb.chemicalTank;
            long ab = amount(true, sa.getStored(), sa.getCapacity(), sb.getStored(), sb.getCapacity());
            long ba = amount(true, sb.getStored(), sb.getCapacity(), sa.getStored(), sa.getCapacity());
            if (ab >= ba && ab > 0 && cb.isCompatibleWith(ca)) {
                long left = sb.insert(sa.getStack().copyWithAmount(ab), Action.EXECUTE, AutomationType.INTERNAL).getAmount();
                sa.shrinkStack(ab - left, Action.EXECUTE);
            } else if (ba > 0 && ca.isCompatibleWith(cb)) {
                long left = sa.insert(sb.getStack().copyWithAmount(ba), Action.EXECUTE, AutomationType.INTERNAL).getAmount();
                sb.shrinkStack(ba - left, Action.EXECUTE);
            }
        } else if (a instanceof EnergyNetwork ea && b instanceof EnergyNetwork eb) {
            var sa = ea.energyContainer;
            var sb = eb.energyContainer;
            long ab = amount(true, sa.getEnergy(), sa.getMaxEnergy(), sb.getEnergy(), sb.getMaxEnergy());
            long ba = amount(true, sb.getEnergy(), sb.getMaxEnergy(), sa.getEnergy(), sa.getMaxEnergy());
            if (ab >= ba && ab > 0) {
                long left = sb.insert(ab, Action.EXECUTE, AutomationType.INTERNAL);
                sa.extract(ab - left, Action.EXECUTE, AutomationType.INTERNAL);
            } else if (ba > 0) {
                long left = sa.insert(ba, Action.EXECUTE, AutomationType.INTERNAL);
                sb.extract(ba - left, Action.EXECUTE, AutomationType.INTERNAL);
            }
        }
    }

    private static long amount(boolean balance, long stored, long capacity, long other, long limit) {
        if (stored <= 0 || limit <= other || capacity <= 0) return 0;
        long max = Math.min(stored, limit - other);
        if (!balance) return max;
        double surplus = ((double) stored * limit - (double) other * capacity) / ((double) capacity + limit);
        return Math.min(max, (long) Math.max(0, surplus));
    }

    private static void transfer(DynamicNetwork<?, ?, ?> from, DynamicNetwork<?, ?, ?> to, boolean balance) {
        if (from instanceof FluidNetwork a && to instanceof FluidNetwork b) {
            var src = a.fluidTank;
            var dst = b.fluidTank;
            int n = (int) amount(balance, src.getFluidAmount(), src.getCapacity(), dst.getFluidAmount(), dst.getCapacity());
            if (n > 0 && b.isCompatibleWith(a)) {
                int left = dst.insert(src.getFluid().copyWithAmount(n), Action.EXECUTE, AutomationType.INTERNAL).getAmount();
                src.shrinkStack(n - left, Action.EXECUTE);
            }
        } else if (from instanceof ChemicalNetwork a && to instanceof ChemicalNetwork b) {
            var src = a.chemicalTank;
            var dst = b.chemicalTank;
            long n = amount(balance, src.getStored(), src.getCapacity(), dst.getStored(), dst.getCapacity());
            if (n > 0 && b.isCompatibleWith(a)) {
                long left = dst.insert(src.getStack().copyWithAmount(n), Action.EXECUTE, AutomationType.INTERNAL).getAmount();
                src.shrinkStack(n - left, Action.EXECUTE);
            }
        } else if (from instanceof EnergyNetwork a && to instanceof EnergyNetwork b) {
            var src = a.energyContainer;
            var dst = b.energyContainer;
            long n = amount(balance, src.getEnergy(), src.getMaxEnergy(), dst.getEnergy(), dst.getMaxEnergy());
            if (n > 0) {
                long left = dst.insert(n, Action.EXECUTE, AutomationType.INTERNAL);
                src.extract(n - left, Action.EXECUTE, AutomationType.INTERNAL);
            }
        }
    }
}
