package com.aeroportal.client;

import java.util.Map;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class RemoteBlockTintTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void missingBiomeStillUsesTheResolverAtTheTargetCoordinates() {
        RemoteBlockView view = new RemoteBlockView(Map.of(), -64, 320);
        int tint = view.getBlockTint(new BlockPos(10011, -59, 100005), (biome, x, z) -> {
            assertNotNull(biome);
            assertEquals(10011.0, x);
            assertEquals(100005.0, z);
            return 0x345678;
        });
        assertEquals(0x345678, tint);
    }

    @Test
    void missingBiomeFallsBackToPlainsGrassAndFoliageInsteadOfWhite() {
        RemoteBlockView view = new RemoteBlockView(Map.of(), -64, 320);
        BlockPos pos = new BlockPos(-17, -59, -33);
        assertEquals(0x91BD59, view.getBlockTint(pos, (biome, x, z) -> biome.getGrassColor(x, z)));
        assertEquals(0x77AB2F, view.getBlockTint(pos, (biome, x, z) -> biome.getFoliageColor()));
        assertEquals(0x3F76E4, view.getBlockTint(pos, (biome, x, z) -> biome.getWaterColor()));
    }
}
