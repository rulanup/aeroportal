package com.aeroportal.compat.create.bridge.mixin;

import com.simibubi.create.content.contraptions.AbstractContraptionEntity;
import net.minecraft.core.BlockPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.gen.Accessor;

@Pseudo
@Mixin(targets = "com.simibubi.create.content.contraptions.actors.trainControls.ControlsServerHandler$ControlsContext",
        remap = false)
public interface TrainControlsContextAccessor {
    @Accessor("entity")
    AbstractContraptionEntity aeroportal$entity();

    @Accessor("controlsLocalPos")
    BlockPos aeroportal$controlsLocalPos();
}
