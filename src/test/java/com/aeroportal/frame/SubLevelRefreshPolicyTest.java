package com.aeroportal.frame;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link SubLevelRefreshPolicy} 的策略与"扫描频率预算"测试。
 *
 * <p><b>这就是本次优化的可测性能证据。</b>Sable 的
 * {@code SubLevelContainer#queryIntersecting} 是对全部子层级的惰性过滤
 * （已用 javap 确认），所以每 tick 的枚举成本可以精确写成
 * {@code 枚举次数 × 子层级数量}。把"枚举次数"这一项从策略里抽出来之后，
 * 就能用一个假的 1000 tick 时间线断言"枚举次数从 1000 降到 100（或 0）"——
 * 这是确定性的、可在 CI 里跑的，不依赖 profiler，也不依赖真机帧率。
 */
class SubLevelRefreshPolicyTest {

    /** 模拟一条时间线，返回每种模式的出现次数。 */
    private record Trace(long full, long ranged, long none) {
    }

    private static Trace run(SubLevelRefreshPolicy policy, int startTick, int ticks, boolean hasRanges,
                             java.util.function.IntPredicate missPending) {
        long full = 0;
        long ranged = 0;
        long none = 0;
        for (int tick = startTick; tick < startTick + ticks; tick++) {
            SubLevelRefreshPolicy.Mode mode =
                    policy.decide(tick, hasRanges, missPending.test(tick), false);
            switch (mode) {
                case FULL -> full++;
                case RANGED -> ranged++;
                case NONE -> none++;
            }
        }
        return new Trace(full, ranged, none);
    }

    @Test
    void testFirstTickAlwaysBuildsTheIndex() {
        SubLevelRefreshPolicy policy = new SubLevelRefreshPolicy();
        assertEquals(SubLevelRefreshPolicy.Mode.FULL, policy.decide(0, false, false, true),
                "索引为空时必须全量枚举一次，否则第一个 tick 的所有门都查不到船");
    }

    @Test
    void testSameTickIsIdempotent() {
        // 渲染帧每帧都会调 refresh，而帧率远高于 tick 率；
        // 没有这条去重，就是每帧一次全量枚举（改动前就是这样）
        SubLevelRefreshPolicy policy = new SubLevelRefreshPolicy();
        assertEquals(SubLevelRefreshPolicy.Mode.FULL, policy.decide(7, false, false, true));
        assertEquals(SubLevelRefreshPolicy.Mode.NONE, policy.decide(7, false, false, false),
                "同一 tick 的第二次调用必须什么都不做");
        assertEquals(SubLevelRefreshPolicy.Mode.NONE, policy.decide(7, true, true, false),
                "同 tick 去重优先于一切：连 miss 也不该在同 tick 内触发第二次扫描");
        assertEquals(1L, policy.fullScanCount());
    }

    @Test
    void testDeclaredRangesTakePriority() {
        SubLevelRefreshPolicy policy = new SubLevelRefreshPolicy();
        policy.decide(0, false, false, true); // 建立初始索引
        for (int tick = 1; tick < 50; tick++) {
            assertEquals(SubLevelRefreshPolicy.Mode.RANGED, policy.decide(tick, true, false, false),
                    "有声明范围时不该再做全量枚举（tick=" + tick + "）");
        }
        assertEquals(1L, policy.fullScanCount(), "只有首帧那一次全量，之后全靠范围");
    }

    @Test
    void testPeriodicFullScanWithoutDeclarations() {
        // 现有两个调用点（AeroPortals / PortalRenderHook）不声明范围，
        // 这条就是它们的兜底路径：每 DEFAULT_FULL_SCAN_INTERVAL_TICKS tick 一次
        SubLevelRefreshPolicy policy = new SubLevelRefreshPolicy();
        Trace trace = run(policy, 0, 1000, false, tick -> false);
        assertEquals(100L, trace.full(),
                "1000 tick 内应当只有 100 次全量枚举（每 " + SubLevelRefreshPolicy.DEFAULT_FULL_SCAN_INTERVAL_TICKS
                        + " tick 一次），实际：" + trace);
        assertEquals(900L, trace.none());
        assertEquals(0L, trace.ranged());
    }

    @Test
    void testDeclaredRangesRemoveFullScansEntirely() {
        SubLevelRefreshPolicy policy = new SubLevelRefreshPolicy();
        policy.decide(0, false, false, true); // 首帧建立索引（这一次无法避免）
        Trace trace = run(policy, 1, 1000, true, tick -> false);
        assertEquals(0L, trace.full(), "声明了范围之后不该再有任何全量枚举，实际：" + trace);
        assertEquals(1000L, trace.ranged());
    }

    @Test
    void testMissTriggersForcedFullScanButIsDebounced() {
        // 陈旧的、指向已销毁子层级的门链会每帧都 miss。
        // 强制回扫必须存在（否则漏掉的船永远补不上），但必须被防抖限制住。
        SubLevelRefreshPolicy policy = new SubLevelRefreshPolicy();
        Trace trace = run(policy, 0, 1000, true, tick -> true);
        assertEquals(50L, trace.full(),
                "持续 miss 时全量回扫应当被限制在每 " + SubLevelRefreshPolicy.DEFAULT_FORCED_SCAN_INTERVAL_TICKS
                        + " tick 一次（1000/20 = 50），实际：" + trace);
        assertEquals(950L, trace.ranged());
    }

    @Test
    void testMissDoesNotStarveTheIndexWhenRangesAreDeclared() {
        // 这是策略顺序的关键用例：如果"有范围"优先于"miss"，
        // 那么一旦调用方开始声明范围，漏掉的船就再也没有机会被索引到
        SubLevelRefreshPolicy policy = new SubLevelRefreshPolicy();
        policy.decide(0, false, false, true);
        // tick 1..19：miss 但还没到防抖窗口 → 只查范围
        assertEquals(SubLevelRefreshPolicy.Mode.RANGED, policy.decide(1, true, true, false));
        // tick 20：到达防抖窗口 → 必须让位给一次全量回扫
        assertEquals(SubLevelRefreshPolicy.Mode.FULL, policy.decide(20, true, true, false),
                "miss 必须在防抖窗口到期后打断'按范围查'，否则漏掉的船永远补不上");
    }

    @Test
    void testTickRollbackForcesScan() {
        // 换维度/世界重载会让 tick 计数器回退。此时若按差值判断会得到负数，
        // 结果就是"永远不扫描"——门在整局游戏里都不动。
        SubLevelRefreshPolicy policy = new SubLevelRefreshPolicy();
        assertEquals(SubLevelRefreshPolicy.Mode.FULL, policy.decide(500, false, false, true));
        assertEquals(SubLevelRefreshPolicy.Mode.FULL, policy.decide(3, false, false, false),
                "tick 回退时应当按'很久没扫过'处理，而不是永久不扫");
    }

    @Test
    void testResetClearsTimelineAndCounters() {
        SubLevelRefreshPolicy policy = new SubLevelRefreshPolicy();
        policy.decide(0, false, false, true);
        assertTrue(policy.fullScanCount() > 0);
        policy.reset();
        assertEquals(0L, policy.fullScanCount());
        assertEquals(0L, policy.skippedCount());
        // reset 之后同一 tick 应当重新可以决策
        assertEquals(SubLevelRefreshPolicy.Mode.FULL, policy.decide(0, false, false, true));
    }

    @Test
    void testScanBudgetIsAtLeastTenTimesLowerThanEveryTick() {
        // 性能证据的汇总断言：把"每 tick 全量枚举"当作基线 1.0，
        // 无人声明范围时应当降到 ≤ 0.1，有人声明范围时降到 0。
        // 这条断言的作用是守住常量：谁把 DEFAULT_FULL_SCAN_INTERVAL_TICKS 改回 1，
        // 或者把"有范围"这条分支删掉，这里立刻会红。
        int ticks = 1000;
        SubLevelRefreshPolicy fallback = new SubLevelRefreshPolicy();
        long fallbackScans = run(fallback, 0, ticks, false, tick -> false).full();

        SubLevelRefreshPolicy ranged = new SubLevelRefreshPolicy();
        ranged.decide(0, false, false, true);
        long rangedScans = run(ranged, 1, ticks, true, tick -> false).full();

        assertTrue(fallbackScans * 10 <= ticks,
                "无人声明范围时，枚举次数必须比'每 tick 一次'低至少 10 倍，实际：" + fallbackScans + "/" + ticks);
        assertEquals(0L, rangedScans,
                "有人声明范围时，稳态下不该有全量枚举，实际：" + rangedScans + "/" + ticks);
    }
}
