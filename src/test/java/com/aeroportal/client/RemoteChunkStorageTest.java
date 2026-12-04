package com.aeroportal.client;

import net.minecraft.SharedConstants;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class RemoteChunkStorageTest {

    private static final ResourceKey<Level> OVERWORLD = dimension("minecraft:overworld");
    private static final ResourceKey<Level> NETHER = dimension("minecraft:the_nether");

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @AfterAll
    static void clearStorage() {
        RemoteChunkStorage.clear();
    }

    @Test
    void sameChunkCoordinatesRemainIsolatedByDimension() {
        RemoteChunkStorage.put(OVERWORLD, 4, -3, chunk("minecraft:stone"));
        RemoteChunkStorage.put(NETHER, 4, -3, chunk("minecraft:dirt"));

        assertTrue(RemoteChunkStorage.get(OVERWORLD, 4, -3).stateAt(0, 0, 0).is(Blocks.STONE));
        assertTrue(RemoteChunkStorage.get(NETHER, 4, -3).stateAt(0, 0, 0).is(Blocks.DIRT));
        assertEquals(1, RemoteChunkStorage.size(OVERWORLD));
        assertEquals(1, RemoteChunkStorage.size(NETHER));

        assertEquals(1, RemoteChunkStorage.clearRegion(OVERWORLD, 4, -3, 0));

        assertNull(RemoteChunkStorage.get(OVERWORLD, 4, -3));
        assertTrue(RemoteChunkStorage.get(NETHER, 4, -3).stateAt(0, 0, 0).is(Blocks.DIRT));
    }

    private static CompoundTag chunk(String blockId) {
        CompoundTag paletteEntry = new CompoundTag();
        paletteEntry.putString("Name", blockId);
        ListTag blockPalette = new ListTag();
        blockPalette.add(paletteEntry);
        CompoundTag blockStates = new CompoundTag();
        blockStates.put("palette", blockPalette);

        CompoundTag section = new CompoundTag();
        section.putByte("Y", (byte) 0);
        section.put("block_states", blockStates);
        ListTag sections = new ListTag();
        sections.add(section);

        CompoundTag chunk = new CompoundTag();
        chunk.put("sections", sections);
        return chunk;
    }

    private static ResourceKey<Level> dimension(String id) {
        return ResourceKey.create(Registries.DIMENSION, ResourceLocation.parse(id));
    }
}
