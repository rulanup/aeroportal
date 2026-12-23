package com.aeroportal.compat.create.bridge.mixin;

import com.aeroportal.net.PlotDrive;
import com.simibubi.create.AllBlocks;
import com.simibubi.create.content.kinetics.base.KineticBlockEntity;
import net.minecraft.world.level.block.Block;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(value = KineticBlockEntity.class, remap = false)
abstract class PlotKineticMixin implements PlotDrive.Source {
    @Override public PlotDrive.Sample aeroportal$sample() {
        var be = (KineticBlockEntity)(Object)this;
        var state = be.getBlockState();
        if (!AllBlocks.SHAFT.has(state) && !AllBlocks.COGWHEEL.has(state)
                && !AllBlocks.LARGE_COGWHEEL.has(state) && !AllBlocks.MECHANICAL_ARM.has(state)) return null;
        var arm = this instanceof PlotDrive.ArmSource source ? source.aeroportal$arm() : null;
        return new PlotDrive.Sample(Block.getId(state), be.getSpeed(), arm);
    }

    @Override public void aeroportal$apply(PlotDrive.Sample sample) {
        var be = (KineticBlockEntity)(Object)this;
        be.setSpeed(sample.speed());
        if (sample.arm() != null && this instanceof PlotDrive.ArmSource arm)
            arm.aeroportal$animate(sample.arm());
    }
}
