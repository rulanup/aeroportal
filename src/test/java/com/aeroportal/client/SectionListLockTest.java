package com.aeroportal.client;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 区段列表锁与 {@code renderSectionLayer} HEAD 强制还原的真值表。
 *
 * <p>真机事故：
 * <ul>
 *   <li>收集 1590 个区段，{@code applyFrustum} 清空重填后只剩 16 个；</li>
 *   <li>{@code 19:53:24 (frame=4)}：同一 {@code depth=1} 槽位内 {@code inFrustum=351} 且
 *       {@code applyFrustumBlocked=false}，进入 {@code renderSectionLayer} 时仍被另一路径换成仅剩 4 个区段。</li>
 * </ul>
 */
class SectionListLockTest {

    @Test
    void exactSlotRejectsRingAliasesAndUsesHalfOpenNegativeEdges() {
        assertTrue(SectionListLock.containsColumn(-16, 16, -16, 16));
        assertTrue(SectionListLock.containsColumn(-16, 16, -.001, 31.999));
        assertFalse(SectionListLock.containsColumn(-16, 16, 0, 31));
        assertFalse(SectionListLock.containsColumn(-16, 16, -16, 32));
        assertFalse(SectionListLock.containsColumn(-16, 16, 192, 16));
    }

    @Test
    void repeatedGraphUpdatesUseOnlyTheCurrentPassAndItsOwnDepth() {
        SectionListLock.resetAll();
        try {
            var list = new ArrayList<>(List.of(2, 7));
            SectionListLock.captureSnapshot(true, 1, list);
            list.clear();
            assertTrue(SectionListLock.reuseCollection(1, list));
            assertEquals(List.of(2, 7), list);
            SectionListLock.markForcedEmpty(2);
            assertTrue(SectionListLock.reuseCollection(2, list));
            assertTrue(list.isEmpty());
            SectionListLock.clearDepth(1);
            assertFalse(SectionListLock.reuseCollection(1, list));
        } finally {
            SectionListLock.resetAll();
        }
    }

    @BeforeEach
    void setUp() {
        SectionListLock.resetAll();
    }

    @Test
    void locksWhenPortalViewCollectedSections() {
        assertTrue(SectionListLock.shouldSkipApplyFrustum(true, 1590),
                "离屏通道已收集区段时必须拦住原版清空");
        assertTrue(SectionListLock.shouldSkipApplyFrustum(true, 1),
                "哪怕只收集到 1 个区段，那也是我们自己算出来的结果，不该被覆盖");
    }

    @Test
    void doesNotLockOutsidePortalView() {
        // 主画面通道必须完全交给原版：它要按玩家视锥做遮挡图增量更新
        assertFalse(SectionListLock.shouldSkipApplyFrustum(false, 1590));
        assertFalse(SectionListLock.shouldSkipApplyFrustum(false, 0));
    }

    @Test
    void doesNotLockWhenNothingWasCollected() {
        // 收集数为 0 说明我们自己没填成功（例如 ViewArea 尚未就绪）；
        // 这时锁死一个空列表只会让门内彻底变黑，不如让原版兜底
        assertFalse(SectionListLock.shouldSkipApplyFrustum(true, 0));
        assertFalse(SectionListLock.shouldSkipApplyFrustum(true, -1));
    }

    @Test
    void refillOnlyWhenSizeDivergedFromCollected() {
        // 不变式：visibleAtDraw == inFrustum。不等才重填
        assertTrue(SectionListLock.needsRefill(true, 1590, 16),
                "收集 1590 却只剩 16 个：必须按虚拟视锥重填");
        assertFalse(SectionListLock.needsRefill(true, 1590, 1590),
                "数量一致时不得重填：每帧多扫一遍 1.5 万个区段是白给的开销");
        assertFalse(SectionListLock.needsRefill(false, 1590, 16),
                "主画面通道不做重填");
        assertFalse(SectionListLock.needsRefill(true, 0, 0),
                "没收集过就没什么可重填");
    }

    @Test
    void restoresFullSnapshotAtRenderSectionLayerHeadWhenShrunkFrom351To4() {
        List<String> collected = new ArrayList<>();
        for (int i = 0; i < 351; i++) {
            collected.add("sec-" + i);
        }
        SectionListLock.captureSnapshot(true, 1, collected);
        assertEquals(351, SectionListLock.snapshotSize(1));

        // 模拟进入 renderSectionLayer 前被不经过 applyFrustum 的路径篡改只剩 4 个区段
        List<String> liveVisibleSections = new ArrayList<>(List.of("sec-0", "sec-1", "sec-2", "sec-3"));
        assertTrue(SectionListLock.restoreSnapshot(true, 1, liveVisibleSections),
                "列表被缩水时必须强制从快照还原");
        assertEquals(351, liveVisibleSections.size(),
                "还原后 visibleAtDraw 必须严格等于 inFrustum (351)");
        assertEquals(collected, liveVisibleSections, "还原后区段元素与排序必须逐项一致");

        // 已经一致时不得重复清空复制
        assertFalse(SectionListLock.restoreSnapshot(true, 1, liveVisibleSections));
    }

    @Test
    void snapshotsAreIsolatedByRenderDepthAndClearedSafely() {
        List<String> depth1 = List.of("outer-0", "outer-1", "outer-2");
        List<String> depth2 = List.of("inner-0");
        SectionListLock.captureSnapshot(true, 1, depth1);
        SectionListLock.captureSnapshot(true, 2, depth2);

        List<String> target1 = new ArrayList<>();
        List<String> target2 = new ArrayList<>();
        assertTrue(SectionListLock.restoreSnapshot(true, 1, target1));
        assertTrue(SectionListLock.restoreSnapshot(true, 2, target2));
        assertEquals(depth1, target1, "内层快照不得覆盖外层 depth=1 快照");
        assertEquals(depth2, target2);

        // 主画面通道不得触碰快照
        List<String> mainTarget = new ArrayList<>(List.of("main-only"));
        assertFalse(SectionListLock.restoreSnapshot(false, 1, mainTarget));
        assertEquals(List.of("main-only"), mainTarget);

        SectionListLock.clearDepth(1);
        assertEquals(-1, SectionListLock.snapshotSize(1));
        assertEquals(1, SectionListLock.snapshotSize(2));
    }

    /**
     * 显式"强制为空"状态的真值表。
     *
     * <p>真机根因：虚拟相机落在主相机 ViewArea 网格之外时，收集阶段必须交回空列表，
     * 但空列表天生不会进 {@link SectionListLock#captureSnapshot}（见其对空列表的早退），
     * 于是单凭"有没有快照"分不清"还没收集"与"收集后确实为空"。{@code markForcedEmpty}
     * 就是补上这个区分：标记为真时，{@code applyFrustum}/绘制期兜底都不得再让任何路径
     * 往列表里塞回区段——这是"门框内细绿带/孤立三角锥"那个 bug 的根治点。
     */
    @Test
    void forcedEmptyMarksAndClearsIndependentlyOfSnapshot() {
        assertFalse(SectionListLock.isForcedEmpty(1), "初始状态不得是强制为空");

        SectionListLock.markForcedEmpty(1);
        assertTrue(SectionListLock.isForcedEmpty(1), "标记后必须读到强制为空");
        // markForcedEmpty 必须同时清掉旧快照：否则 restoreSnapshot 会拿上一帧的非空快照
        // 把刚清空的列表重新填满，等于白标记。
        assertEquals(-1, SectionListLock.snapshotSize(1),
                "强制为空时不得残留旧快照，否则 restoreSnapshot 会把列表重新填满");

        SectionListLock.clearForcedEmpty(1);
        assertFalse(SectionListLock.isForcedEmpty(1), "清除后必须恢复为非强制为空");
    }

    @Test
    void forcedEmptyIsIsolatedByDepthAndResetByClearDepthAndResetAll() {
        SectionListLock.markForcedEmpty(1);
        SectionListLock.markForcedEmpty(2);
        assertTrue(SectionListLock.isForcedEmpty(1));
        assertTrue(SectionListLock.isForcedEmpty(2));

        // clearDepth 只清自己那一层，不能把别的递归深度一起误清
        SectionListLock.clearDepth(1);
        assertFalse(SectionListLock.isForcedEmpty(1), "clearDepth 必须清掉对应深度的强制空标记");
        assertTrue(SectionListLock.isForcedEmpty(2), "clearDepth(1) 不得影响 depth=2 的标记");

        SectionListLock.resetAll();
        assertFalse(SectionListLock.isForcedEmpty(2), "resetAll 必须清空所有深度的强制空标记");
    }

    /**
     * {@code shouldForceEmptyOutsideViewArea} 的真值表：三个输入里只要有一个不满足就不能强制为空。
     *
     * <p>这是从两处 Mixin（{@code LevelRendererMixin#aeroportal$collectPortalSections}、
     * {@code SectionOcclusionGraphMixin#aeroportal$collectFromViewArea}）里抽出来的共享纯判据，
     * 单独钉死它能在没有真机环境的前提下覆盖"虚拟相机落在主相机 ViewArea 外必须交回空列表"这条修复。
     */
    @Test
    void forceEmptyOutsideViewAreaOnlyWhenAllThreeConditionsHold() {
        assertTrue(SectionListLock.shouldForceEmptyOutsideViewArea(true, true, false),
                "离屏通道 + 有虚拟相机坐标 + 落在网格外，必须强制为空");

        assertFalse(SectionListLock.shouldForceEmptyOutsideViewArea(false, true, false),
                "不在离屏通道时不得强制为空：主画面通道必须交给原版");
        assertFalse(SectionListLock.shouldForceEmptyOutsideViewArea(true, false, false),
                "没有虚拟相机坐标（退化场景）时判据不适用，不得强制为空");
        assertFalse(SectionListLock.shouldForceEmptyOutsideViewArea(true, true, true),
                "虚拟相机确实在主相机网格内时是正常场景，必须走标准收集，不得强制为空");
    }
}
