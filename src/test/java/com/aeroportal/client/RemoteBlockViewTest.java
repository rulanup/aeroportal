package com.aeroportal.client;

import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RemoteBlockViewTest {

    @Test
    void negativeWorldAndClippedColumnExposeHeightRatherThanTheAbsoluteCeiling() {
        var full = new RemoteBlockView(Map.of(), -64, 320);
        assertEquals(384, full.getHeight());
        assertEquals(320, full.getMaxBuildHeight());
        var belowZero = new RemoteBlockView(Map.of(), -64, -9);
        assertEquals(55, belowZero.getHeight());
        assertEquals(-9, belowZero.getMaxBuildHeight());
    }

    @Test
    void missingSkyLightUsesTargetDimensionCapability() {
        ResourceKey<Level> nether = ResourceKey.create(Registries.DIMENSION,
                ResourceLocation.withDefaultNamespace("the_nether"));
        RemoteDimensionState state = new RemoteDimensionState(nether, 0, 256,
                ResourceLocation.withDefaultNamespace("the_nether"),
                ResourceLocation.withDefaultNamespace("the_nether"),
                false, true, true, 0.1F, 100L, 6000L, 0.0F, 0.0F);
        RemoteBlockView view = new RemoteBlockView(Map.of(), RegistryAccess.EMPTY, state);

        assertEquals(0, view.getBrightness(LightLayer.SKY, new BlockPos(0, 32, 0)));
        assertEquals(0, view.getBrightness(LightLayer.BLOCK, new BlockPos(0, 32, 0)));
        assertEquals(0, view.getMinBuildHeight());
        assertEquals(256, view.getHeight());
    }
}
