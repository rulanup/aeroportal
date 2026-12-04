package com.aeroportal.client;

import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class RemoteDimensionLightmapTest {
    @Test
    void targetAmbientAndBlockLightDetermineTerrainBrightness() {
        var dark = state(false, 0.0F, 6000L, 0.0F);
        var ambient = state(false, 0.3F, 6000L, 0.0F);
        assertTrue(red(RemoteDimensionLightmap.pixel(ambient, 0, 0, 0.0F))
                > red(RemoteDimensionLightmap.pixel(dark, 0, 0, 0.0F)));
        assertTrue(red(RemoteDimensionLightmap.pixel(dark, 15, 0, 0.0F))
                > red(RemoteDimensionLightmap.pixel(dark, 0, 0, 0.0F)));
    }

    @Test
    void noSkylightTargetIgnoresSkyCoordinatesAndWorldTime() {
        assertEquals(RemoteDimensionLightmap.pixel(state(false, 0.1F, 6000L, 0.0F), 0, 0, 0.0F),
                RemoteDimensionLightmap.pixel(state(false, 0.1F, 18000L, 1.0F), 0, 15, 0.0F));
    }

    @Test
    void targetTimeAndWeatherUpdateTerrainSkyLighting() {
        int day = red(RemoteDimensionLightmap.pixel(state(true, 0.0F, 6000L, 0.0F), 0, 15, 0.0F));
        int night = red(RemoteDimensionLightmap.pixel(state(true, 0.0F, 18000L, 0.0F), 0, 15, 0.0F));
        int rain = red(RemoteDimensionLightmap.pixel(state(true, 0.0F, 6000L, 1.0F), 0, 15, 0.0F));
        assertTrue(day > night);
        assertTrue(day > rain);
    }

    private static int red(int abgr) {
        return abgr & 255;
    }

    private static RemoteDimensionState state(boolean sky, float ambient, long time, float rain) {
        return new RemoteDimensionState(sky ? Level.OVERWORLD : Level.NETHER, 0, 256,
                ResourceLocation.withDefaultNamespace(sky ? "overworld" : "the_nether"),
                ResourceLocation.withDefaultNamespace(sky ? "overworld" : "the_nether"),
                sky, !sky, !sky, ambient, 100L, time, rain, 0.0F);
    }
}
