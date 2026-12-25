package com.aeroportal.mixin.client;

import com.aeroportal.client.PortalRenderContext;
import com.aeroportal.client.PortalRenderDebugLogger;
import com.aeroportal.client.PortalRenderHook;
import com.aeroportal.client.PortalSectionProbe;
import com.aeroportal.client.SectionListLock;
import com.aeroportal.client.PortalVisibilityGrace;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.annotation.Nullable;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.SectionOcclusionGraph;
import net.minecraft.client.renderer.ViewArea;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 保护外层主相机持有的 {@link SectionOcclusionGraph} 不被传送门重入渲染污染：
 * 传送门渲染期间不使图失效、不消耗外层视锥更新位，也不提交异步全量图任务；
 * 改由已加载的 {@code viewArea.sections} 按虚拟相机视锥同步收集并排序可见区段。
 */
@Mixin(SectionOcclusionGraph.class)
public abstract class SectionOcclusionGraphMixin {

    /** 参与"可画"判定的渲染层；{@code translucent} 也算，因为水面/玻璃同样是可见地形。 */
    private static final net.minecraft.client.renderer.RenderType[] LAYERS = {
            net.minecraft.client.renderer.RenderType.solid(),
            net.minecraft.client.renderer.RenderType.cutoutMipped(),
            net.minecraft.client.renderer.RenderType.cutout(),
            net.minecraft.client.renderer.RenderType.translucent()
    };

    @Shadow
    @Nullable
    private ViewArea viewArea;

    @Shadow
    private boolean needsFullUpdate;

    @Shadow
    @Final
    private AtomicBoolean needsFrustumUpdate;

    @Unique
    private final PortalVisibilityGrace.GraphState aeroportal$graceGraph = new PortalVisibilityGrace.GraphState();

    @Unique
    private boolean aeroportal$inTeleportGrace() {
        var level = Minecraft.getInstance().level;
        return level != null && PortalVisibilityGrace.GLOBAL.isActive(
                level, level.getGameTime(), System.nanoTime());
    }

    @Inject(method = "invalidate", at = @At("HEAD"), cancellable = true)
    private void aeroportal$skipInvalidateDuringPortalRender(CallbackInfo ci) {
        boolean portalPass = PortalRenderHook.isRenderingPortalView();
        if (aeroportal$graceGraph.onInvalidation(portalPass, !portalPass && aeroportal$inTeleportGrace())) {
            ci.cancel();
        }
    }

    @Inject(method = "consumeFrustumUpdate", at = @At("HEAD"), cancellable = true)
    private void aeroportal$preserveFrustumUpdateFlag(CallbackInfoReturnable<Boolean> cir) {
        if (PortalRenderHook.isRenderingPortalView()) {
            cir.setReturnValue(false);
        }
    }

    @Inject(method = "update", at = @At("HEAD"), cancellable = true)
    private void aeroportal$collectSectionsForPortalUpdate(
            boolean smartCull, Camera camera, Frustum frustum,
            List<SectionRenderDispatcher.RenderSection> visibleSections, CallbackInfo ci) {
        boolean portalPass = PortalRenderHook.isRenderingPortalView();
        boolean grace = !portalPass && aeroportal$inTeleportGrace();
        PortalVisibilityGrace.Update decision = aeroportal$graceGraph.onUpdate(portalPass, grace);
        if (decision == PortalVisibilityGrace.Update.RESTORE) {
            this.needsFullUpdate = true;
            // Partial updates can append to our conservative list before the full
            // task finishes. Force vanilla to clear/reapply its frustum this frame.
            this.needsFrustumUpdate.set(true);
            return;
        }
        if (decision == PortalVisibilityGrace.Update.VANILLA) {
            return;
        }
        // Bypass update itself as well: needsFullUpdate may already have been set
        // before prediction. This avoids both full and partial graph walks here.
        if (PortalRenderHook.currentRenderDepth() == 1) {
            PortalRenderHook.probeSectionUpdateCalled = true;
        }
        aeroportal$collectFromViewArea(frustum, camera != null ? camera.getPosition() : null, visibleSections);
        ci.cancel();
    }

    @Inject(method = "addSectionsInFrustum", at = @At("HEAD"), cancellable = true)
    private void aeroportal$collectSectionsInFrustumDuringPortalRender(
            Frustum frustum, List<SectionRenderDispatcher.RenderSection> visibleSections, CallbackInfo ci) {
        if (!PortalRenderHook.isRenderingPortalView() && !aeroportal$inTeleportGrace()) {
            return;
        }
        if (PortalRenderHook.currentRenderDepth() == 1) {
            PortalRenderHook.probeFrustumApplied = true;
        }
        aeroportal$collectFromViewArea(frustum, null, visibleSections);
        ci.cancel();
    }

    private void aeroportal$collectFromViewArea(Frustum frustum, @Nullable Vec3 camPos,
                                                List<SectionRenderDispatcher.RenderSection> visibleSections) {
        boolean portalPass = PortalRenderHook.isRenderingPortalView();
        Frustum standardFrustum = portalPass ? PortalRenderContext.standardFrustum() : null;
        // The current pass has normally just collected and sorted the same standard frustum.
        // The per-depth snapshot is cleared on exit, including when a nested draw fails.
        if (standardFrustum != null && SectionListLock.reuseCollection(
                PortalRenderHook.currentRenderDepth(), visibleSections)) return;
        visibleSections.clear();
        Frustum effectiveFrustum = standardFrustum != null ? standardFrustum : frustum;
        Vec3 effectiveCamPos = camPos != null ? camPos : portalPass
                ? PortalRenderContext.virtualCameraPos()
                : Minecraft.getInstance().gameRenderer.getMainCamera().getPosition();
        boolean outerDepth = PortalRenderHook.currentRenderDepth() == 1;
        boolean diag = portalPass && PortalRenderDebugLogger.wantsSnapshot();
        if (this.viewArea == null || this.viewArea.sections == null || effectiveFrustum == null) {
            if (outerDepth) {
                PortalRenderHook.probeViewAreaSections = 0;
                PortalRenderHook.probeSectionsInFrustum = 0;
            }
            if (diag) {
                PortalSectionProbe.recordCollection(PortalRenderHook.currentRenderDepth(), 0, 0, 0, 0);
            }
            return;
        }
        // 与 LevelRendererMixin#aeroportal$collectPortalSections 同一个盲区：这是实际驱动
        // renderLevel 内部填充的生产路径（经 update/addSectionsInFrustum 钩进来），
        // 虚拟相机落在主相机 ViewArea 网格之外时，this.viewArea.sections 里全是围着主相机
        // 的区段，用虚拟视锥去扫只会扫出"主相机周边碰巧落入虚拟视锥边缘"的几何巧合——
        // 门框内细绿带/孤立三角锥就是这条路径画出来的，必须在这里同样钉死为空。
        // 判据与 LevelRendererMixin 共用同一个纯函数（SectionListLock#shouldForceEmptyOutsideViewArea），
        // 避免两处各写一份条件、行为漂移。
        if (this.viewArea.sections.length > 0) {
            Minecraft minecraft = Minecraft.getInstance();
            boolean insideMainViewArea = effectiveCamPos != null
                    && minecraft.levelRenderer instanceof com.aeroportal.client.PortalLevelRendererState state
                    && state.aeroportal$isInsideViewArea(effectiveCamPos.x, effectiveCamPos.z);
            if (SectionListLock.shouldForceEmptyOutsideViewArea(portalPass, effectiveCamPos != null, insideMainViewArea)) {
                int depth = PortalRenderHook.currentRenderDepth();
                if (outerDepth) {
                    PortalRenderHook.probeViewAreaSections = this.viewArea.sections.length;
                    PortalRenderHook.probeSectionsInFrustum = 0;
                }
                if (diag) {
                    PortalSectionProbe.recordCollection(depth, 0, 0, 0, 0);
                }
                SectionListLock.markForcedEmpty(depth);
                return;
            }
        }
        int total = 0;
        int compiled = 0;
        int drawableSolid = 0;
        int drawableAny = 0;
        for (SectionRenderDispatcher.RenderSection section : this.viewArea.sections) {
            if (section == null) {
                continue;
            }
            total++;
            if (effectiveFrustum.isVisible(section.getBoundingBox())) {
                visibleSections.add(section);
                // compiled/drawable* 只供 wantsSnapshot() 快照诊断使用，正常渲染帧不查 getCompiled()/HashSet。
                if (!diag) {
                    continue;
                }
                // compiled = 非脏；drawable = 真有实体层网格。
                //
                // 这两个数必须分开记：LevelRenderer#compileSections 在把区段排进异步队列之后
                // 立刻调用 setNotDirty()，所以"排了队但还没编译完"的区段同样满足 !isDirty()。
                // 只记 compiled 会让"还没网格"看起来像"已经能画"，把真正的阻断点藏起来。
                // 真正决定 renderSectionLayer 是否提交的是 getCompiled().isEmpty(layer)。
                if (!section.isDirty()) {
                    compiled++;
                }
                // 两个可画计数必须分开记，它们回答的是两个不同问题：
                //   drawableSolid —— 只有实体层有网格的区段数（超平坦世界里空气层天然为空，
                //                    这个数小是<b>正常</b>的，不代表渲染出问题）；
                //   drawableAny   —— 任一层（solid / cutout_mipped / cutout / translucent）
                //                    有网格就算，才是"这一块地形能不能看见"的量。
                // 之前只记 solid 又在快照里叫 drawable，看起来像"6600 编译完只剩 8 个能画"，
                // 把真正的阻断点藏了起来。
                boolean anyLayer = false;
                for (net.minecraft.client.renderer.RenderType layer : LAYERS) {
                    if (!section.getCompiled().isEmpty(layer)) {
                        anyLayer = true;
                        break;
                    }
                }
                if (anyLayer) {
                    drawableAny++;
                }
                if (!section.getCompiled().isEmpty(net.minecraft.client.renderer.RenderType.solid())) {
                    drawableSolid++;
                }
            }
        }
        if (outerDepth) {
            PortalRenderHook.probeViewAreaSections = total;
            PortalRenderHook.probeSectionsInFrustum = visibleSections.size();
        }
        if (diag) {
            PortalSectionProbe.recordCollection(PortalRenderHook.currentRenderDepth(),
                    visibleSections.size(), compiled, drawableSolid, drawableAny);
        }
        if (effectiveCamPos != null && visibleSections.size() > 1) {
            final double cx = effectiveCamPos.x;
            final double cy = effectiveCamPos.y;
            final double cz = effectiveCamPos.z;
            visibleSections.sort((a, b) -> {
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
        if (portalPass) {
            int depth = PortalRenderHook.currentRenderDepth();
            if (visibleSections.isEmpty()) {
                // 非空才进快照的契约保持不动；0 命中时用 forcedEmpty 标记本次扫描结果为空，
                // 防止同一层在 update / applyFrustum 路径中重复全表扫描。离屏退出 clearDepth 必清。
                SectionListLock.markForcedEmpty(depth);
            } else {
                SectionListLock.captureSnapshot(true, depth, visibleSections);
                SectionListLock.clearForcedEmpty(depth);
            }
        }
    }
}
