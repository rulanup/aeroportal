package com.aeroportal.mixin.client;

import com.aeroportal.client.PortalLevelRendererState;
import com.aeroportal.client.PortalRenderContext;
import com.aeroportal.client.PortalRenderDebugLogger;
import com.aeroportal.client.PortalRenderHook;
import com.aeroportal.client.PortalSectionProbe;
import com.aeroportal.client.SectionListLock;
import com.aeroportal.client.PortalTerrainBridge;
import com.aeroportal.compat.iris.IrisPortal;
import com.aeroportal.compat.sodium.SodiumCompat;
import com.mojang.blaze3d.vertex.PoseStack;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.util.ArrayList;
import java.util.List;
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
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Vector3d;
import org.joml.Vector4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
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
        // 虚拟相机落在主相机 ViewArea 网格之外时，this.viewArea.sections 里的每一个区段都围着
        // 主相机本身，不是围着虚拟相机/出口门。拿虚拟视锥去扫这张网格，命中的只会是"主相机周围
        // 哪一小块 AABB 碰巧落进虚拟视锥锥体边缘"的几何巧合——这正是"门框内细绿带/远处孤立三角锥"
        // 的根因：它把主相机自己的地形误当成了出口地形画出来。此时必须交回空列表，近景全权交给
        // RemoteTerrainRenderer（它用的是同一个 aeroportal$isInsideViewArea 判据，参见
        // PortalRenderHook 里 virtualInsideGrid 的计算），不能再让两条路径都"各画一半"。
        Vec3 camPos = PortalRenderContext.virtualCameraPos();
        boolean insideMainViewArea = camPos != null && aeroportal$isInsideViewArea(camPos.x, camPos.z);
        if (SectionListLock.shouldForceEmptyOutsideViewArea(
                PortalRenderHook.isRenderingPortalView(), camPos != null, insideMainViewArea)) {
            this.visibleSections.clear();
            if (PortalRenderHook.isRenderingPortalView()) {
                int depth = PortalRenderHook.currentRenderDepth();
                if (depth == 1) {
                    PortalRenderHook.probeViewAreaSections = this.viewArea.sections.length;
                    PortalRenderHook.probeSectionsInFrustum = 0;
                }
                if (PortalRenderDebugLogger.wantsSnapshot()) {
                    PortalSectionProbe.recordCollection(depth, 0, 0, 0, 0);
                }
                // captureSnapshot 对空列表直接早退（见其注释），不会覆盖掉上一帧遗留的非空快照；
                // 必须显式标记"这一层本次收集就是空的"，否则 applyFrustum/绘制期兜底会把这份
                // 空判定当成"还没收集"，转头又用主相机自己的视锥把列表重新填满。
                SectionListLock.markForcedEmpty(depth);
            }
            return 0;
        }
        boolean diag = PortalRenderDebugLogger.wantsSnapshot();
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
                // compiled/drawable* 只供 wantsSnapshot() 的诊断快照使用；probeSectionsInFrustum
                // 参与 applyFrustum 拦截判据，因此 count 与快照捕获始终照常维护。
                if (diag) {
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
        }
        // camPos 已在上面声明过（判定是否在 ViewArea 内时用过），这里直接复用，
        // 避免同一方法内重复声明同名局部变量导致编译失败。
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
            if (diag) {
                PortalSectionProbe.recordCollection(depth, count, compiled, drawableSolid, drawableAny);
            }
            if (count == 0) {
                // 完整扫描结果确定为 0：显式锁定空结果，阻止 reuseCollection/applyFrustum 因
                // "空列表不进快照" 而用主相机/重复视锥再全表扫 2 遍。退出本层时 PortalRenderHook
                // 内层 finally 的 SectionListLock.clearDepth(renderDepth) 必清理本标记，不串下一门。
                SectionListLock.markForcedEmpty(depth);
            } else {
                SectionListLock.captureSnapshot(true, depth, this.visibleSections);
                // 本次是正常非空收集，清掉可能残留的"显式空"标记。
                SectionListLock.clearForcedEmpty(depth);
            }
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
    public SectionRenderDispatcher.RenderSection[] aeroportal$terrainSections() {
        return this.viewArea == null || this.viewArea.sections == null
                ? new SectionRenderDispatcher.RenderSection[0] : this.viewArea.sections;
    }

    @Override
    public boolean aeroportal$isInsideViewArea(double x, double z) {
        if (this.viewArea == null || this.viewArea.sections == null || this.viewArea.sections.length == 0) {
            return false;
        }
        if (SodiumCompat.installed() || !Double.isFinite(x) || !Double.isFinite(z)) return false;
        // getRenderSectionAt wraps outside coordinates onto the ring. Check the actual origin,
        // otherwise an exit hundreds of blocks away would steal terrain from the main camera.
        var pos = BlockPos.containing(x, viewArea.getLevelHeightAccessor().getMinBuildHeight(), z);
        var slot = ((ViewAreaAccess) viewArea).aeroportal$sectionAt(pos);
        if (slot == null) return false;
        BlockPos origin = slot.getOrigin();
        return SectionListLock.containsColumn(origin.getX(), origin.getZ(), x, z);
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
        if (com.aeroportal.compat.IpCompat.pipelineDelegated()) {
            // IP 全权托管：IP 会用自己的 inner/outer 视锥重写 visibleSections。
            // 我们这套「锁住收集结果、禁止 applyFrustum 重填」的做法与它直接冲突，托管期间退让。
            return;
        }
        int depth = PortalRenderHook.currentRenderDepth();
        // 显式空判定优先于"收集数"判据：虚拟相机落在 ViewArea 外时收集数本就是 0，
        // 若不单独拦，shouldSkipApplyFrustum(collected=0) 会判 false，放任原版用主相机的
        // offsetFrustum 重新扫一遍 viewArea.sections——那正是误把主相机周边地形画成
        // 出口地形的根因，必须在这里连同"收集数为 0"一起拦下来。
        if (PortalRenderHook.isRenderingPortalView() && SectionListLock.isForcedEmpty(depth)) {
            this.visibleSections.clear();
            if (depth == 1) {
                PortalRenderHook.probeApplyFrustumBlocked = true;
            }
            ci.cancel();
            return;
        }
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
        if (SodiumCompat.installed() || !PortalRenderHook.isRenderingPortalView()) {
            return;
        }
        int depth = PortalRenderHook.currentRenderDepth();
        if (SectionListLock.isForcedEmpty(depth)) {
            // 没有非空快照可还原（空列表从不进 captureSnapshot），但状态仍必须钉死为空：
            // 任何中途路径（原版兜底 / 兼容模组）往列表里塞的区段都是围着主相机的误判几何。
            this.visibleSections.clear();
            return;
        }
        SectionListLock.restoreSnapshot(true, depth, this.visibleSections);
    }

    /**
     * {@code renderSectionLayer} 入口（HEAD）强制用缓存快照还原 {@code visibleSections}，
     * 确保无论中间哪条管线动过列表，进入 GPU 提交时 {@code visibleAtDraw == inFrustum}。
     */
    @Inject(method = "renderSectionLayer", at = @At("HEAD"))
    private void aeroportal$restoreVisibleSectionsBeforeDraw(RenderType type, double camX, double camY, double camZ,
                                                             Matrix4f frustumMatrix, Matrix4f projectionMatrix,
                                                             CallbackInfo ci) {
        if (SodiumCompat.installed()) return;
        if (!PortalRenderHook.isRenderingPortalView()) {
            PortalTerrainBridge.beforeLayer(this, type, camX, camY, camZ, frustumMatrix, projectionMatrix);
            return;
        }
        int depth = PortalRenderHook.currentRenderDepth();
        if (SectionListLock.isForcedEmpty(depth)) {
            this.visibleSections.clear();
            return;
        }
        SectionListLock.restoreSnapshot(true, depth, this.visibleSections);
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
        if (SodiumCompat.installed() || !PortalRenderHook.isRenderingPortalView()) {
            return;
        }
        if (type != RenderType.solid()) {
            return;
        }
        int depth = PortalRenderHook.currentRenderDepth();
        boolean diag = PortalRenderDebugLogger.wantsSnapshot();
        if (SectionListLock.isForcedEmpty(depth)) {
            // 虚拟相机在 ViewArea 外或显式空收集的这一层本就该是空：不重填，也不让任何中途改动的列表
            // 蒙混过关进入绘制统计。
            this.visibleSections.clear();
            if (diag) {
                if (depth == 1) {
                    PortalRenderHook.probeVisibleAtDraw = 0;
                    PortalRenderHook.probeDrawableSections = 0;
                    PortalRenderHook.probeDrawnCenter = "none";
                }
                PortalSectionProbe.recordDraw(depth, 0, 0, "none");
            }
            return;
        }
        // 兜底：HEAD 已经还原过快照；只有长度偏离期望（被外部路径改动）时才重扫恢复，
        // 正常一致时省掉每次 solid RETURN 再做的 O(N) sameElements 比对。
        int snapshotSize = SectionListLock.snapshotSize(depth);
        int expected = snapshotSize > 0 ? snapshotSize : PortalRenderHook.probeSectionsInFrustum;
        if (SectionListLock.needsRefill(true, expected, this.visibleSections.size())
                && !SectionListLock.restoreSnapshot(true, depth, this.visibleSections)) {
            if (SectionListLock.needsRefill(true, expected, this.visibleSections.size())) {
                aeroportal$collectPortalSections();
            }
        }
        if (!diag) {
            return;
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
        PortalSectionProbe.recordDraw(depth, this.visibleSections.size(), drawable, center);
    }

    /** 主 pass 本帧是否已完成过 runLightUpdates（只由渲染线程读写）。 */
    @Unique
    private boolean aeroportal$mainLightDrained;

    private boolean aeroportal$shouldSkipPortalLightDrain() {
        // 仅当主 pass 已在本帧完成过光照 drain 且非 Iris 活动管线时跳过内层重复 drain。
        // 非 Iris 挂载点在 AFTER_TRANSLUCENT_BLOCKS，Iris 无光影挂载点也在主 renderLevel 的该阶段，
        // 均位于主 renderLevel 的 light_update_queue / light_updates 之后。
        return this.aeroportal$mainLightDrained
                && PortalRenderHook.isRenderingPortalView()
                && !IrisPortal.active();
    }

    @Redirect(method = "renderLevel", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/multiplayer/ClientLevel;pollLightUpdates()V"))
    private void aeroportal$dedupePortalLightPoll(ClientLevel level) {
        if (!aeroportal$shouldSkipPortalLightDrain()) {
            level.pollLightUpdates();
        }
    }

    @Redirect(method = "renderLevel", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/lighting/LevelLightEngine;runLightUpdates()I"))
    private int aeroportal$dedupePortalLightRun(LevelLightEngine lightEngine) {
        if (aeroportal$shouldSkipPortalLightDrain()) {
            // 原版 renderLevel 在调用 runLightUpdates 后紧跟 pop 丢弃返回值（javap 已核实）。
            return 0;
        }
        int result = lightEngine.runLightUpdates();
        this.aeroportal$mainLightDrained = true;
        return result;
    }

    @Inject(method = "renderLevel", at = @At(value = "INVOKE", shift = At.Shift.AFTER,
            target = "Lorg/joml/Matrix4fStack;pushMatrix()Lorg/joml/Matrix4fStack;"))
    private void aeroportal$worldMatrixEntered(CallbackInfo ci) {
        PortalRenderHook.worldMatrixPushed(true);
    }

    @Inject(method = "renderLevel", at = @At(value = "INVOKE", shift = At.Shift.AFTER,
            target = "Lorg/joml/Matrix4fStack;popMatrix()Lorg/joml/Matrix4fStack;"))
    private void aeroportal$worldMatrixLeft(CallbackInfo ci) {
        PortalRenderHook.worldMatrixPushed(false);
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
        // frustumPos/frustumPoints 只在 captureFrustum(...) 中写入；重入期间 push 已将
        // captureFrustum 置 false、capturedFrustum 置 null（renderLevel 也不读它们），
        // 无需深拷贝数组与 8 个 Vector4f，直接存引用占位即可（pop 不回写它们）。
        Snapshot snapshot = new Snapshot(
                this.cullingFrustum,
                this.capturedFrustum,
                this.captureFrustum,
                this.frustumPos,
                this.frustumPoints,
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
        // frustumPos / frustumPoints 在离屏期间不会被改写（captureFrustum=false），无需重写回。
        if (!aeroportal$sameSectionElements(this.visibleSections, snapshot.visibleSections())) {
            this.visibleSections.clear();
            this.visibleSections.addAll(snapshot.visibleSections());
        }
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

    private static boolean aeroportal$sameSectionElements(
            List<SectionRenderDispatcher.RenderSection> current,
            List<SectionRenderDispatcher.RenderSection> saved) {
        if (current == saved) {
            return true;
        }
        if (current == null || saved == null || current.size() != saved.size()) {
            return false;
        }
        for (int i = 0; i < current.size(); i++) {
            if (current.get(i) != saved.get(i)) {
                return false;
            }
        }
        return true;
    }
}
