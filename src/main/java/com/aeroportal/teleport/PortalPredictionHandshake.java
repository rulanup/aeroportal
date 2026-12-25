package com.aeroportal.teleport;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Per-player idempotence and a bounded server witness. The service owns actual recovery effects. */
public final class PortalPredictionHandshake {
    public static final long WITNESS_TTL_TICKS=6L;
    private static final long FALLBACK_RETENTION_TICKS=40L;
    public enum TickDecision { AUTHORITATIVE_TELEPORT, WAIT_FOR_CONFIRMATION, ALREADY_CONFIRMED }
    public enum Confirmation { ACCEPTED, WRONG_PORTAL, REPLAYED, RECOVERED }
    private record Crossing(UUID portalId,boolean sideA) { }
    private record Pending(Crossing crossing,long expiresAt) { }
    private record Confirmed(Crossing crossing,long expiresAt) { }
    private record Recovered(Crossing crossing,long appliedAt,long expiresAt) { }
    private final Map<UUID,Pending> pending=new HashMap<>();
    private final Map<UUID,Confirmed> confirmed=new HashMap<>();
    private final Map<UUID,Recovered> recovered=new HashMap<>();
    private final Map<UUID,Long> lastSequence=new HashMap<>();

    public TickDecision onServerCrossing(UUID player,UUID portalId,boolean sideA,boolean predictionSupported,long gameTime) {
        if(!predictionSupported)return TickDecision.AUTHORITATIVE_TELEPORT;
        Crossing crossing=new Crossing(portalId,sideA);
        Confirmed confirmation=confirmed.get(player);
        if(confirmation!=null && gameTime<=confirmation.expiresAt() && confirmation.crossing().equals(crossing)) {
            confirmed.remove(player);
            return TickDecision.ALREADY_CONFIRMED;
        }
        Recovered fallback=recovered.get(player);
        if(fallback!=null && gameTime<=fallback.appliedAt()+WITNESS_TTL_TICKS && fallback.crossing().equals(crossing))
            return TickDecision.ALREADY_CONFIRMED;
        Pending witness=pending.get(player);
        if(witness!=null && witness.crossing().equals(crossing))return TickDecision.WAIT_FOR_CONFIRMATION;
        pending.put(player,new Pending(crossing,gameTime+WITNESS_TTL_TICKS));
        return TickDecision.WAIT_FOR_CONFIRMATION;
    }
    public Confirmation onClientConfirmation(UUID player,long sequence,UUID portalId,boolean sideA,long gameTime) {
        Long previous=lastSequence.get(player);
        if(previous!=null && sequence<=previous)return Confirmation.REPLAYED;
        Crossing crossing=new Crossing(portalId,sideA);
        Recovered fallback=recovered.get(player);
        // v2 has no source time. Conservatively suppress only the short post-fallback window.
        if(fallback!=null && gameTime<=fallback.appliedAt()+WITNESS_TTL_TICKS && fallback.crossing().equals(crossing)) {
            lastSequence.put(player,sequence);
            return Confirmation.RECOVERED;
        }
        Pending witness=pending.get(player);
        if(witness!=null && !witness.crossing().equals(crossing))return Confirmation.WRONG_PORTAL;
        lastSequence.put(player,sequence);
        pending.remove(player);
        confirmed.put(player,new Confirmed(crossing,gameTime+2L));
        return Confirmation.ACCEPTED;
    }
    /** Returns expired owners once; only the service may decide whether a real witness remains safe. */
    public Set<UUID> expire(long gameTime) {
        if (pending.isEmpty() && confirmed.isEmpty() && recovered.isEmpty()) return Set.of();
        Set<UUID> expired=new HashSet<>();
        pending.entrySet().removeIf(e->{
            boolean remove=gameTime>e.getValue().expiresAt();
            if(remove)expired.add(e.getKey());
            return remove;
        });
        if(!confirmed.isEmpty())confirmed.entrySet().removeIf(e->gameTime>e.getValue().expiresAt());
        if(!recovered.isEmpty())recovered.entrySet().removeIf(e->gameTime>e.getValue().expiresAt());
        return expired.isEmpty() ? Set.of() : Set.copyOf(expired);
    }

    /** O(1) 判断握手内部是否还有任何状态（供零门 tick 早退判断使用）。 */
    public boolean isEmpty() {
        return pending.isEmpty() && confirmed.isEmpty() && recovered.isEmpty() && lastSequence.isEmpty();
    }
    /** Call before sending a fallback packet so reentrant/late confirmations cannot apply it again. */
    public void onFallbackApplied(UUID player,UUID portalId,boolean sideA,long gameTime) {
        pending.remove(player);
        confirmed.remove(player);
        recovered.put(player,new Recovered(new Crossing(portalId,sideA),gameTime,gameTime+FALLBACK_RETENTION_TICKS));
    }
    public boolean wasFallbackApplied(UUID player,UUID portalId,boolean sideA,double sampleTime,long gameTime) {
        Recovered fallback=recovered.get(player);
        return fallback!=null && fallback.crossing().equals(new Crossing(portalId,sideA))
                && gameTime<=fallback.expiresAt() && Double.isFinite(sampleTime)
                && sampleTime>=fallback.appliedAt()-FALLBACK_RETENTION_TICKS && sampleTime<=fallback.appliedAt();
    }
    public void cancelPending(UUID player) { pending.remove(player); }

    /** Cancels only the witness for this exact crossing; a later or opposite crossing remains valid. */
    public boolean cancelPending(UUID player,UUID portalId,boolean sideA) {
        Pending witness=pending.get(player);
        if(witness==null || !witness.crossing().equals(new Crossing(portalId,sideA)))return false;
        pending.remove(player);
        return true;
    }
    public void forget(UUID player) {
        pending.remove(player);confirmed.remove(player);recovered.remove(player);lastSequence.remove(player);
    }
    public void clear() { pending.clear();confirmed.clear();recovered.clear();lastSequence.clear(); }
}
