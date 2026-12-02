package com.aeroportal.client;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 区段列表锁的真值表。
 *
 * <p>真机事故：离屏通道收集到 1590 个区段，绘制期只剩 16 个（{@code inFrustum=1590 →
 * visibleAtDraw=16}），门内只剩孤岛。原因是原版 {@code setupRender} 的
 * {@code applyFrustum} 分支在离屏通道里每帧都会触发并清空重填。
 *
 * <p>这里把"什么时候该锁、什么时候必须让原版跑"钉住——尤其是最后两条：
 * 锁的语义必须建立在"我们自己确实收集到了东西"之上，否则会把一个空列表锁死。
 */
class SectionListLockTest {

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
}
