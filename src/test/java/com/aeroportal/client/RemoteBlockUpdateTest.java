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
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 远端区块的<b>单方块增量更新</b>链路：{@link RemoteChunkData#withBlockState}、
 * {@link RemoteChunkStorage#putDecoded}、{@link RemoteBlockUpdates#apply}。
 *
 * <p>这条链路有四个"静默失败"的坑，每个都用一条用例钉住，因为它们都不会抛异常，
 * 只会表现为门内画面和实际方块不一致，极难与"包没到"区分开：
 *
 * <ol>
 *   <li><b>就地改字段</b>：{@link RemoteMeshCache} 的失效判据是对象身份
 *       （{@code existing.source() == chunk}）。就地改 = 数据变了身份没变 = 永不重烘焙。</li>
 *   <li><b>不重算 nonEmpty</b>：烘焙按 {@link RemoteChunkData#sectionHasBlocks} 整段跳过空气。
 *       往全空区段里放方块却不刷新标记，该区段会被当成空气整段跳过。</li>
 *   <li><b>凭空造区块</b>：给未缓存的区块应用方块更新时若顺手建一个 {@link RemoteChunkData}，
 *       造出来的区块没有光照与群系，会画出错误的亮度与染色。</li>
 *   <li><b>幂等包也换实例</b>：重复/重排的方块包若每次都换实例，同一片区域会每帧重烘焙一次。</li>
 * </ol>
 *
 * <p>构造方式沿用同包既有测试：手工最小 NBT（{@code sections} 列表，每项含 {@code Y} 与
 * {@code block_states.palette}，单元素调色板不写 {@code data}），不需要真实 {@code Level}。
 * 所有缓存与计数器都是静态的，因此每条用例前后都清空，避免跨用例串味。
 */
class RemoteBlockUpdateTest {

    private static final ResourceKey<Level> OVERWORLD = dimension("minecraft:overworld");
    private static final ResourceKey<Level> NETHER = dimension("minecraft:the_nether");

    /**
     * 样例区块的区段布局（默认 1.21 主世界：{@code minSectionY = -4}，共 24 段）：
     * 区段 {@code Y=0}（世界 y 0..15）整段石头，区段 {@code Y=4}（世界 y 64..79）整段空气。
     * 于是 y=70 → 区段序号 8，y=10 → 区段序号 4，两条用例天然落在不同区段。
     */
    private static final int AIR_SECTION_INDEX = 8;
    private static final int GROUND_SECTION_INDEX = 4;

    @BeforeAll
    static void bootstrap() {
        // 调色板条目要经 BuiltInRegistries.BLOCK 还原成 BlockState，先按既有测试的做法引导一次。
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

    /** RemoteChunkStorage / RemoteBlockUpdates 都是静态单例，用例之间必须互不污染。 */
    private static void resetSharedState() {
        RemoteChunkStorage.clear();
        RemoteBlockUpdates.reset();
    }

    // ------------------------------------------------------------------
    // 1. 新实例语义（网格重烘焙的前提）
    // ------------------------------------------------------------------

    /**
     * {@code withBlockState} 必须产出<b>新实例</b>且不动原实例。
     *
     * <p>这是整条链路的基石：{@link RemoteMeshCache#meshFor} 用 {@code existing.source() == chunk}
     * 判断"数据没变"，所以只有换实例才能让门内那片地形重烘焙。若改成就地改字段，
     * 断言 {@code assertNotSame} 会先炸；即使侥幸通过，{@code original} 的状态也会被污染。
     */
    @Test
    void withBlockStateReturnsNewInstanceAndLeavesOriginalUntouched() {
        RemoteChunkData original = sampleChunk(0, 0);

        RemoteChunkData updated = original.withBlockState(3, 70, 5, Blocks.STONE.defaultBlockState());

        assertNotSame(original, updated, "必须返回新实例，否则 RemoteMeshCache 的身份判据永不失效");
        assertTrue(original.stateAt(3, 70, 5).isAir(), "原实例在该坐标必须仍是旧状态（空气）");
        assertTrue(updated.stateAt(3, 70, 5).is(Blocks.STONE), "新实例在该坐标必须是新状态（石头）");

        // 身份之外的定位信息必须原样继承，否则写回缓存会落到错的槽位。
        assertEquals(original.chunkX(), updated.chunkX(), "chunkX 必须继承");
        assertEquals(original.chunkZ(), updated.chunkZ(), "chunkZ 必须继承");
        assertEquals(original.sectionCount(), updated.sectionCount(), "区段数量必须继承");
        assertEquals(original.sectionBaseY(AIR_SECTION_INDEX), updated.sectionBaseY(AIR_SECTION_INDEX),
                "区段高度映射必须继承");
    }

    // ------------------------------------------------------------------
    // 2. 只动目标区段
    // ------------------------------------------------------------------

    /**
     * 改 y=70 的方块不能碰到 y=10 所在的那个区段（拷贝构造器是浅拷贝，未改区段数组与原实例共享）。
     *
     * <p>同时钉住"只改一个方块"：目标区段里除该坐标外必须一格未动。
     */
    @Test
    void untouchedSectionsStayIdenticalToTheOriginal() {
        RemoteChunkData original = sampleChunk(0, 0);

        RemoteChunkData updated = original.withBlockState(3, 70, 5, Blocks.STONE.defaultBlockState());

        // y=10 属于区段序号 4（基高 0），y=70 属于序号 8（基高 64）：不是同一段。
        assertEquals(0, original.sectionBaseY(GROUND_SECTION_INDEX), "区段序号 4 的起始世界 Y 必须是 0");
        assertEquals(64, original.sectionBaseY(AIR_SECTION_INDEX), "区段序号 8 的起始世界 Y 必须是 64");
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                assertEquals(original.stateAt(x, 10, z), updated.stateAt(x, 10, z),
                        "y=10 在另一个区段，不该被这次改动碰到（x=" + x + ", z=" + z + "）");
            }
        }
        assertTrue(updated.stateAt(8, 10, 9).is(Blocks.STONE), "相邻区段整段仍是石头");
        assertTrue(updated.stateAt(8, 79, 9).is(Blocks.AIR), "相邻区段边缘也不受影响");

        // 目标区段（y 64..79）里只应多出这一块石头。
        int nonAir = 0;
        for (int y = 64; y < 80; y++) {
            for (int x = 0; x < 16; x++) {
                for (int z = 0; z < 16; z++) {
                    if (!updated.stateAt(x, y, z).isAir()) {
                        nonAir++;
                    }
                }
            }
        }
        assertEquals(1, nonAir, "增量更新只改一个方块，不能连带改整段");
    }

    // ------------------------------------------------------------------
    // 3. nonEmpty 重算（"烘焙整段跳过该区段"这个已知坑）
    // ------------------------------------------------------------------

    /**
     * 往原本全空气的区段里放一块石头，{@code sectionHasBlocks} 必须从 false 变 true。
     *
     * <p>{@code RemoteChunkMesh.bake} 把 {@code chunk::sectionHasBlocks} 当 {@code IntPredicate}
     * 传入，false 的区段被整段跳过。标记不刷新时的表现是"改了方块，门里什么都没变"。
     *
     * <p>反向也必须成立：打掉该区段最后一块非空气方块后标记要回落为 false，
     * 否则整段空气会一直被当作有内容去烘焙（白烧 CPU）。
     */
    @Test
    void nonEmptyIsRecomputedForTheTouchedSection() {
        RemoteChunkData original = sampleChunk(0, 0);
        assertFalse(original.sectionHasBlocks(AIR_SECTION_INDEX),
                "样例布局自检：区段 Y=4 必须是整段空气");

        RemoteChunkData updated = original.withBlockState(3, 70, 5, Blocks.STONE.defaultBlockState());
        assertTrue(updated.sectionHasBlocks(AIR_SECTION_INDEX),
                "增量更新后必须重算 nonEmpty，否则烘焙会整段跳过该区段");

        assertFalse(original.sectionHasBlocks(AIR_SECTION_INDEX), "原实例的标记不能被连带修改");

        // 反向：把刚放进去的那块打掉，区段回到全空气。
        RemoteChunkData emptied = updated.withBlockState(3, 70, 5, Blocks.AIR.defaultBlockState());
        assertNotSame(updated, emptied, "状态确实变了，仍然要换实例");
        assertFalse(emptied.sectionHasBlocks(AIR_SECTION_INDEX),
                "打掉最后一块非空气方块后 nonEmpty 必须回落为 false");
        assertTrue(emptied.sectionHasBlocks(GROUND_SECTION_INDEX), "其它区段的标记不受影响");
    }

    // ------------------------------------------------------------------
    // 4. 越界坐标
    // ------------------------------------------------------------------

    /**
     * 越界坐标一律返回 {@code this}：不抛异常、不造新实例。
     *
     * <p>远端包的内容由服务端决定，客户端不能因为一个坏坐标就崩掉整帧；
     * 而"返回新实例"会让缓存无谓地换实例并重烘焙。
     */
    @Test
    void outOfBoundsCoordinatesReturnThisWithoutThrowing() {
        RemoteChunkData chunk = sampleChunk(0, 0);
        BlockState stone = Blocks.STONE.defaultBlockState();

        assertSame(chunk, chunk.withBlockState(-1, 70, 5, stone), "localX = -1");
        assertSame(chunk, chunk.withBlockState(16, 70, 5, stone), "localX = 16");
        assertSame(chunk, chunk.withBlockState(3, 70, -1, stone), "localZ = -1");
        assertSame(chunk, chunk.withBlockState(3, 70, 16, stone), "localZ = 16");
        assertSame(chunk, chunk.withBlockState(3, 10000, 5, stone), "y 高于维度顶部");
        assertSame(chunk, chunk.withBlockState(3, -10000, 5, stone), "y 低于维度底部");
        assertSame(chunk, chunk.withBlockState(3, 70, 5, null), "null 状态");

        // 边界上的合法坐标必须照常生效（别把范围检查写成 off-by-one）。
        assertNotSame(chunk, chunk.withBlockState(0, 70, 0, stone), "(0, 70, 0) 是合法局部坐标");
        assertNotSame(chunk, chunk.withBlockState(15, 70, 15, stone), "(15, 70, 15) 是合法局部坐标");
    }

    // ------------------------------------------------------------------
    // 5. 幂等
    // ------------------------------------------------------------------

    /**
     * 写入与该坐标当前完全相同的状态时返回 {@code this}。
     *
     * <p>网络重排或重复下发很常见。若这里换实例，{@code putDecoded} 就会换缓存槽位、
     * 自增 revision、并让 {@link RemoteMeshCache} 重烘焙——每帧一次，代价是整片地形。
     */
    @Test
    void writingTheSameStateReturnsThis() {
        RemoteChunkData chunk = sampleChunk(0, 0);

        assertSame(chunk, chunk.withBlockState(0, 10, 0, Blocks.STONE.defaultBlockState()),
                "写回与当前相同的石头（实心区段）");
        assertSame(chunk, chunk.withBlockState(7, 70, 9, Blocks.AIR.defaultBlockState()),
                "写回与当前相同的空气（空区段）");

        // 幂等只针对"同状态"：换一种状态仍必须换实例，否则真实改动会被吃掉。
        assertNotSame(chunk, chunk.withBlockState(0, 10, 0, Blocks.DIRT.defaultBlockState()),
                "状态不同时必须换实例");
    }

    // ------------------------------------------------------------------
    // 6. putDecoded / get 往返
    // ------------------------------------------------------------------

    /**
     * {@code putDecoded} 存进去的是<b>同一个实例</b>，且键取自实例自身的区块坐标。
     *
     * <p>用负区块坐标顺带压一下 {@code ((long) chunkX << 32) ^ (chunkZ & 0xFFFFFFFFL)} 这个键公式。
     */
    @Test
    void putDecodedStoresTheExactInstanceUnderItsOwnChunkCoordinates() {
        RemoteChunkData data = sampleChunk(-3, 7);

        RemoteChunkStorage.putDecoded(OVERWORLD, data);

        assertSame(data, RemoteChunkStorage.get(OVERWORLD, -3, 7), "必须取回同一个实例（身份即数据）");
        assertEquals(1, RemoteChunkStorage.size(OVERWORLD), "该维度应有且仅有 1 个区块");
        assertEquals(1, RemoteChunkStorage.size(), "全局总数也应为 1");
        assertNull(RemoteChunkStorage.get(OVERWORLD, 3, 7), "键不能把 -3 和 3 混为一谈");
        assertNull(RemoteChunkStorage.get(OVERWORLD, -3, -7), "键不能把 7 和 -7 混为一谈");
    }

    // ------------------------------------------------------------------
    // 7. 维度隔离
    // ------------------------------------------------------------------

    /**
     * 同坐标在两个维度各放一份，互不覆盖；{@code clearRegion} 只清指定的那个维度。
     *
     * <p>主视角与出口维度常常是同一组区块坐标（比如门就开在 x=4 附近），
     * 维度不隔离的表现是"清掉一扇门的缓存，另一维度的地形跟着消失"。
     */
    @Test
    void dimensionsAreIsolatedAndClearRegionTouchesOnlyOne() {
        RemoteChunkData overworldChunk = sampleChunk(4, -3, "minecraft:stone");
        RemoteChunkData netherChunk = sampleChunk(4, -3, "minecraft:dirt");

        RemoteChunkStorage.putDecoded(OVERWORLD, overworldChunk);
        RemoteChunkStorage.putDecoded(NETHER, netherChunk);

        assertSame(overworldChunk, RemoteChunkStorage.get(OVERWORLD, 4, -3), "主世界必须是自己的那份");
        assertSame(netherChunk, RemoteChunkStorage.get(NETHER, 4, -3), "下界必须是自己的那份");
        assertTrue(RemoteChunkStorage.get(OVERWORLD, 4, -3).stateAt(0, 10, 0).is(Blocks.STONE));
        assertTrue(RemoteChunkStorage.get(NETHER, 4, -3).stateAt(0, 10, 0).is(Blocks.DIRT));
        assertEquals(1, RemoteChunkStorage.size(OVERWORLD));
        assertEquals(1, RemoteChunkStorage.size(NETHER));

        assertEquals(1, RemoteChunkStorage.clearRegion(OVERWORLD, 4, -3, 0), "半径 0 只清这一个区块");

        assertNull(RemoteChunkStorage.get(OVERWORLD, 4, -3), "主世界这份应被清掉");
        assertSame(netherChunk, RemoteChunkStorage.get(NETHER, 4, -3), "下界那份必须还在");
        assertEquals(0, RemoteChunkStorage.size(OVERWORLD));
        assertEquals(1, RemoteChunkStorage.size(NETHER));
    }

    // ------------------------------------------------------------------
    // 8. apply 的脏标记语义
    // ------------------------------------------------------------------

    /**
     * {@code apply} 必须让缓存里的实例<b>换成新身份</b>（网格才会重烘焙），
     * 并且该坐标的状态、{@code applied()} 计数、{@code revision()} 都要跟上。
     *
     * <p>三条断言分别防：就地改（身份不变 → 画面停在改动前）、改了方块但缓存没换、
     * 以及"改了但渲染侧看不到"（revision 是渲染侧的粗粒度失效信号）。
     */
    @Test
    void applyReplacesTheCachedInstanceSoTheMeshRebakes() {
        RemoteChunkData original = sampleChunk(0, 0);
        RemoteChunkStorage.putDecoded(OVERWORLD, original);
        long revisionBefore = RemoteChunkStorage.revision();

        RemoteBlockUpdates.apply(OVERWORLD, 3, 70, 5, Block.getId(Blocks.STONE.defaultBlockState()));

        RemoteChunkData updated = RemoteChunkStorage.get(OVERWORLD, 0, 0);
        assertNotNull(updated, "区块本来就在缓存里，更新后不能丢");
        assertNotSame(original, updated, "身份必须变化，否则 RemoteMeshCache 永不重烘焙");
        assertTrue(updated.stateAt(3, 70, 5).is(Blocks.STONE), "该坐标必须已经是石头");
        assertTrue(original.stateAt(3, 70, 5).isAir(), "旧实例必须保持旧状态（不能被就地改）");
        assertEquals(1, RemoteChunkStorage.size(OVERWORLD), "不能多造一个区块");
        assertEquals(1, RemoteBlockUpdates.applied(), "applied() 必须自增");
        assertTrue(RemoteChunkStorage.revision() > revisionBefore, "写回缓存必须自增 revision");
        assertTrue(updated.sectionHasBlocks(AIR_SECTION_INDEX),
                "经由 apply 的路径同样要刷新 nonEmpty");
    }

    /**
     * 重复应用同一条更新包：第二次起必须是纯空操作，不得换实例、不得计数。
     *
     * <p>这是"幂等"在链路层的样子——服务端可能因为区块重发/客户端重连把同一批方块再推一遍。
     */
    @Test
    void applyingTheSameUpdateTwiceDoesNotRebakeAgain() {
        RemoteChunkStorage.putDecoded(OVERWORLD, sampleChunk(0, 0));
        int stoneId = Block.getId(Blocks.STONE.defaultBlockState());

        RemoteBlockUpdates.apply(OVERWORLD, 3, 70, 5, stoneId);
        RemoteChunkData afterFirst = RemoteChunkStorage.get(OVERWORLD, 0, 0);
        long revisionAfterFirst = RemoteChunkStorage.revision();

        RemoteBlockUpdates.apply(OVERWORLD, 3, 70, 5, stoneId);

        assertSame(afterFirst, RemoteChunkStorage.get(OVERWORLD, 0, 0),
                "重复包不得换实例（换实例 = 白白重烘焙）");
        assertEquals(revisionAfterFirst, RemoteChunkStorage.revision(), "重复包不得自增 revision");
        assertEquals(1, RemoteBlockUpdates.applied(), "重复包不得计入 applied");
    }

    // ------------------------------------------------------------------
    // 9. 未缓存区块是空操作
    // ------------------------------------------------------------------

    /**
     * 缓存里没有这个区块时 {@code apply} 什么都不做。
     *
     * <p>远端缓存是"玩家正透过某扇门看到的出口区域"。收到不在其中的更新说明订阅已结束
     * （玩家走开 / 门被清除）或包比区块先到——这两种情况都不该凭空造区块：造出来的区块
     * 没有光照与群系，会画出错误的亮度与染色，而且它会一直留在缓存里直到被卸载。
     */
    @Test
    void applyOnAnUncachedChunkIsANoOp() {
        RemoteBlockUpdates.apply(OVERWORLD, 3, 70, 5, Block.getId(Blocks.STONE.defaultBlockState()));

        assertEquals(0, RemoteChunkStorage.size(), "不得凭空造区块");
        assertNull(RemoteChunkStorage.get(OVERWORLD, 0, 0), "该区块坐标必须仍然是空的");
        assertEquals(0, RemoteChunkStorage.size(OVERWORLD));
        assertEquals(0, RemoteBlockUpdates.applied(), "空操作不能计入 applied");
    }

    /**
     * 负世界坐标必须按 floor 折算区块与局部坐标（{@code x >> 4} / {@code x & 15}）。
     *
     * <p>写成 {@code x / 16} 或 {@code x % 16} 时，x=-1 会被算成区块 0、局部 -1，
     * 于是这条更新要么落到隔壁区块，要么被范围检查静默丢弃。
     */
    @Test
    void applyMapsNegativeWorldCoordinatesWithFloorSemantics() {
        RemoteChunkData original = sampleChunk(-1, -2);
        RemoteChunkStorage.putDecoded(OVERWORLD, original);

        // 世界坐标 (-1, 70, -17) → 区块 (-1, -2)，局部 (15, 70, 15)
        RemoteBlockUpdates.apply(OVERWORLD, -1, 70, -17, Block.getId(Blocks.STONE.defaultBlockState()));

        RemoteChunkData updated = RemoteChunkStorage.get(OVERWORLD, -1, -2);
        assertNotNull(updated, "区块 (-1, -2) 本来就在缓存里");
        assertNotSame(original, updated, "负坐标同样要换实例");
        assertTrue(updated.stateAt(15, 70, 15).is(Blocks.STONE),
                "(-1, 70, -17) 必须落到区块 (-1, -2) 的局部 (15, 15)");
        assertEquals(1, RemoteBlockUpdates.applied());
    }

    /**
     * 空维度 / 空数据 / 空维度参数一律忽略，绝不入缓存。
     *
     * <p>包解码失败时上游可能传 null；这里若放行，缓存里会出现键为 null 的槽位，
     * 或者一个坐标正确的空区块。
     */
    @Test
    void nullArgumentsAreIgnored() {
        RemoteChunkStorage.putDecoded(null, sampleChunk(0, 0));
        RemoteChunkStorage.putDecoded(OVERWORLD, null);
        assertEquals(0, RemoteChunkStorage.size(), "空维度/空数据都不得入缓存");

        RemoteBlockUpdates.apply(null, 0, 70, 0, Block.getId(Blocks.STONE.defaultBlockState()));
        assertEquals(0, RemoteChunkStorage.size(), "空维度不得造区块");
        assertEquals(0, RemoteBlockUpdates.applied());
    }

    // ------------------------------------------------------------------
    // 10. revision 单调递增
    // ------------------------------------------------------------------

    /**
     * {@code revision()} 在 {@code putDecoded} 前后必须递增（同坐标覆写也算）。
     *
     * <p>它同时是渲染侧的粗粒度失效信号（地形桥、维度状态重算）；漏掉自增会让
     * 某些依赖 revision 的路径看不到这次改动，而按身份失效的网格缓存却已经更新——
     * 两者不一致时的表现是"地形变了但亮度/群系/地形桥还是旧的"。
     */
    @Test
    void putDecodedBumpsTheRevisionMonotonically() {
        long before = RemoteChunkStorage.revision();

        RemoteChunkStorage.putDecoded(OVERWORLD, sampleChunk(0, 0));
        long afterFirst = RemoteChunkStorage.revision();
        assertTrue(afterFirst > before, "putDecoded 必须自增 revision（当前 " + before + " → " + afterFirst + "）");

        // 同坐标覆写同样是一次内容变化，必须继续递增。
        RemoteChunkStorage.putDecoded(OVERWORLD, sampleChunk(0, 0));
        long afterOverwrite = RemoteChunkStorage.revision();
        assertTrue(afterOverwrite > afterFirst,
                "同坐标覆写也要自增 revision（当前 " + afterFirst + " → " + afterOverwrite + "）");

        // 另一维度也要推进同一个计数器。
        RemoteChunkStorage.putDecoded(NETHER, sampleChunk(0, 0));
        assertTrue(RemoteChunkStorage.revision() > afterOverwrite, "换维度写入同样要自增");
    }

    @Test
    void snapshotIsReadOnlySharedAndInvalidatedOnlyInTheWrittenDimension() {
        var first = sampleChunk(0, -2);
        RemoteChunkStorage.putDecoded(OVERWORLD, first);
        var view = RemoteChunkStorage.snapshot(OVERWORLD);
        assertSame(view, RemoteChunkStorage.snapshot(OVERWORLD));
        assertThrows(UnsupportedOperationException.class, view::clear);
        RemoteChunkStorage.putDecoded(NETHER, sampleChunk(0, -2));
        assertSame(view, RemoteChunkStorage.snapshot(OVERWORLD));
        var replacement = sampleChunk(0, -2, "minecraft:diamond_block");
        RemoteChunkStorage.putDecoded(OVERWORLD, replacement);
        var key = RemoteChunkStorage.chunkKey(0, -2);
        assertSame(first, view.get(key));
        assertSame(replacement, RemoteChunkStorage.snapshot(OVERWORLD).get(key));
    }

    @Test
    void snapshotsCannotResurrectRemovedChunksOrPreviousWorlds() {
        RemoteChunkStorage.putDecoded(OVERWORLD, sampleChunk(2, 3));
        RemoteChunkStorage.putDecoded(OVERWORLD, sampleChunk(3, 3));
        var original = RemoteChunkStorage.snapshot(OVERWORLD);
        assertEquals(0, RemoteChunkStorage.clearRegion(OVERWORLD, 8, 8, 0));
        assertSame(original, RemoteChunkStorage.snapshot(OVERWORLD));
        long kept = RemoteChunkStorage.chunkKey(2, 3);
        assertEquals(1, RemoteChunkStorage.clearExcept(OVERWORLD, java.util.Set.of(kept)));
        assertEquals(java.util.Set.of(kept), RemoteChunkStorage.snapshot(OVERWORLD).keySet());
        assertEquals(1, RemoteChunkStorage.clearRegion(OVERWORLD, 2, 3, 0));
        assertTrue(RemoteChunkStorage.snapshot(OVERWORLD).isEmpty());
        assertEquals(2, original.size());
        RemoteChunkStorage.putDecoded(OVERWORLD, sampleChunk(2, 3));
        assertEquals(1, RemoteChunkStorage.snapshot(OVERWORLD).size());
        RemoteChunkStorage.clear();
        assertTrue(RemoteChunkStorage.snapshot(OVERWORLD).isEmpty());
    }

    // ------------------------------------------------------------------
    // 样例区块构造
    // ------------------------------------------------------------------

    private static RemoteChunkData sampleChunk(int chunkX, int chunkZ) {
        return sampleChunk(chunkX, chunkZ, "minecraft:stone");
    }

    /**
     * 最小可用区块 NBT：区段 {@code Y=0} 整段 {@code groundBlock}，区段 {@code Y=4} 整段空气。
     *
     * <p>单元素调色板按原版约定不写 {@code data}，{@code decodeStates} 会把整段填成该方块；
     * 这正好给出一条"实心区段 + 全空区段"并存、且不依赖真实 {@code Level} 的样例。
     */
    private static RemoteChunkData sampleChunk(int chunkX, int chunkZ, String groundBlock) {
        CompoundTag tag = new CompoundTag();
        ListTag sections = new ListTag();
        sections.add(uniformSection(0, groundBlock));
        sections.add(uniformSection(4, "minecraft:air"));
        tag.put("sections", sections);
        return RemoteChunkData.decode(chunkX, chunkZ, tag);
    }

    private static CompoundTag uniformSection(int sectionY, String blockId) {
        CompoundTag paletteEntry = new CompoundTag();
        paletteEntry.putString("Name", blockId);
        ListTag blockPalette = new ListTag();
        blockPalette.add(paletteEntry);
        CompoundTag blockStates = new CompoundTag();
        blockStates.put("palette", blockPalette);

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
