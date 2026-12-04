package com.aeroportal.client;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class RemoteChunkDataDimensionTest {

    @Test
    void decodeUsesDimensionBuildHeight() {
        CompoundTag chunkTag = new CompoundTag();
        ListTag sections = new ListTag();
        sections.add(section(-1, "minecraft:gold_block", 0x11, 0x22, "minecraft:swamp"));
        sections.add(section(0, "minecraft:stone", 0x53, 0xA7, "minecraft:plains"));
        sections.add(section(15, "minecraft:dirt", 0xB6, 0xD8, "minecraft:badlands"));
        sections.add(section(16, "minecraft:gold_block", 0x11, 0x22, "minecraft:swamp"));
        chunkTag.put("sections", sections);

        RemoteChunkData chunk = RemoteChunkData.decode(2, -1, chunkTag, 0, 256);

        assertEquals(16, chunk.sectionCount());
        assertEquals(0, chunk.sectionBaseY(0));
        assertEquals(240, chunk.sectionBaseY(15));
        assertTrue(chunk.hasSection(0));
        assertTrue(chunk.hasSection(240));
        assertFalse(chunk.hasSection(-16));
        assertFalse(chunk.hasSection(256));
        assertTrue(chunk.stateAt(0, 0, 0).is(Blocks.STONE));
        assertTrue(chunk.stateAt(0, 240, 0).is(Blocks.DIRT));
        assertTrue(chunk.stateAt(0, -16, 0).is(Blocks.AIR));
        assertTrue(chunk.stateAt(0, 256, 0).is(Blocks.AIR));
        assertEquals(3, chunk.skyLightAt(0, 0, 0));
        assertEquals(6, chunk.skyLightAt(0, 240, 0));
        assertEquals(7, chunk.blockLightAt(0, 0, 0));
        assertEquals(8, chunk.blockLightAt(0, 240, 0));
        assertEquals(ResourceLocation.withDefaultNamespace("plains"), chunk.biomeAt(0, 0, 0));
        assertEquals(ResourceLocation.withDefaultNamespace("badlands"), chunk.biomeAt(0, 240, 0));
        assertNull(chunk.biomeAt(0, -16, 0));
        assertNull(chunk.biomeAt(0, 256, 0));
    }

    private static CompoundTag section(int sectionY, String blockId, int skyLight, int blockLight, String biomeId) {
        CompoundTag block = new CompoundTag();
        block.putString("Name", blockId);
        ListTag blockPalette = new ListTag();
        blockPalette.add(block);
        CompoundTag blockStates = new CompoundTag();
        blockStates.put("palette", blockPalette);

        ListTag biomePalette = new ListTag();
        biomePalette.add(StringTag.valueOf(biomeId));
        CompoundTag biomes = new CompoundTag();
        biomes.put("palette", biomePalette);

        byte[] sky = new byte[2048];
        byte[] blockLightData = new byte[2048];
        sky[0] = (byte) skyLight;
        blockLightData[0] = (byte) blockLight;

        CompoundTag section = new CompoundTag();
        section.putByte("Y", (byte) sectionY);
        section.put("block_states", blockStates);
        section.put("biomes", biomes);
        section.putByteArray("SkyLight", sky);
        section.putByteArray("BlockLight", blockLightData);
        return section;
    }
}
