package com.aeroportal.compat.sodium.mixin;

import com.aeroportal.compat.sodium.PortalSectionJobs;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.sugar.Local;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import java.util.ArrayDeque;
import java.util.Map;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSection;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionManager;
import net.minecraft.core.SectionPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * A built section can contain old geometry indefinitely when it is behind the main camera.
 * Merge a bounded set of hints after the main visibility traversal and before Sodium spends its
 * normal worker/upload budget. No graph invalidation, second scheduler or forced chunk loads.
 */
@Mixin(value = RenderSectionManager.class, remap = false)
public abstract class SectionJobsMixin implements PortalSectionJobs {
    @Shadow private Map<?, ArrayDeque<RenderSection>> taskLists;
    @Unique private final LongLinkedOpenHashSet aeroportal$requests = new LongLinkedOpenHashSet();

    /**
     * The first job snapshots the column before isBuilt() becomes true. A later block packet
     * can otherwise be lost permanently, e.g. half of a newly placed frame at a chunk edge.
     * Only change the scheduling decision. Sodium still coalesces updates, waits for the
     * running job, and owns the actual built flag, visibility lists, and upload budget.
     */
    @ModifyExpressionValue(method = "scheduleRebuild(IIIZ)V", at = @At(value = "INVOKE",
            target = "Lnet/caffeinemc/mods/sodium/client/render/chunk/RenderSection;isBuilt()Z"))
    private boolean aeroportal$keepChangesAfterSnapshot(boolean built, @Local RenderSection section) {
        return built || (!section.isDisposed() && section.getLastSubmittedFrame() != -1
                && section.getLastUploadFrame() == -1);
    }

    @Override
    public void aeroportal$request(RenderSection section) {
        if (aeroportal$requests.size() < 128) {
            aeroportal$requests.add(SectionPos.asLong(section.getChunkX(), section.getChunkY(), section.getChunkZ()));
        }
    }

    @Inject(method = "updateChunks", at = @At("HEAD"))
    private void aeroportal$buildVisibleExits(boolean immediate, CallbackInfo ci) {
        if (aeroportal$requests.isEmpty()) return;
        var sections = ((SectionManagerAccess) this).aeroportal$sections();
        var keys = aeroportal$requests.iterator();
        int added = 0;
        while (keys.hasNext() && added < 16) {
            RenderSection section = sections.get(keys.nextLong());
            if (section == null || section.isDisposed()) continue;
            String target = PortalSectionJobs.queue(section);
            if (target == null) continue;
            ArrayDeque<RenderSection> queue = null;
            boolean queued = false;
            for (var e : taskLists.entrySet()) {
                if (e.getValue().contains(section)) {
                    queued = true;
                    break;
                }
                if (e.getKey() instanceof Enum<?> type && type.name().equals(target)) queue = e.getValue();
            }
            if (!queued && queue != null && queue.size() < 128) {
                queue.addLast(section);
                added++;
            }
        }
        aeroportal$requests.clear();
    }
}
