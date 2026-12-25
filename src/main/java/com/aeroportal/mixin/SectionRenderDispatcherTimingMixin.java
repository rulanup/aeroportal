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
    private static final ThreadLocal<long[]> COMPILE_STARTED = ThreadLocal.withInitial(() -> new long[1]);
    private static final ThreadLocal<long[]> UPLOAD_STARTED = ThreadLocal.withInitial(() -> new long[1]);

    @Inject(method = "rebuildSectionSync", at = @At("HEAD"))
    private void aeroportal$beginCompile(SectionRenderDispatcher.RenderSection section,
                                          RenderRegionCache cache, CallbackInfo ci) {
        COMPILE_STARTED.get()[0] = PortalPerformanceDiagnostics.begin();
    }

    @Inject(method = "rebuildSectionSync", at = @At("RETURN"))
    private void aeroportal$endCompile(SectionRenderDispatcher.RenderSection section,
                                        RenderRegionCache cache, CallbackInfo ci) {
        long[] slot = COMPILE_STARTED.get();
        long started = slot[0];
        slot[0] = 0L;
        PortalPerformanceDiagnostics.end(PortalPerformanceDiagnostics.SECTION_COMPILE_SYNC, started);
    }

    @Inject(method = "uploadAllPendingUploads", at = @At("HEAD"))
    private void aeroportal$beginUpload(CallbackInfo ci) {
        UPLOAD_STARTED.get()[0] = PortalPerformanceDiagnostics.begin();
    }

    @Inject(method = "uploadAllPendingUploads", at = @At("RETURN"))
    private void aeroportal$endUpload(CallbackInfo ci) {
        long[] slot = UPLOAD_STARTED.get();
        long started = slot[0];
        slot[0] = 0L;
        PortalPerformanceDiagnostics.end(PortalPerformanceDiagnostics.SECTION_UPLOAD, started);
    }
}
