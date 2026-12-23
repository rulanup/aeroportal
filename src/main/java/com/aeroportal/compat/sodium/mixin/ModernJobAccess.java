package com.aeroportal.compat.sodium.mixin;

import net.caffeinemc.mods.sodium.client.render.chunk.RenderSection;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.executor.ChunkJob;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value = RenderSection.class, remap = false)
public interface ModernJobAccess {
    @Accessor("pendingUpdateType") int aeroportal$pending();
    @Accessor("runningJob") ChunkJob aeroportal$running();
}
