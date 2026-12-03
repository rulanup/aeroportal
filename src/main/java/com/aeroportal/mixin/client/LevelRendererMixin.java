package com.aeroportal.mixin.client;

import com.aeroportal.client.PortalLevelRendererState;
import com.aeroportal.client.PortalRenderContext;
import com.aeroportal.client.PortalRenderHook;
import com.aeroportal.client.PortalSectionProbe;
import com.aeroportal.client.SectionListLock;
import com.mojang.blaze3d.vertex.PoseStack;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.util.ArrayList;
import java.util.Locale;
import javax.annotation.Nullable;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.ViewArea;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Vector3d;
import org.joml.Vector4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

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

    private static final RenderType[] AEROPORTAL_TERRAIN_LAYERS = {
            RenderType.solid(),
            RenderType.cutoutMipped(),
            RenderType.cutout(),
            RenderType.translucent()
    };

    @Override
    public int aeroportal$collectPortalSections() {
        Frustum standardFrustum = PortalRenderContext.standardFrustum();
        Frustum activeFrustum = standardFrustum != null ? standardFrustum : this.cullingFrustum;
        if (this.viewArea == null || this.viewArea.sections == null || activeFrustum == null) {
            return -1;
        }
        this.visibleSections.clear();
        int total = 0;
        int count = 0;
        int compiled = 0;
        int drawableSolid = 0;
        int drawableAny = 0;
        for (SectionRenderDispatcher.RenderSection section : this.viewArea.sections) {
            if (section == null) {
                continue;
            }
            total++;
            if (activeFrustum.isVisible(section.getBoundingBox())) {
                this.visibleSections.add(section);
                count++;
                if (!section.isDirty()) {
                    compiled++;
                }
                if (aeroportal$hasAnyTerrainLayer(section)) {
                    drawableAny++;
                }
                if (!section.getCompiled().isEmpty(RenderType.solid())) {
                    drawableSolid++;
                }
            }
        }
        Vec3 camPos = PortalRenderContext.virtualCameraPos();
        if (camPos != null && this.visibleSections.size() > 1) {
            final double cx = camPos.x;
            final double cy = camPos.y;
            final double cz = camPos.z;
            this.visibleSections.sort((a, b) -> {
                BlockPos oa = a.getOrigin();
                BlockPos ob = b.getOrigin();
                double dxa = oa.getX() + 8.0 - cx;
                double dya = oa.getY() + 8.0 - cy;
                double dza = oa.getZ() + 8.0 - cz;
                double dxb = ob.getX() + 8.0 - cx;
                double dyb = ob.getY() + 8.0 - cy;
                double dzb = ob.getZ() + 8.0 - cz;
                return Double.compare(dxa * dxa + dya * dya + dza * dza, dxb * dxb + dyb * dyb + dzb * dzb);
            });
        }
        if (PortalRenderHook.isRenderingPortalView()) {
            int depth = PortalRenderHook.currentRenderDepth();
            if (depth == 1) {
                PortalRenderHook.probeViewAreaSections = total;
                PortalRenderHook.probeSectionsInFrustum = count;
            }
            PortalSectionProbe.recordCollection(depth, count, compiled, drawableSolid, drawableAny);
            SectionListLock.captureSnapshot(true, depth, this.visibleSections);
        }
        return count;
    }

    private static boolean aeroportal$hasAnyTerrainLayer(SectionRenderDispatcher.RenderSection section) {
        for (RenderType layer : AEROPORTAL_TERRAIN_LAYERS) {
            if (!section.getCompiled().isEmpty(layer)) {
                return true;
            }
        }
        return false;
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

    /**
     * 锁住离屏通道已收集的 {@code visibleSections}，禁止原版 {@code applyFrustum} 清空重填。
     *
     * <p><b>为什么必须拦：</b>{@code setupRender} 里那条分支是
     * {@code consumeFrustumUpdate() || 旋转档位变化}。我们把 {@code consumeFrustumUpdate} 强制成
     * false，但旋转档位比较的是<b>虚拟相机</b>与上一帧缓存的档位——主画面刚写过缓存，
     * 虚拟相机朝向必然不同，于是这条分支在离屏通道里<b>每帧都触发</b>：
     * {@code applyFrustum} 先 {@code visibleSections.clear()}，再用 {@code offsetFrustum(...)}
     * 这份**拷贝**视锥重填。真机实测：收集到 1590 个区段，绘制期只剩 16 个，门内只剩孤岛。
     *
     * <p>收集用的视锥就是这一帧要画的那个视锥，重填既无必要，又会用另一个视锥把列表换成另一个
     * 结果。收集数为 0 时不拦（让原版逻辑兜底），判据见 {@link SectionListLock}。
     */
    @Inject(method = "applyFrustum", at = @At("HEAD"), cancellable = true)
    private void aeroportal$lockVisibleSections(Frustum frustum, CallbackInfo ci) {
        int depth = PortalRenderHook.currentRenderDepth();
        int collected = SectionListLock.snapshotSize(depth) > 0
                ? SectionListLock.snapshotSize(depth)
                : PortalRenderHook.probeSectionsInFrustum;
        if (SectionListLock.shouldSkipApplyFrustum(PortalRenderHook.isRenderingPortalView(), collected)) {
            if (depth == 1) {
                PortalRenderHook.probeApplyFrustumBlocked = true;
            }
            ci.cancel();
        }
    }

    /**
     * {@code setupRender} 结束后立即强制还原离屏区段快照：
     * 避免原版不经过 {@code applyFrustum} 的路径或兼容模组在准备阶段替换 {@code visibleSections}。
     */
    @Inject(method = "setupRender", at = @At("RETURN"))
    private void aeroportal$restoreVisibleSectionsAfterSetup(Camera camera, Frustum frustum,
                                                             boolean hasCapturedFrustum, boolean spectator,
                                                             CallbackInfo ci) {
        if (PortalRenderHook.isRenderingPortalView()) {
            SectionListLock.restoreSnapshot(true, PortalRenderHook.currentRenderDepth(), this.visibleSections);
        }
    }

    /**
     * {@code renderSectionLayer} 入口（HEAD）强制用缓存快照还原 {@code visibleSections}，
     * 确保无论中间哪条管线动过列表，进入 GPU 提交时 {@code visibleAtDraw == inFrustum}。
     */
    @Inject(method = "renderSectionLayer", at = @At("HEAD"))
    private void aeroportal$restoreVisibleSectionsBeforeDraw(RenderType type, double camX, double camY, double camZ,
                                                            Matrix4f frustumMatrix, Matrix4f projectionMatrix,
                                                            CallbackInfo ci) {
        if (PortalRenderHook.isRenderingPortalView()) {
            SectionListLock.restoreSnapshot(true, PortalRenderHook.currentRenderDepth(), this.visibleSections);
        }
    }

    /**
     * 绘制期采样：离屏通道把实体层真正提交给 GPU 的那一刻，数一次"到底画了几个区段"。
     *
     * <p><b>为什么必须在这里数，而不是在收集区段时数：</b>收集期能拿到的只有
     * {@code !section.isDirty()}，而 {@code LevelRenderer#compileSections} 在把区段排进
     * 异步编译队列之后<b>立刻</b>调用 {@code setNotDirty()}——队列里还没编译完的区段
     * 同样满足 {@code !isDirty()}。于是"非脏"读数会虚高，而真正的提交条件是
     * {@code !section.getCompiled().isEmpty(renderType)}。两者之间的差值就是"进列表但画不出来"的那一批。
     *
     * <p>只采样 {@code RenderType.solid()}：{@code renderSectionLayer} 每帧被调用多次
     * （solid / cutoutMipped / cutout / translucent / tripwire），而"地形画了几个区段"这个
     * 问题在实体层就已经回答完；按层累加反而会让读数依赖渲染顺序。这里按任一地形层有网格计数，
     * 与收集期的 {@code drawableAny} 保持同口径（{@code drawn == drawableAny}）。
     */
    @Inject(method = "renderSectionLayer", at = @At("RETURN"))
    private void aeroportal$probeSectionLayerDraw(RenderType type, double camX, double camY, double camZ,
                                                  Matrix4f frustumMatrix, Matrix4f projectionMatrix,
                                                  CallbackInfo ci) {
        if (!PortalRenderHook.isRenderingPortalView() || type != RenderType.solid()) {
            return;
        }
        int depth = PortalRenderHook.currentRenderDepth();
        // 兜底：若快照未命中且长度仍与收集数不一致，按虚拟视锥重填
        int expected = SectionListLock.snapshotSize(depth) > 0
                ? SectionListLock.snapshotSize(depth)
                : PortalRenderHook.probeSectionsInFrustum;
        if (!SectionListLock.restoreSnapshot(true, depth, this.visibleSections)
                && SectionListLock.needsRefill(true, expected, this.visibleSections.size())) {
            aeroportal$collectPortalSections();
        }
        if (depth == 1) {
            PortalRenderHook.probeVisibleAtDraw = this.visibleSections.size();
        }
        int drawable = 0;
        double sumX = 0.0;
        double sumY = 0.0;
        double sumZ = 0.0;
        for (SectionRenderDispatcher.RenderSection section : this.visibleSections) {
            if (section == null || !aeroportal$hasAnyTerrainLayer(section)) {
                continue;
            }
            drawable++;
            BlockPos origin = section.getOrigin();
            sumX += origin.getX() + 8.0;
            sumY += origin.getY() + 8.0;
            sumZ += origin.getZ() + 8.0;
        }
        String center = drawable == 0
                ? "none"
                : String.format(Locale.ROOT, "(%.1f,%.1f,%.1f)", sumX / drawable, sumY / drawable, sumZ / drawable);
        if (depth == 1) {
            PortalRenderHook.probeDrawableSections = drawable;
            PortalRenderHook.probeDrawnCenter = center;
        }
        // 按递归深度隔离写入：每个离屏通道（含嵌套）各占一个槽位。
        // 这是"857 → 13"那对假读数的根治点——两个数从此不可能再来自不同通道。
        PortalSectionProbe.recordDraw(depth, this.visibleSections.size(), drawable, center);
    }

    @Inject(method = "renderEntity", at = @At("RETURN"))
    private void aeroportal$trackOffscreenLocalPlayerRender(Entity entity,
                                                           double camX, double camY, double camZ,
                                                           float partialTick, PoseStack poseStack,
                                                           MultiBufferSource bufferSource, CallbackInfo ci) {
        if (PortalRenderContext.isRendering() && entity == Minecraft.getInstance().player) {
            PortalRenderContext.markCurrentLayerLocalPlayerRendered();
        }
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
