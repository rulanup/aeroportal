package com.aeroportal.teleport;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class PortalChunkWarmerTest {
    @Test
    void firstUseDoesNotOverflowTheUninitializedTick() {
        assertTrue(PortalChunkWarmer.shouldRefreshTickets(Long.MIN_VALUE, 0));
        assertTrue(PortalChunkWarmer.shouldRefreshTickets(Long.MIN_VALUE, 1200));
    }

    @Test
    void renewsBeforeThePreviousTicketExpires() {
        long lastRefresh = 800;
        int interval = PortalChunkWarmer.REFRESH_INTERVAL_TICKS;
        assertTrue(interval < PortalChunkWarmer.TICKET_TIMEOUT_TICKS);
        assertFalse(PortalChunkWarmer.shouldRefreshTickets(lastRefresh, lastRefresh));
        assertFalse(PortalChunkWarmer.shouldRefreshTickets(lastRefresh, lastRefresh + interval - 1));
        assertTrue(PortalChunkWarmer.shouldRefreshTickets(lastRefresh, lastRefresh + interval));
        assertTrue(PortalChunkWarmer.shouldRefreshTickets(lastRefresh, lastRefresh + interval + 1));
    }

    @Test
    void renewsImmediatelyWhenTheServerTickGoesBackwards() {
        assertTrue(PortalChunkWarmer.shouldRefreshTickets(200, 3));
        assertTrue(PortalChunkWarmer.shouldRefreshTickets(Integer.MAX_VALUE, Integer.MIN_VALUE));
    }
}
