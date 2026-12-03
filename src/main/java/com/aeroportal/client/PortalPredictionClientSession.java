package com.aeroportal.client;

import com.aeroportal.net.PortalPredictSweepPayload;
import com.aeroportal.net.PortalPredictionResultPayload;
import java.util.Optional;
import org.joml.Vector3d;

/** One optimistic transaction, with finite wall-clock retries independent of FPS/TPS. */
public final class PortalPredictionClientSession {
    private PortalPredictSweepPayload request;
    private long created;
    private int stage;
    public boolean begin(PortalPredictSweepPayload next,long now) {
        if(request!=null||next.sequence()<=0||next.recovery())return false;
        request=next;created=now;stage=0;return true;
    }
    public Optional<PortalPredictSweepPayload> retry(long now) {
        if(request==null)return Optional.empty();
        long elapsed=now-created;
        long deadline=switch(stage){case 0->250_000_000L;case 1->750_000_000L;case 2->1_500_000_000L;default->Long.MAX_VALUE;};
        if(elapsed<deadline||stage>=3)return Optional.empty();
        stage++;
        if(stage<3)return Optional.of(request);
        return Optional.of(new PortalPredictSweepPayload(request.sequence(),request.linkId(),request.sideA(),request.dimension(),
                request.previousTime(),request.currentTime(),request.previousFeet(),request.currentFeet(),request.mappingFeet(),
                request.renderPreviousFeet(),request.entityPreviousFeet(),request.partialTick(),request.intersectionLocal(),request.claimedExit(),true));
    }
    public Optional<PortalPredictSweepPayload> pending() { return Optional.ofNullable(request); }
    public boolean complete(PortalPredictionResultPayload result) {
        if(request==null||result.sequence()!=request.sequence()||!result.dimension().equals(request.dimension()))return false;
        Vector3d c=result.correction();
        if(!Double.isFinite(c.x)||!Double.isFinite(c.y)||!Double.isFinite(c.z)||c.lengthSquared()>.25)return false;
        if(result.status()==PortalPredictionResultPayload.Status.ACCEPTED) {
            if(result.reason()!=PortalPredictionResultPayload.Reason.NONE)return false;
        } else if(c.lengthSquared()>1e-12)return false;
        clear();return true;
    }
    public boolean expired(long now) { return request!=null&&now-created>10_000_000_000L; }
    public void defer(long nanos) { if(request!=null&&nanos>0)created+=nanos; }
    public void clear() { request=null;stage=0;created=0; }
}
