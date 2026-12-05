package com.aeroportal.teleport;

import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PortalPredictionHandshakeTest {
    private static final UUID PLAYER = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final UUID PORTAL_A = UUID.fromString("00000000-0000-0000-0000-00000000000a");
    private static final UUID PORTAL_B = UUID.fromString("00000000-0000-0000-0000-00000000000b");

    @Test
    void tickFirstWaitsForConfirmationWithoutSendingHardTeleport() {
        PortalPredictionHandshake handshake = new PortalPredictionHandshake();

        assertEquals(PortalPredictionHandshake.TickDecision.WAIT_FOR_CONFIRMATION,
                handshake.onServerCrossing(PLAYER, PORTAL_A, true, true, 100L));
        assertEquals(PortalPredictionHandshake.TickDecision.WAIT_FOR_CONFIRMATION,
                handshake.onServerCrossing(PLAYER, PORTAL_A, true, true, 102L));
        assertEquals(PortalPredictionHandshake.Confirmation.ACCEPTED,
                handshake.onClientConfirmation(PLAYER, 1L, PORTAL_A, true, 103L));
        assertTrue(handshake.expire(104L).isEmpty(),
                "a valid delayed confirmation must clear the server-tick witness");
        assertEquals(PortalPredictionHandshake.TickDecision.ALREADY_CONFIRMED,
                handshake.onServerCrossing(PLAYER, PORTAL_A, true, true, 104L));
    }

    @Test
    void packetFirstIsIdempotentWhenTheServerTickSeesTheSameCrossing() {
        PortalPredictionHandshake handshake = new PortalPredictionHandshake();

        assertEquals(PortalPredictionHandshake.Confirmation.ACCEPTED,
                handshake.onClientConfirmation(PLAYER, 1L, PORTAL_A, true, 200L));
        assertEquals(PortalPredictionHandshake.TickDecision.ALREADY_CONFIRMED,
                handshake.onServerCrossing(PLAYER, PORTAL_A, true, true, 201L));
        assertTrue(handshake.expire(202L).isEmpty());
    }

    @Test
    void aNegotiatedClientNeverFallsBackToHardTeleportOnWitnessTimeout() {
        PortalPredictionHandshake handshake = new PortalPredictionHandshake();

        assertEquals(PortalPredictionHandshake.TickDecision.WAIT_FOR_CONFIRMATION,
                handshake.onServerCrossing(PLAYER, PORTAL_A, true, true, 300L));
        assertEquals(Set.of(PLAYER), handshake.expire(300L + PortalPredictionHandshake.WITNESS_TTL_TICKS + 1));
        // Keep the baseline test identity, but replace the old no-recovery contract:
        // an opt-in client may miss its render sample, so the service must consume
        // an expired real witness once and remember that fallback before hard teleport.
        long applied=300L+PortalPredictionHandshake.WITNESS_TTL_TICKS+1;
        handshake.onFallbackApplied(PLAYER,PORTAL_A,true,applied);
        assertTrue(handshake.wasFallbackApplied(PLAYER,PORTAL_A,true,300.0,applied+1));
        assertEquals(PortalPredictionHandshake.Confirmation.RECOVERED,
                handshake.onClientConfirmation(PLAYER,1L,PORTAL_A,true,applied+1),
                "late v2 confirmation must not apply an already recovered crossing again");
        assertTrue(handshake.expire(applied+2).isEmpty(),"consumed fallback must not expire for another teleport");
    }

    @Test
    void localPreflightAbortCancelsOnlyTheMatchingPortalWitness() {
        PortalPredictionHandshake handshake = new PortalPredictionHandshake();
        handshake.onServerCrossing(PLAYER, PORTAL_A, true, true, 600L);

        assertTrue(!handshake.cancelPending(PLAYER, PORTAL_B, true), "a different portal must not cancel this witness");
        assertTrue(!handshake.cancelPending(PLAYER, PORTAL_A, false), "the reverse side must not cancel this witness");
        assertTrue(handshake.cancelPending(PLAYER, PORTAL_A, true), "the matching preflight abort must cancel it");
        assertTrue(handshake.expire(600L + PortalPredictionHandshake.WITNESS_TTL_TICKS + 1).isEmpty(),
                "a locally rejected crossing must not expire into a delayed fallback");
        assertEquals(PortalPredictionHandshake.TickDecision.WAIT_FOR_CONFIRMATION,
                handshake.onServerCrossing(PLAYER, PORTAL_A, true, true, 700L),
                "a later fresh crossing may create a new witness after cancellation");
    }

    @Test
    void repeatedWitnessDoesNotExtendItsOriginalDeadline() {
        PortalPredictionHandshake handshake=new PortalPredictionHandshake();
        handshake.onServerCrossing(PLAYER,PORTAL_A,true,true,100L);
        handshake.onServerCrossing(PLAYER,PORTAL_A,true,true,101L);
        assertEquals(Set.of(PLAYER),handshake.expire(100L+PortalPredictionHandshake.WITNESS_TTL_TICKS+1));
    }

    @Test
    void fallbackTombstoneDistinguishesDoorDirectionAndNewerSample() {
        PortalPredictionHandshake handshake=new PortalPredictionHandshake();
        handshake.onFallbackApplied(PLAYER,PORTAL_A,true,100L);
        assertTrue(handshake.wasFallbackApplied(PLAYER,PORTAL_A,true,99.0,101L));
        assertEquals(false,handshake.wasFallbackApplied(PLAYER,PORTAL_B,true,99.0,101L));
        assertEquals(false,handshake.wasFallbackApplied(PLAYER,PORTAL_A,false,99.0,101L));
        assertEquals(false,handshake.wasFallbackApplied(PLAYER,PORTAL_A,true,102.0,102L));
    }

    @Test
    void legacyClientStillUsesTheServerAuthoritativePath() {
        PortalPredictionHandshake handshake = new PortalPredictionHandshake();
        assertEquals(PortalPredictionHandshake.TickDecision.AUTHORITATIVE_TELEPORT,
                handshake.onServerCrossing(PLAYER, PORTAL_A, true, false, 400L));
    }

    @Test
    void rejectsReplaysAndWrongDoorOrDirectionConfirmations() {
        PortalPredictionHandshake handshake = new PortalPredictionHandshake();
        assertEquals(PortalPredictionHandshake.TickDecision.WAIT_FOR_CONFIRMATION,
                handshake.onServerCrossing(PLAYER, PORTAL_A, false, true, 500L));

        assertEquals(PortalPredictionHandshake.Confirmation.WRONG_PORTAL,
                handshake.onClientConfirmation(PLAYER, 1L, PORTAL_B, false, 501L));
        assertEquals(PortalPredictionHandshake.Confirmation.WRONG_PORTAL,
                handshake.onClientConfirmation(PLAYER, 1L, PORTAL_A, true, 501L));
        assertEquals(PortalPredictionHandshake.Confirmation.ACCEPTED,
                handshake.onClientConfirmation(PLAYER, 2L, PORTAL_A, false, 501L));
        assertEquals(PortalPredictionHandshake.Confirmation.REPLAYED,
                handshake.onClientConfirmation(PLAYER, 2L, PORTAL_A, false, 502L));
        assertEquals(PortalPredictionHandshake.Confirmation.REPLAYED,
                handshake.onClientConfirmation(PLAYER, 1L, PORTAL_A, false, 502L));
    }
}
