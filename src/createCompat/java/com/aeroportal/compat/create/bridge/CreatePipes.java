package com.aeroportal.compat.create.bridge;

import com.aeroportal.compat.pipe.PipeLinks;
import com.aeroportal.compat.pipe.PipeLinks.Face;
import com.aeroportal.compat.pipe.PipeLinks.Kind;
import com.simibubi.create.content.fluids.FlowSource;
import com.simibubi.create.content.fluids.FluidPropagator;
import com.simibubi.create.content.fluids.FluidTransportBehaviour;
import com.simibubi.create.content.fluids.pipes.FluidPipeBlock;
import com.simibubi.create.content.fluids.pump.PumpBlockEntity;
import com.simibubi.create.foundation.ICapabilityProvider;
import com.simibubi.create.foundation.blockEntity.behaviour.BlockEntityBehaviour;
import net.createmod.catnip.math.BlockFace;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.neoforged.neoforge.fluids.capability.IFluidHandler;

public final class CreatePipes implements PipeLinks.Adapter {
    static FluidTransportBehaviour pipe(BlockEntity tile) {
        return tile == null ? null : BlockEntityBehaviour.get(tile, FluidTransportBehaviour.TYPE);
    }

    @Override public Kind kind(BlockEntity tile) {
        return pipe(tile) != null ? Kind.CREATE : null;
    }

    @Override public boolean open(BlockEntity tile, Direction side) {
        var pipe = pipe(tile);
        return pipe != null && (tile.getBlockState().getBlock() instanceof FluidPipeBlock
                || pipe.canHaveFlowToward(tile.getBlockState(), side));
    }

    @Override public void refresh(Face face) {
        var level = face.level();
        var pos = face.pos();
        var state = level.getBlockState(pos);
        if (state.getBlock() instanceof FluidPipeBlock block) {
            var updated = block.updateBlockState(state, face.side(), null, level, pos);
            if (state != updated) level.setBlockAndUpdate(pos, updated);
        }
        var tile = face.tile();
        if (tile instanceof PumpBlockEntity pump) pump.updatePressureChange();
        else if (pipe(tile) != null) FluidPropagator.propagateChangedPipe(level, pos, level.getBlockState(pos));
    }

    @Override public IFluidHandler fluid(Face face) {
        var opposite = PipeLinks.peer(face);
        return opposite == null ? null : new PortalFluidHandler(opposite.face());
    }

    public interface Outlet {
        IFluidHandler aeroportal$openOutlet();
    }

    /** Create still owns pump pressure, timing, simulation and extraction. */
    public static final class Source extends FlowSource {
        private final ICapabilityProvider<IFluidHandler> provider;

        public Source(ServerLevel level, BlockFace location) {
            super(location);
            var handler = new PortalFluidHandler(new Face(level, location.getPos(), location.getFace()));
            provider = () -> handler;
        }

        @Override public boolean isEndpoint() { return true; }
        @Override public ICapabilityProvider<IFluidHandler> provideHandler() { return provider; }
    }
}
