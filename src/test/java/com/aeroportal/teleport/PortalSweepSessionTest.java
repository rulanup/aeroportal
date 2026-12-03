package com.aeroportal.teleport;

import com.aeroportal.net.PortalPredictSweepPayload;
import com.aeroportal.net.PortalPredictionResultPayload;
import java.util.UUID;
import net.minecraft.resources.ResourceLocation;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PortalSweepSessionTest {
    private static final ResourceLocation DIM=ResourceLocation.parse("minecraft:overworld");
    private static final UUID DOOR=new UUID(1,2);
    private final Object player=new Object(),connection=new Object();

    @Test void identicalBodyReturnsOriginalResultEvenAfterNormalMovement() {
        PortalSweepSession s=new PortalSweepSession();
        PortalPredictSweepPayload request=request(1,false,0);
        assertEquals(PortalSweepSession.Disposition.NEW,s.inspect(player,connection,DIM,0,request,10).disposition());
        s.remember(request,result(1,PortalPredictionResultPayload.Status.ACCEPTED),0,10,false);
        var cached=s.inspect(player,connection,DIM,0,request,12);
        assertEquals(PortalSweepSession.Disposition.CACHED,cached.disposition());
        assertEquals(PortalPredictionResultPayload.Status.ACCEPTED,cached.result().status());
    }
    @Test void changedBodyWithSameSequenceIsNeverAnotherTransaction() {
        PortalSweepSession s=new PortalSweepSession();
        s.inspect(player,connection,DIM,0,request(1,false,0),10);
        s.remember(request(1,false,0),result(1,PortalPredictionResultPayload.Status.ACCEPTED),0,10,false);
        assertEquals(PortalSweepSession.Disposition.MODIFIED,
                s.inspect(player,connection,DIM,0,request(1,false,0.1),11).disposition());
    }
    @Test void explicitRecoveryIsSameBodyAndTrackedAsOneEffect() {
        PortalSweepSession s=new PortalSweepSession();
        s.inspect(player,connection,DIM,0,request(1,false,0),10);
        s.remember(request(1,false,0),result(1,PortalPredictionResultPayload.Status.ACCEPTED),0,10,false);
        assertEquals(PortalSweepSession.Disposition.CACHED,
                s.inspect(player,connection,DIM,0,request(1,true,0),11).disposition());
        assertFalse(s.recoveryApplied(1));
        s.remember(request(1,true,0),result(1,PortalPredictionResultPayload.Status.RECOVERED),1,11,true);
        assertTrue(s.recoveryApplied(1));
        assertEquals(PortalSweepSession.Disposition.CACHED,
                s.inspect(player,connection,DIM,1,request(1,true,0),12).disposition());
    }
    @Test void externalVanillaTeleportEpochMakesOldSuccessStale() {
        PortalSweepSession s=new PortalSweepSession();
        s.inspect(player,connection,DIM,0,request(1,false,0),10);
        s.remember(request(1,false,0),result(1,PortalPredictionResultPayload.Status.ACCEPTED),0,10,false);
        assertEquals(PortalSweepSession.Disposition.STALE,
                s.inspect(player,connection,DIM,9,request(1,false,0),11).disposition());
    }
    @Test void connectionGenerationCanStartAtSequenceOne() {
        PortalSweepSession s=new PortalSweepSession();
        s.inspect(player,connection,DIM,0,request(1,false,0),10);
        s.remember(request(1,false,0),result(1,PortalPredictionResultPayload.Status.ACCEPTED),0,10,false);
        assertEquals(PortalSweepSession.Disposition.NEW,
                s.inspect(new Object(),new Object(),DIM,0,request(1,false,0),11).disposition());
    }
    @Test void dimensionChangeCannotReuseCachedPositionResult() {
        PortalSweepSession s=new PortalSweepSession();
        s.inspect(player,connection,DIM,0,request(1,false,0),10);
        s.remember(request(1,false,0),result(1,PortalPredictionResultPayload.Status.ACCEPTED),0,10,false);
        assertEquals(PortalSweepSession.Disposition.STALE,
                s.inspect(player,connection,ResourceLocation.parse("minecraft:the_nether"),1,request(1,false,0),11).disposition());
    }
    @Test void deferredSameBodyCanBeReevaluatedAfterOwnerFinishes() {
        PortalSweepSession s=new PortalSweepSession();
        s.inspect(player,connection,DIM,7,request(1,false,0),10);
        s.remember(request(1,false,0),result(1,PortalPredictionResultPayload.Status.DEFERRED),7,10,false);
        assertEquals(PortalSweepSession.Disposition.NEW,
                s.inspect(player,connection,DIM,7,request(1,false,0),11).disposition());
        assertEquals(PortalSweepSession.Disposition.MODIFIED,
                s.inspect(player,connection,DIM,7,request(1,false,0.1),11).disposition());
    }
    @Test void resultRetentionIsBoundedButEvictionDoesNotPermitReplay() {
        PortalSweepSession s=new PortalSweepSession();
        for(int i=1;i<=80;i++) {
            s.inspect(player,connection,DIM,0,request(i,false,0),10);
            s.remember(request(i,false,0),result(i,PortalPredictionResultPayload.Status.ACCEPTED),0,10,false);
        }
        assertTrue(s.size()<=64);
        assertEquals(PortalSweepSession.Disposition.STALE,
                s.inspect(player,connection,DIM,0,request(1,false,0),11).disposition());
        assertEquals(PortalSweepSession.Disposition.STALE,
                s.inspect(player,connection,DIM,0,request(80,false,0),100).disposition());
    }
    private static PortalPredictSweepPayload request(long sequence,boolean recovery,double delta) {
        return new PortalPredictSweepPayload(sequence,DOOR,true,DIM,9,10,new Vector3d(1,0,0.3),
                new Vector3d(1,0,-0.2),new Vector3d(1,0,-0.2),new Vector3d(1,0,0.3),new Vector3d(1,0,0.3),
                1,new Vector3d(1,1.62,0),new Vector3d(33+delta,0,0.2),recovery);
    }
    private static PortalPredictionResultPayload result(long sequence,PortalPredictionResultPayload.Status status) {
        return new PortalPredictionResultPayload(sequence,DIM,status,PortalPredictionResultPayload.Reason.NONE,new Vector3d(),-1);
    }
}
