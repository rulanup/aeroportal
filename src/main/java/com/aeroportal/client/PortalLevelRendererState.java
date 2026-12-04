package com.aeroportal.client;

import java.util.List;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.culling.Frustum;
import org.joml.Vector3d;
import org.joml.Vector4f;

/**
 * 供 {@link PortalRenderHook} 在重入 {@code LevelRenderer#renderLevel} 前后保存与恢复外层共享状态。
 *
 * <p>由 {@code LevelRendererMixin} 实现到原版 {@code LevelRenderer} 上。
 */
public interface PortalLevelRendererState {

    /**
     * 外层 {@code LevelRenderer} 的共享状态快照。
     */
    record Snapshot(
            Frustum cullingFrustum,
            Frustum capturedFrustum,
            boolean captureFrustum,
            Vector3d frustumPos,
            Vector4f[] frustumPoints,
            List<SectionRenderDispatcher.RenderSection> visibleSections,
            double prevCamX,
            double prevCamY,
            double prevCamZ,
            double prevCamRotX,
            double prevCamRotY,
            int lastCameraSectionX,
            int lastCameraSectionY,
            int lastCameraSectionZ,
            double xTransparentOld,
            double yTransparentOld,
            double zTransparentOld,
            int renderedEntities,
            int culledEntities) {
    }

    /** 保存当前外层渲染状态，并把重入期间不应生效的捕获状态临时置空。 */
    Snapshot aeroportal$pushPortalRenderState();

    /** 将 {@link #aeroportal$pushPortalRenderState()} 保存的外层渲染状态完整写回。 */
    void aeroportal$popPortalRenderState(Snapshot snapshot);

    /**
     * 用当前 {@code cullingFrustum}（= 离屏通道的虚拟相机视锥）重建 {@code visibleSections}。
     *
     * <p><b>为什么不靠 {@code SectionOcclusionGraph}：</b>原版那张图是从<b>主相机</b>所在区段
     * 沿可见性连通路径扩散的——门在两扇相距较远时，目标侧的区段根本不在同一条扩散链上，
     * 于是"已经编译好、也在虚拟视锥里"的区段一个都不会被收进来，门内只剩锚点周围一小块。
     * 这里改成对整张 ViewArea 做纯视锥测试，把"扩散连通性"这个前提整个去掉。
     *
     * @return 收集到的区段数（诊断用；{@code -1} 表示调用方拿不到 ViewArea）
     */
    int aeroportal$collectPortalSections();

    /**
     * 世界坐标 {@code (x, z)} 是否落在当前 ViewArea 的区段网格覆盖范围内。
     *
     * <p>ViewArea 的网格由 {@code LevelRenderer#setupRender} 按<b>玩家</b>位置重排、宽度等于
     * 渲染距离。虚拟相机跑出这张网格时，目标侧压根没有 {@code RenderSection} 对象可用——
     * 这不是视锥问题，也不是编译问题，任何离屏视锥改动都救不了。把这个判断暴露出来，
     * 是为了让"门内孤岛"能被一句读数直接归因，而不是又一轮猜测。
     */
    boolean aeroportal$isInsideViewArea(double x, double z);

    /** Read-only main-grid lookup; callers must check exact origins, since ViewArea is a ring. */
    SectionRenderDispatcher.RenderSection[] aeroportal$terrainSections();
}
