package com.aeroportal.mixin.client;

import com.aeroportal.client.PortalLevelRendererState;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.util.ArrayList;
import javax.annotation.Nullable;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.culling.Frustum;
import org.joml.Vector3d;
import org.joml.Vector4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/**
 * 为 {@link LevelRenderer} 提供重入期间的状态快照与恢复能力，防止内层虚拟相机
 * 篡改外层主相机的 {@code capturedFrustum}、{@code visibleSections}、相机缓存与半透明排序坐标。
 */
@Mixin(LevelRenderer.class)
public abstract class LevelRendererMixin implements PortalLevelRendererState {

    @Shadow
    @Final
    private ObjectArrayList<SectionRenderDispatcher.RenderSection> visibleSections;

    @Shadow
    private Frustum cullingFrustum;

    @Shadow
    private boolean captureFrustum;

    @Shadow
    @Nullable
    private Frustum capturedFrustum;

    @Shadow
    @Final
    private Vector4f[] frustumPoints;

    @Shadow
    @Final
    private Vector3d frustumPos;

    @Shadow
    private double prevCamX;

    @Shadow
    private double prevCamY;

    @Shadow
    private double prevCamZ;

    @Shadow
    private double prevCamRotX;

    @Shadow
    private double prevCamRotY;

    @Shadow
    private int lastCameraSectionX;

    @Shadow
    private int lastCameraSectionY;

    @Shadow
    private int lastCameraSectionZ;

    @Shadow
    private double xTransparentOld;

    @Shadow
    private double yTransparentOld;

    @Shadow
    private double zTransparentOld;

    @Shadow
    private int renderedEntities;

    @Shadow
    private int culledEntities;

    @Override
    public Snapshot aeroportal$pushPortalRenderState() {
        Vector4f[] pointsCopy = new Vector4f[this.frustumPoints.length];
        for (int i = 0; i < this.frustumPoints.length; i++) {
            Vector4f p = this.frustumPoints[i];
            pointsCopy[i] = p == null ? null : new Vector4f(p);
        }
        Snapshot snapshot = new Snapshot(
                this.cullingFrustum,
                this.capturedFrustum,
                this.captureFrustum,
                new Vector3d(this.frustumPos),
                pointsCopy,
                new ArrayList<>(this.visibleSections),
                this.prevCamX,
                this.prevCamY,
                this.prevCamZ,
                this.prevCamRotX,
                this.prevCamRotY,
                this.lastCameraSectionX,
                this.lastCameraSectionY,
                this.lastCameraSectionZ,
                this.xTransparentOld,
                this.yTransparentOld,
                this.zTransparentOld,
                this.renderedEntities,
                this.culledEntities);
        this.capturedFrustum = null;
        this.captureFrustum = false;
        return snapshot;
    }

    @Override
    public void aeroportal$popPortalRenderState(Snapshot snapshot) {
        if (snapshot == null) {
            return;
        }
        this.cullingFrustum = snapshot.cullingFrustum();
        this.capturedFrustum = snapshot.capturedFrustum();
        this.captureFrustum = snapshot.captureFrustum();
        this.frustumPos.set(snapshot.frustumPos());
        Vector4f[] savedPoints = snapshot.frustumPoints();
        for (int i = 0; i < this.frustumPoints.length && i < savedPoints.length; i++) {
            if (savedPoints[i] == null) {
                this.frustumPoints[i] = null;
            } else if (this.frustumPoints[i] != null) {
                this.frustumPoints[i].set(savedPoints[i]);
            } else {
                this.frustumPoints[i] = new Vector4f(savedPoints[i]);
            }
        }
        this.visibleSections.clear();
        this.visibleSections.addAll(snapshot.visibleSections());
        this.prevCamX = snapshot.prevCamX();
        this.prevCamY = snapshot.prevCamY();
        this.prevCamZ = snapshot.prevCamZ();
        this.prevCamRotX = snapshot.prevCamRotX();
        this.prevCamRotY = snapshot.prevCamRotY();
        this.lastCameraSectionX = snapshot.lastCameraSectionX();
        this.lastCameraSectionY = snapshot.lastCameraSectionY();
        this.lastCameraSectionZ = snapshot.lastCameraSectionZ();
        this.xTransparentOld = snapshot.xTransparentOld();
        this.yTransparentOld = snapshot.yTransparentOld();
        this.zTransparentOld = snapshot.zTransparentOld();
        this.renderedEntities = snapshot.renderedEntities();
        this.culledEntities = snapshot.culledEntities();
    }
}
