package com.aeroportal.client;

import com.aeroportal.AeroPortalsNetwork;
import com.aeroportal.compat.SableCompat;
import com.aeroportal.frame.WorldFrameProvider;
import com.aeroportal.net.PortalPredictSweepPayload;
import com.aeroportal.net.PortalPosePayload;
import com.aeroportal.net.PortalPredictPreflightAbortPayload;
import com.aeroportal.net.PortalPredictionResultPayload;
import com.aeroportal.portal.*;
import com.aeroportal.teleport.*;
import java.util.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3d;

/** Negotiated sweep protocol. Frame and simulation observations never share a mutable sample. */
final class ClientPortalPredictionV3 {
    private record Key(UUID id,boolean sideA) { }
    private record Frames(Pose source,Pose destination,long tick) { }
    private static final class Track {
        final PortalLink link;
        final boolean sideA;
        final PortalPredictionSampler tick=new PortalPredictionSampler(),render=new PortalPredictionSampler();
        final NavigableMap<Long,Frames> poses=new TreeMap<>();
        Track(PortalLink link,boolean sideA) { this.link=link;this.sideA=sideA; }
        PortalEndpoint source() { return sideA?link.a():link.b(); }
        PortalEndpoint destination() { return sideA?link.b():link.a(); }
    }
    private record Candidate(Track track,PortalPredictionSampler.Sweep sweep,Frames frames) { }
    private static final Map<Key,Track> tracks=new HashMap<>();
    // Reused non-escaping scratch collections: observe() is client-thread-only (tickPre/tickPost/render) and non-reentrant.
    private static final Map<UUID,Integer> OBS_PAIR_COUNTS=new HashMap<>();
    private static final Set<Key> OBS_ACTIVE=new HashSet<>();
    private static final PortalFrameProvider FRAMES=new WorldFrameProvider();
    private static final PortalPredictionClientSession SESSION=new PortalPredictionClientSession();
    private static final TeleportCooldown COOLDOWN=new TeleportCooldown(ClientPortalTeleportPrediction.COOLDOWN_TICKS);
    private static LocalPlayer owner;
    private static Object world;
    private static Candidate queued;
    private static long sequence;
    private static long pausedAt;
    private static long observedLevelTick=Long.MIN_VALUE;
    private static int ticksSinceFrame;
    private static final PortalPoseHistory networkPoses = new PortalPoseHistory();
    private static long lastPosePacket = Long.MIN_VALUE;

    private ClientPortalPredictionV3() { }
    static boolean negotiated() {
        var connection=Minecraft.getInstance().getConnection();
        return connection!=null&&connection.hasChannel(PortalPredictSweepPayload.TYPE)
                &&connection.hasChannel(PortalPredictionResultPayload.TYPE)
                &&connection.hasChannel(PortalPredictPreflightAbortPayload.TYPE);
    }
    static void reset() {
        tracks.clear();SESSION.clear();COOLDOWN.clear();queued=null;owner=null;world=null;pausedAt=0;observedLevelTick=Long.MIN_VALUE;
        ticksSinceFrame = 0;
        networkPoses.clear();
        lastPosePacket = Long.MIN_VALUE;
        PortalTerrainBridge.reset();
    }
    private static boolean bind() {
        Minecraft mc=Minecraft.getInstance();
        if(mc.player==null||mc.level==null||!negotiated()) { reset();return false; }
        if(owner!=mc.player||world!=mc.level) { reset();owner=mc.player;world=mc.level; }
        long logicalTick=mc.level.getGameTime();
        if(logicalTick<observedLevelTick) { tracks.clear();queued=null; }
        observedLevelTick=logicalTick;
        long now=System.nanoTime();
        if(mc.isPaused()) { if(pausedAt==0)pausedAt=now;return false; }
        if(pausedAt!=0) { SESSION.defer(now-pausedAt);pausedAt=0;tracks.clear();queued=null; }
        return true;
    }
    static void tickPre() {
        if(!bind())return;
        if(!retry())return;
        // If no intervening frame can show the crossing, commit before the next LocalPlayer movement packet.
        if(queued!=null&&SESSION.pending().isEmpty())apply(queued,1.0);
        observe(false,1.0);
    }
    static void tickPost() {
        if (!bind()) return;
        observe(false, 1.0);
        // During catch-up, waiting for a slow render callback can outlive the server's
        // crossing witness. The normal old-position packet has already been sent by this tick.
        // Use the real interpolation fraction. apply() still waits if the eye has not crossed.
        if (++ticksSinceFrame > 1 && queued != null && SESSION.pending().isEmpty()
                && !PortalRenderHook.isRenderingPortalView()) {
            apply(queued, Minecraft.getInstance().getTimer().getGameTimeDeltaPartialTick(false));
        }
    }
    static void render() {
        if(!bind()||PortalRenderHook.isRenderingPortalView())return;
        ticksSinceFrame = 0;
        if(!retry())return;
        double alpha=Minecraft.getInstance().getTimer().getGameTimeDeltaPartialTick(false);
        observe(true,Math.max(0,Math.min(1,alpha)));
        if(queued!=null&&SESSION.pending().isEmpty())apply(queued,alpha);
    }
    private static boolean retry() {
        long now=System.nanoTime();
        SESSION.retry(now).ifPresent(payload->{
            PortalTraversalDiagnostics.event(payload.recovery()?"client.timeoutRecovery":"client.retry",payload.sequence());
            AeroPortalsNetwork.sendSweep(payload);
        });
        if(SESSION.expired(now)) {
            PortalTraversalDiagnostics.event("client.timeoutDisconnect",SESSION.pending().orElseThrow().sequence());
            Minecraft.getInstance().getConnection().getConnection().disconnect(
                    Component.literal("Portal prediction recovery timed out; reconnect to resynchronise."));
            reset();return false;
        }
        return true;
    }
    private static boolean moving(Track track) {
        return track.source().space() instanceof FrameSpace.SubLevel
                || track.destination().space() instanceof FrameSpace.SubLevel;
    }

    static void acceptPoses(PortalPosePayload payload) {
        var mc = Minecraft.getInstance();
        if (mc.hasSingleplayerServer() || !bind() || payload.tick() <= lastPosePacket
                || !mc.level.dimension().location().equals(payload.dimension())) return;
        lastPosePacket = payload.tick();
        networkPoses.retain(payload.poses().keySet());
        for (var link : ClientPortalCache.links()) {
            var pair = payload.poses().get(link.id());
            if (pair == null || !link.dimA().equals(mc.level.dimension()) || !link.dimA().equals(link.dimB())) continue;
            networkPoses.remember(link, payload.tick(), space -> Optional.of(
                    space.equals(link.a().space()) ? pair.a() : pair.b()));
        }
    }

    private static boolean usesPublishedFrames(Minecraft mc) {
        return mc.hasSingleplayerServer() || mc.getConnection() != null
                && mc.getConnection().hasChannel(PortalPosePayload.TYPE);
    }

    private static Frames published(Track track, long tick) {
        Optional<PortalPoseHistory.Sample> sample;
        if (Minecraft.getInstance().hasSingleplayerServer()) {
            var service = PortalTeleportService.instance();
            if (service == null) return null;
            sample = service.predictionSample(track.link, track.sideA, tick);
        } else {
            sample = networkPoses.publishedForClient(track.link, track.sideA, tick);
        }
        if (sample.isEmpty()) return null;
        var frame = sample.get();
        return new Frames(frame.source(), frame.destination(), frame.tick());
    }

    private static Frames frames(Track track) {
        var mc = Minecraft.getInstance();
        long tick = mc.level.getGameTime();
        if (moving(track) && usesPublishedFrames(mc)) return published(track, tick);
        var a=FRAMES.poseOf(track.source().space());var b=FRAMES.poseOf(track.destination().space());
        if(a.isEmpty()||b.isEmpty())return null;
        return new Frames(new Pose(a.get().position(),a.get().rotation()),new Pose(b.get().position(),b.get().rotation()),tick);
    }
    private static PortalGeometry geometry(PortalEndpoint endpoint,Pose pose) {
        return endpoint.resolve(space->Optional.of(pose));
    }

    /** Static visual feet interpolate from the previous simulation endpoint to the current one.
     * Moving endpoints additionally address the server pose by floor(time), so keep its stamp.
     */
    static double visualTime(long tick, double alpha, boolean moving) {
        return moving ? tick + Math.min(.999999, alpha) : tick - 1.0 + alpha;
    }

    private static double visualTime(Track track, long tick, double alpha) {
        return visualTime(tick, alpha, moving(track));
    }
    private static void observe(boolean render,double alpha) {
        Minecraft mc=Minecraft.getInstance();LocalPlayer p=owner;
        SableCompat.refresh(mc.level,mc.level.getGameTime());
        var all=ClientPortalCache.links();
        OBS_PAIR_COUNTS.clear();
        OBS_ACTIVE.clear();
        Map<UUID,Integer> pairCounts=OBS_PAIR_COUNTS;
        for(var link:all)pairCounts.merge(link.pairId(),1,Integer::sum);
        Set<Key> active=OBS_ACTIVE;
        for(var link:all) {
            if(!link.dimA().equals(link.dimB())||!link.dimA().equals(mc.level.dimension()))continue;
            for(int side=0;side<(pairCounts.getOrDefault(link.pairId(),1)==1?2:1);side++) {
                boolean sideA=side==0;Key key=new Key(link.id(),sideA);active.add(key);
                Track track=tracks.get(key);
                if(track==null||!track.link.equals(link)) { track=new Track(link,sideA);tracks.put(key,track); }
                Frames f=frames(track);
                if(f==null) { track.tick.clear();track.render.clear();track.poses.clear();continue; }
                // A client can process multiple motion samples against the same
                // published pose. Keep their local simulation intervals distinct.
                long tick=mc.level.getGameTime();track.poses.put(tick,f);
                // Single transient TreeMap view (C2 escape-analysis elided); pollFirstEntry() would allocate N Map.Entry objects.
                track.poses.headMap(tick-3,false).clear();
                while(track.poses.size()>4)track.poses.pollFirstEntry();
                Vector3d feet=render?visualFeet(p,alpha):position(p);
                PortalGeometry source=geometry(track.source(),f.source());
                boolean horizontal=PortalCrossingDetector.isHorizontalDoor(source);
                boolean diag=horizontal&&PortalTraversalDiagnostics.enabled();
                PortalGeometry target=diag?geometry(track.destination(),f.destination()):null;
                Vector3d pos=position(p);
                COOLDOWN.observePosition(p.getUUID(),pos,tick);
                boolean pending=!SESSION.pending().isEmpty();
                boolean eligible=ClientPortalTeleportPrediction.isPredictionEligible(p.isPassenger(),p.isSleeping(),p.isDeadOrDying());
                boolean onCooldown=COOLDOWN.isOnCooldown(p.getUUID(),tick);
                boolean exitHysteresis=COOLDOWN.isBlockedByExitHysteresis(p.getUUID(),source,pos,tick);
                boolean enabled=!pending&&eligible&&!onCooldown&&!exitHysteresis;
                double time = render ? visualTime(track, tick, alpha) : tick;
                var sample=new PortalPredictionSampler.Sample(feet,f.source(),time);
                PortalPredictionSampler sampler=render?track.render:track.tick;
                var previousSample=diag?sampler.previousSample():java.util.Optional.<PortalPredictionSampler.Sample>empty();
                var hit=sampler.observe(track.source(),sample,p.getBbWidth(),p.getBbHeight(),p.getEyeHeight(),enabled);
                if(diag&&(hit.isPresent()||!enabled||Math.abs(source.signedDistance(feet))<=1.0)) {
                    PortalTraversalDiagnostics.event("client.v3_sample",0L,"link",link.id(),"sideA",sideA,
                            "phase",render?"render":"tick","previousTime",previousSample.map(PortalPredictionSampler.Sample::time).orElse(Double.NaN),
                            "currentTime",time,"previousFeet",previousSample.map(PortalPredictionSampler.Sample::feet).orElse(null),
                            "currentFeet",feet,"crossing",hit.isPresent(),"enabled",enabled,"pending",pending,
                            "eligible",eligible,"cooldown",onCooldown,
                            "exitHysteresis",exitHysteresis,"feet",feet,"signedDistance",source.signedDistance(feet),
                            "sourceEndpoint",track.source(),"targetEndpoint",track.destination(),"source",source,"target",target);
                }
                if(hit.isPresent()) {
                    Candidate incoming=new Candidate(track,hit.get(),f);
                    if(diag) PortalTraversalDiagnostics.event("client.v3_crossing",0L,"link",link.id(),"sideA",sideA,
                            "previousFeet",hit.get().previous().feet(),"currentFeet",hit.get().current().feet(),
                            "intersection",hit.get().crossing().local(),"t",hit.get().crossing().t(),
                            "sourceEndpoint",track.source(),"targetEndpoint",track.destination(),"source",source,"target",target);
                    if(queued==null||crossingTime(incoming)<crossingTime(queued))queued=incoming;
                }
            }
        }
        tracks.keySet().retainAll(active);
        if(queued!=null&&!active.contains(new Key(queued.track().link.id(),queued.track().sideA)))queued=null;
    }
    private static double crossingTime(Candidate c) {
        var s=c.sweep();return s.previous().time()+(s.current().time()-s.previous().time())*s.crossing().t();
    }
    private static Vector3d position(LocalPlayer p) { return new Vector3d(p.getX(),p.getY(),p.getZ()); }
    private static Vector3d visualFeet(LocalPlayer p,double alpha) {
        Vec3 eye=p.getEyePosition((float)alpha);
        return new Vector3d(eye.x,eye.y-p.getEyeHeight(),eye.z);
    }
    private static void apply(Candidate candidate,double alpha) {
        Minecraft mc=Minecraft.getInstance();LocalPlayer p=owner;Track track=candidate.track();
        // Create can move a standing player across the exit plane again after the cabin's
        // handoff. Match the server's ownership check before issuing an independent sweep.
        if (com.aeroportal.compat.create.CreateCompat.isTrainOrPassenger(p)) {
            PortalTraversalDiagnostics.event("client.v3_candidate_cleared", 0L,
                    "reason", "lift_contact", "link", track.link.id());
            tracks.clear();
            queued = null;
            return;
        }
        if(!ClientPortalTeleportPrediction.isPredictionEligible(p.isPassenger(),p.isSleeping(),p.isDeadOrDying())) {
            PortalTraversalDiagnostics.event("client.v3_candidate_cleared",0L,"reason","ineligible_at_apply","link",track.link.id(),"sideA",track.sideA);
            queued=null;return;
        }
        alpha=Math.max(0,Math.min(1,alpha));
        Frames now=frames(track);if(now==null) { queued=null;return; }
        long tick = mc.level.getGameTime();
        double previousTime = candidate.sweep().previous().time();
        double currentTime = visualTime(track, tick, alpha);
        Pose previousPose = candidate.sweep().previous().pose();
        Frames old;
        if (moving(track) && usesPublishedFrames(mc)) {
            // Use exactly the published interval for all three poses the server will select.
            // Recompute intersection and placement below before sending any prediction.
            long shift = tick - now.tick();
            previousTime -= shift;
            currentTime -= shift;
            long start = (long) Math.floor(previousTime);
            old = published(track, now.tick() - 1);
            Frames first = start == now.tick() ? now : start == now.tick() - 1 ? old : published(track, start);
            if (old == null || old.tick() != now.tick() - 1 || first == null || first.tick() != start) {
                PortalTraversalDiagnostics.event("client.v3_candidate_cleared", 0L,
                        "reason", "missing_published_interval", "link", track.link.id());
                queued = null;
                return;
            }
            previousPose = first.source();
            if (shift != 0) PortalTraversalDiagnostics.event("client.shipClock", 0L,
                    "client", tick, "published", now.tick(), "start", start);
        } else {
            old = track.poses.get(tick - 1);
            if (old == null) {
                if (moving(track)) { queued = null; return; }
                old = now;
            }
        }
        PortalGeometry src=geometry(track.source(),now.source()),dst=geometry(track.destination(),now.destination());
        PortalGeometry previousSource=geometry(track.source(),previousPose);
        Vector3d visual=visualFeet(p,alpha);
        var hit=PortalCrossingDetector.detectEyeApertureCrossing(previousSource,src,
                candidate.sweep().previous().feet(),visual,p.getEyeHeight(),p.getBbWidth(),p.getBbHeight());
        if(hit.isEmpty()) {
            if(PortalCrossingDetector.isHorizontalDoor(src)) PortalTraversalDiagnostics.event(
                    "client.v3_candidate_waiting",0L,"reason","visual_feet_not_crossed","link",track.link.id(),"sideA",track.sideA,
                    "simulationPreviousFeet",candidate.sweep().previous().feet(),"visualFeet",visual,
                    "sourceEndpoint",track.source(),"targetEndpoint",track.destination(),"source",src,"target",dst);
            return; // Camera has not crossed yet, even if this simulation tick has.
        }
        Vector3d current=position(p),xo=new Vector3d(p.xo,p.yo,p.zo),xOld=new Vector3d(p.xOld,p.yOld,p.zOld);
        var mapped=PortalEndpointMapping.map(geometry(track.source(),old.source()),geometry(track.destination(),old.destination()),
                src,dst,current,xo,xOld,alpha,p.getEyeHeight());
        // 与服务端同一套速度映射：混合门对（水平↔竖直）削掉 90° 旋转凭空造出的水平动能，
        // 否则跳进地板门的下落速度会 1:1 变成竖门水平高速，人被当炮弹甩出去。
        Vector3d velocity=PortalTransform.mapRelativeVelocityForCrossing(src,dst,new Vector3d(p.getDeltaMovement().x,p.getDeltaMovement().y,p.getDeltaMovement().z));
        double sign=PortalTransform.exitSignForCrossing(src,dst,current,velocity);
        // 超远门对的目标区块在客户端从未加载：净空无从判定，但门对几何由链接包完整携带，
        // 刚体映射本身就是服务端在净空成立时采用的落点。按它预测，把"能不能站"留给服务端裁决。
        boolean exitChunkLoaded=mc.level.hasChunkAt(BlockPos.containing(mapped.current().x,mapped.current().y,mapped.current().z));
        Vector3d sourceCrossFeet=PortalCrossingDetector.feetAtCrossing(previousSource,src,
                candidate.sweep().previous().feet(),visual,hit.get().t());
        Vector3d exitCrossEye=PortalTransform.mapPosition(src,dst,
                new Vector3d(sourceCrossFeet).add(0,p.getEyeHeight(),0));
        Vector3d exitCrossFeet=new Vector3d(exitCrossEye).sub(0,p.getEyeHeight(),0);
        // 落点吸附必须与服务端共用同一份实现（含混合朝向门对的刚体兜底与孔径横向内缩），
        // 否则客户端声称的落点会被服务端按 CLAIM 拒掉、玩家被拉回源侧（橡皮筋）。
        var apertureCrossFeet=PortalTeleportService.snapCrossFeetToDestination(src,dst,sourceCrossFeet,
                p.getEyeHeight(),p.getBbWidth(),p.getBbHeight());
        var mappedPlacementFeet=PortalTeleportService.fitMappedFeetToDestination(dst,mapped.current(),
                p.getBbWidth(),p.getBbHeight());
        var exit=apertureCrossFeet.isPresent()&&mappedPlacementFeet.isPresent()
                ? (exitChunkLoaded
                    ? PortalExitPlacement.resolveCrossingEitherSide(src,dst,mappedPlacementFeet.get(),sign,p.getBbWidth(),p.getBbHeight(),
                        Math.hypot(velocity.x,velocity.z),
                        point->mc.level.noCollision(p,p.getBoundingBox().move(point.x-current.x,point.y-current.y,point.z-current.z)))
                    : Optional.of(new Vector3d(mappedPlacementFeet.get())))
                : Optional.<Vector3d>empty();
        if (!mc.hasSingleplayerServer() && track.source().space() instanceof FrameSpace.World
                && track.destination().space() instanceof FrameSpace.World
                && mc.level instanceof PortalPredictionClock clock) {
            double lead = clock.aeroportal$clockLead(currentTime);
            if (lead > 0) {
                PortalTraversalDiagnostics.event("client.staticClock", 0L, "visual", currentTime, "lead", lead);
                previousTime -= lead;
                currentTime -= lead;
            }
        }
        if(exit.isEmpty()) {
            boolean apertureRejected=apertureCrossFeet.isEmpty()||mappedPlacementFeet.isEmpty();
            String reason=apertureRejected?"destination_aperture_not_fit":"resolveMapped_empty";
            long abortSequence=++sequence;
            var abort=new PortalPredictPreflightAbortPayload(abortSequence,track.link.id(),track.sideA,
                    mc.level.dimension().location(),previousTime,currentTime,
                    candidate.sweep().previous().feet(),visual,hit.get().local(),
                    apertureRejected?PortalPredictPreflightAbortPayload.DESTINATION_APERTURE_NOT_FIT
                            :PortalPredictPreflightAbortPayload.EXIT_PLACEMENT_BLOCKED);
            AeroPortalsNetwork.sendPreflightAbort(abort);
            PortalTraversalDiagnostics.event("client.v3_preflight_rejected",abortSequence,"reason",reason,"link",track.link.id(),
                    "sideA",track.sideA,"sourceFeet",current,"crossingFeet",sourceCrossFeet,"mappedExit",mapped.current(),
                    "exitCrossFeet",exitCrossFeet,"snapCrossFeet",apertureCrossFeet.orElse(null),
                    "snapMappedExit",mappedPlacementFeet.orElse(null),"chunkLoaded",exitChunkLoaded,
                    "sourceEndpoint",track.source(),"targetEndpoint",track.destination(),"source",src,"target",dst,"normalSign",sign,
                    "serverAbortSent",true,"recoveryFeet",abort.previousFeet());
            tracks.clear();queued=null;return;
        }
        Vector3d collisionShift=new Vector3d(exit.get()).sub(mapped.current());
        long next=++sequence;
        var packet=new PortalPredictSweepPayload(next,track.link.id(),track.sideA,mc.level.dimension().location(),
                previousTime,currentTime,
                candidate.sweep().previous().feet(),visual,current,xo,xOld,alpha,hit.get().local(),exit.get(),false);
        if(!SESSION.begin(packet,System.nanoTime()))return;
        writeState(p,exit.get(),new Vector3d(mapped.renderPrevious()).add(collisionShift),
                new Vector3d(mapped.entityPrevious()).add(collisionShift),velocity,
                geometry(track.source(),old.source()),geometry(track.destination(),old.destination()),src,dst);
        PortalTraversalDiagnostics.event("client.predicted",next,"door",track.link.id(),"sideA",track.sideA,
                "dimension",packet.dimension(),"sampleTimes",packet.previousTime(),packet.currentTime(),
                "pose",now,"source",current,"intersection",hit.get().local(),"claim",exit.get(),
                "xo",xo,"xOld",xOld,"partialTick",alpha,"clearance",collisionShift);
        // 穿门侧倾：按「横向速度 vs 法向速度」的比例注入，0.4 秒指数回正；只影响相机，不碰位置与命中。
        try {
            double lateral = velocity.dot(dst.axisW());
            double normal = Math.abs(velocity.dot(dst.normal()));
            if (PortalCrossingDetector.isHorizontalDoor(src) != PortalCrossingDetector.isHorizontalDoor(dst)) {
                // 混合朝向门对（水平 ↔ 竖直 90° 旋转）：垂直自由落体穿地板门时横向速度趋近 0，
                // 速度分量给不出可感知的侧倾，但 90° 的朝向突变理应有感，叠加一份保底基准脉冲。
                // sideSign 必须是几何符号而非速度符号——此时横向速度的符号在浮点噪声里会随机抖动，
                // 用玩家水平朝向与出口门横向轴的点积符号才稳定。
                double yawRadians = Math.toRadians(p.getYRot());
                Vector3d facing = new Vector3d(-Math.sin(yawRadians), 0.0, Math.cos(yawRadians));
                double sideSign = facing.dot(dst.axisW()) >= 0.0 ? 1.0 : -1.0;
                ClientPortalCameraRollEvents.beginFromMixedOrientationCrossing(Math.abs(lateral), normal, sideSign);
            } else {
                ClientPortalCameraRollEvents.beginFromCrossing(Math.abs(lateral), normal, lateral >= 0.0 ? 1.0 : -1.0);
            }
        } catch (RuntimeException ignored) {
            // 侧倾是纯表现层：任何异常都不该打断预测链路。
        }
        PortalTerrainBridge.begin(mc, src, dst, exit.get(), track.link, track.destination(), sign);
        // Send on the same frame/Pre-tick before any exit movement packet. TCP keeps each direction ordered.
        AeroPortalsNetwork.sendSweep(packet);
        COOLDOWN.record(p.getUUID(),tick);COOLDOWN.recordExit(p.getUUID(),dst,sign,tick);
        tracks.clear();queued=null;
    }
    private static void writeState(LocalPlayer p,Vector3d current,Vector3d xo,Vector3d xOld,Vector3d velocity,
            PortalGeometry oldSrc,PortalGeometry oldDst,PortalGeometry src,PortalGeometry dst) {
        // 与服务端同一套映射：水平↔竖直门对不能直接甩刚性 yaw（会硬掰头/翻到万向节附近）。
        PortalTransform.YawPitch rotation=PortalTransform.mapViewAcross(
                src,dst,p.getYRot(),p.getXRot(),p.getYRot());
        float yaw=rotation.yaw(),pitch=rotation.pitch();
        float head=PortalTransform.mapViewAcross(src,dst,p.getYHeadRot(),p.getXRot(),p.getYHeadRot()).yaw();
        float body=PortalTransform.mapViewAcross(src,dst,p.yBodyRot,0.0F,p.yBodyRot).yaw();
        var oldRot=ClientPortalTeleportPrediction.mapPreviousRotation(oldSrc,oldDst,p.yRotO,p.xRotO,yaw);
        var oldHead=ClientPortalTeleportPrediction.mapPreviousRotation(oldSrc,oldDst,p.yHeadRotO,p.xRotO,head);
        var oldBody=ClientPortalTeleportPrediction.mapPreviousRotation(oldSrc,oldDst,p.yBodyRotO,0.0F,body);
        var bob=ClientPortalTeleportPrediction.mapPreviousRotation(src,dst,p.yBob,p.xBob,yaw);
        var oldBob=ClientPortalTeleportPrediction.mapPreviousRotation(oldSrc,oldDst,p.yBobO,p.xBobO,yaw);
        p.setPos(current.x,current.y,current.z);
        p.xo=xo.x;p.yo=xo.y;p.zo=xo.z;p.xOld=xOld.x;p.yOld=xOld.y;p.zOld=xOld.z;
        p.setDeltaMovement(velocity.x,velocity.y,velocity.z);
        p.setYRot(yaw);p.setXRot(pitch);p.yRotO=oldRot.yaw();p.xRotO=oldRot.pitch();
        p.setYHeadRot(head);p.yHeadRotO=oldHead.yaw();p.setYBodyRot(body);p.yBodyRotO=oldBody.yaw();
        p.yBob=bob.yaw();p.xBob=bob.pitch();p.yBobO=oldBob.yaw();p.xBobO=oldBob.pitch();
    }
    static void result(PortalPredictionResultPayload result) {
        if(!bind()||!SESSION.complete(result))return;
        if (result.status() != PortalPredictionResultPayload.Status.ACCEPTED) PortalVisibilityGrace.GLOBAL.clearExit();
        switch(result.status()) {
            case ACCEPTED -> {
                Vector3d shift=result.correction();
                // A sub-centimetre confirmation is bookkeeping, not a fresh position reset.
                if(shift.lengthSquared()>.0001) {
                    LocalPlayer p=owner;p.setPos(p.getX()+shift.x,p.getY()+shift.y,p.getZ()+shift.z);
                    p.xo+=shift.x;p.yo+=shift.y;p.zo+=shift.z;p.xOld+=shift.x;p.yOld+=shift.y;p.zOld+=shift.z;
                }
                PortalTraversalDiagnostics.event("client.accepted",result.sequence(),"correction",shift);
            }
            case DEFERRED -> PortalTraversalDiagnostics.event("client.deferred",result.sequence(),"reason",result.reason(),"teleportId",result.teleportId());
            case REJECTED -> PortalTraversalDiagnostics.event("client.rejected",result.sequence(),"reason",result.reason(),"teleportId",result.teleportId());
            case RECOVERED -> PortalTraversalDiagnostics.event("client.recovered",result.sequence(),"reason",result.reason(),"teleportId",result.teleportId());
        }
        tracks.clear();queued=null;
    }
    static void authoritativePosition(int teleportId) {
        PortalVisibilityGrace.GLOBAL.clearExit();
        PortalTraversalDiagnostics.event("client.vanillaPosition",SESSION.pending().map(PortalPredictSweepPayload::sequence).orElse(0L),"teleportId",teleportId);
        SESSION.clear();tracks.clear();queued=null;
    }
}
