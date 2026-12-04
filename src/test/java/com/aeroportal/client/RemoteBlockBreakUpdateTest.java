package com.aeroportal.client;

import net.minecraft.SharedConstants;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 远端快照「方块被破坏后变空」的<b>增量刷新</b>链路：{@link RemoteBlockUpdates#apply} 把一个
 * 空气状态写回远端缓存时，必须同时满足三件事，否则门内那块方块会"打不掉"或"打掉后画面停在原样"：
 *
 * <ol>
 *   <li><b>换实例</b>：{@link RemoteMeshCache#meshFor} 的失效判据是对象身份
 *       （{@code existing.source() == chunk}）。破坏后不换实例 = 数据变了身份没变 = 永不重烘焙。</li>
 *   <li><b>重算 nonEmpty</b>：{@code RemoteChunkMesh.bake} 把 {@code chunk::sectionHasBlocks}
 *       当 {@code IntPredicate}，false 的区段整段跳过。敲碎某区段最后一块方块后标记不回落，
 *       该区段会被当成空气整段跳过——恰好"看起来是对的"，但一旦再放回方块就永远画不出来。</li>
 *   <li><b>revision 递增</b>：它同时是渲染侧的粗粒度失效信号（地形桥、维度状态重算），
 *       漏掉会让"地形变了但亮度/群系/地形桥还是旧的"。</li>
 * </ol>
 *
 * <p>与同包的 {@link RemoteBlockUpdateTest} 的分工：那边覆盖<b>放置</b>方向（空区段写入石头、
 * {@code withBlockState} 的幂等/越界/新实例语义、{@code putDecoded} 与维度隔离）；
 * 这里只补<b>破坏</b>方向——走完整的 {@code apply → putDecoded → get} 链路，断言
 * "区段变空后烘焙必须跳过它"，以及"往已经是空气的位置写空气不得制造多余重烘焙"。
 *
 * <p>构造方式沿用既有测试：手工最小 NBT（{@code sections} 列表，每项含 {@code Y} 与
 * {@code block_states.palette}），双元素调色板（空气 + 石头）配手工打包的 {@code data} 长数组，
 * 就能在<b>没有真实 {@code Level}</b> 的前提下造出"某区段只有 N 块石头"的稀疏布局。
 * 打包公式必须与原版 {@code PalettedContainer} 一致：索引
 * {@code ((y & 15) << 8) | (z << 4) | x}，位宽 {@code max(4, ceil(log2(size)))}，每 long 装
 * {@code 64 / bits} 个索引、小端顺序。
 */
class RemoteBlockBreakUpdateTest {

    private static final ResourceKey<Level> OVERWORLD = dimension("minecraft:overworld");

    /**
     * 样例区块的区段布局（默认 1.21 主世界：{@code minSectionY = -4}，共 24 段）：
     * 区段 {@code Y=0}（世界 y 0..15）整段石头作对照组；
     * 区段 {@code Y=4}（世界 y 64..79）只有若干块石头、其余全是空气；
     * 区段 {@code Y=8}（世界 y 128..143）只下发空 {@code block_states}（整段等价空气）。
     * 区段序号 = {@code Y - minSectionY}。
     */
    private static final int GROUND_SECTION_INDEX = 4;
    private static final int BREAK_SECTION_INDEX = 8;
    private static final int NO_DATA_SECTION_INDEX = 12;

    /** 被破坏的那块石头：区块 (0, 0) 内的局部坐标 (3, 70, 5)。 */
    private static final int BREAK_X = 3;
    private static final int BREAK_Y = 70;
    private static final int BREAK_Z = 5;

    /** 同一区段里的第二块石头（"打掉一块还有别的"的对照坐标）。 */
    private static final int OTHER_X = 11;
    private static final int OTHER_Y = 70;
    private static final int OTHER_Z = 12;

    /** 区段 {@code Y=4} 里一块本来就没有方块的位置（幂等包的落点）。 */
    private static final int AIR_X = 7;
    private static final int AIR_Y = 70;
    private static final int AIR_Z = 9;

    /** 区段 {@code Y=8} 里一块"从没下发过方块数据"的位置。 */
    private static final int NO_DATA_X = 2;
    private static final int NO_DATA_Y = 130;
    private static final int NO_DATA_Z = 2;

    /**
     * 方块状态 id 必须<b>按需</b>求值，不能做成 static final：类初始化早于 {@code @BeforeAll}，
     * 那时 {@code BuiltInRegistries.BLOCK} 还是空的，{@code Block.getId} 会拿到 -1，
     * 于是 {@link Block#stateById} 解出来是一个未注册状态——断言会以极难定位的方式失败。
     */
    private static int airId() {
        return Block.getId(Blocks.AIR.defaultBlockState());
    }

    private static int stoneId() {
        return Block.getId(Blocks.STONE.defaultBlockState());
    }

    @BeforeAll
    static void bootstrap() {
        // 调色板条目要经 BuiltInRegistries.BLOCK 还原成 BlockState，Block.getId/stateById 也需要注册表就绪。
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @BeforeEach
    void clearBeforeEachTest() {
        resetSharedState();
    }

    @AfterEach
    void clearAfterEachTest() {
        resetSharedState();
    }

    /** RemoteChunkStorage / RemoteBlockUpdates / RemoteMeshCache 都是静态单例，用例之间必须互不污染。 */
    private static void resetSharedState() {
        RemoteChunkStorage.clear();
        RemoteBlockUpdates.reset();
        RemoteMeshCache.clear();
    }

    // ------------------------------------------------------------------
    // 1. 敲碎区段里最后一块方块 → 该区段必须变成"可整段跳过"
    // ------------------------------------------------------------------

    /**
     * 区段里只有 1 块石头时，把它破坏成空气后 {@code sectionHasBlocks} 必须从 true 变 false。
     *
     * <p>这条锁住"敲碎后烘焙必须跳过该区段"：{@code RemoteChunkMesh.bake} 把
     * {@code chunk::sectionHasBlocks} 当 {@code IntPredicate} 传入，标记不回落时这一整段空气
     * 会一直被逐方块扫（白烧 CPU），而更糟的是反向语义——标记停留在 true 意味着"这段有东西"，
     * 一旦之后又放回方块，烘焙会以为无需重建。
     *
     * <p>同时钉住"变空 ≠ 变没数据"：{@code present} 不能被顺手清掉，否则
     * {@code hasSection(y)} 与 {@code stateAt} 两个公开判据会互相矛盾。
     */
    @Test
    void breakingTheOnlyBlockEmptiesTheSection() {
        RemoteChunkData original = chunkWithStonesInBreakSection(blockIndex(BREAK_Y, BREAK_X, BREAK_Z));
        RemoteChunkStorage.putDecoded(OVERWORLD, original);

        // 前置自检：夹具确实是"该区段只有 1 块石头"，否则后面的断言没有意义。
        assertTrue(original.sectionHasBlocks(BREAK_SECTION_INDEX),
                "夹具自检：区段 Y=4 里必须有 1 块石头");
        assertTrue(original.stateAt(BREAK_X, BREAK_Y, BREAK_Z).is(Blocks.STONE),
                "夹具自检：(3, 70, 5) 必须是石头");
        assertTrue(original.stateAt(AIR_X, AIR_Y, AIR_Z).isAir(),
                "夹具自检：(7, 70, 9) 必须是空气（同一区段里唯一的非空气方块就是被破坏那块）");
        assertEquals(3, original.populatedSections(),
                "夹具自检：Y=0 / Y=4 / Y=8 三段都下发过（present 由 decode 设定，与是否含方块无关）");

        RemoteBlockUpdates.apply(OVERWORLD, BREAK_X, BREAK_Y, BREAK_Z, airId());

        RemoteChunkData updated = RemoteChunkStorage.get(OVERWORLD, 0, 0);
        assertNotNull(updated, "区块本来就在缓存里，破坏后不能丢");
        assertNotSame(original, updated, "破坏后必须换实例，否则 RemoteMeshCache 的身份判据永不失效");
        assertTrue(updated.stateAt(BREAK_X, BREAK_Y, BREAK_Z).isAir(),
                "该坐标必须已经变成空气");
        assertFalse(updated.sectionHasBlocks(BREAK_SECTION_INDEX),
                "区段里最后一块方块被敲碎后 nonEmpty 必须回落为 false，否则烘焙会整段扫描（并误判'这段有内容'）");
        assertTrue(updated.hasSection(BREAK_Y),
                "变空不等于变没数据：present 必须仍然为 true，否则 hasSection 与 stateAt 会互相矛盾");
        assertEquals(3, updated.populatedSections(), "破坏一个方块不该让区段从'有数据'变成'没数据'");

        // 对照组：另一个整段石头的区段完全不受影响。
        assertTrue(updated.sectionHasBlocks(GROUND_SECTION_INDEX), "相邻区段的标记不能被连带清掉");
        assertTrue(updated.stateAt(8, 10, 9).is(Blocks.STONE), "相邻区段的方块不能被连带清掉");

        // 旧实例必须保持旧状态（拷贝构造是"先克隆再改克隆"）。
        assertTrue(original.sectionHasBlocks(BREAK_SECTION_INDEX), "原实例的 nonEmpty 不能被就地改");
        assertTrue(original.stateAt(BREAK_X, BREAK_Y, BREAK_Z).is(Blocks.STONE),
                "原实例在该坐标必须仍是石头");
    }

    // ------------------------------------------------------------------
    // 2. revision 必须递增（渲染侧的粗粒度失效信号）
    // ------------------------------------------------------------------

    /**
     * 破坏前后 {@link RemoteChunkStorage#revision()} 必须递增，{@code applied()} 记一次。
     *
     * <p>按身份失效的 {@link RemoteMeshCache} 只覆盖网格本身；地形桥、维度状态重算等路径
     * 只看 revision。两者不一致时的表现是"方块消失了，但亮度/群集染色还停在旧值"。
     */
    @Test
    void revisionAdvancesOnBreak() {
        RemoteChunkStorage.putDecoded(OVERWORLD, chunkWithStonesInBreakSection(blockIndex(BREAK_Y, BREAK_X, BREAK_Z)));
        long revisionBefore = RemoteChunkStorage.revision();

        RemoteBlockUpdates.apply(OVERWORLD, BREAK_X, BREAK_Y, BREAK_Z, airId());

        long revisionAfter = RemoteChunkStorage.revision();
        assertTrue(revisionAfter > revisionBefore,
                "破坏方块必须自增 revision（当前 " + revisionBefore + " → " + revisionAfter + "）");
        assertEquals(1, RemoteBlockUpdates.applied(), "破坏必须计入 applied()");
        assertEquals(1, RemoteChunkStorage.size(OVERWORLD), "换实例不能多造一个区块");
        assertEquals(1, RemoteChunkStorage.size(), "全局总数同样只能是 1");

        // 同一条破坏包重发：客户端在 breakTicks 后每 4 tick 重发 FINISH，服务端也可能重发方块包。
        // 此时坐标已经是空气，必须完全静默——不换实例、不推进 revision、不计入 applied。
        RemoteChunkData afterFirst = RemoteChunkStorage.get(OVERWORLD, 0, 0);
        long revisionAfterFirst = RemoteChunkStorage.revision();
        RemoteBlockUpdates.apply(OVERWORLD, BREAK_X, BREAK_Y, BREAK_Z, airId());
        assertSame(afterFirst, RemoteChunkStorage.get(OVERWORLD, 0, 0), "重复的破坏包不得换实例");
        assertEquals(revisionAfterFirst, RemoteChunkStorage.revision(), "重复的破坏包不得自增 revision");
        assertEquals(1, RemoteBlockUpdates.applied(), "重复的破坏包不得计入 applied");
    }

    // ------------------------------------------------------------------
    // 3. 对象身份变化（RemoteMeshCache 的失效判据）
    // ------------------------------------------------------------------

    /**
     * 破坏后 {@link RemoteChunkStorage#get} 返回的实例必须 {@code !=} 破坏前的实例。
     *
     * <p>{@link RemoteMeshCache#meshFor} 的复用条件是 {@code existing.source() == chunk}：
     * 只有换实例才能让门内那片地形重烘焙，这是"门内画面立刻变空"的前提。反过来，
     * 没有改动时两次 {@code get} 必须是同一个实例——否则每帧都会重烘焙一次整片地形。
     */
    @Test
    void meshIdentityChangesSoItRebakes() {
        RemoteChunkData before = chunkWithStonesInBreakSection(blockIndex(BREAK_Y, BREAK_X, BREAK_Z));
        RemoteChunkStorage.putDecoded(OVERWORLD, before);

        // 未改动：身份必须稳定（RemoteMeshCache 靠这一点跳过重烘焙）。
        assertSame(RemoteChunkStorage.get(OVERWORLD, 0, 0), RemoteChunkStorage.get(OVERWORLD, 0, 0),
                "没有改动时 get 必须返回同一个实例");

        RemoteBlockUpdates.apply(OVERWORLD, BREAK_X, BREAK_Y, BREAK_Z, airId());

        RemoteChunkData after = RemoteChunkStorage.get(OVERWORLD, 0, 0);
        assertNotNull(after, "破坏后区块必须仍在缓存里");
        assertNotSame(before, after,
                "破坏后必须换实例，否则 meshFor 的 existing.source() == chunk 永远成立，门内那块方块永远不消失");
        assertSame(after, RemoteChunkStorage.get(OVERWORLD, 0, 0),
                "换实例之后缓存里必须稳定地是这一个新的（否则每帧重烘焙）");

        // 区块定位信息必须继承：换实例后仍落到同一个网格缓存槽位，不会泄漏出第二个条目。
        assertEquals(before.chunkX(), after.chunkX(), "chunkX 必须继承");
        assertEquals(before.chunkZ(), after.chunkZ(), "chunkZ 必须继承");
        assertEquals(1, RemoteChunkStorage.size(OVERWORLD), "不得在缓存里多出第二个区块槽位");
    }

    // ------------------------------------------------------------------
    // 4. 往已经是空气的位置写空气 → 纯空操作
    // ------------------------------------------------------------------

    /**
     * 破坏包落在本来就是空气的坐标上时必须返回同一个实例（幂等），不制造多余重烘焙。
     *
     * <p>两种情况都会真实发生：<b>(a)</b> 目标区段已经收到过方块数据、该坐标就是空气
     * （同一个区段里有别的方块，客户端重发 FINISH / 服务端重发方块包时命中）；
     * <b>(b)</b> 目标区段在远端 NBT 里<b>没有</b> {@code block_states}（数组里全是 null，
     * {@code stateAt} 等价空气）。后者是历史缺陷点：只比 {@code previous == state} 时，
     * null 与空气不等，于是会补出一个 4096 元素的空气数组、产出新实例、多一次约 32KB 分配
     * 加一次整片地形重烘焙。
     */
    @Test
    void airIntoAlreadyAirSectionIsNoOp() {
        RemoteChunkData chunk = chunkWithStonesInBreakSection(blockIndex(BREAK_Y, BREAK_X, BREAK_Z));
        RemoteChunkStorage.putDecoded(OVERWORLD, chunk);
        long revisionBefore = RemoteChunkStorage.revision();

        // (a) 有数据但该坐标本来就是空气。
        assertTrue(chunk.stateAt(AIR_X, AIR_Y, AIR_Z).isAir(), "夹具自检：落点必须是空气");
        RemoteBlockUpdates.apply(OVERWORLD, AIR_X, AIR_Y, AIR_Z, airId());

        assertSame(chunk, RemoteChunkStorage.get(OVERWORLD, 0, 0),
                "往空气写空气不得换实例（换实例 = 白白重烘焙整片地形）");
        assertEquals(revisionBefore, RemoteChunkStorage.revision(), "空操作不得自增 revision");
        assertEquals(0, RemoteBlockUpdates.applied(), "空操作不得计入 applied");

        // (b) 该区段从未下发过 block_states：整段等价空气，写空气同样是空操作。
        assertTrue(chunk.stateAt(NO_DATA_X, NO_DATA_Y, NO_DATA_Z).isAir(),
                "夹具自检：未下发 block_states 的区段对外等价空气");
        RemoteBlockUpdates.apply(OVERWORLD, NO_DATA_X, NO_DATA_Y, NO_DATA_Z, airId());

        assertSame(chunk, RemoteChunkStorage.get(OVERWORLD, 0, 0),
                "往'没有方块数据'的区段写空气同样不得换实例");
        assertEquals(revisionBefore, RemoteChunkStorage.revision(), "空操作不得自增 revision");
        assertEquals(0, RemoteBlockUpdates.applied(), "空操作不得计入 applied");

        // 反向自检：同一条链路写"非空气"必须真的生效，否则上面两条 assertSame 可能只是
        // 因为 apply 整条链路没跑（假绿）。
        RemoteBlockUpdates.apply(OVERWORLD, NO_DATA_X, NO_DATA_Y, NO_DATA_Z, stoneId());
        RemoteChunkData afterPlace = RemoteChunkStorage.get(OVERWORLD, 0, 0);
        assertNotSame(chunk, afterPlace, "往空区段放石头必须换实例");
        assertTrue(afterPlace.stateAt(NO_DATA_X, NO_DATA_Y, NO_DATA_Z).is(Blocks.STONE),
                "往空区段放石头必须生效");
        assertTrue(afterPlace.sectionHasBlocks(NO_DATA_SECTION_INDEX),
                "放石头后该区段的 nonEmpty 必须变 true");
        assertEquals(1, RemoteBlockUpdates.applied(), "这一条必须计入 applied");
    }

    // ------------------------------------------------------------------
    // 5. 区段里还有别的方块时，破坏一块不得把区段标记清掉
    // ------------------------------------------------------------------

    /**
     * 区段里有 2 块石头时破坏其中 1 块：{@code sectionHasBlocks} 必须仍是 true。
     *
     * <p>这是第 1 条用例的反向对照，防"nonEmpty 直接写成 false"这种过度简化：
     * 那样会让整段有内容的区段被烘焙跳过，门内那一整段地形凭空消失。
     */
    @Test
    void breakingOneOfTwoBlocksKeepsTheSectionPopulated() {
        RemoteChunkData original = chunkWithStonesInBreakSection(
                blockIndex(BREAK_Y, BREAK_X, BREAK_Z), blockIndex(OTHER_Y, OTHER_X, OTHER_Z));
        RemoteChunkStorage.putDecoded(OVERWORLD, original);
        assertTrue(original.stateAt(OTHER_X, OTHER_Y, OTHER_Z).is(Blocks.STONE),
                "夹具自检：第二块石头必须在");

        RemoteBlockUpdates.apply(OVERWORLD, BREAK_X, BREAK_Y, BREAK_Z, airId());

        RemoteChunkData updated = RemoteChunkStorage.get(OVERWORLD, 0, 0);
        assertNotSame(original, updated, "破坏必须换实例");
        assertTrue(updated.stateAt(BREAK_X, BREAK_Y, BREAK_Z).isAir(), "被破坏的那块必须变空气");
        assertTrue(updated.sectionHasBlocks(BREAK_SECTION_INDEX),
                "区段里还有别的方块时 nonEmpty 必须保持 true，否则整段地形会被烘焙跳过");
        assertTrue(updated.stateAt(OTHER_X, OTHER_Y, OTHER_Z).is(Blocks.STONE),
                "同区段的另一块石头不能被连带打掉");
    }

    // ------------------------------------------------------------------
    // 夹具：稀疏区段（手工打包调色板索引）
    // ------------------------------------------------------------------

    /**
     * 区段 {@code Y=0} 整段石头 + 区段 {@code Y=4} 只有 {@code stoneIndices} 这几块石头
     * + 区段 {@code Y=8} 只下发空 {@code block_states}。
     */
    private static RemoteChunkData chunkWithStonesInBreakSection(int... stoneIndices) {
        CompoundTag tag = new CompoundTag();
        ListTag sections = new ListTag();
        sections.add(uniformSection(0, "minecraft:stone"));
        sections.add(sparseSection(4, stoneIndices));
        sections.add(noBlockStatesSection(8));
        tag.put("sections", sections);
        return RemoteChunkData.decode(0, 0, tag);
    }

    /** 区段内方块序号，与原版 {@code PalettedContainer} 的 {@code ((y & 15) << 8) | (z << 4) | x} 一致。 */
    private static int blockIndex(int y, int localX, int localZ) {
        return ((y & 15) << 8) | (localZ << 4) | localX;
    }

    /**
     * 双元素调色板（0 = 空气，1 = 石头）+ 手工打包的 {@code data}：只有 {@code setIndices} 位置是石头。
     *
     * <p>为什么手工打包而不是先 decode 再 {@code withBlockState}：夹具若走被测的生产代码，
     * "区段里只有 1 块石头"这个前置条件本身就会被 {@code withBlockState} 的 nonEmpty 重算
     * 顺带修正，第 1 条用例就变成"自己验证自己"。走 NBT 让前置状态由 {@code decode} 独立算出。
     */
    private static CompoundTag sparseSection(int sectionY, int... setIndices) {
        CompoundTag airEntry = new CompoundTag();
        airEntry.putString("Name", "minecraft:air");
        CompoundTag stoneEntry = new CompoundTag();
        stoneEntry.putString("Name", "minecraft:stone");
        ListTag blockPalette = new ListTag();
        blockPalette.add(airEntry);
        blockPalette.add(stoneEntry);

        // 调色板 2 项 → 位宽 max(4, ceil(log2(2))) = 4，每 long 装 16 个索引，小端顺序。
        final int bits = 4;
        final int perLong = 64 / bits;
        final int blocks = 4096;
        long[] packed = new long[(blocks + perLong - 1) / perLong];
        for (int index : setIndices) {
            packed[index / perLong] |= 1L << ((index % perLong) * bits);
        }

        CompoundTag blockStates = new CompoundTag();
        blockStates.put("palette", blockPalette);
        blockStates.put("data", new LongArrayTag(packed));
        return section(sectionY, blockStates);
    }

    /** 单元素调色板（整段同一种方块）：按原版约定不写 {@code data}。 */
    private static CompoundTag uniformSection(int sectionY, String blockId) {
        CompoundTag paletteEntry = new CompoundTag();
        paletteEntry.putString("Name", blockId);
        ListTag blockPalette = new ListTag();
        blockPalette.add(paletteEntry);
        CompoundTag blockStates = new CompoundTag();
        blockStates.put("palette", blockPalette);
        return section(sectionY, blockStates);
    }

    /** 只下发空 {@code block_states}：数组里全是 null，{@code stateAt} 对外等价空气。 */
    private static CompoundTag noBlockStatesSection(int sectionY) {
        return section(sectionY, new CompoundTag());
    }

    private static CompoundTag section(int sectionY, CompoundTag blockStates) {
        ListTag biomePalette = new ListTag();
        biomePalette.add(StringTag.valueOf("minecraft:plains"));
        CompoundTag biomes = new CompoundTag();
        biomes.put("palette", biomePalette);

        CompoundTag section = new CompoundTag();
        section.putByte("Y", (byte) sectionY);
        section.put("block_states", blockStates);
        section.put("biomes", biomes);
        return section;
    }

    private static ResourceKey<Level> dimension(String id) {
        return ResourceKey.create(Registries.DIMENSION, ResourceLocation.parse(id));
    }
}
