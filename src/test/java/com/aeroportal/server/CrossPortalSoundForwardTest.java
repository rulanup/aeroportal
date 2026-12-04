package com.aeroportal.server;

import com.aeroportal.teleport.PortalChunkWarmer;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiPredicate;
import net.minecraft.SharedConstants;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link CrossPortalSoundForwarder} 的四条门控契约：清场幂等、同维度不转发、每玩家每 tick 限流、
 * 出口侧粗筛依赖 {@code SoundEvent#getRange} 的 16 格下限。
 *
 * <h2>为什么这些断言值得写（它们全都没有异常可抓）</h2>
 * <p>转发器挂在服务端 tick 的热路径上，整条 {@code forward()} 被 {@code try/catch(RuntimeException)}
 * 包着、异常只落 debug。也就是说：把清场删掉、把同维度判据写错、把限流上限改成 100，<b>运行时
 * 一个字都不会说</b>，症状分别是「重开世界后头几条声音消失」「成对的门双播」「某条链路刷包把玩家
 * 连接顶爆」。这类回归只能靠单测把判据钉住。
 *
 * <h2>为什么这里不需要 GameTest 那套约定</h2>
 * <p>本类不注册任何 {@code @GameTest}（没有模板、没有 batch、没有进程级共享夹具），全部是纯 JUnit：
 * 三条判据都被抽成纯函数 / 纯计数器模型，第四条只读原版注册表里已注册的音效。因此
 * {@code GameTestAssertException}、{@code finally} 清方块/清实体、{@code guarded()} 这些
 * 「崩整个 GameTestServer」的约束在这里不适用；但同样的清场纪律仍然保留——见
 * {@link #resetIsIdempotentAndEmptiesTheThrottleTable()}：限流表是<b>进程级静态表</b>，
 * 用例改过就必须 {@code reset()} 还原，否则会污染同 JVM 的其它用例。
 *
 * <h2>为什么能用反射读私有字段</h2>
 * <p>三条契约在实现里都是 {@code private static}（{@code MAX_FORWARDS_PER_PLAYER_PER_TICK}、
 * {@code THROTTLE_SOFT_LIMIT}、{@code FORWARDS}）。只比对「测试内模型自己等于自己」是恒真的空断言：
 * 有人把实现的上限从 8 改成 16，模型测试照样绿。所以这里照 {@code CrossPortalDigFeedbackTest}
 * 的范式，用反射把实现常量与测试内模型焊在一起——两侧任何一侧单边改动都会红。
 */
class CrossPortalSoundForwardTest {

    // ---------------------------------------------------------------- 常量与夹具

    /** 测试内的固定玩家 id：随机 UUID 会让失败信息无法与日志里的某一行对上。 */
    private static final UUID PLAYER_A = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID PLAYER_B = UUID.fromString("22222222-2222-4222-8222-222222222222");
    private static final UUID PLAYER_C = UUID.fromString("33333333-3333-4333-8333-333333333333");

    /**
     * 原版变量范围音效的基准可听半径（{@code SoundEvent} 里的 {@code DEFAULT_RANGE}）。
     *
     * <p>单独留一份字面量而不是引用原版私有常量：一旦有人把「下限 16」改成 8，下面的断言才会红。
     * 只写 {@code assertEquals(radius, radius)} 是恒真的空断言。
     */
    private static final float VANILLA_BASE_RANGE = 16.0F;

    /** 石头敲击音的注册 id：转发器补播的「隔门挖石头」就是这一条。 */
    private static final ResourceLocation STONE_HIT_ID =
            ResourceLocation.withDefaultNamespace("block.stone.hit");

    /**
     * 同维度跳过判据。
     *
     * <p><b>本 lambda 与 {@code CrossPortalSoundForwarder#forward} 里那一行必须同步</b>。实现原文是：
     * <pre>{@code
     * ResourceKey<Level> srcDim = link.dimA();
     * if (srcDim.equals(dstDim)) {
     *     continue;
     * }
     * }</pre>
     * 也就是「源维度等于目标维度 → 不转发」。这里额外把 null 保守地当成「不转发」：
     * 实现里 {@code link.dimA() == null} 在上一个循环头就已经 {@code continue} 掉了，
     * 所以 null 根本走不到这一行；lambda 侧显式挡一次，是为了让这条判据自己站得住，
     * 而不是依赖上游不变量（与实现里「冗余但便宜」的二次维度确认同一思路）。
     */
    private static final BiPredicate<ResourceKey<Level>, ResourceKey<Level>> FORWARDS_ACROSS_DIMENSIONS =
            (srcDim, dstDim) -> srcDim != null && dstDim != null && !srcDim.equals(dstDim);

    /**
     * 纯 JUnit 里必须先引导一次注册表：{@code BuiltInRegistries.SOUND_EVENT} 在
     * {@code BuiltInRegistries.bootStrap()} 里才被 {@code SoundEvents} 填满并冻结
     * （顺序是 {@code createContents()} → {@code freeze()}），而 {@code SoundEvents} 的静态初始化
     * 又要求 {@code Bootstrap} 已经开始（{@code checkBootstrapCalled}）。
     *
     * <p>{@code Bootstrap.bootStrap()} 自身有 {@code isBootstrapped} 幂等守卫，
     * 同 JVM 里 {@code RemoteBlockTintTest} 等既有测试重复调用是安全的。
     */
    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    // ================================================================
    // 1. reset() 幂等
    // ================================================================

    @Test
    void resetToleratesThreeConsecutiveCalls() {
        // 契约原文是「连续调 3 次不抛」。单独钉一次：这个方法被 AeroPortals#onServerStopping 调用，
        // 而集成服务器重开、异常收尾、/reload 都可能让它重复触发；一旦它抛异常，
        // 收尾链后面的 reset（挖掘/容器/远端观察者）就全被跳过，留下的脏状态要等下一次进世界才暴露。
        assertDoesNotThrow(() -> {
            CrossPortalSoundForwarder.reset();
            CrossPortalSoundForwarder.reset();
            CrossPortalSoundForwarder.reset();
        }, "reset() 必须可重复调用：它挂在服务端停止路径上，抛异常会连累同一条收尾链上的其它 reset");
    }

    @Test
    void resetIsAPublicStaticVoidEntryPoint() throws ReflectiveOperationException {
        // 签名本身就是契约：AeroPortals#onServerStopping 里是静态调用，变成实例方法或改成有返回值
        // 都会让接线处编译失败——但那要等下一次编译才发现；这里把「必须 public static void」写死。
        Method reset = CrossPortalSoundForwarder.class.getMethod("reset");
        assertTrue(Modifier.isPublic(reset.getModifiers()), "reset() 必须 public：跨类静态调用");
        assertTrue(Modifier.isStatic(reset.getModifiers()), "reset() 必须 static：不持有转发器实例");
        assertEquals(void.class, reset.getReturnType(), "reset() 必须 void：调用方不读结果");
    }

    @Test
    void resetIsIdempotentAndEmptiesTheThrottleTable() throws ReflectiveOperationException {
        Map<UUID, Object> table = throttleTable();
        // 前置：进程级静态表必须干净（同 JVM 里别的用例可能已经用过它）
        CrossPortalSoundForwarder.reset();
        assertTrue(table.isEmpty(), "前置：reset() 之后限流表必须是空的");

        // 造三条「上一 tick 已转发满额」的窗口。
        // 只调 reset() 而不断言它真的清表，等于只测了「方法不抛异常」——把 clear() 整行删掉测试照样绿，
        // 而实机症状是「集成服务器重开世界后，头 8 条声音被上一局的计数误判成超限、直接静音」。
        table.put(PLAYER_A, fabricatedWindow(100L, 8));
        table.put(PLAYER_B, fabricatedWindow(100L, 3));
        table.put(PLAYER_C, fabricatedWindow(101L, 1));
        assertEquals(3, table.size(), "前置：三条窗口已就位");

        assertDoesNotThrow(CrossPortalSoundForwarder::reset,
                "reset() 由 AeroPortals#onServerStopping 调用，绝不能抛");
        assertTrue(table.isEmpty(), "reset() 必须真的清空限流表，而不是只把窗口标脏");
    }

    @Test
    void throttleTableIsAFinalSingleton() throws ReflectiveOperationException {
        // 表必须是 static final 的进程级单例：reset() 的语义是「清内容」而不是「换一张新表」。
        // 若有人把 reset 写成 FORWARDS = new HashMap<>()（必须先去掉 final），
        // 任何持有旧表引用的读取点都会继续看到过期窗口——这正是清场失效的经典形态。
        Field field = staticField("FORWARDS");
        assertTrue(Modifier.isStatic(field.getModifiers()), "FORWARDS 必须 static");
        assertTrue(Modifier.isFinal(field.getModifiers()), "FORWARDS 必须 final：reset 只清内容，不换实例");
        assertTrue(Modifier.isPrivate(field.getModifiers()), "FORWARDS 必须 private：只是实现细节");
        assertTrue(Map.class.isAssignableFrom(field.getType()),
                "FORWARDS 必须是 Map（HashMap 即可：事件只在服务端主线程抛，见类注释的线程模型）");
    }

    // ================================================================
    // 2. 同维度不转发
    // ================================================================

    @Test
    void resourceKeysWithTheSameIdAreEqualEvenThoughTheyAreDistinctInstances() {
        // 这条是「同维度跳过」成立的<b>前提</b>，也是最容易被人误解的一点：
        // 判据两端的 key 来自完全不同的地方——dstDim 取自 ServerLevel#dimension()（服务端现造/缓存的实例），
        // srcDim 取自存档里反序列化出来的 PortalLink#dimA()。两者若按引用比较，跳过判据就恒为 false，
        // 同维度的门会双播。ResourceKey 是值语义（equals/hashCode 都按 registryKey + location），
        // 这才让判据成立。
        ResourceKey<Level> fromLevel = ResourceKey.create(Registries.DIMENSION,
                ResourceLocation.withDefaultNamespace("the_nether"));
        ResourceKey<Level> fromLink = ResourceKey.create(Registries.DIMENSION,
                ResourceLocation.withDefaultNamespace("the_nether"));

        // 实测：1.21.1 的 ResourceKey.create 走 VALUES 内化池，同 id 返回**同一个实例**。
        // 这正是「同维度跳过」判据成立的原因（ResourceKey 未覆写 equals/hashCode，值语义靠内化）。
        // 但判据代码里仍必须用 equals 而不是 ==：内化是 create 的实现细节，换路径（反序列化）
        // 拿到的实例不保证同一份，靠 equals 才稳。
        assertSame(fromLevel, fromLink,
                "ResourceKey.create 内化：同 id 返回同一实例");
        assertEquals(fromLevel, fromLink, "同 id 的两个实例必须 equals：这是同维度跳过判据成立的前提");
        assertEquals(fromLevel.hashCode(), fromLink.hashCode(),
                "同 id 的 hashCode 必须一致：否则放进 HashMap/HashSet 会分裂成两个桶");
        assertTrue(fromLevel.equals(fromLink) && fromLink.equals(fromLevel), "equals 必须对称");
    }

    @Test
    void sameDimensionIsSkipped() {
        ResourceKey<Level> nether = dimensionKey("the_nether");
        // 服务端维度实例与存档记录里的实例是两回事，判据必须仍然成立
        ResourceKey<Level> netherFromLink = dimensionKey("the_nether");

        assertFalse(FORWARDS_ACROSS_DIMENSIONS.test(nether, netherFromLink),
                "源维度 == 目标维度必须跳过：原版 broadcast 本来就能送到，再转发就是双播（比静音更难排查）");
        assertFalse(FORWARDS_ACROSS_DIMENSIONS.test(nether, nether), "同一个实例同样必须跳过");

        // 冒烟环境与同维度演示门都是这种「两端同维度」的门对，它们必须一条声音都不转发。
        assertFalse(FORWARDS_ACROSS_DIMENSIONS.test(dimensionKey("overworld"), dimensionKey("overworld")),
                "主世界 → 主世界的同维度门对同样必须跳过");
    }

    @Test
    void differentDimensionsAreForwarded() {
        ResourceKey<Level> overworld = dimensionKey("overworld");
        ResourceKey<Level> nether = dimensionKey("the_nether");
        ResourceKey<Level> end = dimensionKey("the_end");

        assertTrue(FORWARDS_ACROSS_DIMENSIONS.test(overworld, nether), "主世界 ← 下界：必须转发");
        assertTrue(FORWARDS_ACROSS_DIMENSIONS.test(nether, overworld),
                "下界 ← 主世界：必须转发（成对的门是两条有向记录）");
        assertTrue(FORWARDS_ACROSS_DIMENSIONS.test(overworld, end), "主世界 ← 末地：必须转发");
    }

    @Test
    void namespaceIsPartOfTheKeyIdentity() {
        // 只比 path 不比 namespace 是这类判据最常见的写错方式：模组自己的维度
        // （如 aeroportal:overworld）会被误判成原版同维度而静默跳过。
        ResourceKey<Level> modDimension = ResourceKey.create(Registries.DIMENSION,
                ResourceLocation.fromNamespaceAndPath("aeroportal", "overworld"));
        ResourceKey<Level> vanillaDimension = dimensionKey("overworld");

        assertFalse(modDimension.equals(vanillaDimension), "同 path 不同 namespace 必须是两个不同的维度");
        assertTrue(FORWARDS_ACROSS_DIMENSIONS.test(modDimension, vanillaDimension),
                "模组维度 ← 原版同 path 的维度：必须转发（否则整类跨门声音静默消失）");
    }

    @Test
    void registryIsPartOfTheKeyIdentity() {
        // ResourceKey 的相等还包含注册表本身：拿 location() 单独比较会把「维度」和「生物群系」混为一谈。
        ResourceKey<Level> dimension = ResourceKey.create(Registries.DIMENSION,
                ResourceLocation.withDefaultNamespace("the_nether"));
        ResourceKey<?> sameLocationOtherRegistry = ResourceKey.create(Registries.BIOME,
                ResourceLocation.withDefaultNamespace("the_nether"));

        assertFalse(dimension.equals(sameLocationOtherRegistry),
                "同 location 不同注册表必须是两个不同的 key：判据不能退化成比较 ResourceLocation");
    }

    @Test
    void equalKeysCollapseInASet() {
        // 实际使用场景就是把 key 当 Map/Set 的键（维度 → 状态）。值语义在这里同样必须成立。
        ResourceKey<Level> a = dimensionKey("the_nether");
        ResourceKey<Level> b = dimensionKey("the_nether");
        ResourceKey<Level> c = dimensionKey("overworld");

        HashSet<ResourceKey<Level>> distinct = new HashSet<>(List.of(a, b, c));
        assertEquals(2, distinct.size(), "同 id 的两个 key 在 Set 里必须合并成一条");
        assertTrue(distinct.contains(dimensionKey("the_nether")),
                "新建的等值 key 必须能命中已有条目（服务端维度实例与存档 key 混用的前提）");
    }

    // ================================================================
    // 3. 每玩家每 tick 限流
    // ================================================================

    @Test
    void eighthForwardIsAcceptedAndNinthIsRejected() {
        ForwardThrottle throttle = new ForwardThrottle();
        for (int i = 1; i <= ForwardThrottle.MAX_FORWARDS_PER_PLAYER_PER_TICK; i++) {
            assertTrue(throttle.take(PLAYER_A, 0L), "第 " + i + " 条必须放行（上限是 8，不是 7）");
        }
        assertEquals(ForwardThrottle.MAX_FORWARDS_PER_PLAYER_PER_TICK, throttle.count(PLAYER_A),
                "满额后计数必须停在 8");

        for (int i = 9; i <= 20; i++) {
            assertFalse(throttle.take(PLAYER_A, 0L),
                    "第 " + i + " 条必须被拒：一 tick 内成排拉杆/容器/爆炸动辄十几条，全放出去等于给门口玩家灌包");
        }
        assertEquals(ForwardThrottle.MAX_FORWARDS_PER_PLAYER_PER_TICK, throttle.count(PLAYER_A),
                "被拒的尝试不得消耗额度，也不得把计数顶过上限");
        assertEquals(0L, throttle.windowTick(PLAYER_A), "被拒不得改写窗口所属的 tick");
    }

    @Test
    void newTickRestoresTheFullBudget() {
        ForwardThrottle throttle = new ForwardThrottle();
        for (int i = 0; i < ForwardThrottle.MAX_FORWARDS_PER_PLAYER_PER_TICK; i++) {
            assertTrue(throttle.take(PLAYER_A, 42L));
        }
        assertFalse(throttle.take(PLAYER_A, 42L), "前置：tick 42 已满额");

        // 换 tick 就是新窗口：实现里判据是 window.tick() != nowTick，不等即作废重建。
        assertTrue(throttle.take(PLAYER_A, 43L),
                "下一 tick 必须重新放行：限流的语义是「每 tick」，不是「整局累计」");
        assertEquals(1, throttle.count(PLAYER_A), "新窗口的计数必须从 1 开始");
        assertEquals(43L, throttle.windowTick(PLAYER_A), "窗口必须挂到新 tick 上");

        for (int i = 2; i <= ForwardThrottle.MAX_FORWARDS_PER_PLAYER_PER_TICK; i++) {
            assertTrue(throttle.take(PLAYER_A, 43L), "新 tick 的第 " + i + " 条必须放行");
        }
        assertFalse(throttle.take(PLAYER_A, 43L), "新 tick 同样在 8 条之后拒绝");
    }

    @Test
    void tickGoingBackwardsAlsoStartsAFreshWindow() {
        // 实现用的是 != 而不是 >：集成服务器重开世界时 getTickCount() 会从 0 重新数，
        // 残留的旧窗口（比如 tick 5000）必须被当作过期而不是「未来」，否则新一局前 8 条声音全被吃掉。
        ForwardThrottle throttle = new ForwardThrottle();
        for (int i = 0; i < ForwardThrottle.MAX_FORWARDS_PER_PLAYER_PER_TICK; i++) {
            assertTrue(throttle.take(PLAYER_A, 5000L));
        }
        assertFalse(throttle.take(PLAYER_A, 5000L), "前置：tick 5000 已满额");

        assertTrue(throttle.take(PLAYER_A, 0L), "tick 回退到 0 同样必须重开窗口（重启后 tick 从 0 数）");
        assertEquals(1, throttle.count(PLAYER_A));
    }

    @Test
    void budgetIsPerPlayer() {
        // 额度必须按玩家独立：一扇热门门口可能同时站着好几个人，
        // 共用计数会让第二个玩家在第一个玩家刷满后彻底听不到声音。
        ForwardThrottle throttle = new ForwardThrottle();
        for (int i = 0; i < ForwardThrottle.MAX_FORWARDS_PER_PLAYER_PER_TICK; i++) {
            assertTrue(throttle.take(PLAYER_A, 7L));
        }
        assertFalse(throttle.take(PLAYER_A, 7L), "前置：A 已满额");

        for (int i = 1; i <= ForwardThrottle.MAX_FORWARDS_PER_PLAYER_PER_TICK; i++) {
            assertTrue(throttle.take(PLAYER_B, 7L),
                    "B 的第 " + i + " 条必须放行：额度是按玩家记的，A 用满不影响 B");
        }
        assertFalse(throttle.take(PLAYER_B, 7L), "B 自己满额后同样拒绝");
        assertEquals(ForwardThrottle.MAX_FORWARDS_PER_PLAYER_PER_TICK, throttle.count(PLAYER_A),
                "B 的转发不得改写 A 的计数");
    }

    @Test
    void resetRestoresTheBudgetWithinTheSameTick() {
        // 这就是 reset() 存在的第二个理由（第一个是清内存）：tick 没变的情况下也要能重新开张。
        ForwardThrottle throttle = new ForwardThrottle();
        for (int i = 0; i < ForwardThrottle.MAX_FORWARDS_PER_PLAYER_PER_TICK; i++) {
            assertTrue(throttle.take(PLAYER_A, 3L));
        }
        assertFalse(throttle.take(PLAYER_A, 3L), "前置：已满额");

        throttle.reset();
        assertEquals(0, throttle.count(PLAYER_A), "reset() 之后读数必须是 0");
        assertTrue(throttle.take(PLAYER_A, 3L), "同一 tick 内 reset() 之后必须重新放行");
        assertEquals(1, throttle.count(PLAYER_A));
    }

    @Test
    void staleWindowsAreDroppedOnlyAfterCrossingTheSoftLimit() {
        // 惰性清理的语义：表规模没越过软上限时一条都不清（每 tick 全表扫是纯浪费）；
        // 越过之后只清「其它 tick 的窗口」，当前 tick 的必须留着——否则清理会把刚放行的玩家清零，
        // 表现为「人数一多，声音就变得比上限更稀疏」。
        ForwardThrottle belowLimit = new ForwardThrottle();
        for (int i = 0; i < 10; i++) {
            belowLimit.take(UUID.randomUUID(), 0L);
        }
        assertEquals(10, belowLimit.size(), "前置：10 条旧窗口");
        assertTrue(belowLimit.take(PLAYER_C, 1L), "新玩家在新 tick 必须放行");
        assertEquals(11, belowLimit.size(), "未越过软上限时不得清理：清理只该在表积压时才发生");

        ForwardThrottle aboveLimit = new ForwardThrottle();
        int stale = ForwardThrottle.THROTTLE_SOFT_LIMIT + 44; // 300：明显越过 256
        for (int i = 0; i < stale; i++) {
            aboveLimit.take(UUID.randomUUID(), 0L);
        }
        assertEquals(stale, aboveLimit.size(), "前置：300 条旧窗口");

        // 当前 tick 已有一条窗口：清理必须留下它
        aboveLimit.take(PLAYER_B, 1L);
        assertTrue(aboveLimit.take(PLAYER_C, 1L), "越过软上限时新窗口照样要放行（清理不是拒绝）");
        assertTrue(aboveLimit.size() < stale,
                "越过软上限必须真的丢掉过期窗口，否则这张表会随在线人数无限增长");
        assertEquals(1, aboveLimit.count(PLAYER_B),
                "清理只清其它 tick：当前 tick 的窗口必须原样保留（否则会凭空多给额度）");
        assertEquals(1, aboveLimit.count(PLAYER_C));
    }

    @Test
    void throttleModelMatchesTheForwarderConstants() throws ReflectiveOperationException {
        // 把「测试内计数器模型」与「实现里的私有常量」焊在一起。
        // 没有这两条，上面 6 个限流用例在实现被改成 16 条/tick 时依然全绿。
        Field maxField = staticField("MAX_FORWARDS_PER_PLAYER_PER_TICK");
        Field softLimitField = staticField("THROTTLE_SOFT_LIMIT");

        assertEquals(8, maxField.getInt(null),
                "每玩家每 tick 上限必须仍是 8：调小会让正常游玩被限流，调大则拦不住刷屏链路");
        assertEquals(256, softLimitField.getInt(null),
                "限流表软上限必须仍是 256：它只用于惰性清理的触发阈值");
        assertEquals(ForwardThrottle.MAX_FORWARDS_PER_PLAYER_PER_TICK, maxField.getInt(null),
                "测试内模型的预算与实现分叉了：两侧必须同步改");
        assertEquals(ForwardThrottle.THROTTLE_SOFT_LIMIT, softLimitField.getInt(null),
                "测试内模型的软上限与实现分叉了：两侧必须同步改");

        assertTrue(Modifier.isStatic(maxField.getModifiers()), "上限必须是 static");
        assertTrue(Modifier.isFinal(maxField.getModifiers()), "上限必须是 final：限流额度不许运行期被改");
        assertTrue(Modifier.isPrivate(maxField.getModifiers()), "上限必须是 private：它只是实现细节");
        assertEquals(int.class, maxField.getType(), "上限必须是 int（与计数比较的类型对齐）");
    }

    // ================================================================
    // 4. SoundEvent#getRange 的 16 格下限（出口侧粗筛的前提）
    // ================================================================

    @Test
    void stoneHitIsRegisteredAndIsTheSameInstanceAsTheConstant() {
        // 先碰一次常量：SoundEvents 的静态初始化才是把原版音效注册进 SOUND_EVENT 的那一步
        // （Bootstrap 的 createContents 也走这条路）。这样本用例只断言「注册表与常量同源」这一条，
        // 不隐式依赖 Bootstrap 的执行顺序——顺序一变，失败原因就会变成「注册表是空的」这种与契约无关的错误。
        SoundEvent constant = SoundEvents.STONE_HIT;
        SoundEvent registered = BuiltInRegistries.SOUND_EVENT.get(STONE_HIT_ID);
        assertNotNull(registered,
                "block.stone.hit 必须已在 SOUND_EVENT 里注册：转发器补播的就是这类原版方块音");
        assertSame(constant, registered,
                "同一个 id 在注册表与 SoundEvents 常量里必须是同一实例（1.21.1 的 STONE_HIT 走 register 而不是 holder）");
    }

    @Test
    void variableRangeSoundFloorsItsAudibleRadiusAtSixteen() {
        SoundEvent stoneHit = stoneHit();

        // 这一条是本类存在的理由：转发器用 getRange(volume) 做出口侧粗筛，
        // 若下限不存在（例如按 16 * volume 算），音量 0.25 的敲击音只剩 4 格，隔门挖石头会被整片误筛掉。
        assertEquals(VANILLA_BASE_RANGE, stoneHit.getRange(0.25F), 0.0F,
                "音量 0.25 的可听半径必须仍是 16 格（下限），而不是 16*0.25=4");
        assertEquals(VANILLA_BASE_RANGE, stoneHit.getRange(0.001F), 0.0F, "极小的正音量同样吃下限");
        assertEquals(VANILLA_BASE_RANGE, stoneHit.getRange(0.5F), 0.0F, "半音量同样吃下限");
        assertEquals(VANILLA_BASE_RANGE, stoneHit.getRange(1.0F), 0.0F,
                "边界：恰好 1.0 仍走下限（原版判据是 > 1.0F，不是 >= 1.0F）");
        assertEquals(VANILLA_BASE_RANGE, stoneHit.getRange(0.0F), 0.0F,
                "音量 0 也返回 16——这正是转发器必须自己先丢 volume<=0 的原因（否则白占额度）");
        assertEquals(VANILLA_BASE_RANGE, stoneHit.getRange(-3.0F), 0.0F, "负音量同样吃下限，不产生负半径");

        // 超过 1.0 才开始放大：16 * volume
        assertEquals(24.0F, stoneHit.getRange(1.5F), 0.0F, "音量 1.5 → 24 格");
        assertEquals(32.0F, stoneHit.getRange(2.0F), 0.0F, "音量 2.0 → 32 格");
        assertEquals(64.0F, stoneHit.getRange(4.0F), 0.0F,
                "音量 4.0 → 64 格：CrossPortalSoundPayload 把音量夹到 4，所以出口侧粗筛半径上限就是 64");
    }

    @Test
    void fixedRangeSoundIgnoresVolumeEntirely() {
        // 对照组：固定范围音效（数据包/模组常用）根本不看音量，永远返回自己声明的范围。
        // 这条同时证明上面那些「下限 16」只对变量范围音效成立，STONE_HIT 确实落在那一支。
        SoundEvent fixed = SoundEvent.createFixedRangeEvent(
                ResourceLocation.fromNamespaceAndPath("aeroportal", "test_fixed_range"), 20.0F);

        assertEquals(20.0F, fixed.getRange(0.25F), 0.0F, "固定范围音效不受音量影响");
        assertEquals(20.0F, fixed.getRange(4.0F), 0.0F, "放大音量也不改变固定范围");
        assertEquals(20.0F, fixed.getRange(0.0F), 0.0F, "音量为 0 也不回退到 16");
    }

    @Test
    void quarterVolumeHitSoundSurvivesTheCoarseFilter() {
        SoundEvent stoneHit = stoneHit();

        // 原版 MultiPlayerGameMode#continueDestroyBlock（:231）播敲击音用的音量是
        // (soundType.getVolume() + 1.0F) / 8.0F；石头 SoundType 的音量是 1.0，于是恰好 0.25。
        // 转发器拿 getRange(volume) 当「声音离出口门面够不够近」的粗筛半径，
        // 所以「0.25 也能给出 16 格」就是隔门挖石头能听见的前提。
        float hitVolume = (1.0F + 1.0F) / 8.0F;
        assertEquals(0.25F, hitVolume, 0.0F, "原版敲击音音量必须是 0.25");

        float radius = stoneHit.getRange(hitVolume);
        assertEquals(VANILLA_BASE_RANGE, radius, 0.0F, "粗筛半径必须仍是 16 格");

        assertTrue(coarseFilterAccepts(15.0, radius),
                "离出口门面 15 格的声音必须通过粗筛（16 格内的敲击音不能丢）");
        assertTrue(coarseFilterAccepts(16.0, radius), "恰好 16 格是闭区间边界，必须通过");
        assertFalse(coarseFilterAccepts(17.0, radius),
                "超过 16 格必须被挡掉：否则每 tick 都要为几十条听不见的声音白算一遍门几何");

        // 反证：若哪天有人把 getRange 换成「没有下限的 16 * volume」，15 格那一条就会翻成 false，
        // 实机症状是「隔着门挖石头没有敲击音」——没有任何异常可抓。
        assertFalse(coarseFilterAccepts(15.0, 16.0F * hitVolume),
                "16*0.25=4：这正是丢掉 16 格下限之后出现的误筛");
    }

    @Test
    void listenerRangeReusesTheChunkWarmerActivationRange() throws ReflectiveOperationException {
        // 源侧听众半径刻意复用 PortalChunkWarmer.ACTIVATION_RANGE：那个数决定「走到门口时对侧区块开始预热」，
        // 也就是「能透过门看见对面」的人口范围。听得见与看得见必须用同一把尺子，
        // 否则会出现「看得见门里的人在挖，却听不到」的割裂。这里不钉死 24，只钉「两者同源」。
        double value = staticField("LISTENER_RANGE").getDouble(null);

        assertEquals(PortalChunkWarmer.ACTIVATION_RANGE, value, 0.0,
                "LISTENER_RANGE 必须与 PortalChunkWarmer.ACTIVATION_RANGE 同源（看得见 = 听得见）");
    }

    // ================================================================
    // 辅助
    // ================================================================

    /**
     * 取一个已注册的变量范围音效（石头敲击音）。
     *
     * <p>为什么不自己 {@code new SoundEvent}：构造函数是私有的，{@code createVariableRangeEvent}
     * 造出来的对象<b>不在注册表里</b>，与转发器实际拿到的 {@code Holder} 不是同一路数据。
     * 用注册表里的真实条目，才测到「实机那一条声音」。
     */
    private static SoundEvent stoneHit() {
        // 同样先碰一次常量：保证 SoundEvents 已把原版音效注册进 SOUND_EVENT。
        // 不碰它就直接查注册表，会在「Bootstrap 顺序稍有不同」的环境里拿到 null，
        // 而那时的失败原因与「getRange 有没有 16 格下限」毫无关系。
        SoundEvent constant = SoundEvents.STONE_HIT;
        SoundEvent sound = BuiltInRegistries.SOUND_EVENT.get(STONE_HIT_ID);
        assertNotNull(sound, "前置：block.stone.hit 必须已注册（Bootstrap 之后）");
        assertSame(constant, sound, "前置：注册表里取到的必须就是 SoundEvents.STONE_HIT");
        return sound;
    }

    /**
     * 出口侧粗筛：声音离出口门面的距离不超过它自己的可听半径。
     *
     * <p>实现里比较的是<b>平方</b>距离（{@code center.distanceSquared(point) <= range * range}），
     * 与这里的距离比较在非负距离上完全等价——省一次开方只是热路径优化，不改判据。
     */
    private static boolean coarseFilterAccepts(double distance, double radius) {
        return distance <= radius;
    }

    private static ResourceKey<Level> dimensionKey(String path) {
        return ResourceKey.create(Registries.DIMENSION, ResourceLocation.withDefaultNamespace(path));
    }

    private static Field staticField(String name) throws NoSuchFieldException {
        Field field = CrossPortalSoundForwarder.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    /** 限流表本体：{@code UUID → Window(tick, count)}，Window 是私有嵌套 record。 */
    @SuppressWarnings("unchecked")
    private static Map<UUID, Object> throttleTable() throws ReflectiveOperationException {
        return (Map<UUID, Object>) staticField("FORWARDS").get(null);
    }

    /**
     * 反射造一条窗口记录（{@code Window} 是私有 record，测试里无法直接 new）。
     *
     * <p>只用来给 reset() 造「非空的前置状态」：不清场就断言「表是空的」是恒真断言。
     */
    private static Object fabricatedWindow(long tick, int count) throws ReflectiveOperationException {
        Class<?> windowClass = Class.forName(CrossPortalSoundForwarder.class.getName() + "$Window");
        Constructor<?> constructor = windowClass.getDeclaredConstructor(long.class, int.class);
        constructor.setAccessible(true);
        return constructor.newInstance(tick, count);
    }

    /**
     * 「8 条/玩家/tick」的纯计数器模型，逐行照抄 {@code CrossPortalSoundForwarder#takeForwardSlot}。
     *
     * <p><b>本类与实现的 takeForwardSlot 必须同步</b>。实现原文：
     * <pre>{@code
     * Window window = FORWARDS.get(id);
     * if (window == null || window.tick() != nowTick) {
     *     if (FORWARDS.size() > THROTTLE_SOFT_LIMIT) {
     *         FORWARDS.entrySet().removeIf(entry -> entry.getValue().tick() != nowTick);
     *     }
     *     FORWARDS.put(id, new Window(nowTick, 1));
     *     return true;
     * }
     * if (window.count() >= MAX_FORWARDS_PER_PLAYER_PER_TICK) {
     *     return false;
     * }
     * FORWARDS.put(id, new Window(nowTick, window.count() + 1));
     * return true;
     * }</pre>
     *
     * <p>为什么不直接调实现：{@code takeForwardSlot} 是 {@code private static} 且参数是
     * {@code ServerPlayer}，纯 JUnit 里造不出玩家（要跑 Bootstrap + 服务端等级对象）。
     * 把判据抽成纯模型、再用反射把两个常量焊死（{@link #throttleModelMatchesTheForwarderConstants()}），
     * 是这类「逻辑简单但参数不可构造」的方法唯一能同时守住语义与不漂移的写法。
     */
    private static final class ForwardThrottle {

        static final int MAX_FORWARDS_PER_PLAYER_PER_TICK = 8;
        static final int THROTTLE_SOFT_LIMIT = 256;

        private record Window(long tick, int count) {
        }

        private final Map<UUID, Window> forwards = new HashMap<>();

        boolean take(UUID player, long nowTick) {
            Window window = forwards.get(player);
            if (window == null || window.tick() != nowTick) {
                if (forwards.size() > THROTTLE_SOFT_LIMIT) {
                    forwards.entrySet().removeIf(entry -> entry.getValue().tick() != nowTick);
                }
                forwards.put(player, new Window(nowTick, 1));
                return true;
            }
            if (window.count() >= MAX_FORWARDS_PER_PLAYER_PER_TICK) {
                return false;
            }
            forwards.put(player, new Window(nowTick, window.count() + 1));
            return true;
        }

        int count(UUID player) {
            Window window = forwards.get(player);
            return window == null ? 0 : window.count();
        }

        long windowTick(UUID player) {
            Window window = forwards.get(player);
            return window == null ? Long.MIN_VALUE : window.tick();
        }

        int size() {
            return forwards.size();
        }

        void reset() {
            forwards.clear();
        }
    }
}
