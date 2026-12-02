package com.aeroportal.mixin.client;

import com.aeroportal.client.PortalLevelRendererState;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.util.ArrayList;
import javax.annotation.Nullable;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.ViewArea;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.core.BlockPos;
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
    private ViewArea viewArea;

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
    public int aeroportal$collectPortalSections() {
        if (this.viewArea == null || this.viewArea.sections == null || this.cullingFrustum == null) {
            return -1;
        }
        this.visibleSections.clear();
        int count = 0;
        for (SectionRenderDispatcher.RenderSection section : this.viewArea.sections) {
            if (section != null && this.cullingFrustum.isVisible(section.getBoundingBox())) {
                this.visibleSections.add(section);
                count++;
            }
        }
        return count;
    }

    @Override
    public boolean aeroportal$isInsideViewArea(double x, double z) {
        if (this.viewArea == null || this.viewArea.sections == null || this.viewArea.sections.length == 0) {
            return false;
        }
        int minX = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE;
        int minZ = Integer.MAX_VALUE;
        int maxZ = Integer.MIN_VALUE;
        for (SectionRenderDispatcher.RenderSection section : this.viewArea.sections) {
            if (section == null) {
                continue;
            }
            BlockPos origin = section.getOrigin();
            minX = Math.min(minX, origin.getX());
            maxX = Math.max(maxX, origin.getX());
            minZ = Math.min(minZ, origin.getZ());
            maxZ = Math.max(maxZ, origin.getZ());
        }
        return x >= minX && x <= maxX + 16 && z >= minZ && z <= maxZ + 16;
    }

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
