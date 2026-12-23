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
                transfer(link.a, link.b, true);
                transfer(link.b, link.a, true);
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
