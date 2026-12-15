package com.aeroportal.mixin;

import com.aeroportal.teleport.PortalPerformanceDiagnostics;
import net.minecraft.client.renderer.chunk.RenderRegionCache;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Opt-in timing around synchronous section compilation and render-thread uploads. */
@Mixin(SectionRenderDispatcher.class)
public abstract class SectionRenderDispatcherTimingMixin {
    private static final ThreadLocal<Long> COMPILE_STARTED = ThreadLocal.withInitial(() -> 0L);
    private static final ThreadLocal<Long> UPLOAD_STARTED = ThreadLocal.withInitial(() -> 0L);

    @Inject(method = "rebuildSectionSync", at = @At("HEAD"))
    private void aeroportal$beginCompile(SectionRenderDispatcher.RenderSection section,
                                          RenderRegionCache cache, CallbackInfo ci) {
        COMPILE_STARTED.set(PortalPerformanceDiagnostics.begin());
    }

    @Inject(method = "rebuildSectionSync", at = @At("RETURN"))
    private void aeroportal$endCompile(SectionRenderDispatcher.RenderSection section,
                                        RenderRegionCache cache, CallbackInfo ci) {
        long started = COMPILE_STARTED.get();
        COMPILE_STARTED.remove();
        PortalPerformanceDiagnostics.end(PortalPerformanceDiagnostics.SECTION_COMPILE_SYNC, started);
    }

    @Inject(method = "uploadAllPendingUploads", at = @At("HEAD"))
    private void aeroportal$beginUpload(CallbackInfo ci) {
        UPLOAD_STARTED.set(PortalPerformanceDiagnostics.begin());
    }

    @Inject(method = "uploadAllPendingUploads", at = @At("RETURN"))
    private void aeroportal$endUpload(CallbackInfo ci) {
        long started = UPLOAD_STARTED.get();
        UPLOAD_STARTED.remove();
        PortalPerformanceDiagnostics.end(PortalPerformanceDiagnostics.SECTION_UPLOAD, started);
    }
}
