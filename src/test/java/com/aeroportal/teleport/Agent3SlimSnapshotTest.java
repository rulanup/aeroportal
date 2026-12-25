package com.aeroportal.teleport;

import static org.junit.jupiter.api.Assertions.*;

import com.aeroportal.client.RemoteChunkData;
import java.util.List;
import net.minecraft.SharedConstants;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RotatedPillarBlock;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * 纯无头 JUnit：验证精简区块快照筛选键集合与客户端 RemoteChunkData 解码消费键完全一致，
 * 光照、群系、Properties 方块状态与跨 long 位压缩解包不丢失、不错位。
 */
class Agent3SlimSnapshotTest {

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void slimTagKeepsAllConsumedSectionKeysAndDropsUnconsumedPayloadWithoutMutatingSource() {
        CompoundTag full = buildFullTag();
        int originalTopKeyCount = full.size();

        CompoundTag slim = RemoteChunkSnapshotWriter.slimSectionsOnly(full);
        assertEquals(originalTopKeyCount, full.size(), "slimSectionsOnly 绝不能修改传入的原 tag");
        assertTrue(full.contains("entities"), "原 tag 仍保留原键");
        assertFalse(slim.contains("entities"), "精简 tag 去掉实体存档 NBT");
        assertFalse(slim.contains("block_entities"), "精简 tag 去掉方块实体存档 NBT");
        assertFalse(slim.contains("Heightmaps"), "精简 tag 去掉未消费高度图");
        assertFalse(slim.contains("structures"), "精简 tag 去掉未消费结构数据");
        assertFalse(slim.contains("neoforge:attachments"), "精简 tag 去掉未消费 attachments");
        assertTrue(slim.contains("sections"), "保留 sections");

        RemoteChunkData fromFull = RemoteChunkData.decode(0, 0, full, -64, 384);
        RemoteChunkData fromSlim = RemoteChunkData.decode(0, 0, slim);

        assertEquals(fromFull.populatedSections(), fromSlim.populatedSections());
        for (int y : new int[]{-64, -63, -60, 0, 1, 64}) {
            for (int x : new int[]{0, 1, 5, 15}) {
                assertEquals(fromFull.stateAt(x, y, 0), fromSlim.stateAt(x, y, 0), "方块状态一致 at " + x + "," + y);
                assertEquals(fromFull.skyLightAt(x, y, 0), fromSlim.skyLightAt(x, y, 0), "SkyLight 不丢失");
                assertEquals(fromFull.blockLightAt(x, y, 0), fromSlim.blockLightAt(x, y, 0), "BlockLight 不丢失");
            }
        }
        assertEquals(fromFull.biomeAt(0, 0, 0), fromSlim.biomeAt(0, 0, 0), "群系不丢失");
        assertTrue(fromSlim.hasSection(0));
        assertTrue(fromSlim.sectionHasBlocks(0));

        ListTag sections = slim.getList("sections", Tag.TAG_COMPOUND);
        assertTrue(sections.size() > 0);
        CompoundTag s0 = sections.getCompound(1); // index 0 为 Y=-4，index 1 为 Y=0
        for (String key : List.of("Y", "block_states", "biomes", "BlockLight")) {
            assertTrue(s0.contains(key), "消费键保留: " + key);
        }
        // SkyLight 在 s0（Y=-4）中非空数组写了 2048 字节，故应保留
        CompoundTag sNeg4 = sections.getCompound(0);
        assertTrue(sNeg4.contains("SkyLight"));
        assertEquals(List.of("Y", "block_states", "biomes", "SkyLight", "BlockLight"),
                RemoteChunkSnapshotWriter.CONSUMED_SECTION_KEYS);
    }

    @Test
    void packedPaletteIndicesAndPropertiesDecodeExactly() {
        CompoundTag full = buildFullTag();
        RemoteChunkData decoded = RemoteChunkData.decode(0, 0, RemoteChunkSnapshotWriter.slimSectionsOnly(full));

        // palette: 0=stone, 1=dirt, 2=oak_log(axis=x)；bits=4，perLong=16（按 long 槽位对齐打包）
        // index 5 -> palette 1 (dirt)：i = (localY<<8)|(localZ<<4)|localX = 5 => localY=0, localZ=0, localX=5
        assertTrue(decoded.stateAt(5, 0, 0).is(Blocks.DIRT), "索引 5 应解为 palette 1 (dirt)");
        assertTrue(decoded.stateAt(0, 0, 0).is(Blocks.STONE), "索引 0 默认 palette 0 (stone)");
        // index 17 -> palette 2 (oak_log)：17 = (0<<8)|(1<<4)|1 => localY=0, localZ=1, localX=1
        assertTrue(decoded.stateAt(1, 0, 1).is(Blocks.OAK_LOG), "索引 17 应解为 palette 2 (oak_log)");
        assertEquals(Direction.Axis.X, decoded.stateAt(1, 0, 1).getValue(RotatedPillarBlock.AXIS),
                "Properties axis=x 正确还原");
        // index 4095 = (15<<8)|(15<<4)|15 => localY=15, localZ=15, localX=15 -> palette 1 (dirt)
        assertTrue(decoded.stateAt(15, 15, 15).is(Blocks.DIRT), "最后一个 long 末尾索引 4095 正确解包");
    }

    @Test
    void snapshotHeightKeysOverrideDefaultBoundsForCustomDimensionHeight() {
        CompoundTag section = sectionWithY(0, singlePaletteStates("minecraft:stone"));
        ListTag sections = new ListTag();
        sections.add(section);
        CompoundTag tag = new CompoundTag();
        tag.put("sections", sections);
        tag.putInt(RemoteChunkSnapshotWriter.MIN_Y_KEY, 0);
        tag.putInt(RemoteChunkSnapshotWriter.HEIGHT_KEY, 256);

        RemoteChunkData decoded = RemoteChunkData.decode(0, 0, tag, -64, 384);
        assertEquals(16, decoded.sectionCount());
        assertEquals(0, decoded.sectionBaseY(0));
        assertEquals(240, decoded.sectionBaseY(15));
        assertTrue(decoded.stateAt(0, 0, 0).is(Blocks.STONE));
        assertTrue(decoded.hasSection(0));
    }

    private static CompoundTag buildFullTag() {
        int bits = 4;
        int perLong = 64 / bits;
        long[] packed = new long[(4096 + perLong - 1) / perLong];
        packed[5 / perLong] |= 1L << ((5 % perLong) * bits);          // index 5 -> palette 1
        packed[17 / perLong] |= 2L << ((17 % perLong) * bits);        // index 17 -> palette 2
        packed[4095 / perLong] |= 1L << ((4095 % perLong) * bits);    // index 4095 -> palette 1

        ListTag palette = new ListTag();
        palette.add(blockEntry("minecraft:stone", null));
        palette.add(blockEntry("minecraft:dirt", null));
        CompoundTag props = new CompoundTag();
        props.putString("axis", "x");
        palette.add(blockEntry("minecraft:oak_log", props));

        CompoundTag blockStates = new CompoundTag();
        blockStates.put("palette", palette);
        blockStates.put("data", new LongArrayTag(packed));

        ListTag biomePalette = new ListTag();
        biomePalette.add(StringTag.valueOf("minecraft:plains"));
        CompoundTag biomes = new CompoundTag();
        biomes.put("palette", biomePalette);

        CompoundTag sNeg4 = new CompoundTag();
        sNeg4.putByte("Y", (byte) -4);
        sNeg4.put("block_states", blockStates);
        sNeg4.put("biomes", biomes);
        sNeg4.putByteArray("SkyLight", new byte[2048]);
        byte[] blockLight = new byte[2048];
        blockLight[0] = 9;
        sNeg4.putByteArray("BlockLight", blockLight);

        CompoundTag sGround = sectionWithY(0, blockStates);
        byte[] sky0 = new byte[2048];
        sky0[0] = 7;
        sGround.putByteArray("SkyLight", sky0);
        sGround.put("biomes", biomes);

        ListTag sections = new ListTag();
        sections.add(sNeg4);
        sections.add(sGround);

        CompoundTag root = new CompoundTag();
        root.putInt("DataVersion", 3955);
        root.put("sections", sections);
        root.putBoolean("isLightOn", true);
        root.put("entities", new ListTag());
        root.put("block_entities", new ListTag());
        root.put("Heightmaps", new CompoundTag());
        root.put("structures", new CompoundTag());
        root.put("neoforge:attachments", new CompoundTag());
        return root;
    }

    private static CompoundTag sectionWithY(int sectionY, CompoundTag blockStates) {
        CompoundTag s = new CompoundTag();
        s.putByte("Y", (byte) sectionY);
        s.put("block_states", blockStates);
        ListTag bp = new ListTag();
        bp.add(StringTag.valueOf("minecraft:plains"));
        CompoundTag biomes = new CompoundTag();
        biomes.put("palette", bp);
        s.put("biomes", biomes);
        s.putByteArray("SkyLight", new byte[2048]);
        byte[] bl = new byte[2048];
        bl[0] = 3;
        s.putByteArray("BlockLight", bl);
        return s;
    }

    private static CompoundTag singlePaletteStates(String name) {
        ListTag p = new ListTag();
        p.add(blockEntry(name, null));
        CompoundTag bs = new CompoundTag();
        bs.put("palette", p);
        return bs;
    }

    private static CompoundTag blockEntry(String name, CompoundTag props) {
        CompoundTag c = new CompoundTag();
        c.putString("Name", name);
        if (props != null) c.put("Properties", props);
        return c;
    }
}
