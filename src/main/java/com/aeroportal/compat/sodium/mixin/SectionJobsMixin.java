package com.aeroportal.compat.sodium.mixin;

import com.aeroportal.compat.sodium.PortalSectionJobs;
import com.aeroportal.compat.sodium.SodiumCompat;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.sugar.Local;
import java.util.ArrayDeque;
import java.util.HashMap;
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
    private static final int HINT_QUEUE_CAPACITY = 256;
    private static final int HINTS_PER_FRAME = 16;
    // Generous safety rail only (Sodium's own TaskQueueType/ChunkUpdateType budgets govern submission).
    // Unlike the old 128 hard cap, hitting the rail requeues the hint for a later frame instead of dropping it.
    private static final int SODIUM_QUEUE_SAFETY_RAIL = 2048;

    @Shadow private Map<?, ArrayDeque<RenderSection>> taskLists;
    @Unique private final SodiumCompat.HintQueue aeroportal$hints =
            new SodiumCompat.HintQueue(HINT_QUEUE_CAPACITY, HINTS_PER_FRAME);
    @Unique private Map<String, ArrayDeque<RenderSection>> aeroportal$queuesByName;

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
        if (section == null || section.isDisposed()) return;
        aeroportal$hints.offer(SectionPos.asLong(section.getChunkX(), section.getChunkY(), section.getChunkZ()));
    }

    @Inject(method = "updateChunks", at = @At("HEAD"))
    private void aeroportal$buildVisibleExits(boolean immediate, CallbackInfo ci) {
        var hints = aeroportal$hints;
        if (hints.isEmpty()) return;
        if (aeroportal$queuesByName == null) {
            // Resolve enum keys once by name: works on both 0.6.13 (ChunkUpdateType) and 0.8.12 (TaskQueueType)
            // without referencing either enum class directly. Values are the stable ArrayDeque instances.
            Map<String, ArrayDeque<RenderSection>> byName = new HashMap<>();
            for (var entry : taskLists.entrySet()) {
                if (entry.getKey() instanceof Enum<?> type) byName.put(type.name(), entry.getValue());
            }
            aeroportal$queuesByName = byName;
        }
        var sections = ((SectionManagerAccess) this).aeroportal$sections();
        int steps = hints.perFrameLimit();
        for (int i = 0; i < steps && !hints.isEmpty(); i++) {
            long key = hints.poll();
            RenderSection section = sections.get(key);
            // Section gone or already scheduled by Sodium itself: hint is obsolete and safely consumed.
            if (section == null || section.isDisposed()) continue;
            String target = PortalSectionJobs.queue(section);
            if (target == null) continue;
            ArrayDeque<RenderSection> queue = aeroportal$queuesByName.get(target);
            if (queue == null || queue.size() >= SODIUM_QUEUE_SAFETY_RAIL) {
                // Queue temporarily congested or unmapped: keep the hint for a later frame instead of losing it.
                hints.requeue(key);
                continue;
            }
            // Only ONE target queue is checked for membership, bounded to <= perFrameLimit candidates per frame.
            if (!queue.contains(section)) queue.addLast(section);
        }
    }
}
