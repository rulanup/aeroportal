package com.aeroportal.compat.sodium.mixin;

import it.unimi.dsi.fastutil.longs.Long2ReferenceMap;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSection;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionManager;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.SortedRenderLists;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value = RenderSectionManager.class, remap = false)
public interface SectionManagerAccess {
    @Accessor("sectionByPosition")
    Long2ReferenceMap<RenderSection> aeroportal$sections();

    @Accessor("renderLists")
    void aeroportal$lists(SortedRenderLists lists);
}
