package com.aeroportal.client;

import java.util.List;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;

/**
 * 远端区块的方块与光照快照：由服务端下发的区块 NBT 解出，<b>不进入 ClientChunkCache</b>。
 *
 * <p>为什么自己解而不是 {@code ChunkSerializer.read}：后者要一个真实的 {@code Level} 与
 * {@code PoiManager}，而这条链路恰恰是在"客户端没有那个维度的 ClientLevel"时才需要。
 * 只解区块 NBT 的方块、群系调色板与 SkyLight/BlockLight，不构造 LevelChunk，也不改动原版区块表。
 *
 * <p>调色板条目是 {@code {Name, Properties}}；索引位宽 {@code max(4, ceil(log2(palette)))}
 * 由写入端决定，必须按同一公式解包，否则整片地形会错位成噪点。
 */
public final class RemoteChunkData {

    /** 1.21 主世界高度范围 -64..319，共 24 个 16 格区段。 */
    public static final int SECTION_COUNT = 24;
    public static final int MIN_SECTION_Y = -4;
    private static final int BLOCKS_PER_SECTION = 4096;
    private static final int LIGHT_VALUES = 2048;

    private final int chunkX;
    private final int chunkZ;
    private final int minSectionY;
    private final BlockState[][] sections;
    private final ResourceLocation[][] biomes;
    private final byte[][] skyLight;
    private final byte[][] blockLight;
    private final boolean[] present;
    /** 该区段是否含非空气方块：烘焙时用它跳过整段空气，避免逐方块扫空气。 */
    private final boolean[] nonEmpty;

    private RemoteChunkData(int chunkX, int chunkZ, int minBuildHeight, int height) {
        this.chunkX = chunkX;
        this.chunkZ = chunkZ;
        this.minSectionY = Math.floorDiv(minBuildHeight, 16);
        int sectionCount = Math.max(0, Math.floorDiv(height + 15, 16));
        this.sections = new BlockState[sectionCount][];
        this.biomes = new ResourceLocation[sectionCount][];
        this.skyLight = new byte[sectionCount][];
        this.blockLight = new byte[sectionCount][];
        this.present = new boolean[sectionCount];
        this.nonEmpty = new boolean[sectionCount];
    }

    /**
     * 浅拷贝构造：数组<b>容器</b>各自复制一份，区段数组本体仍与原实例共享。
     *
     * <p>为什么只复制容器：一次方块更新只动一个区段，把 24 个 4096 元素的区段全深拷贝等于
     * 每条方块包都分配 400KB。共享未被修改的区段是安全的——所有区段数组在
     * {@code decode} 之后都不再被写入，{@link #withBlockState} 也是"先克隆、再改克隆"。
     */
    private RemoteChunkData(RemoteChunkData source) {
        this.chunkX = source.chunkX;
        this.chunkZ = source.chunkZ;
        this.minSectionY = source.minSectionY;
        this.sections = source.sections.clone();
        this.biomes = source.biomes.clone();
        this.skyLight = source.skyLight.clone();
        this.blockLight = source.blockLight.clone();
        this.present = source.present.clone();
        this.nonEmpty = source.nonEmpty.clone();
    }

    public int chunkX() {
        return chunkX;
    }

    public int chunkZ() {
        return chunkZ;
    }

    public static RemoteChunkData decode(int chunkX, int chunkZ, CompoundTag tag) {
        return decode(chunkX, chunkZ, tag, MIN_SECTION_Y << 4, SECTION_COUNT << 4);
    }

    public static RemoteChunkData decode(int chunkX, int chunkZ, CompoundTag tag,
                                         int minBuildHeight, int height) {
        // 快照自带高度基准时优先按快照真实高度解（与 RemoteChunkSnapshotWriter 的键一致）：
        // 防止维度状态包晚到或缺失时把自定义高度维度按默认 -64/384 解丢区段。
        if (tag.contains("aeroportalMinY", Tag.TAG_INT) && tag.contains("aeroportalHeight", Tag.TAG_INT)) {
            int tagMin = tag.getInt("aeroportalMinY");
            int tagHeight = tag.getInt("aeroportalHeight");
            if (tagHeight > 0) {
                minBuildHeight = tagMin;
                height = tagHeight;
            }
        }
        RemoteChunkData data = new RemoteChunkData(chunkX, chunkZ, minBuildHeight, height);
        ListTag sectionsTag = tag.getList("sections", Tag.TAG_COMPOUND);
        for (int i = 0; i < sectionsTag.size(); i++) {
            CompoundTag section = sectionsTag.getCompound(i);
            int index = section.getByte("Y") - data.minSectionY;
            if (index < 0 || index >= data.sectionCount()) {
                continue;
            }
            data.present[index] = true;
            data.sections[index] = section.get("block_states") instanceof CompoundTag blockStates
                    ? decodeStates(blockStates) : null;
            data.biomes[index] = section.get("biomes") instanceof CompoundTag biomeTag
                    ? decodeBiomes(biomeTag) : null;
            data.nonEmpty[index] = hasNonAir(data.sections[index]);
            data.skyLight[index] = section.get("SkyLight") instanceof net.minecraft.nbt.ByteArrayTag skyTag
                    ? skyTag.getAsByteArray() : null;
            data.blockLight[index] = section.get("BlockLight") instanceof net.minecraft.nbt.ByteArrayTag blockTag
                    ? blockTag.getAsByteArray() : null;
        }
        return data;
    }

    /**
     * 返回"只有目标方块不同"的<b>新实例</b>；坐标越界或状态未变时返回 {@code this}（不抛异常）。
     *
     * <p><b>为什么必须产出新实例而不是就地改：</b>{@link RemoteMeshCache} 用<b>对象身份</b>
     * 判断网格是否需要重烘焙（{@code existing.source() == chunk}）。就地改字段等于
     * "数据变了但身份没变"，门内画面会一直停在改动前那一帧。
     *
     * <p><b>为什么必须重算该区段的 nonEmpty：</b>烘焙按 {@link #sectionHasBlocks} 整段跳过空气。
     * 若只改了方块不刷新标记，往原本全空的区段里放方块（或打掉某个区段里最后一块非空气方块）时，
     * 该区段会被当成空气整段跳过——表现为"改了方块，但门里什么都没变"，而且极难和
     * "包没到"区分开。
     *
     * @param localX 区块内局部 X（0..15）
     * @param y      世界坐标 Y（按 {@code minSectionY} 折算区段序号）
     * @param localZ 区块内局部 Z（0..15）
     * @param state  新的方块状态
     */
    public RemoteChunkData withBlockState(int localX, int y, int localZ, BlockState state) {
        if (state == null || (localX | localZ) < 0 || localX > 15 || localZ > 15) {
            return this;
        }
        int index = (y >> 4) - minSectionY;
        if (index < 0 || index >= sectionCount()) {
            return this;
        }
        BlockState[] original = sections[index];
        int i = ((y & 15) << 8) | (localZ << 4) | localX;
        BlockState previous = original == null ? null : original[i];
        // 幂等判据要按「对外可见的状态」算，而不是按数组里的字面值：
        // 缺 block_states 的区段在 stateAt 里等价于空气，所以往这种区段写空气同样是幂等包。
        // 只比 previous == state 时这里会 new 一个 4096 元素的空气数组并产出新实例，
        // 也就是一次约 32KB 的多余分配 + 一次多余网格重烘焙。
        if (previous == null ? state.isAir() : previous == state) {
            // 幂等包（网络重排、同状态重复下发）：换实例只会让网格白白重烘焙一次。
            return this;
        }
        BlockState[] updated;
        if (original == null) {
            // 该区段没有下发过方块数据（远端 NBT 里缺 block_states）：按"整段空气"补齐。
            // 不补的话数组里全是 null，虽然 stateAt 会把 null 当空气，但烘焙拿到 null 引用
            // 与"明确是空气"不是一回事，这里一次填满换来之后的行为确定。
            updated = new BlockState[BLOCKS_PER_SECTION];
            java.util.Arrays.fill(updated, net.minecraft.world.level.block.Blocks.AIR.defaultBlockState());
        } else {
            updated = original.clone();
        }
        updated[i] = state;
        RemoteChunkData copy = new RemoteChunkData(this);
        copy.sections[index] = updated;
        copy.nonEmpty[index] = hasNonAir(updated);
        // 补齐出来的区段现在是「真的收到过数据」了：不置 present 会让 hasSection(y) 仍报 false，
        // 而 stateAt 已经能取到方块——同一个区段两个公开判据互相矛盾。
        copy.present[index] = true;
        return copy;
    }

    public int sectionCount() {
        return sections.length;
    }

    /** 原版群系为 4×4×4 quart cells，位宽下限是 1，不能沿用方块调色板的 4。 */
    private static ResourceLocation[] decodeBiomes(CompoundTag tag) {
        ListTag paletteTag = tag.getList("palette", Tag.TAG_STRING);
        if (paletteTag.isEmpty()) {
            return null;
        }
        ResourceLocation[] palette = new ResourceLocation[paletteTag.size()];
        for (int i = 0; i < palette.length; i++) {
            palette[i] = ResourceLocation.tryParse(paletteTag.getString(i));
        }
        ResourceLocation[] cells = new ResourceLocation[64];
        if (palette.length == 1) {
            java.util.Arrays.fill(cells, palette[0]);
        } else {
            int bits = Math.max(1, 32 - Integer.numberOfLeadingZeros(palette.length - 1));
            int[] indices = unpackIndices(tag.getLongArray("data"), bits, cells.length);
            for (int i = 0; i < cells.length; i++) {
                int index = indices[i];
                cells[i] = index >= 0 && index < palette.length ? palette[index] : null;
            }
        }
        return cells;
    }

    /** 目标方块所属 quart cell 的群系 ID；缺失/损坏时由视图回退到平原。 */
    public ResourceLocation biomeAt(int localX, int y, int localZ) {
        int section = (y >> 4) - minSectionY;
        if (section < 0 || section >= sectionCount() || biomes[section] == null
                || (localX | localZ) < 0 || localX > 15 || localZ > 15) {
            return null;
        }
        return biomes[section][((y & 15) >> 2) << 4 | (localZ >> 2) << 2 | (localX >> 2)];
    }

    private static BlockState[] decodeStates(CompoundTag blockStates) {
        ListTag paletteTag = blockStates.getList("palette", Tag.TAG_COMPOUND);
        if (paletteTag.isEmpty()) {
            // 缺调色板等价于整段空气：sections[index] 为 null 时 stateAt 返回空气、hasNonAir 返回 false、
            // withBlockState 也有 original == null 分支，公开行为与全 null 的 4096 数组完全一致但零分配。
            return null;
        }
        BlockState[] palette = new BlockState[paletteTag.size()];
        for (int i = 0; i < paletteTag.size(); i++) {
            palette[i] = resolveState(paletteTag.getCompound(i));
        }
        BlockState[] states = new BlockState[BLOCKS_PER_SECTION];
        if (blockStates.get("data") instanceof LongArrayTag longArrayTag) {
            long[] packed = longArrayTag.getAsLongArray();
            int bits = bitsFor(palette.length);
            int perLong = 64 / bits;
            long mask = (1L << bits) - 1L;
            BlockState fallback = palette[0];
            // 直接解包到 BlockState[]：不走 int[4096] 中转数组（原版打包按 long 对齐不跨 long）。
            int i = 0;
            for (int longIndex = 0; longIndex < packed.length && i < BLOCKS_PER_SECTION; longIndex++) {
                long word = packed[longIndex];
                int shift = 0;
                for (int k = 0; k < perLong && i < BLOCKS_PER_SECTION; k++) {
                    int paletteIndex = (int) ((word >>> shift) & mask);
                    states[i++] = paletteIndex >= 0 && paletteIndex < palette.length
                            ? palette[paletteIndex] : fallback;
                    shift += bits;
                }
            }
            if (i < BLOCKS_PER_SECTION) {
                java.util.Arrays.fill(states, i, BLOCKS_PER_SECTION, fallback);
            }
        } else {
            // 单一调色板（整段同一种方块）时写入端不写 data
            java.util.Arrays.fill(states, palette[0]);
        }
        return states;
    }

    /** 调色板索引位宽：写入端用 {@code max(4, ceil(log2(size)))}，解包必须用同一公式。 */
    static int bitsFor(int paletteSize) {
        if (paletteSize <= 1) {
            return 4;
        }
        return Math.max(4, 32 - Integer.numberOfLeadingZeros(paletteSize - 1));
    }

    /**
     * 位压缩调色板索引解包（纯函数，可单测）。
     *
     * <p>每个 long 按小端顺序装 {@code 64/bits} 个索引，跨 long 的索引不会出现——
     * 这是原版 {@code PalettedContainer} 的打包约定，算错位宽或每 long 个数就会整片错位。
     *
     * @return 长度 {@code count} 的索引数组；越界（损坏包）位置填 -1
     */
    static int[] unpackIndices(long[] packed, int bits, int count) {
        int[] out = new int[count];
        java.util.Arrays.fill(out, -1);
        if (packed == null || bits <= 0 || bits > 32 || count <= 0) {
            return out;
        }
        int perLong = 64 / bits;
        long mask = (1L << bits) - 1L;
        for (int i = 0; i < count; i++) {
            int longIndex = i / perLong;
            if (longIndex >= packed.length) {
                break;
            }
            int shift = (i % perLong) * bits;
            out[i] = (int) ((packed[longIndex] >>> shift) & mask);
        }
        return out;
    }

    private static BlockState resolveState(CompoundTag entry) {
        ResourceLocation id = ResourceLocation.tryParse(entry.getString("Name"));
        Block block = id == null ? null : BuiltInRegistries.BLOCK.get(id);
        BlockState state = block == null ? net.minecraft.world.level.block.Blocks.AIR.defaultBlockState()
                : block.defaultBlockState();
        if (entry.get("Properties") instanceof CompoundTag properties && !properties.isEmpty()) {
            for (String key : properties.getAllKeys()) {
                state = withProperty(state, key, properties.getString(key));
            }
        }
        return state;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static BlockState withProperty(BlockState state, String key, String value) {
        Property<?> property = state.getBlock().getStateDefinition().getProperty(key);
        if (property == null) {
            return state;
        }
        // 属性值是 NBT 里的字符串，只能按属性自身的解析器还原；泛型在这里被擦除，
        // 用 raw 调用再交给 applyValue 做类型安全的单次转换。
        return applyValue(state, (Property) property, value);
    }

    private static <T extends Comparable<T>> BlockState applyValue(BlockState state, Property<T> property,
                                                                   String value) {
        return property.getValue(value).map(parsed -> state.setValue(property, parsed)).orElse(state);
    }

    /**
     * 内容完全等价判定（包级，供 {@link RemoteChunkStorage#put} 在收到重复快照时保留原实例免重烘）。
     * 返回 true 时本对象与 other 的所有公开读取方法（stateAt/光照/biomeAt/hasSection/sectionHasBlocks）结果完全一致。
     */
    boolean sameContentAs(RemoteChunkData other) {
        if (other == this) {
            return true;
        }
        if (other == null || chunkX != other.chunkX || chunkZ != other.chunkZ
                || minSectionY != other.minSectionY || sections.length != other.sections.length) {
            return false;
        }
        for (int s = 0; s < sections.length; s++) {
            if (present[s] != other.present[s] || nonEmpty[s] != other.nonEmpty[s]) {
                return false;
            }
            BlockState[] a = sections[s];
            BlockState[] b = other.sections[s];
            if (a != b && !java.util.Arrays.equals(a, b)) {
                return false;
            }
            if (!java.util.Arrays.equals(skyLight[s], other.skyLight[s])
                    || !java.util.Arrays.equals(blockLight[s], other.blockLight[s])) {
                return false;
            }
            if (biomes[s] != other.biomes[s] && !java.util.Arrays.equals(biomes[s], other.biomes[s])) {
                return false;
            }
        }
        return true;
    }

    /** 局部坐标（0..15）取方块；区块外或区段缺失返回空气。 */
    public BlockState stateAt(int localX, int y, int localZ) {
        int index = (y >> 4) - minSectionY;
        if (index < 0 || index >= sectionCount() || sections[index] == null) {
            return net.minecraft.world.level.block.Blocks.AIR.defaultBlockState();
        }
        if ((localX | localZ) < 0 || localX > 15 || localZ > 15) {
            return net.minecraft.world.level.block.Blocks.AIR.defaultBlockState();
        }
        int i = ((y & 15) << 8) | (localZ << 4) | localX;
        BlockState state = sections[index][i];
        return state == null ? net.minecraft.world.level.block.Blocks.AIR.defaultBlockState() : state;
    }

    /** 该区段是否真的收到过（用来区分"空区块"和"没数据"）。 */
    public boolean hasSection(int y) {
        int index = (y >> 4) - minSectionY;
        return index >= 0 && index < sectionCount() && present[index];
    }

    /** 该区段序号 → 目标维度中的起始世界 Y。 */
    public int sectionBaseY(int sectionIndex) {
        return (sectionIndex + minSectionY) << 4;
    }

    /** 该区段是否含非空气方块（整段空气的区段不需要烘焙）。 */
    public boolean sectionHasBlocks(int sectionIndex) {
        return sectionIndex >= 0 && sectionIndex < sectionCount() && nonEmpty[sectionIndex];
    }

    private static boolean hasNonAir(BlockState[] states) {
        if (states == null) {
            return false;
        }
        for (BlockState state : states) {
            if (state != null && !state.isAir()) {
                return true;
            }
        }
        return false;
    }

    public int skyLightAt(int localX, int y, int localZ) {
        return nibble(skyLight, localX, y, localZ);
    }

    public int blockLightAt(int localX, int y, int localZ) {
        return nibble(blockLight, localX, y, localZ);
    }

    private int nibble(byte[][] arrays, int localX, int y, int localZ) {
        int index = (y >> 4) - minSectionY;
        if (index < 0 || index >= sectionCount() || arrays[index] == null || arrays[index].length < LIGHT_VALUES) {
            return -1;
        }
        if ((localX | localZ) < 0 || localX > 15 || localZ > 15) {
            return -1;
        }
        int i = ((y & 15) << 8) | (localZ << 4) | localX;
        int value = arrays[index][i >> 1];
        return (i & 1) == 0 ? value & 0x0F : (value >> 4) & 0x0F;
    }

    /** 供诊断/测试用：解出的非空区段数量。 */
    public int populatedSections() {
        int count = 0;
        for (boolean value : present) {
            if (value) {
                count++;
            }
        }
        return count;
    }

    static List<Long> debugPack(long[] values) {
        return java.util.Arrays.stream(values).boxed().toList();
    }
}
