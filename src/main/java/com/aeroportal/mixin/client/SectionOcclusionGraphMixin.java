package com.aeroportal.mixin.client;

import com.aeroportal.client.PortalRenderHook;
import java.util.List;
import javax.annotation.Nullable;
import net.minecraft.client.Camera;
import net.minecraft.client.renderer.SectionOcclusionGraph;
import net.minecraft.client.renderer.ViewArea;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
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

    @Shadow
    @Nullable
    private ViewArea viewArea;

    @Inject(method = "invalidate", at = @At("HEAD"), cancellable = true)
    private void aeroportal$skipInvalidateDuringPortalRender(CallbackInfo ci) {
        if (PortalRenderHook.isRenderingPortalView()) {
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
        if (!PortalRenderHook.isRenderingPortalView()) {
            return;
        }
        PortalRenderHook.probeSectionUpdateCalled = true;
        aeroportal$collectFromViewArea(frustum, camera != null ? camera.getPosition() : null, visibleSections);
        ci.cancel();
    }

    @Inject(method = "addSectionsInFrustum", at = @At("HEAD"), cancellable = true)
    private void aeroportal$collectSectionsInFrustumDuringPortalRender(
            Frustum frustum, List<SectionRenderDispatcher.RenderSection> visibleSections, CallbackInfo ci) {
        if (!PortalRenderHook.isRenderingPortalView()) {
            return;
        }
        PortalRenderHook.probeFrustumApplied = true;
        aeroportal$collectFromViewArea(frustum, null, visibleSections);
        ci.cancel();
    }

    private void aeroportal$collectFromViewArea(Frustum frustum, @Nullable Vec3 camPos,
                                                List<SectionRenderDispatcher.RenderSection> visibleSections) {
        visibleSections.clear();
        if (this.viewArea == null || this.viewArea.sections == null || frustum == null) {
            PortalRenderHook.probeViewAreaSections = 0;
            PortalRenderHook.probeSectionsInFrustum = 0;
            PortalRenderHook.probeSectionsCompiled = 0;
            return;
        }
        int total = 0;
        int compiled = 0;
        for (SectionRenderDispatcher.RenderSection section : this.viewArea.sections) {
            if (section == null) {
                continue;
            }
            total++;
            if (frustum.isVisible(section.getBoundingBox())) {
                visibleSections.add(section);
                // 已经编译过网格的区段才会真的出现在画面上；未编译的会被
                // LevelRenderer#renderSectionLayer 按 getCompiled().isEmpty(layer) 跳过。
                // 这个计数是区分"被视锥剔掉"与"从来没编译过"的唯一直接证据。
                if (!section.isDirty()) {
                    compiled++;
                }
            }
        }
        PortalRenderHook.probeViewAreaSections = total;
        PortalRenderHook.probeSectionsInFrustum = visibleSections.size();
        PortalRenderHook.probeSectionsCompiled = compiled;
        if (camPos != null && visibleSections.size() > 1) {
            final double cx = camPos.x;
            final double cy = camPos.y;
            final double cz = camPos.z;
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
    }
}
