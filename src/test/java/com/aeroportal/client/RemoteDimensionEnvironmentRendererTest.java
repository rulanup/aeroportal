package com.aeroportal.client;

import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class RemoteDimensionEnvironmentRendererTest {

    @Test
    void targetEnvironmentColorsUseTargetDimensionState() {
        RemoteDimensionState overworld = state("minecraft:overworld", "minecraft:overworld",
                true, 0.0F, 6000L, 0.0F, 0.0F);
        RemoteDimensionState nether = state("minecraft:the_nether", "minecraft:the_nether",
                false, 0.1F, 18000L, 0.8F, 0.6F);
        int biomeSkyColor = 0x78A7FF;
        int biomeFogColor = 0xC0D8FF;

        RemoteDimensionEnvironmentRenderer.Colors overworldColors =
                RemoteDimensionEnvironmentRenderer.colorsFor(overworld, biomeSkyColor, biomeFogColor);
        RemoteDimensionEnvironmentRenderer.Colors netherColors =
                RemoteDimensionEnvironmentRenderer.colorsFor(nether, biomeSkyColor, biomeFogColor);

        assertNotEquals(overworldColors, netherColors);
        assertEquals(netherColors.fogRgb(), netherColors.skyRgb(),
                "a no-skylight target must use its fog background instead of Overworld sky");
        assertNotEquals(biomeSkyColor, netherColors.skyRgb(),
                "a no-skylight target must not inherit blue Overworld sky");
        assertNotEquals(biomeFogColor, netherColors.fogRgb(),
                "target ambient light and weather must affect its fog color");

        RemoteDimensionState clearWeather = state("minecraft:the_nether", "minecraft:the_nether",
                false, 0.0F, 6000L, 0.0F, 0.0F);
        assertNotEquals(netherColors,
                RemoteDimensionEnvironmentRenderer.colorsFor(clearWeather, biomeSkyColor, biomeFogColor));
    }

    private static RemoteDimensionState state(String dimensionId, String effectsId, boolean hasSkyLight,
                                              float ambientLight, long dayTime,
                                              float rainLevel, float thunderLevel) {
        ResourceKey<Level> dimension = ResourceKey.create(Registries.DIMENSION,
                ResourceLocation.parse(dimensionId));
        return new RemoteDimensionState(dimension, 0, 256,
                ResourceLocation.parse(dimensionId), ResourceLocation.parse(effectsId),
                hasSkyLight, !hasSkyLight, !hasSkyLight, ambientLight,
                1000L, dayTime, rainLevel, thunderLevel);
    }
}
