package com.aeroportal.compat.sodium.mixin;

import net.caffeinemc.mods.sodium.client.render.chunk.lists.ChunkRenderList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** 0.8.12 changed both methods. Keep those descriptors out of the 0.6.13 path. */
@Mixin(value = ChunkRenderList.class, remap = false)
public interface ModernListAccess {
    @Invoker("reset") void aeroportal$reset(int frame, boolean sorted);
    @Invoker("add") void aeroportal$add(int index, int flags);
}
