package com.aeroportal.teleport;

import com.aeroportal.portal.*;
import java.util.*;

/** Server-owned logical poses. Timestamp selection is deterministic, before any geometry check. */
public final class PortalPoseHistory {
    public static final int MAX_AGE_TICKS = 40;
    public record Frame(PortalGeometry source, PortalGeometry destination, long tick) { }
    private record Entry(PortalLink link, Pose a, Pose b) { }
    private final Map<UUID,LinkedHashMap<Long,Entry>> frames = new HashMap<>();

    public void remember(PortalLink link,long tick,PortalFrameProvider provider) {
        Optional<Pose> a=provider.poseOf(link.a().space()),b=provider.poseOf(link.b().space());
        if(a.isEmpty() || b.isEmpty()) return;
        var history=frames.computeIfAbsent(link.id(),id->new LinkedHashMap<>());
        history.putIfAbsent(tick,new Entry(link,copy(a.get()),copy(b.get())));
        history.entrySet().removeIf(e->e.getKey()<tick-MAX_AGE_TICKS);
        while(history.size()>MAX_AGE_TICKS+1)history.remove(history.keySet().iterator().next());
    }
    public Optional<Frame> at(PortalLink link,boolean sideA,double sampleTime,long now) {
        if(!Double.isFinite(sampleTime)||sampleTime<now-MAX_AGE_TICKS||sampleTime>now+1.0)return Optional.empty();
        long tick=Math.min(now,(long)Math.floor(sampleTime));
        // World geometry has no changing pose and needs no synthetic history.
        if(link.a().space() instanceof FrameSpace.World && link.b().space() instanceof FrameSpace.World)
            return Optional.of(new Frame((sideA?link.a():link.b()).resolve(s->Optional.of(Pose.IDENTITY)),
                    (sideA?link.b():link.a()).resolve(s->Optional.of(Pose.IDENTITY)),tick));
        var history=frames.get(link.id()); Entry e=history==null?null:history.get(tick);
        if(e==null||!e.link().equals(link))return Optional.empty();
        PortalGeometry a=link.a().resolve(s->Optional.of(e.a())),b=link.b().resolve(s->Optional.of(e.b()));
        return Optional.of(new Frame(sideA?a:b,sideA?b:a,tick));
    }
    private static Pose copy(Pose pose) { return new Pose(pose.position(),pose.rotation()); }
    public void retain(Set<UUID> activeIds) { frames.keySet().retainAll(activeIds); }
    public void clear() { frames.clear(); }
}
