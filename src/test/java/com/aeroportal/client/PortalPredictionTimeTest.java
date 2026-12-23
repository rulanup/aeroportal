package com.aeroportal.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import org.junit.jupiter.api.Test;

class PortalPredictionTimeTest {
    @Test
    void staticEyeSamplesStayInsideTheCompletedSimulationInterval() {
        assertEquals(732.0, ClientPortalPredictionV3.visualTime(733, 0, false));
        assertEquals(732.48, ClientPortalPredictionV3.visualTime(733, .48, false));
        assertEquals(733.0, ClientPortalPredictionV3.visualTime(733, 1, false));
    }

    @Test
    void movingViewRetainsThePublishedPoseTickEvenAtTheEndOfInterpolation() {
        for (double alpha : new double[]{0, .25, .9999999, 1}) {
            assertEquals(733, (long) Math.floor(ClientPortalPredictionV3.visualTime(733, alpha, true)));
        }
    }

    @Test
    void catchingUpDoesNotSendAStaticSweepFromTheFutureOrChangeItsDuration() {
        double previous = 742, current = 742.2400102615356;
        double shift = PortalPredictionClock.lead(current, 734, 250_000_000, 50_000_000);
        assertEquals(739, current - shift);
        assertEquals(current - previous, (current - shift) - (previous - shift), 1e-12);
        assertEquals(0, PortalPredictionClock.lead(738.8, 734, 250_000_000, 50_000_000));
    }

    @Test
    void clockNeverAdvancesAnOldSampleOrReusesAnExpiredSync() {
        assertEquals(0, PortalPredictionClock.lead(990, 1000, 0, 50_000_000));
        assertEquals(0, PortalPredictionClock.lead(1050, 1000, 100_000_000, 50_000_000));
        assertEquals(0, PortalPredictionClock.lead(1040, 1000, 2_100_000_000L, 50_000_000));
        assertEquals(0, PortalPredictionClock.lead(1050, 1000, -1, 50_000_000));
        assertEquals(0, PortalPredictionClock.lead(1050, 1000, 0, 0));
        assertEquals(0, PortalPredictionClock.lead(1050, Long.MIN_VALUE, 0, 50_000_000));
        assertEquals(1.75, PortalPredictionClock.lead(1004, 1000, 225_000_000, 100_000_000));
    }
}
