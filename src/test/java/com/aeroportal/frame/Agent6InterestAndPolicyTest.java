package com.aeroportal.frame;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * 验证 Phase 5 改动后的范围合并上限（优先在 MAX_EXTENT 内合并成并集盒而不丢覆盖范围）
 * 以及索引为空世界的 SubLevelRefreshPolicy 补扫节流。
 */
class Agent6InterestAndPolicyTest {

    private static InterestRanges.Box cube(double x, double y, double z, double size) {
        return new InterestRanges.Box(x, y, z, x + size, y + size, z + size);
    }

    @Test
    void cappedCompactionMergesUnionBoxesWithoutLosingAnyOriginalRange() {
        InterestRanges ranges = new InterestRanges();
        List<InterestRanges.Box> inputs = new java.util.ArrayList<>();
        // 12 个互不重叠、间距使体积膨胀超过 MERGE_GROWTH_FACTOR 的小盒，
        // 但彼此间距仍在 MAX_EXTENT (256) 跨度内，适合压缩成 <= 8 个并集盒。
        for (int i = 0; i < 12; i++) {
            var b = cube(i * 28.0, 64, 0, 16.0);
            inputs.add(b);
            ranges.add(b);
        }
        List<InterestRanges.Box> drained = ranges.drain();
        assertTrue(drained.size() <= InterestRanges.MAX_BOXES,
                "压缩后盒数不得超过 MAX_BOXES，实际：" + drained.size());
        for (InterestRanges.Box in : inputs) {
            boolean covered = drained.stream().anyMatch(out ->
                    out.minX() <= in.minX() && out.maxX() >= in.maxX()
                            && out.minY() <= in.minY() && out.maxY() >= in.maxY()
                            && out.minZ() <= in.minZ() && out.maxZ() >= in.maxZ());
            assertTrue(covered, "压缩不得丢弃任何原始关注范围：" + in + " 不在 " + drained + " 中");
        }
        for (InterestRanges.Box out : drained) {
            assertTrue(out.maxX() - out.minX() <= InterestRanges.MAX_EXTENT + 1.0e-6,
                    "压缩产生的并集盒单轴跨度不得超过 MAX_EXTENT：" + out);
            assertTrue(out.maxY() - out.minY() <= InterestRanges.MAX_EXTENT + 1.0e-6);
            assertTrue(out.maxZ() - out.minZ() <= InterestRanges.MAX_EXTENT + 1.0e-6);
        }
    }

    @Test
    void alwaysEmptyIndexIsThrottledByFullScanInterval() {
        SubLevelRefreshPolicy policy = new SubLevelRefreshPolicy(10, 20);
        int fullScans = 0;
        for (int tick = 0; tick < 1000; tick++) {
            if (policy.decide(tick, false, false, true) == SubLevelRefreshPolicy.Mode.FULL) {
                fullScans++;
            }
        }
        assertTrue(fullScans <= 105,
                "空世界索引为空时不应每 tick 全量扫描，1000 tick 应约 100 次全量，实际：" + fullScans);
        assertTrue(fullScans >= 90, "空世界仍须保留周期兜底补扫（新船出现可被发现），实际：" + fullScans);
    }

    @Test
    void emptyIndexFirstScanStillImmediateAndDoesNotStarveDeclaredRangesWhenNonEmpty() {
        SubLevelRefreshPolicy policy = new SubLevelRefreshPolicy(10, 20);
        assertEquals(SubLevelRefreshPolicy.Mode.FULL, policy.decide(0, true, false, true),
                "首帧从未全量过时即使有声明范围也应立即建立索引");
        assertEquals(SubLevelRefreshPolicy.Mode.RANGED, policy.decide(1, true, false, false),
                "非空索引且声明了范围时仍走 RANGED");
    }
}
