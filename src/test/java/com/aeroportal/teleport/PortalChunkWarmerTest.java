package com.aeroportal.teleport;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PortalChunkWarmerTest {
    @Test
    void renewalStartsEvenOnFreshServersAndResumesAfterTickRollover() {
        assertTrue(PortalChunkWarmer.shouldRefreshTickets(Long.MIN_VALUE, 0));
        assertFalse(PortalChunkWarmer.shouldRefreshTickets(10, 29));
        assertTrue(PortalChunkWarmer.shouldRefreshTickets(10, 30));
        assertTrue(PortalChunkWarmer.shouldRefreshTickets(Integer.MAX_VALUE, Integer.MIN_VALUE));
    }
}
