package com.aeroportal.client;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 探针分层隔离：不同递归深度的读数必须互不覆盖。
 *
 * <p>这条用例针对的是一台真机误判：六个静态字段被"最深一层"覆盖，快照里
 * {@code inFrustum} 来自最外层、{@code visibleAtDraw} 来自最内层，并排印成
 * "857 → 13"，被读成"绘制前列表被清空"。分层之后这种并排读数在结构上不可能再发生。
 */
class PortalSectionProbeTest {

    @BeforeEach
    void setUp() {
        PortalSectionProbe.reset();
    }

    @Test
    void testDepthsAreIsolated() {
        PortalSectionProbe.recordCollection(1, 857, 716, 206, 900);
        PortalSectionProbe.recordDraw(1, 857, 206, "(0.0,0.0,0.0)");
        PortalSectionProbe.recordCollection(2, 13, 12, 12, 13);
        PortalSectionProbe.recordDraw(2, 13, 12, "(1.0,2.0,3.0)");

        PortalSectionProbe.Slot outer = PortalSectionProbe.slot(1);
        PortalSectionProbe.Slot inner = PortalSectionProbe.slot(2);

        assertEquals(857, outer.inFrustum(), "最外层读数必须保持自己的值");
        assertEquals(857, outer.visibleAtDraw(), "最外层绘制期读数不能被内层覆盖");
        assertEquals(13, inner.inFrustum(), "内层读数独立");
        assertEquals(13, inner.visibleAtDraw());
        // 这正是被误读的那一对数字：现在它们分属不同槽位，不再并排出现
        assertEquals(2, PortalSectionProbe.deepestRecorded());
    }

    @Test
    void testCollectionAndDrawAccumulateOnTheSameSlot() {
        PortalSectionProbe.recordCollection(1, 500, 400, 300, 450);
        PortalSectionProbe.recordDraw(1, 480, 300, "(4.0,5.0,6.0)");

        PortalSectionProbe.Slot slot = PortalSectionProbe.slot(1);
        assertEquals(500, slot.inFrustum(), "绘制期写入不得清掉收集期读数");
        assertEquals(400, slot.compiled());
        assertEquals(300, slot.drawableSolid());
        assertEquals(450, slot.drawableAny());
        assertEquals(480, slot.visibleAtDraw());
        assertEquals(300, slot.drawn());
        assertEquals("(4.0,5.0,6.0)", slot.center());
    }

    @Test
    void testOutOfRangeDepthsAreClampedInsteadOfThrowing() {
        PortalSectionProbe.recordCollection(-3, 1, 1, 1, 1);
        PortalSectionProbe.recordCollection(99, 7, 7, 7, 7);
        assertEquals(7, PortalSectionProbe.slot(99).inFrustum(), "越界深度必须夹到最后一个槽位");
        assertEquals(PortalSectionProbe.MAX_DEPTH - 1, PortalSectionProbe.indexOf(99));
        assertEquals(0, PortalSectionProbe.indexOf(-1));
        // 渲染线程不允许因为一次坏深度抛异常
        assertEquals(7, PortalSectionProbe.slot(PortalSectionProbe.MAX_DEPTH - 1).inFrustum());
    }

    @Test
    void testResetClearsEveryDepth() {
        PortalSectionProbe.recordCollection(1, 100, 100, 100, 100);
        PortalSectionProbe.recordDraw(1, 90, 90, "x");
        assertTrue(PortalSectionProbe.slot(1).recorded());

        PortalSectionProbe.reset();
        assertFalse(PortalSectionProbe.slot(1).recorded(), "reset 之后不得残留上一帧读数");
        assertEquals(-1, PortalSectionProbe.deepestRecorded());
    }

    @Test
    void testInnerSummarySkipsOutermostAndUnrecordedDepths() {
        PortalSectionProbe.recordCollection(1, 857, 716, 206, 900);
        PortalSectionProbe.recordCollection(2, 13, 12, 12, 13);
        PortalSectionProbe.recordDraw(2, 13, 12, "(1.0,2.0,3.0)");

        String inner = PortalSectionProbe.describeInner(1);
        assertFalse(inner.contains("in=857"), "最外层不该出现在内层汇总里");
        assertTrue(inner.contains("d2["), "内层必须出现在汇总里");
        assertTrue(inner.contains("in=13"), "内层读数必须带上");

        // 只记录最外层时，内层汇总必须为空（否则 note 会塞一堆无意义的空槽）
        PortalSectionProbe.reset();
        PortalSectionProbe.recordCollection(1, 857, 716, 206, 900);
        assertEquals("", PortalSectionProbe.describeInner(1),
                "只记录了最外层时汇总应为空");
    }

    @Test
    void testFirstFrameProbeResetClearsStaleCollectedCountAndRecordsNonMinusOneSlot() {
        // 模拟上一帧残留的收集计数，首帧主通道重置后不得留给跳过的帧冒充
        PortalRenderHook.probeCollectedSections = 953;
        PortalRenderHook.probeSectionsInFrustum = 953;
        PortalRenderHook.resetFrameProbes();

        assertEquals(-1, PortalRenderHook.probeCollectedSections,
                "主帧重置必须清空上一帧残留的 probeCollectedSections");
        assertEquals(0, PortalRenderHook.probeSectionsInFrustum);
        assertFalse(PortalSectionProbe.slot(1).recorded(),
                "首帧重置后 depth=1 槽位在收集前应为空，不得残留上一帧读数");

        // 首帧实际跑完收集与绘制后，槽位所有关键字段均非 -1 且满足 visibleAtDraw == inFrustum, drawn == drawableAny
        PortalSectionProbe.recordCollection(1, 351, 299, 171, 210);
        PortalSectionProbe.recordDraw(1, 351, 210, "(-4.0,-56.0,12.0)");
        PortalSectionProbe.Slot firstFrame = PortalSectionProbe.slot(1);
        assertTrue(firstFrame.recorded());
        assertEquals(351, firstFrame.inFrustum());
        assertEquals(351, firstFrame.visibleAtDraw());
        assertEquals(210, firstFrame.drawableAny());
        assertEquals(210, firstFrame.drawn());
    }
}
