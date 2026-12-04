package com.aeroportal.client;

import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNull;

class RemoteTerrainRendererStateTest {

    private static final ResourceKey<Level> OVERWORLD = dimension("minecraft:overworld");

    @AfterEach
    void clearStates() {
        RemoteDimensionStateCache.clear();
    }

    @Test
    void sameDimensionRenderDoesNotUseCachedRemoteSnapshotState() {
        RemoteDimensionStateCache.put(new RemoteDimensionState(OVERWORLD, 0, 256,
                ResourceLocation.withDefaultNamespace("overworld"),
                ResourceLocation.withDefaultNamespace("overworld"),
                true, false, false, 0.0F, 100L, 6000L, 0.0F, 0.0F));

        assertNull(RemoteTerrainRenderer.stateForRender(OVERWORLD, OVERWORLD));
    }

    private static ResourceKey<Level> dimension(String id) {
        return ResourceKey.create(Registries.DIMENSION, ResourceLocation.parse(id));
    }
}
