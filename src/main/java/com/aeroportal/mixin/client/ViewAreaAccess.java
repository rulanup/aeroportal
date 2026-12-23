package com.aeroportal.mixin.client;

import net.minecraft.client.renderer.ViewArea;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.core.BlockPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** Use 1.21.1's ring lookup instead of scanning every section to find the grid bounds. */
@Mixin(ViewArea.class)
public interface ViewAreaAccess {
    @Invoker("getRenderSectionAt")
    SectionRenderDispatcher.RenderSection aeroportal$sectionAt(BlockPos pos);
}
