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

/**
 * 远端方块更新的<b>待补（pending）与重放</b>链路：{@link RemoteBlockUpdates#apply} 在区块尚未到达时
 * 把更新放进有界待补表，等 {@link RemoteChunkStorage#put} 落缓存后由
 * {@link RemoteBlockUpdates#onChunkArrived} 补上。
 *
 * <p><b>为什么这条链路必须单独钉住：</b>方块更新是一个 5 字段的小包，区块是几十 KB 的 NBT，
 * 两者走同一条连接但后者要过压缩与分片，所以"更新比区块先到"是常态而不是异常。旧实现在这种
 * 情况下直接丢弃，那块方块就停在改动前，直到服务端把整块重发（可能几分钟，甚至要等玩家重新
 * 走到门口）——表现为"透过门看到的地形和实际不一致"，且不会抛任何异常，极难与"包没到"区分。
 *
 * <p>待补表同时有四个容易写坏的约束，每个都用一条用例钉住：
 * <ol>
 *   <li><b>不能静默丢弃</b>：未缓存区块的更新必须进待补表（{@code pendingCount()} 可观测）。</li>
 *   <li><b>重放后必须清账</b>：区块到达后待补条数归零、该坐标真的变成新状态、{@code applied()} 自增。</li>
 *   <li><b>重放不得二次入队</b>：否则「到达 → 卸载 → 到达」会让同一批更新在表里无限循环。
 *       这条用"区块其实没到也调一次 {@code onChunkArrived}"来压。</li>
 *   <li><b>有界</b>：订阅结束（玩家走开 / 门被清除）后仍有在途更新，它们的区块永远不会到达；
 *       没有上限就是永久内存增长。</li>
 * </ol>
 *
 * <p>与同包既有测试的分工：{@link RemoteBlockUpdateTest} 覆盖"区块已在缓存里"的放置方向
 * （新实例语义、幂等、越界、维度隔离），{@link RemoteBlockBreakUpdateTest} 覆盖破坏方向；
 * 这里只补"区块还没到"这一条路径，不重复它们已覆盖的断言。
 *
 * <p>构造方式沿用同包既有测试：手工最小 NBT（{@code sections} 列表，每项含 {@code Y} 与
 * {@code block_states.palette}，单元素调色板不写 {@code data}），不需要真实 {@code Level}。
 * 本类是纯 JUnit 单测，<b>不是</b> GameTest：不需要模板、batch 或服务端 tick。
 * 待补表、缓存与计数器都是静态单例，因此每条用例前后都清空。
 */
class RemoteBlockUpdateReplayTest {

    private static final ResourceKey<Level> OVERWORLD = dimension("minecraft:overworld");
    private static final ResourceKey<Level> NETHER = dimension("minecraft:the_nether");

    /**
     * 样例区块的区段布局（默认 1.21 主世界：{@code minSectionY = -4}，共 24 段）：
     * 区段 {@code Y=0}（世界 y 0..15）整段石头作对照，区段 {@code Y=4}（世界 y 64..79）整段空气。
     * 于是 y=70 → 区段序号 8，y=10 → 区段序号 4。
     */
    private static final int AIR_SECTION_INDEX = 8;
    private static final int GROUND_SECTION_INDEX = 4;

    /** 待补更新的落点：区块 (0, 0) 内局部 (3, 70, 5)。 */
    private static final int LOCAL_X = 3;
    private static final int WORLD_Y = 70;
    private static final int LOCAL_Z = 5;

    /**
     * 方块状态 id 必须<b>按需</b>求值，不能做成 static final：类初始化早于 {@code @BeforeAll}，
     * 那时 {@code BuiltInRegistries.BLOCK} 还是空的，{@code Block.getId} 会拿到 -1，
     * 于是 {@link Block#stateById} 解出来是一个未注册状态——断言会以极难定位的方式失败。
     */
    private static int stoneId() {
        return Block.getId(Blocks.STONE.defaultBlockState());
    }

    private static int dirtId() {
        return Block.getId(Blocks.DIRT.defaultBlockState());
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

    /**
     * 远端区块缓存、待补表、维度状态与网格缓存都是静态单例，用例之间必须互不污染。
     *
     * <p>维度状态也要清：{@code RemoteChunkStorage.put} 会按它决定区段高度范围，
     * 残留一份别的 {@code minBuildHeight} 会让同一个世界 y 落到不同区段序号。
     */
    private static void resetSharedState() {
        RemoteChunkStorage.clear();
        RemoteBlockUpdates.reset();
        RemoteDimensionStateCache.clear();
        RemoteMeshCache.clear();
    }

    // ------------------------------------------------------------------
    // 1. 区块未到：进待补表，而不是静默丢弃
    // ------------------------------------------------------------------

    /**
     * 给<b>不在缓存里</b>的区块应用方块更新：{@code applied()} 不增，{@code pendingCount()} 为 1。
     *
     * <p>旧实现这里是纯空操作（"收到不在缓存里的更新说明订阅结束或包比区块先到"，一律丢）。
     * 后半句恰恰是常态，丢弃的代价是那块方块停在改动前，直到整区块重发。
     *
     * <p>同时钉住"待补 ≠ 凭空造区块"：待补表里只有一条更新，缓存里必须仍然一个区块都没有。
     * 造出来的区块缺光照与群系，会画出错误的亮度与染色，而且会一直留在缓存里。
     */
    @Test
    void applyToAnUncachedChunkIsQueuedInsteadOfDropped() {
        RemoteBlockUpdates.apply(OVERWORLD, LOCAL_X, WORLD_Y, LOCAL_Z, stoneId());

        assertEquals(1, RemoteBlockUpdates.pendingCount(),
                "区块不在缓存里时更新必须进待补表；为 0 说明又被静默丢弃了");
        assertEquals(0, RemoteBlockUpdates.applied(), "还没写进任何区块，不能计入 applied");
        assertEquals(0, RemoteChunkStorage.size(), "待补不等于凭空造区块");
        assertNull(RemoteChunkStorage.get(OVERWORLD, 0, 0), "缓存里不能出现这个区块坐标");

        // 空维度参数一律忽略，也不能进待补表（否则键里会出现 null 维度）。
        RemoteBlockUpdates.apply(null, LOCAL_X, WORLD_Y, LOCAL_Z, stoneId());
        assertEquals(1, RemoteBlockUpdates.pendingCount(), "空维度不得入待补表");
    }

    // ------------------------------------------------------------------
    // 2. 区块到达：重放并清账
    // ------------------------------------------------------------------

    /**
     * 区块走真实入口 {@link RemoteChunkStorage#put} 落缓存后调用 {@code onChunkArrived}：
     * 待补条数归零、该坐标变成更新的值、{@code applied()} 自增、缓存里换实例。
     *
     * <p>为什么必须换实例：{@link RemoteMeshCache} 的失效判据是对象身份
     * （{@code existing.source() == chunk}）。重放若就地改字段，数据变了身份没变，
     * 门内那片地形会一直停在改动前那一帧——和"更新被丢弃"的表现一模一样。
     */
    @Test
    void chunkArrivalReplaysThePendingUpdate() {
        RemoteBlockUpdates.apply(OVERWORLD, LOCAL_X, WORLD_Y, LOCAL_Z, stoneId());
        assertEquals(1, RemoteBlockUpdates.pendingCount(), "前置自检：这条更新必须已经在待补表里");

        RemoteChunkStorage.put(OVERWORLD, 0, 0, sampleChunkTag());
        RemoteChunkData arrived = RemoteChunkStorage.get(OVERWORLD, 0, 0);
        assertNotNull(arrived, "区块必须已经落缓存（put 走的是真实的解码入口）");
        assertTrue(arrived.stateAt(LOCAL_X, WORLD_Y, LOCAL_Z).isAir(),
                "夹具自检：刚到货的区块在该坐标必须是空气，否则下面的断言无法证明重放生效");

        long revisionBefore = RemoteChunkStorage.revision();
        RemoteBlockUpdates.onChunkArrived(OVERWORLD, 0, 0);

        assertEquals(0, RemoteBlockUpdates.pendingCount(), "重放之后待补表必须清账");
        assertEquals(1, RemoteBlockUpdates.applied(), "重放必须计入 applied");
        RemoteChunkData replayed = RemoteChunkStorage.get(OVERWORLD, 0, 0);
        assertNotNull(replayed, "重放不能把区块弄丢");
        assertNotSame(arrived, replayed,
                "重放必须换实例，否则 RemoteMeshCache 的身份判据永不失效");
        assertTrue(replayed.stateAt(LOCAL_X, WORLD_Y, LOCAL_Z).is(Blocks.STONE),
                "重放必须把该坐标写成更新里的状态");
        assertTrue(replayed.sectionHasBlocks(AIR_SECTION_INDEX),
                "重放走的是同一条 withBlockState 路径，nonEmpty 必须跟着刷新");
        assertTrue(replayed.sectionHasBlocks(GROUND_SECTION_INDEX), "对照区段不受影响");
        assertTrue(RemoteChunkStorage.revision() > revisionBefore, "写回缓存必须自增 revision");
        assertEquals(1, RemoteChunkStorage.size(OVERWORLD), "重放不得多造区块");
    }

    // ------------------------------------------------------------------
    // 3. 重复通知同一片区块：纯空操作，且不二次入队
    // ------------------------------------------------------------------

    /**
     * 同一片区块再通知一次 {@code onChunkArrived}：待补条数仍为 0、{@code applied()} 不再增长、
     * revision 不推进、不抛异常。
     *
     * <p>{@code PortalChunkPayload} 的重发（票据续期、客户端重连、同一区块被两扇门同时订阅）
     * 都会让这个入口被重复调用。若它把"没命中"的更新重新入队，
     * 「到达 → 卸载 → 到达」就会让同一批更新在表里无限循环，永远清不掉。
     */
    @Test
    void repeatedChunkArrivalIsANoOpAndDoesNotRequeue() {
        RemoteBlockUpdates.apply(OVERWORLD, LOCAL_X, WORLD_Y, LOCAL_Z, stoneId());
        RemoteChunkStorage.put(OVERWORLD, 0, 0, sampleChunkTag());
        RemoteBlockUpdates.onChunkArrived(OVERWORLD, 0, 0);

        RemoteChunkData afterFirstReplay = RemoteChunkStorage.get(OVERWORLD, 0, 0);
        long revisionAfterFirst = RemoteChunkStorage.revision();
        assertEquals(1, RemoteBlockUpdates.applied(), "前置自检：第一次到达必须已经重放");

        RemoteBlockUpdates.onChunkArrived(OVERWORLD, 0, 0);
        RemoteBlockUpdates.onChunkArrived(OVERWORLD, 0, 0);

        assertEquals(0, RemoteBlockUpdates.pendingCount(), "重复到达不得把更新重新入队");
        assertEquals(1, RemoteBlockUpdates.applied(), "重复到达不得重复计入 applied");
        assertEquals(revisionAfterFirst, RemoteChunkStorage.revision(),
                "重复到达不得自增 revision（自增 = 白白重烘焙整片地形）");
        assertSame(afterFirstReplay, RemoteChunkStorage.get(OVERWORLD, 0, 0),
                "重复到达不得换实例");
    }

    // ------------------------------------------------------------------
    // 4. 有界性
    // ------------------------------------------------------------------

    /**
     * 连续给不同的未缓存区块灌更新、超过上限后，{@code pendingCount()} 必须停在上限之内。
     *
     * <p>为什么必须有上限：订阅结束（玩家走开 / 门被清除）之后服务端可能还有一批在途更新，
     * 它们的区块永远不会到达。没有上限时这些条目会永久占住内存。
     *
     * <p>淘汰方向也要钉住：丢的必须是"最久没被更新的"，<b>刚改的那片核心视野必须留下</b>——
     * 否则表现成"越靠近门口的地形越不更新"。这里用"最后入队的那片区块到达后仍能重放"来验证。
     */
    @Test
    void pendingTableStaysBounded() {
        int overflow = RemoteBlockUpdates.MAX_PENDING + 256;
        for (int i = 0; i < overflow; i++) {
            // 每个 i 落在不同的区块：chunkX = i，区块内局部 (0, 70, 0)。
            RemoteBlockUpdates.apply(OVERWORLD, i * 16, WORLD_Y, 0, stoneId());
        }

        int pending = RemoteBlockUpdates.pendingCount();
        assertTrue(pending <= RemoteBlockUpdates.MAX_PENDING,
                "待补条数必须被上限兜住，当前 " + pending + " > " + RemoteBlockUpdates.MAX_PENDING
                        + "（不设上限 = 订阅结束后永久内存增长）");
        assertTrue(pending > 0, "淘汰不能把整张表清空（当前 " + pending + "）");
        assertEquals(0, RemoteChunkStorage.size(), "待补更新再多也不得凭空造区块");
        assertEquals(0, RemoteBlockUpdates.applied(), "还没重放，applied 必须仍是 0");

        // 最新入队的那片区块必须还在待补表里：淘汰按"最旧优先"，不能连带丢掉刚改的。
        int newestChunkX = overflow - 1;
        RemoteChunkStorage.put(OVERWORLD, newestChunkX, 0, sampleChunkTag());
        RemoteBlockUpdates.onChunkArrived(OVERWORLD, newestChunkX, 0);

        assertEquals(1, RemoteBlockUpdates.applied(),
                "最后入队的那条更新必须仍被重放（淘汰方向写反了就会丢刚改的方块）");
        assertTrue(RemoteChunkStorage.get(OVERWORLD, newestChunkX, 0).stateAt(0, WORLD_Y, 0).is(Blocks.STONE),
                "最新区块里的更新必须真的写进去了");
        assertEquals(pending - 1, RemoteBlockUpdates.pendingCount(),
                "重放一条只减少一条，不能顺手清掉别人的待补");
    }

    // ------------------------------------------------------------------
    // 5. reset 清空待补表
    // ------------------------------------------------------------------

    /**
     * {@link RemoteBlockUpdates#reset()} 必须把待补表与计数器一起清掉。
     *
     * <p>它在客户端每次连接/断开时调用（见 {@code CrossPortalClientLifecycle}），目的是避免跨会话
     * 串数。只清计数不清表时，下一个会话的区块一到就会把上一个会话的方块状态重放进来——
     * 那是另一个世界的数据，表现成"刚进门就看到一片不属于这里的地形"。
     */
    @Test
    void resetClearsThePendingTable() {
        RemoteBlockUpdates.apply(OVERWORLD, LOCAL_X, WORLD_Y, LOCAL_Z, stoneId());
        RemoteBlockUpdates.apply(OVERWORLD, 16 + LOCAL_X, WORLD_Y, LOCAL_Z, stoneId());
        RemoteBlockUpdates.apply(NETHER, LOCAL_X, WORLD_Y, LOCAL_Z, dirtId());
        assertEquals(3, RemoteBlockUpdates.pendingCount(), "前置自检：三条待补");

        RemoteBlockUpdates.reset();

        assertEquals(0, RemoteBlockUpdates.pendingCount(), "reset 必须清空待补表");
        assertEquals(0, RemoteBlockUpdates.applied(), "reset 必须清零 applied");

        // 清空之后即使区块真的到达，也不得把上一个会话的更新重放进来。
        RemoteChunkStorage.put(OVERWORLD, 0, 0, sampleChunkTag());
        RemoteBlockUpdates.onChunkArrived(OVERWORLD, 0, 0);

        assertEquals(0, RemoteBlockUpdates.applied(), "reset 之后旧更新不得被重放");
        assertEquals(0, RemoteBlockUpdates.pendingCount(), "重放路径也不得重新入队");
        assertTrue(RemoteChunkStorage.get(OVERWORLD, 0, 0).stateAt(LOCAL_X, WORLD_Y, LOCAL_Z).isAir(),
                "该坐标必须保持区块自带的状态（空气），不能被上一个会话的更新污染");
    }

    // ------------------------------------------------------------------
    // 6. 区块其实没到：丢弃，不二次入队
    // ------------------------------------------------------------------

    /**
     * 通知"区块到了"但缓存里其实没有（例如 {@code put} 因为 NBT 解不出来提前 return 了）：
     * 这些更新必须被<b>丢弃</b>，不得重新入队。
     *
     * <p>这是"不二次入队"这条约束的负面用例：重放只走 {@code applyIfCached}，失败即丢。
     * 若失败就重新入队，那么「到达 → 被卸载 → 又到达」会让同一条更新永远在表里打转，
     * 而且每次都占一个上限名额，最终把真正等待中的更新挤掉。
     *
     * <p>漏掉的那一条迟早会被整块重发覆盖——这是可以接受的取舍，无限循环不是。
     */
    @Test
    void arrivalWithoutTheChunkDiscardsInsteadOfRequeueing() {
        RemoteBlockUpdates.apply(OVERWORLD, LOCAL_X, WORLD_Y, LOCAL_Z, stoneId());
        assertEquals(1, RemoteBlockUpdates.pendingCount(), "前置自检：一条待补");

        RemoteBlockUpdates.onChunkArrived(OVERWORLD, 0, 0);

        assertEquals(0, RemoteBlockUpdates.pendingCount(), "重放失败必须丢弃，不得再入队");
        assertEquals(0, RemoteBlockUpdates.applied(), "区块没到，什么也应用不了");
        assertNull(RemoteChunkStorage.get(OVERWORLD, 0, 0), "重放失败也不得凭空造区块");

        // 再通知一次：表里已经空了，必须彻底静默。
        RemoteBlockUpdates.onChunkArrived(OVERWORLD, 0, 0);
        assertEquals(0, RemoteBlockUpdates.pendingCount());
        assertEquals(0, RemoteBlockUpdates.applied());

        // 反向自检：丢掉的更新不会在区块之后真的到达时"复活"——区块自带的状态说了算。
        RemoteChunkStorage.put(OVERWORLD, 0, 0, sampleChunkTag());
        RemoteBlockUpdates.onChunkArrived(OVERWORLD, 0, 0);
        assertEquals(0, RemoteBlockUpdates.applied(), "已丢弃的更新不得被复活");
        assertTrue(RemoteChunkStorage.get(OVERWORLD, 0, 0).stateAt(LOCAL_X, WORLD_Y, LOCAL_Z).isAir());
    }

    // ------------------------------------------------------------------
    // 7. 待补表按 (维度, 区块) 分桶
    // ------------------------------------------------------------------

    /**
     * 待补表按「维度 → 区块」分桶：通知某个区块到达时只能重放这一桶，别处的一条不动。
     *
     * <p>区块长键必须与 {@link RemoteChunkStorage#chunkKey} 用同一个公式（实现里直接复用它的
     * 公开入口）。公式不一致时的表现是"待补表永远匹配不上"——所有更新都在表里等到被淘汰，
     * 而门内的地形一直停在改动前。维度不隔离则相反：清/重放一片区域会连带动到另一维度同坐标的方块。
     */
    @Test
    void pendingIsKeyedPerDimensionAndChunk() {
        // 主世界两片相邻区块 + 下界同坐标一片：区块键与维度都不同。
        RemoteBlockUpdates.apply(OVERWORLD, LOCAL_X, WORLD_Y, LOCAL_Z, stoneId());
        RemoteBlockUpdates.apply(OVERWORLD, 16 + LOCAL_X, WORLD_Y, LOCAL_Z, stoneId());
        RemoteBlockUpdates.apply(NETHER, LOCAL_X, WORLD_Y, LOCAL_Z, dirtId());
        assertEquals(3, RemoteBlockUpdates.pendingCount(), "前置自检：三条待补");

        RemoteChunkStorage.put(OVERWORLD, 0, 0, sampleChunkTag());
        RemoteBlockUpdates.onChunkArrived(OVERWORLD, 0, 0);

        assertEquals(2, RemoteBlockUpdates.pendingCount(), "只重放命中的那一桶");
        assertEquals(1, RemoteBlockUpdates.applied());
        assertTrue(RemoteChunkStorage.get(OVERWORLD, 0, 0).stateAt(LOCAL_X, WORLD_Y, LOCAL_Z).is(Blocks.STONE),
                "命中桶的更新必须生效");
        assertNull(RemoteChunkStorage.get(OVERWORLD, 1, 0), "未命中的区块不得被造出来");

        // 相邻区块（局部坐标相同、区块不同）必须还在表里，稍后到达才重放。
        RemoteChunkStorage.put(OVERWORLD, 1, 0, sampleChunkTag());
        RemoteBlockUpdates.onChunkArrived(OVERWORLD, 1, 0);
        assertEquals(1, RemoteBlockUpdates.pendingCount(), "同一维度的另一片区块单独清账");
        assertEquals(2, RemoteBlockUpdates.applied());
        assertTrue(RemoteChunkStorage.get(OVERWORLD, 1, 0).stateAt(LOCAL_X, WORLD_Y, LOCAL_Z).is(Blocks.STONE));

        // 下界同坐标那条不能被主世界的通知带走。
        RemoteChunkStorage.put(NETHER, 0, 0, sampleChunkTag());
        RemoteBlockUpdates.onChunkArrived(NETHER, 0, 0);
        assertEquals(0, RemoteBlockUpdates.pendingCount(), "下界这一桶最后清账");
        assertEquals(3, RemoteBlockUpdates.applied());
        // 下界那条更新写的是 DIRT（见上方 apply 的第三个参数），这里必须断言 DIRT 而不是 STONE：
        // 断言 STONE 会把「重放到了正确的维度」误判成失败（本用例最初就踩了这一条）。
        assertTrue(RemoteChunkStorage.get(NETHER, 0, 0).stateAt(LOCAL_X, WORLD_Y, LOCAL_Z).is(Blocks.DIRT),
                "下界的更新写的是下界那份缓存（维度隔离）");
        assertTrue(RemoteChunkStorage.get(OVERWORLD, 0, 0).stateAt(LOCAL_X, WORLD_Y, LOCAL_Z).is(Blocks.STONE),
                "主世界那份不受下界重放影响");
    }

    // ------------------------------------------------------------------
    // 8. 同一区块的多条更新一次全部重放
    // ------------------------------------------------------------------

    /**
     * 同一片区块里攒了两条更新时，一次到达必须两条都重放（{@code applied()} += 2）。
     *
     * <p>待补表的内层是"每区块一个列表"，若重放只取列表里第一条（或直接整桶丢弃），
     * 表现成"同一片区域里只有一个方块更新了，其余永远停在旧值"——尤其常见于玩家在门口
     * 连续快速放置/破坏几块方块时。
     */
    @Test
    void allPendingUpdatesOfTheSameChunkAreReplayed() {
        int secondX = LOCAL_X + 1;
        int secondZ = LOCAL_Z + 1;
        RemoteBlockUpdates.apply(OVERWORLD, LOCAL_X, WORLD_Y, LOCAL_Z, stoneId());
        RemoteBlockUpdates.apply(OVERWORLD, secondX, WORLD_Y, secondZ, dirtId());
        assertEquals(2, RemoteBlockUpdates.pendingCount(), "前置自检：同一区块里两条待补");

        RemoteChunkStorage.put(OVERWORLD, 0, 0, sampleChunkTag());
        RemoteBlockUpdates.onChunkArrived(OVERWORLD, 0, 0);

        assertEquals(0, RemoteBlockUpdates.pendingCount(), "整桶必须一次清账");
        assertEquals(2, RemoteBlockUpdates.applied(), "两条更新都要计入 applied");
        RemoteChunkData replayed = RemoteChunkStorage.get(OVERWORLD, 0, 0);
        assertNotNull(replayed);
        assertTrue(replayed.stateAt(LOCAL_X, WORLD_Y, LOCAL_Z).is(Blocks.STONE), "第一条必须生效");
        assertTrue(replayed.stateAt(secondX, WORLD_Y, secondZ).is(Blocks.DIRT), "第二条同样必须生效");
        assertFalse(replayed.stateAt(secondX, WORLD_Y, secondZ).is(Blocks.STONE),
                "第二条不能被第一条的状态覆盖（同一实例上连续写）");
        assertTrue(replayed.stateAt(0, WORLD_Y, 0).isAir(), "没有被更新过的坐标必须保持原样");
    }

    // ------------------------------------------------------------------
    // 样例区块构造
    // ------------------------------------------------------------------

    /**
     * 最小可用区块 NBT：区段 {@code Y=0} 整段石头作对照，区段 {@code Y=4} 整段空气。
     *
     * <p>单元素调色板按原版约定不写 {@code data}，{@code decodeStates} 会把整段填成该方块；
     * 这正好给出一条"实心区段 + 全空区段"并存、且不依赖真实 {@code Level} 的样例。
     * 走真实的 {@link RemoteChunkStorage#put} 而不是直接 {@code putDecoded}，是为了让"区块到达"
     * 这条路径与生产一致（含解码失败提前 return 的分支）。
     */
    private static CompoundTag sampleChunkTag() {
        CompoundTag tag = new CompoundTag();
        ListTag sections = new ListTag();
        sections.add(uniformSection(0, "minecraft:stone"));
        sections.add(uniformSection(4, "minecraft:air"));
        tag.put("sections", sections);
        return tag;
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
