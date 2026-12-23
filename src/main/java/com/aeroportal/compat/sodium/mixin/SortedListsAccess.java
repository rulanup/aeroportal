package com.aeroportal.compat.sodium.mixin;

import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.ChunkRenderList;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.SortedRenderLists;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(value = SortedRenderLists.class, remap = false)
public interface SortedListsAccess {
    @Invoker("<init>")
    static SortedRenderLists aeroportal$create(ObjectArrayList<ChunkRenderList> lists) {
        throw new AssertionError("SortedRenderLists constructor invoker was not applied");
    }
}
