package com.aeroportal.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import java.util.ArrayDeque;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * At shutdown stopServer drains the unload queue with an always-true budget. A holder
 * reactivated during generation can still have a queued unload callback. Its save
 * future is already complete, so vanilla's retry immediately appends another callback
 * to the very queue being drained. The server never gets back to generation work.
 */
@Mixin(ChunkMap.class)
abstract class ChunkUnloadRetryMixin {
    @Shadow @Final private ServerLevel level;
    @Unique private final ArrayDeque<Runnable> aeroportal$afterDrain = new ArrayDeque<>();

    @ModifyArg(method = "scheduleUnload", index = 1, at = @At(value = "INVOKE",
            target = "Ljava/util/concurrent/CompletableFuture;thenRunAsync(Ljava/lang/Runnable;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;"))
    private Executor aeroportal$yieldGenerationRetry(Executor queue, @Local(argsOnly = true) ChunkHolder holder) {
        if (level.getServer().isRunning() || holder.getGenerationRefCount() == 0
                || !holder.getSaveSyncFuture().isDone()) return queue;
        // Only a completed future can submit inline here on the server thread.
        // Keep the original continuation, pendingUnloads ownership checks and saving intact.
        return task -> aeroportal$afterDrain.addLast(() -> queue.execute(task));
    }

    @Inject(method = "processUnloads", at = @At("RETURN"))
    private void aeroportal$publishRetries(BooleanSupplier budget, CallbackInfo ci) {
        // Re-publish before hasWork() is checked. The next drain will see every retry.
        while (!aeroportal$afterDrain.isEmpty()) aeroportal$afterDrain.removeFirst().run();
    }
}
