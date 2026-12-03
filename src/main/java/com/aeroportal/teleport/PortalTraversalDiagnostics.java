package com.aeroportal.teleport;

import com.aeroportal.AeroPortals;
import java.util.*;

/** Opt-in, process-bounded event timeline. Timing categories remain separate from corrections. */
public final class PortalTraversalDiagnostics {
    private static final int LIMIT=512;
    private static final Map<String,Long> counts=new LinkedHashMap<>(),latest=new LinkedHashMap<>();
    private static int emitted;
    private PortalTraversalDiagnostics() { }
    public static boolean enabled() {
        return Boolean.getBoolean("aeroportal.traversalDiagnostics") || "1".equals(System.getenv("AEROPORTAL_TRAVERSAL"));
    }
    public static synchronized void event(String phase,long sequence,Object... detail) {
        if(!enabled())return;
        if(!counts.containsKey(phase)&&counts.size()>=64)return;
        counts.merge(phase,1L,Long::sum);latest.put(phase,sequence);
        if(emitted<LIMIT) { emitted++; AeroPortals.LOGGER.info("[portal-traversal] phase={} sequence={} {}",phase,sequence,Arrays.toString(detail)); }
    }
    public static synchronized long count(String phase) { return counts.getOrDefault(phase,0L); }
    public static synchronized long latest(String phase) { return latest.getOrDefault(phase,0L); }
    public static synchronized Map<String,Long> snapshot() { return Map.copyOf(counts); }
}
