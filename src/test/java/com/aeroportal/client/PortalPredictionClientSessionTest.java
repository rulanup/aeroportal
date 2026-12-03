package com.aeroportal.client;

import com.aeroportal.net.*;
import java.util.UUID;
import net.minecraft.resources.ResourceLocation;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PortalPredictionClientSessionTest {
    private static final ResourceLocation DIM=ResourceLocation.parse("minecraft:overworld");
    private static PortalPredictSweepPayload request(long sequence) {
        return new PortalPredictSweepPayload(sequence,UUID.randomUUID(),true,DIM,1,2,
                new Vector3d(1,0,.2),new Vector3d(1,0,-.2),new Vector3d(1,0,-.2),
                new Vector3d(1,0,.2),new Vector3d(.9,0,.3),.5,new Vector3d(1,1.62,0),new Vector3d(33,0,.2),false);
    }
    private static PortalPredictionResultPayload accepted(long seq) {
        return new PortalPredictionResultPayload(seq,DIM,PortalPredictionResultPayload.Status.ACCEPTED,
                PortalPredictionResultPayload.Reason.NONE,new Vector3d(),0);
    }
    @Test void retryAndRecoveryAreFiniteAndKeepTheSameSequenceAndBody() {
        var s=new PortalPredictionClientSession();var p=request(7);
        assertTrue(s.begin(p,0));assertFalse(s.begin(request(8),1));
        assertTrue(s.retry(249_000_000L).isEmpty());
        assertEquals(p,s.retry(250_000_000L).orElseThrow());
        assertEquals(p,s.retry(750_000_000L).orElseThrow());
        var recovery=s.retry(1_500_000_000L).orElseThrow();
        assertEquals(7,recovery.sequence());assertTrue(recovery.recovery());
        assertEquals(p.mappingFeet(),recovery.mappingFeet());assertEquals(p.linkId(),recovery.linkId());
        assertTrue(s.retry(2_000_000_000L).isEmpty());assertTrue(s.expired(10_000_000_001L));
    }
    @Test void staleAndRepeatedResultsCannotCompleteAnotherPrediction() {
        var s=new PortalPredictionClientSession();s.begin(request(7),0);
        assertFalse(s.complete(accepted(6)));assertTrue(s.pending().isPresent());
        assertTrue(s.complete(accepted(7)));assertFalse(s.complete(accepted(7)));
        assertTrue(s.begin(request(8),1));assertFalse(s.complete(accepted(7)));
    }
    @Test void worldOrConnectionResetMakesOldResultsHarmless() {
        var s=new PortalPredictionClientSession();s.begin(request(7),0);s.clear();
        assertFalse(s.complete(accepted(7)));assertTrue(s.pending().isEmpty());
    }
    @Test void invalidResultCorrectionDoesNotRetireTheTransaction() {
        var s=new PortalPredictionClientSession();s.begin(request(7),0);
        var invalid=new PortalPredictionResultPayload(7,DIM,PortalPredictionResultPayload.Status.ACCEPTED,
                PortalPredictionResultPayload.Reason.NONE,new Vector3d(Double.NaN,0,0),0);
        assertFalse(s.complete(invalid));assertTrue(s.pending().isPresent());
        var tooFar=new PortalPredictionResultPayload(7,DIM,PortalPredictionResultPayload.Status.ACCEPTED,
                PortalPredictionResultPayload.Reason.NONE,new Vector3d(10,0,0),0);
        assertFalse(s.complete(tooFar));
    }
    @Test void pauseDoesNotTurnAHealthyInFlightPredictionIntoAnImmediateTimeout() {
        var s=new PortalPredictionClientSession();s.begin(request(7),0);s.defer(20_000_000_000L);
        assertFalse(s.expired(20_500_000_000L));assertEquals(7,s.retry(20_500_000_000L).orElseThrow().sequence());
    }
}
