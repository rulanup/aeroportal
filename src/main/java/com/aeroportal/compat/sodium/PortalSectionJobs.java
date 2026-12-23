package com.aeroportal.compat.sodium;

import com.aeroportal.compat.sodium.mixin.ModernJobAccess;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSection;

/** Only existing pending builds are eligible. Sort-only requests belong to the main eye. */
public interface PortalSectionJobs {
    void aeroportal$request(RenderSection section);

    static boolean pending(RenderSection section) {
        return queue(section) != null;
    }

    static String queue(RenderSection section) {
        if (SodiumCompat.modern()) {
            var state = (ModernJobAccess) section;
            if (state.aeroportal$running() != null) return null;
            // 0.8.12 ChunkUpdateTypes: bit 3 = initial build, bit 1 = rebuild. Preserve combined sort flags.
            int flags = state.aeroportal$pending();
            if ((flags & 8) != 0) return "INITIAL_BUILD";
            return (flags & 2) != 0 ? "ALWAYS_DEFER" : null;
        }
        return Legacy.queue(section);
    }

    /** 0.6.13's return type no longer exists in 0.8.12. Keep its JVM linkage isolated. */
    final class Legacy {
        private Legacy() {}

        private static String queue(RenderSection section) {
            var pending = section.getPendingUpdate();
            if (pending == null || section.getTaskCancellationToken() != null) return null;
            return switch (pending) {
                case INITIAL_BUILD, REBUILD, IMPORTANT_REBUILD -> pending.name();
                default -> null;
            };
        }
    }
}
