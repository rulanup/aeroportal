package com.aeroportal.client;

/**
 * 离屏通道对 {@code LevelRenderer.visibleSections} 的"锁"判据（纯函数，供单测直接打真值表）。
 *
 * <h2>为什么需要锁</h2>
 * <p>离屏通道用虚拟相机视锥收集完 {@code visibleSections} 之后，原版
 * {@code LevelRenderer#setupRender} 里还有一条分支会在**同一帧内**把它清空重填：
 *
 * <pre>
 * if (sectionOcclusionGraph.consumeFrustumUpdate() || 旋转档位变化) {
 *     applyFrustum(offsetFrustum(cullingFrustum));   // 内部 visibleSections.clear()
 * }
 * </pre>
 *
 * <p>旋转档位比较的是<b>虚拟相机</b>与上一帧缓存的档位：主画面刚写过缓存，
 * 离屏通道的虚拟相机朝向必然不同，于是这条分支在离屏通道里<b>每帧都会触发</b>。
 * 实测（真机 dump）：收集到 1590 个区段，绘制期只剩 16 个，门内只剩孤岛。
 *
 * <p>锁的语义：离屏通道自己收集过区段（{@code collectedSections > 0}）时，
 * 不允许原版这条路径再动它——收集用的视锥就是这一帧要画的那个视锥，
 * 重填既无必要，又会用另一个视锥把列表换成另一个结果。
 *
 * <p>收集数为 0 时<b>不锁</b>：那说明我们自己没填成功（例如 ViewArea 尚未就绪），
 * 此时让原版逻辑照常运行比锁死一个空列表更有用。
 */
public final class SectionListLock {

    private SectionListLock() {
    }

    /**
     * 是否应当阻止原版 {@code applyFrustum} 清空已收集的区段。
     *
     * @param renderingPortalView 当前是否处于离屏通道（{@code PortalRenderHook.isRenderingPortalView()}）
     * @param collectedSections   本次离屏通道已收集到的区段数（{@code probeSectionsInFrustum}）
     */
    public static boolean shouldSkipApplyFrustum(boolean renderingPortalView, int collectedSections) {
        return renderingPortalView && collectedSections > 0;
    }

    /**
     * 绘制前是否需要按虚拟视锥重填一次。
     *
     * <p>这是锁之外的**兜底**：万一还有别的路径改动了列表（原版新增分支、别的模组 mixin），
     * 这里按"当前长度与收集数不等"直接重填，保证 {@code visibleAtDraw == inFrustum} 这条不变式。
     */
    public static boolean needsRefill(boolean renderingPortalView, int collectedSections, int currentSize) {
        return renderingPortalView && collectedSections > 0 && currentSize != collectedSections;
    }
}
