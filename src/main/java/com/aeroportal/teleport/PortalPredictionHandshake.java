package com.aeroportal.teleport;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Per-player idempotence for a predicted crossing and its server-side tick witness. */
public final class PortalPredictionHandshake {
    public static final long WITNESS_TTL_TICKS = 200L;

    public enum TickDecision { AUTHORITATIVE_TELEPORT, WAIT_FOR_CONFIRMATION, ALREADY_CONFIRMED }
    public enum Confirmation { ACCEPTED, WRONG_PORTAL, REPLAYED }

    private record Crossing(UUID portalId, boolean sideA) { }
    private record Pending(Crossing crossing, long expiresAt) { }
    private record Confirmed(Crossing crossing, long expiresAt) { }

    private final Map<UUID, Pending> pending = new HashMap<>();
    private final Map<UUID, Confirmed> confirmed = new HashMap<>();
    private final Map<UUID, Long> lastSequence = new HashMap<>();

    public TickDecision onServerCrossing(UUID player, UUID portalId, boolean sideA,
                                         boolean predictionSupported, long gameTime) {
        if (!predictionSupported) {
            return TickDecision.AUTHORITATIVE_TELEPORT;
        }
        Crossing crossing = new Crossing(portalId, sideA);
        Confirmed confirmation = confirmed.get(player);
        if (confirmation != null && gameTime <= confirmation.expiresAt()
                && confirmation.crossing().equals(crossing)) {
            confirmed.remove(player);
            return TickDecision.ALREADY_CONFIRMED;
        }
        Pending witness = pending.get(player);
        if (witness != null && gameTime <= witness.expiresAt()
                && witness.crossing().equals(crossing)) {
            return TickDecision.WAIT_FOR_CONFIRMATION;
        }
        pending.put(player, new Pending(crossing, gameTime + WITNESS_TTL_TICKS));
        return TickDecision.WAIT_FOR_CONFIRMATION;
    }

    /** Accepts packet-first confirmation too; source/exit geometry and rate limits are checked by the service. */
    public Confirmation onClientConfirmation(UUID player, long sequence, UUID portalId,
                                             boolean sideA, long gameTime) {
        Long previousSequence = lastSequence.get(player);
        if (previousSequence != null && sequence <= previousSequence) {
            return Confirmation.REPLAYED;
        }
        Crossing crossing = new Crossing(portalId, sideA);
        Pending witness = pending.get(player);
        if (witness != null && !witness.crossing().equals(crossing)) {
            return Confirmation.WRONG_PORTAL;
        }
        lastSequence.put(player, sequence);
        pending.remove(player);
        confirmed.put(player, new Confirmed(crossing, gameTime + 2L));
        return Confirmation.ACCEPTED;
    }

    /** Removes expired witnesses without ever invoking a hard teleport. */
    public Set<UUID> expire(long gameTime) {
        Set<UUID> expired = new HashSet<>();
        pending.entrySet().removeIf(entry -> {
            boolean remove = gameTime > entry.getValue().expiresAt();
            if (remove) expired.add(entry.getKey());
            return remove;
        });
        confirmed.entrySet().removeIf(entry -> gameTime > entry.getValue().expiresAt());
        return Set.copyOf(expired);
    }

    public void forget(UUID player) {
        pending.remove(player);
        confirmed.remove(player);
        lastSequence.remove(player);
    }

    public void clear() {
        pending.clear();
        confirmed.clear();
        lastSequence.clear();
    }
}
