package com.aeroportal.client;

import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class RemoteDimensionStateTest {

    private static final ResourceKey<Level> OVERWORLD = dimension("minecraft:overworld");
    private static final ResourceKey<Level> NETHER = dimension("minecraft:the_nether");

    @AfterEach
    void clearCache() {
        RemoteDimensionStateCache.clear();
    }

    @Test
    void dimensionStateUpdatesAreIsolated() {
        RemoteDimensionStateCache.put(state(OVERWORLD, true, 10L));
        RemoteDimensionStateCache.put(state(NETHER, false, 20L));

        assertEquals(10L, RemoteDimensionStateCache.get(OVERWORLD).gameTime());
        assertFalse(RemoteDimensionStateCache.get(NETHER).hasSkyLight());

        RemoteDimensionStateCache.put(state(OVERWORLD, true, 30L));

        assertEquals(30L, RemoteDimensionStateCache.get(OVERWORLD).gameTime());
        assertEquals(20L, RemoteDimensionStateCache.get(NETHER).gameTime());
    }

    @Test
    void clearRemovesAllDimensionStates() {
        RemoteDimensionStateCache.put(state(OVERWORLD, true, 10L));
        RemoteDimensionStateCache.put(state(NETHER, false, 20L));

        RemoteDimensionStateCache.clear();

        assertNull(RemoteDimensionStateCache.get(OVERWORLD));
        assertNull(RemoteDimensionStateCache.get(NETHER));
    }

    private static RemoteDimensionState state(ResourceKey<Level> dimension, boolean hasSkyLight, long gameTime) {
        return new RemoteDimensionState(dimension, 0, 256,
                ResourceLocation.withDefaultNamespace("overworld"), dimension.location(),
                hasSkyLight, !hasSkyLight, !hasSkyLight, 0.0F,
                gameTime, 6000L, 0.25F, 0.0F);
    }

    private static ResourceKey<Level> dimension(String id) {
        return ResourceKey.create(Registries.DIMENSION, ResourceLocation.parse(id));
    }
}
