package com.aeroportal.frame;

import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link InterestRanges} 的策略测试。
 *
 * <p>这个类不碰 Minecraft、不碰 Sable：所有断言都是"给定一组范围，取走的结果必须是什么"。
 * 之所以值得写这么细，是因为这里的每一条策略都直接决定每 tick 的枚举次数，
 * 而枚举次数在游戏里既看不见也测不出（只能靠 profiler），
 * 一旦被后人"顺手简化"就会悄悄退化成全量扫描。
 */
class InterestRangesTest {

    /** 造一个以 (x,y,z) 为最小角、边长为 size 的立方体。 */
    private static InterestRanges.Box cube(double x, double y, double z, double size) {
        return new InterestRanges.Box(x, y, z, x + size, y + size, z + size);
    }

    @Test
    void testEmptyRangesDrainToNothing() {
        InterestRanges ranges = new InterestRanges();
        assertEquals(0, ranges.pendingCount(), "新建的集合不该有待处理的声明");
        List<InterestRanges.Box> drained = ranges.drain();
        assertTrue(drained.isEmpty(), "没有声明时 drain 必须返回空列表，而不是 null 或含空盒的列表");
        assertNotNull(drained, "返回空列表而不是 null，调用方才能直接 for-each");
    }

    @Test
    void testSameBoxDeclaredTwiceDrainsOnce() {
        // 这是"同一 tick 重复请求幂等"的核心用例：渲染帧与服务端 tick 都会声明同一个盒子
        InterestRanges ranges = new InterestRanges();
        InterestRanges.Box box = cube(0, 64, 0, 16);
        assertTrue(ranges.add(box));
        assertTrue(ranges.add(box));
        assertTrue(ranges.add(box));
        List<InterestRanges.Box> drained = ranges.drain();
        assertEquals(1, drained.size(), "同一个盒子声明 N 次只能产生 1 次查询，实际：" + drained);
        assertEquals(box, drained.get(0), "去重不能改动盒子本身");
    }

    @Test
    void testDrainIsIdempotentAcrossCalls() {
        InterestRanges ranges = new InterestRanges();
        InterestRanges.Box box = cube(0, 64, 0, 16);
        ranges.add(box);
        assertEquals(List.of(box), ranges.drain());
        assertTrue(ranges.drain().isEmpty(), "取走即清空：第二次 drain 必须为空，否则同一批范围会被重复枚举");
        // 再声明一次仍然得到同样的结果（不依赖任何内部状态残留）
        ranges.add(box);
        assertEquals(List.of(box), ranges.drain());
    }

    @Test
    void testOverlappingBoxesMergeIntoOne() {
        InterestRanges ranges = new InterestRanges();
        // 两扇门挨在一起：两个 16 格的盒子在 x 上重叠 6 格
        ranges.add(cube(0, 64, 0, 16));
        ranges.add(cube(10, 64, 0, 16));
        List<InterestRanges.Box> drained = ranges.drain();
        assertEquals(1, drained.size(), "相交的盒子必须合并成一次查询，实际：" + drained);
        InterestRanges.Box merged = drained.get(0);
        assertEquals(0.0, merged.minX());
        assertEquals(26.0, merged.maxX(), "合并结果必须覆盖两个输入（0..16 与 10..26 → 0..26）");
    }

    @Test
    void testIdenticalBoxesFromDifferentCallersMerge() {
        InterestRanges ranges = new InterestRanges();
        // 两个调用方（渲染 + 传送）各自算出了同一个门框附近的范围，但不共享对象
        ranges.add(cube(100, 64, 100, 8));
        ranges.add(cube(100, 64, 100, 8));
        assertEquals(1, ranges.drain().size());
    }

    @Test
    void testFarApartBoxesAreNotMerged() {
        // 关键反例：两个相距 100 格的小盒子如果合并，并集是一个 110 格长的盒子，
        // 会把中间所有的船都拉进来——那就等于把"按范围查"退化回"全世界查"。
        InterestRanges ranges = new InterestRanges();
        ranges.add(cube(0, 64, 0, 10));
        ranges.add(cube(100, 64, 0, 10));
        List<InterestRanges.Box> drained = ranges.drain();
        assertEquals(2, drained.size(),
                "相隔 100 格的两个 10 格盒子必须保持独立，合并会让并集体积膨胀 5.5 倍，实际：" + drained);
    }

    @Test
    void testNearbyBoxesMergeWhenGrowthIsCheap() {
        // 相邻但不重叠：并集只比两者之和大 1 倍（间距等于边长），仍值得合并
        InterestRanges ranges = new InterestRanges();
        ranges.add(cube(0, 64, 0, 10));
        ranges.add(cube(10, 64, 0, 10));
        List<InterestRanges.Box> drained = ranges.drain();
        assertEquals(1, drained.size(), "紧邻的盒子合并后体积只翻倍，应当合并，实际：" + drained);
        assertEquals(20.0, drained.get(0).maxX());
    }

    @Test
    void testBoxCountIsCappedKeepingLargestVolumes() {
        InterestRanges ranges = new InterestRanges();
        // 12 个互不相交、体积递增的盒子：只有体积最大的 8 个应当活下来
        for (int i = 0; i < 12; i++) {
            ranges.add(cube(i * 1000.0, 64, 0, (i + 1) * 10.0));
        }
        List<InterestRanges.Box> drained = ranges.drain();
        assertEquals(InterestRanges.MAX_BOXES, drained.size(),
                "合并后仍超上限时必须裁剪到 MAX_BOXES，否则查询次数会随门数线性增长");
        for (InterestRanges.Box box : drained) {
            assertTrue(box.minX() >= 4000.0,
                    "应当保留体积最大的 8 个（i=4..11），实际留下了 minX=" + box.minX());
        }
        // 保留下来的必须仍然有序（排序是可复现性的保证）
        for (int i = 1; i < drained.size(); i++) {
            assertTrue(drained.get(i - 1).minX() <= drained.get(i).minX(), "输出必须按坐标有序");
        }
    }

    @Test
    void testPendingListIsBounded() {
        // "只声明不刷新"的调用方：列表必须有兜底上限，否则一天的会话就能攒出百万条
        InterestRanges ranges = new InterestRanges();
        for (int i = 0; i < 500; i++) {
            ranges.add(cube(i * 5000.0, 64, 0, 4));
        }
        assertTrue(ranges.pendingCount() <= InterestRanges.MAX_PENDING,
                "待处理列表必须被压回上限，实际：" + ranges.pendingCount());
    }

    @Test
    void testOversizedBoxIsClippedAroundCenter() {
        InterestRanges ranges = new InterestRanges();
        // 一个 2000 格的"关注范围"：多半是把 plot 坐标当成世界坐标了
        ranges.add(new InterestRanges.Box(-1000, -1000, -1000, 1000, 1000, 1000));
        List<InterestRanges.Box> drained = ranges.drain();
        assertEquals(1, drained.size());
        InterestRanges.Box clipped = drained.get(0);
        double half = InterestRanges.MAX_EXTENT * 0.5;
        assertEquals(-half, clipped.minX(), 1e-9, "超大范围必须按中心裁到 MAX_EXTENT");
        assertEquals(half, clipped.maxX(), 1e-9);
        assertEquals(0.0, clipped.minX() + clipped.maxX(), 1e-9, "裁剪必须保持中心不变");
    }

    @Test
    void testBoxOutsideWorldIsDropped() {
        InterestRanges ranges = new InterestRanges();
        // 世界坐标上限是 ±3e7，4e7 之外不可能有方块
        assertFalse(ranges.add(new InterestRanges.Box(4.0e7, 64, 4.0e7, 4.0e7 + 16, 80, 4.0e7 + 16)),
                "完全在世界之外的范围必须被丢弃");
        assertEquals(0, ranges.pendingCount());
    }

    @Test
    void testNonFiniteCoordinatesAreRejected() {
        InterestRanges ranges = new InterestRanges();
        assertFalse(ranges.add(new InterestRanges.Box(Double.NaN, 0, 0, 16, 16, 16)), "NaN 坐标必须被拒绝");
        assertFalse(ranges.add(new InterestRanges.Box(0, 0, 0, Double.POSITIVE_INFINITY, 16, 16)),
                "Inf 坐标必须被拒绝");
        assertFalse(ranges.add(null), "null 必须被安全拒绝");
        assertEquals(0, ranges.pendingCount(), "坏输入不允许进入查询列表——否则会变成一次全量扫描");
        assertTrue(ranges.drain().isEmpty());
    }

    @Test
    void testReversedCornersAreNormalizedByFactory() {
        InterestRanges ranges = new InterestRanges();
        // 调用方从两个角算出来的顺序不固定：用显式的 of() 归一化。
        // 直接 new 一个 min/max 传反的盒子会被当成空盒丢掉——"传反"与"空盒"
        // 在数学上无法区分，这一点由 testReversedCornersWithoutFactoryAreRejected 钉住。
        ranges.add(InterestRanges.Box.of(16, 80, 16, 0, 64, 0));
        List<InterestRanges.Box> drained = ranges.drain();
        assertEquals(1, drained.size());
        assertEquals(0.0, drained.get(0).minX());
        assertEquals(16.0, drained.get(0).maxX());
        assertEquals(64.0, drained.get(0).minY());
        assertEquals(80.0, drained.get(0).maxY());
    }

    @Test
    void testReversedCornersWithoutFactoryAreRejected() {
        // 这条是回归测试：第一版实现会在构造器里自动交换 min/max，
        // 结果把 EMPTY(0,0,0,-1,-1,-1) 自己换成了一个合法的 1×1×1 盒子，
        // 于是"空盒"永远不为空，add() 会把垃圾范围放进查询列表。
        assertTrue(InterestRanges.Box.EMPTY.isEmpty(), "EMPTY 必须始终为空盒");
        assertEquals(0.0, InterestRanges.Box.EMPTY.volume());
        InterestRanges ranges = new InterestRanges();
        assertFalse(ranges.add(InterestRanges.Box.EMPTY), "空盒不允许进入查询列表");
        assertFalse(ranges.add(new InterestRanges.Box(16, 80, 16, 0, 64, 0)),
                "min/max 传反的盒子按空盒处理（需要归一化请用 Box.of）");
        assertEquals(0, ranges.pendingCount());
    }

    @Test
    void testAroundRejectsNegativeRadius() {
        InterestRanges ranges = new InterestRanges();
        assertFalse(ranges.add(InterestRanges.Box.around(0, 64, 0, -1)), "负半径必须归成空盒");
        assertTrue(ranges.add(InterestRanges.Box.around(0, 64, 0, 8)));
        assertEquals(1, ranges.drain().size());
    }

    @Test
    void testMergeThroughputIsNotPathological() {
        // 纯逻辑层的性能下限守卫：合并算法是 O(n²)，但 n 被压到个位数，
        // 所以"每 tick 几十次 add + 一次 drain"必须是微秒级的。
        // 这里用宽松上限（2 秒 / 20 万轮）只拦"退化成 O(n³) 或每次分配巨量对象"的改动，
        // 不断言具体耗时（那会让 CI 在不同机器上飘）。
        // 先跑一段预热再计时：JIT 没编译完时解释执行慢一个数量级，
        // 不预热会让这条"性能下限守卫"变成随构建机负载飘红的随机失败。
        InterestRanges warmup = new InterestRanges();
        for (int i = 0; i < 20_000; i++) {
            for (int d = 0; d < 8; d++) {
                warmup.add(cube(d % 4 * 6.0, 64, 0, 16));
            }
            warmup.drain();
        }
        InterestRanges ranges = new InterestRanges();
        int rounds = 200_000;
        long start = System.nanoTime();
        for (int i = 0; i < rounds; i++) {
            // 模拟一帧：8 扇门各自声明一个范围，其中一半重叠
            for (int d = 0; d < 8; d++) {
                ranges.add(cube(d % 4 * 6.0, 64, 0, 16));
            }
            ranges.drain();
        }
        long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
        // 上限放宽到 10 秒：这条用例要拦的是"复杂度退化"（那会是几十倍到几个数量级的差别），
        // 而不是"构建机当时忙"。收紧到 2 秒只会在共享构建机上随机变红，反而训练人忽略它。
        assertTrue(elapsedMs < 10_000L,
                rounds + " 轮 add+drain 耗时 " + elapsedMs + "ms，超过 10000ms 说明合并算法退化");
    }
}
