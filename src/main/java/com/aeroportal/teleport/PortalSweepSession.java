package com.aeroportal.teleport;

import com.aeroportal.net.PortalPredictSweepPayload;
import com.aeroportal.net.PortalPredictionResultPayload;
import java.util.LinkedHashMap;
import net.minecraft.resources.ResourceLocation;

/** Per-connection retention. Cached replies never grant ownership of vanilla's ACK transaction. */
public final class PortalSweepSession {
    private static final int MAX_RESULTS=64;
    private static final long RETENTION_TICKS=80;
    public enum Disposition { NEW, CACHED, MODIFIED, STALE }
    public record Decision(Disposition disposition,PortalPredictionResultPayload result) { }
    private record Entry(PortalPredictSweepPayload request,PortalPredictionResultPayload result,
                         ResourceLocation dimension,int epoch,long tick,boolean recovered) { }
    private final LinkedHashMap<Long,Entry> results=new LinkedHashMap<>();
    private Object player,connection;
    private ResourceLocation dimension;
    private long highestSequence;

    public Decision inspect(Object player,Object connection,ResourceLocation dimension,int epoch,
            PortalPredictSweepPayload request,long tick) {
        if(this.player!=player || this.connection!=connection) {
            this.player=player; this.connection=connection; this.dimension=dimension;
            results.clear(); highestSequence=0;
        }
        prune(tick);
        if(!dimension.equals(this.dimension)) {
            this.dimension=dimension;
            results.clear();
        }
        Entry entry=results.get(request.sequence());
        if(entry!=null) {
            if(!sameBody(entry.request(),request))return new Decision(Disposition.MODIFIED,null);
            if(entry.epoch()!=epoch || !entry.dimension().equals(dimension))return new Decision(Disposition.STALE,null);
            if(entry.result().status()==PortalPredictionResultPayload.Status.DEFERRED)
                return new Decision(request.sequence()<highestSequence?Disposition.STALE:Disposition.NEW,null);
            return new Decision(Disposition.CACHED,entry.result());
        }
        return new Decision(request.sequence()<=highestSequence?Disposition.STALE:Disposition.NEW,null);
    }
    public void remember(PortalPredictSweepPayload request,PortalPredictionResultPayload result,
            int epoch,long tick,boolean recovered) {
        highestSequence=Math.max(highestSequence,request.sequence());
        results.put(request.sequence(),new Entry(request,result,dimension,epoch,tick,recovered));
        prune(tick);
    }
    public boolean recoveryApplied(long sequence) {
        Entry entry=results.get(sequence);
        return entry!=null && entry.recovered();
    }
    public int size() { return results.size(); }
    public void prune(long tick) {
        results.entrySet().removeIf(e->tick-e.getValue().tick()>RETENTION_TICKS);
        while(results.size()>MAX_RESULTS)results.remove(results.keySet().iterator().next());
    }
    /** Recovery is a request for the same transaction, not permission to change its evidence. */
    private static boolean sameBody(PortalPredictSweepPayload a,PortalPredictSweepPayload b) {
        return a.sequence()==b.sequence() && a.linkId().equals(b.linkId()) && a.sideA()==b.sideA()
                && a.dimension().equals(b.dimension())
                && Double.doubleToLongBits(a.previousTime())==Double.doubleToLongBits(b.previousTime())
                && Double.doubleToLongBits(a.currentTime())==Double.doubleToLongBits(b.currentTime())
                && Double.doubleToLongBits(a.partialTick())==Double.doubleToLongBits(b.partialTick())
                && a.previousFeet().equals(b.previousFeet()) && a.currentFeet().equals(b.currentFeet())
                && a.mappingFeet().equals(b.mappingFeet()) && a.renderPreviousFeet().equals(b.renderPreviousFeet())
                && a.entityPreviousFeet().equals(b.entityPreviousFeet())
                && a.intersectionLocal().equals(b.intersectionLocal()) && a.claimedExit().equals(b.claimedExit());
    }
}
