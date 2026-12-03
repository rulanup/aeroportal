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
        assertEquals(PortalPredictionHandshake.TickDecision.WAIT_FOR_CONFIRMATION,
                handshake.onServerCrossing(PLAYER, PORTAL_A, true, true,
                        300L + PortalPredictionHandshake.WITNESS_TTL_TICKS + 2),
                "a witness timeout only resets state; it must never become a position-reset packet");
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
