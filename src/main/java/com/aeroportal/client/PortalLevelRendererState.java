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
}
