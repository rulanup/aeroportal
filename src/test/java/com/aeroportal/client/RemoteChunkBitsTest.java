package com.aeroportal.client;

import org.junit.jupiter.api.Test;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.resources.ResourceLocation;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 远端区块的调色板位压缩解包。
 *
 * <p>这是整条远端渲染链里最容易静默出错的一步：位宽或每 long 个数算错不会抛异常，
 * 只会把地形解成一片错位的方块。纯函数，不需要 Bootstrap。
 */
class RemoteChunkBitsTest {

    @Test
    void biomePaletteUsesQuartCoordinatesAndNegativeSectionHeight() {
        CompoundTag section = new CompoundTag();
        section.putByte("Y", (byte) -4);
        CompoundTag biomes = new CompoundTag();
        ListTag palette = new ListTag();
        palette.add(StringTag.valueOf("minecraft:plains"));
        palette.add(StringTag.valueOf("minecraft:swamp"));
        biomes.put("palette", palette);
        // One bit per biome, 64 quart cells; last x/z/y quart is cell 63.
        biomes.putLongArray("data", new long[]{Long.MIN_VALUE | (1L << 1)});
        section.put("biomes", biomes);
        ListTag sections = new ListTag();
        sections.add(section);
        CompoundTag tag = new CompoundTag();
        tag.put("sections", sections);
        RemoteChunkData chunk = RemoteChunkData.decode(-2, -3, tag);
        assertEquals(ResourceLocation.parse("minecraft:plains"), chunk.biomeAt(0, -64, 0));
        assertEquals(ResourceLocation.parse("minecraft:swamp"), chunk.biomeAt(4, -64, 0));
        assertEquals(ResourceLocation.parse("minecraft:swamp"), chunk.biomeAt(15, -49, 15));
        assertNull(chunk.biomeAt(0, -48, 0));
        assertNull(chunk.biomeAt(16, -64, 0));
    }

    @Test
    void singletonBiomePaletteNeedsNoPackedData() {
        CompoundTag biomes = new CompoundTag();
        ListTag palette = new ListTag();
        palette.add(StringTag.valueOf("minecraft:badlands"));
        biomes.put("palette", palette);
        CompoundTag section = new CompoundTag();
        section.putByte("Y", (byte) 0);
        section.put("biomes", biomes);
        ListTag sections = new ListTag();
        sections.add(section);
        CompoundTag tag = new CompoundTag();
        tag.put("sections", sections);
        RemoteChunkData chunk = RemoteChunkData.decode(0, 0, tag);
        assertEquals(ResourceLocation.parse("minecraft:badlands"), chunk.biomeAt(15, 15, 15));
    }

    @Test
    void biomePaletteCrossesLongBoundariesAndTruncationStaysMissing() {
        CompoundTag biomes = new CompoundTag();
        ListTag palette = new ListTag();
        palette.add(StringTag.valueOf("minecraft:plains"));
        palette.add(StringTag.valueOf("minecraft:swamp"));
        palette.add(StringTag.valueOf("minecraft:badlands"));
        biomes.put("palette", palette);
        // Two bits per cell: cell 31 at the end of long 0, cell 32 at the start of long 1.
        biomes.putLongArray("data", new long[]{2L << 62, 1L});
        CompoundTag section = new CompoundTag();
        section.putByte("Y", (byte) 0);
        section.put("biomes", biomes);
        ListTag sections = new ListTag();
        sections.add(section);
        CompoundTag tag = new CompoundTag();
        tag.put("sections", sections);
        RemoteChunkData chunk = RemoteChunkData.decode(0, 0, tag);
        assertEquals(ResourceLocation.parse("minecraft:badlands"), chunk.biomeAt(15, 7, 15));
        assertEquals(ResourceLocation.parse("minecraft:swamp"), chunk.biomeAt(0, 8, 0));
        biomes.putLongArray("data", new long[]{0L});
        assertNull(RemoteChunkData.decode(0, 0, tag).biomeAt(0, 8, 0));
    }

    @Test
    void paletteBitWidthMatchesVanillaPacking() {
        assertEquals(4, RemoteChunkData.bitsFor(1));
        assertEquals(4, RemoteChunkData.bitsFor(2));
        assertEquals(4, RemoteChunkData.bitsFor(16));
        assertEquals(5, RemoteChunkData.bitsFor(17));
        assertEquals(5, RemoteChunkData.bitsFor(32));
        assertEquals(6, RemoteChunkData.bitsFor(33));
        assertEquals(8, RemoteChunkData.bitsFor(256));
    }

    /**
     * 负高度区段映射：1.21 主世界 Y=-64..319 共 24 个区段，索引 0 对应 Y=-64。
     *
     * <p>这里最容易错的是"以为索引 0 就是 Y=0"：那样 y<0 的地形会整体错位一格区段，
     * 表现为洞穴/峡谷区域凭空消失或多出一层。
     */
    @Test
    void sectionIndexMapsToTheRealWorldHeight() {
        RemoteChunkData chunk = RemoteChunkData.decode(0, 0, new CompoundTag());
        assertEquals(24, RemoteChunkData.SECTION_COUNT);
        assertEquals(-4, RemoteChunkData.MIN_SECTION_Y);
        assertEquals(-64, chunk.sectionBaseY(0));
        assertEquals(-48, chunk.sectionBaseY(1));
        assertEquals(-16, chunk.sectionBaseY(3));
        assertEquals(0, chunk.sectionBaseY(4));
        assertEquals(304, chunk.sectionBaseY(23));
    }

    @Test
    void unpacksEveryIndexInOrder() {
        // bits=4 → 每个 long 装 16 个索引，按小端顺序
        long packed = 0L;
        for (int i = 0; i < 16; i++) {
            packed |= ((long) (i & 0x0F)) << (i * 4);
        }
        int[] values = RemoteChunkData.unpackIndices(new long[]{packed}, 4, 16);
        for (int i = 0; i < 16; i++) {
            assertEquals(i, values[i], "index " + i);
        }
    }

    @Test
    void unpacksAcrossMultipleLongs() {
        // bits=5 → 每个 long 装 12 个索引（64/5）；第 13 个索引落到第二个 long 的第 0 位
        long first = 0L;
        long second = 7L;   // 第二个 long 的第 0 个索引 = 7
        int[] values = RemoteChunkData.unpackIndices(new long[]{first, second}, 5, 13);
        assertEquals(0, values[0]);
        assertEquals(0, values[11]);
        assertEquals(7, values[12]);
    }

    @Test
    void truncatedDataYieldsMissingMarkersInsteadOfGarbage() {
        int[] values = RemoteChunkData.unpackIndices(new long[]{0L}, 5, 40);
        assertEquals(0, values[0]);
        assertEquals(0, values[11]);
        // 第二个 long 缺失：后面全部标 -1，调用方会退回调色板首项（空气/石头），不会读到垃圾索引
        assertEquals(-1, values[12]);
        assertEquals(-1, values[39]);
    }

    @Test
    void degenerateInputsAreRejected() {
        assertArrayEquals(new int[]{-1, -1}, RemoteChunkData.unpackIndices(null, 4, 2));
        assertArrayEquals(new int[]{-1, -1}, RemoteChunkData.unpackIndices(new long[]{0L}, 0, 2));
        assertArrayEquals(new int[]{-1, -1}, RemoteChunkData.unpackIndices(new long[]{0L}, 33, 2));
        assertEquals(0, RemoteChunkData.unpackIndices(new long[]{0L}, 4, 0).length);
    }
}
