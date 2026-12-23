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
    /**
     * 按深度标记"本层收集阶段已显式判定为空列表"（虚拟相机落在主相机 ViewArea 之外）。
     *
     * <p>与 {@link #SNAPSHOTS} 分开记：空快照天生不会被缓存（见 {@link #captureSnapshot}
     * 对空列表的早退），所以仅凭快照缺失无法区分"还没收集"与"收集后确实为空"。
     * 没有这个标记，{@code applyFrustum} 会在 {@code shouldSkipApplyFrustum} 判 false 时
     * 照常用主相机自己的 {@code offsetFrustum} 重新扫一遍 {@code viewArea.sections}，
     * 把刚清空的列表重新填成"主相机周围碰巧落入虚拟视锥边缘"的误判区段——这正是
     * 门框内细绿带/孤立三角锥那个 bug 的根因，必须在这里把它钉死为空。
     */
    private static final boolean[] FORCED_EMPTY = new boolean[PortalSectionProbe.MAX_DEPTH];
    private static final Object LOCK = new Object();

    public static boolean containsColumn(int originX, int originZ, double x, double z) {
        return x >= originX && x < originX + 16.0 && z >= originZ && z < originZ + 16.0;
    }

    /** Whether this view already owns a usable result, including a deliberately empty one. */
    public static <T> boolean reuseCollection(int depth, List<T> target) {
        if (isForcedEmpty(depth)) {
            target.clear();
            return true;
        }
        if (snapshotSize(depth) <= 0) return false;
        restoreSnapshot(true, depth, target);
        return true;
    }

    private SectionListLock() {
    }

    /** 标记本层收集阶段已显式判定为空（虚拟相机在 ViewArea 网格外）。 */
    public static void markForcedEmpty(int depth) {
        int slot = PortalSectionProbe.indexOf(depth);
        synchronized (LOCK) {
            FORCED_EMPTY[slot] = true;
            SNAPSHOTS[slot] = null;
        }
    }

    /** 本层是否处于"显式判定为空"状态：任何后续路径都不得再往列表里塞区段。 */
    public static boolean isForcedEmpty(int depth) {
        int slot = PortalSectionProbe.indexOf(depth);
        synchronized (LOCK) {
            return FORCED_EMPTY[slot];
        }
    }

    /** 清掉本层的"显式判定为空"标记：本次是一次正常（非强制清空）的收集。 */
    public static void clearForcedEmpty(int depth) {
        int slot = PortalSectionProbe.indexOf(depth);
        synchronized (LOCK) {
            FORCED_EMPTY[slot] = false;
        }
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
     * 纯判据：本层收集阶段是否应当放弃扫描主相机 {@code ViewArea} 并交回空列表。
     *
     * <p>抽成静态纯函数（而不是直接内联在 {@code LevelRendererMixin}/
     * {@code SectionOcclusionGraphMixin} 里）是为了能在没有真机 Mixin 环境的
     * JUnit 里单独钉死这条判据：三个输入只要有一个不满足就不能强制为空——
     * 不在离屏通道、没有虚拟相机坐标（退化场景，判据不适用）、或虚拟相机确实在
     * 主相机网格内（正常场景，必须走原版/标准收集）。
     *
     * @param renderingPortalView 当前是否处于离屏通道
     * @param hasVirtualCameraPos 当前层是否有虚拟相机坐标可用
     * @param insideMainViewArea  该虚拟相机坐标是否落在主相机 {@code ViewArea} 网格覆盖范围内
     */
    public static boolean shouldForceEmptyOutsideViewArea(boolean renderingPortalView,
                                                           boolean hasVirtualCameraPos,
                                                           boolean insideMainViewArea) {
        return renderingPortalView && hasVirtualCameraPos && !insideMainViewArea;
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
            FORCED_EMPTY[slot] = false;
        }
    }

    /** 每帧主画面通道开始前清空所有深度缓存。 */
    public static void resetAll() {
        synchronized (LOCK) {
            for (int i = 0; i < SNAPSHOTS.length; i++) {
                SNAPSHOTS[i] = null;
                FORCED_EMPTY[i] = false;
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
