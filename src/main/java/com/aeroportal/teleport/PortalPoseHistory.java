package com.aeroportal.teleport;

import com.aeroportal.portal.*;
import java.util.*;

/** Server-owned logical poses. Timestamp selection is deterministic, before any geometry check. */
public final class PortalPoseHistory {
    public static final int MAX_AGE_TICKS = 40;
    public record Frame(PortalGeometry source, PortalGeometry destination, long tick) { }
    public record Sample(Pose source, Pose destination, long tick) { }
    private record Entry(PortalLink link, Pose a, Pose b) { }
    private final Map<UUID,LinkedHashMap<Long,Entry>> frames = new HashMap<>();
    private final Map<UUID,Long> published = new HashMap<>();

    public synchronized void remember(PortalLink link,long tick,PortalFrameProvider provider) {
        Optional<Pose> a=provider.poseOf(link.a().space()),b=provider.poseOf(link.b().space());
        if (a.isEmpty() || b.isEmpty()) {
            // Historical validation may still need older frames, but a disconnected ship
            // cannot supply a current pose to the integrated client.
            published.remove(link.id());
            return;
        }
        var history=frames.computeIfAbsent(link.id(),id->new LinkedHashMap<>());
        history.putIfAbsent(tick,new Entry(link,copy(a.get()),copy(b.get())));
        history.entrySet().removeIf(e->e.getKey()<tick-MAX_AGE_TICKS);
        while(history.size()>MAX_AGE_TICKS+1)history.remove(history.keySet().iterator().next());
        if (link.a().space() instanceof FrameSpace.SubLevel || link.b().space() instanceof FrameSpace.SubLevel) {
            published.put(link.id(), tick);
        }
    }

    boolean hasMovingFrames() {
        return !published.isEmpty();
    }

    /** Select the clock before resolving a pose. No search for a geometry that passes validation. */
    public synchronized Optional<Sample> publishedForClient(PortalLink link, boolean sideA, long clientTick) {
        Long serverTick = published.get(link.id());
        if (serverTick == null || clientTick - serverTick > MAX_AGE_TICKS) return Optional.empty();
        return predictionSample(link, sideA, Math.min(clientTick, serverTick));
    }

    /**
     * Integrated clients share the server's Sable index. Copy the exact logical sample used for
     * validation, never a live physics handle. The client can tick just before the server publishes
     * its next pose. In that case retain the actual timestamp of the most recent complete sample.
     */
    public synchronized Optional<Sample> predictionSample(PortalLink link, boolean sideA, long tick) {
        var history = frames.get(link.id());
        if (history == null || history.isEmpty()) return Optional.empty();
        long latest = history.lastEntry().getKey();
        if (tick > latest + 1) return Optional.empty();
        long stamp = Math.min(tick, latest);
        var entry = history.get(stamp);
        if (entry == null || !entry.link().equals(link)) return Optional.empty();
        return Optional.of(new Sample(copy(sideA ? entry.a() : entry.b()),
                copy(sideA ? entry.b() : entry.a()), stamp));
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
    public synchronized void retain(Set<UUID> activeIds) {
        frames.keySet().retainAll(activeIds);
        published.keySet().retainAll(activeIds);
    }
    public synchronized void clear() {
        frames.clear();
        published.clear();
    }
}
