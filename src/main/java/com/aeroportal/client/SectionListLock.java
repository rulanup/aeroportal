package com.aeroportal.client;

import java.util.ArrayList;
import java.util.List;

/**
 * 离屏通道对 {@code LevelRenderer.visibleSections} 的"锁"判据与按递归深度隔离的列表快照缓存。
 *
 * <h2>为什么不能只靠拦 {@code applyFrustum}</h2>
 * <p>实机日志（{@code 19:53:24, frame=4}）证明：即使同一 {@code depth=1} 槽位内已收集到
 * {@code inFrustum=351}，在 {@code applyFrustumBlocked=false} 的情况下进入
 * {@code renderSectionLayer} 时列表仍被原版或兼容模组路径清空替换成了仅剩 4 个区段。
 * 因此必须在收集完成时按递归深度缓存完整区段列表快照，并在 {@code setupRender} 结束与
 * {@code renderSectionLayer} 入口（HEAD）强制还原，保证 {@code visibleAtDraw == inFrustum}。
 */
public final class SectionListLock {

    private static final List<?>[] SNAPSHOTS = new List<?>[PortalSectionProbe.MAX_DEPTH];
    private static final Object LOCK = new Object();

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
     * 绘制前是否需要按虚拟视锥重填一次（无快照时的兜底判据）。
     */
    public static boolean needsRefill(boolean renderingPortalView, int collectedSections, int currentSize) {
        return renderingPortalView && collectedSections > 0 && currentSize != collectedSections;
    }

    /**
     * 缓存当前递归深度收集到的完整可见区段列表。
     *
     * <p>收集列表为空时不覆盖已有快照，避免 ViewArea 尚未就绪时把有效列表抹成空。
     */
    public static <T> void captureSnapshot(boolean renderingPortalView, int depth, List<T> sections) {
        if (!renderingPortalView || sections == null || sections.isEmpty()) {
            return;
        }
        int slot = PortalSectionProbe.indexOf(depth);
        List<T> copy = new ArrayList<>(sections);
        synchronized (LOCK) {
            SNAPSHOTS[slot] = copy;
        }
    }

    /**
     * 在 {@code setupRender} 结束或 {@code renderSectionLayer} HEAD 强制用缓存快照还原
     * {@code visibleSections}，防止中途任何原版或第三方管线路径篡改列表。
     *
     * @return {@code true} 表示确实检测到偏移并执行了还原；{@code false} 表示本来一致或无快照
     */
    @SuppressWarnings("unchecked")
    public static <T> boolean restoreSnapshot(boolean renderingPortalView, int depth, List<T> target) {
        if (!renderingPortalView || target == null) {
            return false;
        }
        int slot = PortalSectionProbe.indexOf(depth);
        List<T> cached;
        synchronized (LOCK) {
            cached = (List<T>) SNAPSHOTS[slot];
        }
        if (cached == null || cached.isEmpty()) {
            return false;
        }
        if (sameElements(target, cached)) {
            return false;
        }
        target.clear();
        target.addAll(cached);
        return true;
    }

    /** 当前深度缓存的区段数（未缓存返回 -1）。 */
    public static int snapshotSize(int depth) {
        int slot = PortalSectionProbe.indexOf(depth);
        synchronized (LOCK) {
            List<?> cached = SNAPSHOTS[slot];
            return cached == null ? -1 : cached.size();
        }
    }

    /** 退出某一层离屏通道时释放该层缓存，避免跨通道/跨帧持有过期的区段引用。 */
    public static void clearDepth(int depth) {
        int slot = PortalSectionProbe.indexOf(depth);
        synchronized (LOCK) {
            SNAPSHOTS[slot] = null;
        }
    }

    /** 每帧主画面通道开始前清空所有深度缓存。 */
    public static void resetAll() {
        synchronized (LOCK) {
            for (int i = 0; i < SNAPSHOTS.length; i++) {
                SNAPSHOTS[i] = null;
            }
        }
    }

    private static <T> boolean sameElements(List<T> a, List<T> b) {
        int size = a.size();
        if (size != b.size()) {
            return false;
        }
        for (int i = 0; i < size; i++) {
            if (a.get(i) != b.get(i)) {
                return false;
            }
        }
        return true;
    }
}
