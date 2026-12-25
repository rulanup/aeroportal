package com.aeroportal.teleport;

import com.aeroportal.AeroPortals;
import com.aeroportal.AeroPortalsNetwork;
import com.aeroportal.net.PortalPredictTeleportPayload;
import com.aeroportal.net.PortalPredictSweepPayload;
import com.aeroportal.net.PortalPredictPreflightAbortPayload;
import com.aeroportal.net.PortalPredictionResultPayload;
import com.aeroportal.mixin.ServerGamePacketListenerAccessor;
import com.aeroportal.client.LoadingScreenSuppression;
import com.aeroportal.config.AeroPortalsConfig;
import com.aeroportal.portal.FrameSpace;
import com.aeroportal.portal.FrameVelocity;
import com.aeroportal.portal.PortalCrossingDetector;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.Pose;
import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.portal.PortalLinkManager;
import com.aeroportal.compat.create.CreateCompat;
import com.aeroportal.portal.PortalTransform;
import com.aeroportal.portal.PortalEndpointMapping;
import com.aeroportal.portal.PortalExitPlacement;
import static com.aeroportal.net.PortalPredictionResultPayload.Status;
import static com.aeroportal.net.PortalPredictionResultPayload.Reason;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import java.util.Comparator;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.portal.DimensionTransition;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.event.entity.EntityLeaveLevelEvent;
import net.neoforged.neoforge.event.level.LevelEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import org.joml.Vector3d;

/** 服务端：扫描门附近的实体，判定跨越并执行传送。 */
public final class PortalTeleportService {

    private static final int SAMPLE_MAX_AGE = 40;
    private static final long PRUNE_INTERVAL_TICKS = 20L;
    private static final long EMPTY_CLEANUP_INTERVAL_TICKS = 20L;
    private long lastPruneTick = Long.MIN_VALUE;
    private long lastEmptyCleanupTick = Long.MIN_VALUE;

    /**
     * 单 tick 连续位移上限（格）。
     *
     * <p>创造模式疾跑飞行（含斜向、速度药水）实测约 {@code 1.1 ~ 4.5} 格/tick；这里留到 8 格，
     * 只把真正的一次性瞬移（{@code /tp} 等 &gt; 12 格）当成跳变。
     */
    public static final double MAX_CONTINUOUS_STEP = 8.0;

    /**
     * 搜索盒在门面外扩的距离（格）。
     *
     * <p><b>必须至少覆盖一个 tick 的位移</b>：服务端只用"实体当前坐标"去查这个盒子。
     * 盒子太小时，高速实体会在<b>已经越过门面之后</b>才第一次落进盒子——那时记下的第一个样本
     * 就在门后，跨面线段永远拼不出来，表现正是"直接飞穿过去、不传送"。
     */
    private static final double SEARCH_MARGIN = MAX_CONTINUOUS_STEP;

    /**
     * 传送反馈参数。
     *
     * <p>音量取 0.5 而不是 1.0：船载门会连续不断地发出 PORTAL_AMBIENT 环境音，
     * 满音量的 PORTAL_TRAVEL 叠上去是一声刺耳的爆响，玩家反而听不出"我过去了"。
     * 音高固定 1.0 是刻意的——随距离/门大小改变音高会让同一次传送听起来像 bug。
     */
    private static final float FEEDBACK_VOLUME = 0.5F;
    private static final float FEEDBACK_PITCH = 1.0F;

    /**
     * 跨维度被拒只记一次日志。
     *
     * <p>玩家站在门里时 {@code handleSide} 每 tick 都会命中同一条门，逐次记录会把日志刷爆，
     * 真正的原因（开关是关的）反而被埋掉。配置是 COMMON 级、改了要重启，
     * 所以一个服务端实例只提示一次就够。
     */
    private boolean crossDimensionDeniedLogged;

    private final PortalLinkManager links;
    private final TeleportCooldown cooldown;
    private final Map<SampleKey, SampleState> samples = new HashMap<>();
    private final Map<UUID, ExitReference> exitReferences = new HashMap<>();
    private final PortalPredictionHandshake predictionHandshake = new PortalPredictionHandshake();
    private final PortalPoseHistory poseHistory = new PortalPoseHistory();
    private final Map<UUID, PortalSweepSession> sweepSessions = new HashMap<>();
    private final Map<UUID, PendingWitness> pendingWitnesses = new HashMap<>();
    private final Map<UUID, ConsumedWitness> consumedWitnesses = new HashMap<>();
    private final Map<UUID, PreflightCancellation> preflightCancellations = new HashMap<>();
    private record PendingWitness(ServerPlayer player,Object connection,int epoch,PendingTeleport candidate,
                                  Vector3d sourceFeet,long firstTick) {
        private PendingWitness { sourceFeet=new Vector3d(sourceFeet); }
    }
    private record ConsumedWitness(ServerPlayer player,Object connection,UUID portalId,boolean sideA,
                                   long consumedAt,boolean recovered) { }
    private record PreflightCancellation(Object connection,UUID portalId,boolean sideA,Vector3d crossingFeet,
                                         Vector3d recoveryFeet,long expiresAt) {
        private PreflightCancellation {
            crossingFeet=new Vector3d(crossingFeet);
            recoveryFeet=new Vector3d(recoveryFeet);
        }
    }

    private record SampleKey(UUID entityId, UUID linkId, boolean sideA) {
    }

    /** The tick is only for pruning; crossing endpoints live atomically inside the samplers. */
    private static final class SampleState {
        private final PortalPredictionSampler sampler;
        private long tick;
        private ReturnProbe returns;

        private SampleState(PortalPredictionSampler sampler, long tick, ReturnProbe returns) {
            this.sampler = sampler;
            this.tick = tick;
            this.returns = returns;
        }

        private PortalPredictionSampler sampler() { return sampler; }
        private long tick() { return tick; }
        private ReturnProbe returns() { return returns; }
    }
    private record ExitReference(PortalGeometry geometry,double sign,long tick,ResourceKey<Level> dimension) { }
    private static final class ReturnProbe {
        private final ExitReference exit;
        private final PortalPredictionSampler sampler=new PortalPredictionSampler();
        private PortalPredictionSampler.Sample lastObserved;
        private PortalPredictionSampler.Sweep deferred;
        private ReturnProbe(ExitReference exit) { this.exit=exit; }
    }

    /** Whether a physically valid return sweep must be retained until teleport guards release. */
    public static boolean shouldDeferReturnSweep(boolean cooldownBlocked, boolean exitHysteresisBlocked) {
        return cooldownBlocked || exitHysteresisBlocked;
    }

    /**
     * 这次候选是否要走"等客户端确认"的预测握手。
     *
     * <p><b>水平门与静置补判的穿越一律不协商。</b>静置补判是 {@link PortalCrossingDetector#detectRestingCrossing}
     * 在没有 {@code prev -> curr} 位移时给出的落点，客户端那条链路（{@code ClientPortalPredictionV3}）
     * 只有扫掠语义，结构上产不出对应的确认包。若仍按同维度 + 已协商就进握手，服务端只会：
     * 建 witness → 等 {@link PortalPredictionHandshake#WITNESS_TTL_TICKS} → 超时走 fallback 恢复。
     * 一旦 fallback 的落点吸附失败（混合朝向门对，见 {@link #snapCrossFeetToDestination}），
     * 它就每轮"取消并原地恢复"，玩家站在坑底一动不动、永远不传——实机 {@code f485a5f} 后仍复现。
     * 静置穿越没有任何可预测的位移，服务端直接权威传送既正确也更省一次 RTT。
     *
     * <p>抽成纯函数的理由与 {@link #shouldAcceptPrediction} 相同：真正的传送路径需要
     * {@code ServerLevel}/{@code ServerPlayer}，纯 JUnit 造不出来，而"哪些穿越参与协商"正是
     * 这条链路的分叉点。
     */
    public static boolean negotiatesClientConfirmation(boolean restingCrossing, boolean horizontalDoor,
            boolean sameDimension) {
        // 水平门（地板/天花板）的穿越一律服务端权威执行，理由有两条且都来自实机：
        // 1) 它只有**一次**机会。跨过门平面那一 tick 之后 d0<0 且 d1<0，检测分支直接返回 empty；
        //    若这一 tick 交给客户端协商而客户端没接住，这次穿越就永久丢失（挖空托底方块后必然发生）。
        // 2) 客户端对它的预测结构性不可靠：眼位锚定把脚位压到目标竖门底缘下方 eyeHeight，
        //    落点吸附又只有 1.0 格容差，于是 preflight 常常直接 abort，服务端只能等 6 tick 的
        //    witness 超时，那时玩家已经掉到坑底两格以下，恢复落点又算不出来。
        // 静置补判本来就是服务端自己算的，同样不协商。
        return !restingCrossing && !horizontalDoor && sameDimension;
    }

    private static final boolean TELEPORT_DEBUG_ENABLED = Boolean.getBoolean("aeroportal.teleportDebug");

    private static boolean teleportDebugEnabled() {
        return TELEPORT_DEBUG_ENABLED;
    }

    /** Legacy adjacent-observation predicate; retained for its existing regression contract. */
    static boolean isSampleContinuous(long previousTick, long currentTick) {
        return currentTick - previousTick == 1L;
    }

    /**
     * 门平面容差（格）。
     *
     * <p>{@link PortalCrossingDetector} 刻意把 {@code d == 0} 判为"不是跨越"（避免贴面抖动反复触发），
     * 这个约定只有在"已存样本永远不在平面上"时才自洽。一旦把平面点存成新样本，
     * 下一 tick 的 {@code d0} 仍是 0，跨面事件会被永久吞掉——实体看起来径直穿过了门却没有任何反应。
     */
    static final double SAMPLE_PLANE_EPSILON = 1.0e-7;

    /**
     * 当前采样是否应保留上一个非零侧样本。
     *
     * <p>判据：当前点恰好落在门平面上、而上一样本明显在某一侧。生产采样由
     * {@link PortalPredictionSampler} 保留完整的非零侧观察；此纯判据保留既有测试契约。
     */
    static boolean shouldKeepPreviousSample(double previousDistance, double currentDistance) {
        return Math.abs(currentDistance) <= SAMPLE_PLANE_EPSILON
                && Math.abs(previousDistance) > SAMPLE_PLANE_EPSILON;
    }

    /**
     * 当前服务端实例。
     *
     * <p>网络处理器（{@code AeroPortalsNetwork}）是静态注册的，而本类是随
     * {@code ServerStartedEvent} 构造的实例——两者没有天然的交汇点。
     * 存一个静态引用比把整个类改成单例更小：实例的生命周期仍然由事件驱动，
     * 这里只是让"服务端活着的时候谁在处理传送"这件事可查。
     */
    private static volatile PortalTeleportService instance;

    public PortalTeleportService(PortalLinkManager links, TeleportCooldown cooldown) {
        this.links = links;
        this.cooldown = cooldown;
        instance = this;
    }

    /** 服务端未启动（或已关闭）时为 {@code null}；调用方必须判空。 */
    public static PortalTeleportService instance() {
        return instance;
    }

    /** Called after the owning server has stopped and its event handlers have been removed. */
    public void detach() {
        if (instance == this) instance = null;
    }

    public java.util.Optional<PortalPoseHistory.Sample> predictionSample(PortalLink link, boolean sideA, long tick) {
        return poseHistory.publishedForClient(link, sideA, tick);
    }

    @SubscribeEvent
    public void onServerTick(ServerTickEvent.Post event) {
        if (com.aeroportal.compat.IpCompat.pipelineDelegated()) {
            // IP 全权托管：IP 自己每 tick 采样实体、判定跨越并在服务端校验客户端位置。
            // 这里再跑一遍采样就会与它抢同一批实体（双重触发 / 双重 setPos），
            // 所以整段让位；aeroportal 只保留建门、拆门与 Sable 钩子。
            return;
        }
        MinecraftServer server = event.getServer();
        Collection<PortalLink> allLinks = links.all();
        if (allLinks.isEmpty()) {
            // 零传送门：跳过 pairCounts/pending 与实体扫描，但基于门列表的外部状态对账必须照常运行（与基线一致）！
            // 否则拆掉最后一扇门后 SENT 中已退休视区永远不会退休/发卸载包（客户端残留远端地形），
            // PortalChunkWarmer 残留票据与 PlotStreamer 船移除清理也会被跳过。
            PortalChunkWarmer.tick(server, allLinks, links.frameProvider());
            PortalViewStreamer.tick(server, allLinks, links.frameProvider());
            // 仅当刚拆门遗留了会话/见证等表项时做低频兜底清理。
            if (!samples.isEmpty() || !pendingWitnesses.isEmpty() || !consumedWitnesses.isEmpty()
                    || !preflightCancellations.isEmpty() || !exitReferences.isEmpty()) {
                long nowTick = server.getTickCount();
                if (lastEmptyCleanupTick == Long.MIN_VALUE || nowTick < lastEmptyCleanupTick
                        || nowTick - lastEmptyCleanupTick >= EMPTY_CLEANUP_INTERVAL_TICKS) {
                    lastEmptyCleanupTick = nowTick;
                    expireWitnesses(server);
                    prune(server);
                    cooldown.prune(server.overworld().getGameTime());
                }
            } else if (poseHistory.hasMovingFrames()) {
                poseHistory.retain(Set.of());
            }
            return;
        }
        Map<UUID, Integer> pairCounts = new HashMap<>();
        for (PortalLink link : allLinks) {
            pairCounts.merge(link.pairId(), 1, Integer::sum);
            ServerLevel source=server.getLevel(link.dimA());
            // 纯 World 静态门在 at() 中直接按端点恒等解析、published 只收录 SubLevel 门，写入 41 tick 历史无人读取；
            // 这里跳过对纯 World 门的 remember（PortalPoseHistory 自身存储语义保持不变），混合/船载门照常记录。
            boolean pureWorld = link.a().space() instanceof FrameSpace.World
                    && link.b().space() instanceof FrameSpace.World;
            if(source!=null && !pureWorld)poseHistory.remember(link,source.getGameTime(),links.frameProvider());
        }
        // 超远门对：玩家站到任一侧门口时预热对侧区块，穿门那一刻才不用同步生成地形。
        PortalChunkWarmer.tick(server, allLinks, links.frameProvider());
        PortalPosePublisher.publish(server, allLinks, poseHistory);
        // 同一时刻把对侧区块流式推给该玩家：客户端视距外的区块原版不会下发，透视就只剩天空。
        PortalViewStreamer.tick(server, allLinks, links.frameProvider());
        // 先收集本 tick 所有合法候选，再按射线参数 t 取"最先碰到的那一扇门"。
        // 掉帧后 prev->curr 可能是一条从入口门 A 前拉到出口门 B 附近的长弦，会同时与 A、B 相交；
        // 若按遍历顺序先碰到 B，就会执行 B -> A 的逆向变换，把实体甩到 A 后方一个门间距处。
        Map<UUID, PendingTeleport> pending = new HashMap<>();
        for (PortalLink link : allLinks) {
            handleSide(server, link, true, pending);
            // 成对双向门已各自拥有独立的正/反 Link（均以 dimA 为入口），
            // 只对历史单条 Link 才兜底扫 B 侧，避免同一扇物理门每 tick 被重复扫描两次。
            if (pairCounts.getOrDefault(link.pairId(), 1) == 1) {
                handleSide(server, link, false, pending);
            }
        }
        applyPendingTeleports(pending, server);
        expireWitnesses(server);
        // 内部过期表清理按 20 tick 节流（各判据本身都按时间窗独立判定，延后清理不改变结果）。
        long pruneNow = server.getTickCount();
        if (lastPruneTick == Long.MIN_VALUE || pruneNow < lastPruneTick
                || pruneNow - lastPruneTick >= PRUNE_INTERVAL_TICKS) {
            lastPruneTick = pruneNow;
            prune(server);
        }
    }

    @SubscribeEvent
    public void onServerStopping(net.neoforged.neoforge.event.server.ServerStoppingEvent event) {
        PortalChunkWarmer.releaseAll(event.getServer());
        PortalViewStreamer.reset();
        preflightCancellations.clear();
        pendingWitnesses.clear();
        consumedWitnesses.clear();
        predictionHandshake.clear();
    }

    @SubscribeEvent
    public void onEntityLeaveLevel(EntityLeaveLevelEvent event) {
        if (!(event.getLevel() instanceof ServerLevel)) {
            return;
        }
        Entity entity = event.getEntity();
        UUID id = entity.getUUID();
        clearSamplesFor(id);
        predictionHandshake.forget(id);
        pendingWitnesses.remove(id);
        consumedWitnesses.remove(id);
        preflightCancellations.remove(id);
        sweepSessions.remove(id);
        // 跨维度传送时源维度会触发 CHANGED_DIMENSION 离开事件，此时不能清掉目标侧防乒乓冷却
        if (entity.getRemovalReason() != Entity.RemovalReason.CHANGED_DIMENSION) {
            cooldown.forget(id);
            exitReferences.remove(id);
        }
    }

    @SubscribeEvent
    public void onLevelUnload(LevelEvent.Unload event) {
        if (!(event.getLevel() instanceof ServerLevel unloaded)) {
            return;
        }
        ResourceKey<Level> unloadedDim = unloaded.dimension();
        if (unloadedDim.equals(Level.OVERWORLD)) {
            samples.clear();
            exitReferences.clear();
            cooldown.clear();
            predictionHandshake.clear();
            pendingWitnesses.clear();
            consumedWitnesses.clear();
            preflightCancellations.clear();
            sweepSessions.clear();
            poseHistory.clear();
            return;
        }
        Set<UUID> linksOnDim = new HashSet<>();
        for (PortalLink link : links.all()) {
            if (link.dimA().equals(unloadedDim) || link.dimB().equals(unloadedDim)) {
                linksOnDim.add(link.id());
            }
        }
        samples.keySet().removeIf(k -> linksOnDim.contains(k.linkId()));
        exitReferences.values().removeIf(exit -> exit.dimension().equals(unloadedDim));
    }

    private void handleSide(MinecraftServer server, PortalLink link, boolean sideA,
                            Map<UUID, PendingTeleport> pending) {
        ServerLevel level = server.getLevel(sideA ? link.dimA() : link.dimB());
        if (level == null) {
            return;
        }
        PortalEndpoint endpoint = sideA ? link.a() : link.b();
        // SubLevel 姿态缺失时必须跳过本 tick，绝不能退回恒等姿态：那会把 plot 局部坐标
        // （如 27848/-24139/-25623）当世界坐标用于穿门判定/传送，玩家会直接落进远端虚空。
        Optional<PortalGeometry> sourceGeometry = endpoint.resolveOrEmpty(links.frameProvider());
        if (sourceGeometry.isEmpty()) {
            if (teleportDebugEnabled()) {
                AeroPortals.LOGGER.info("[teleport-debug] skip unresolved source endpoint link={} sideA={} space={}",
                        link.id(), sideA, endpoint.space());
            }
            return;
        }
        PortalGeometry geometry = sourceGeometry.get();
        // 声明关注范围：以这扇门的世界位置为中心 32 格。传送每 tick 都要解析几何，
        // 把子层级索引限制在门附近，避免为视野外的船做姿态换算与速度差分。
        com.aeroportal.compat.SableCompat.declareInterestAround(level,
                new Vector3d(geometry.origin()), 32.0);
        // 移动门的判定必须在「门自己的参考系」里做，否则门的位移会被算成实体的位移：
        // 船朝人开来会凭空传送（假阳性），船带着人走会该传不传（假阴性）。
        // Each entity/door keeps the pose paired with its own feet and observation time.
        final Pose currentFrame = links.frameProvider().poseOf(endpoint.space()).orElse(Pose.IDENTITY);
        // 本 tick 该侧当前门面几何只解析一次，供搜索盒内所有实体共享（原 observe 内每实体重复 resolve 同一结果）。
        final PortalGeometry currentDoorGeometry = endpoint.resolve(space -> Optional.of(currentFrame));
        AABB search = boundingBox(geometry).inflate(SEARCH_MARGIN);
        // 高速飞行：本 tick 的位移线段两端都必须被采样到，否则跨面判定会被整段跳过。
        // 盒子按 MAX_CONTINUOUS_STEP 外扩后，单 tick ≤8 格的连续运动至少留下一次"门前样本"。

        long now = server.overworld().getGameTime();
        for (Entity entity : level.getEntitiesOfClass(Entity.class, search)) {
            // Create manages both dimensional carriage instances and transfers their riders.
            // A second changeDimension here can remount the player on a rejected UUID duplicate.
            if (CreateCompat.isTrainOrPassenger(entity)) {
                continue;
            }
            // 乘客跟着载具走，不单独处理。
            //
            // 为什么：MC 的 Entity#changeDimension 已经处理了乘客——它先 unRide、对每个乘客递归
            // changeDimension、再 startRiding 重新骑上；同维度的 teleportTo 也会 teleportPassengers。
            // 如果这里再把乘客单独传一次，就会出现"乘客被传两次"或"位置互相打架"，
            // 而且结果**取决于遍历顺序**（载具先 → 乘客被带走；乘客先 → 乘客自己走），
            // 这正是之前那条骑乘测试时红时绿的根因。
            //
            // 附带好处：玩家作为乘客时不走 ServerPlayer#teleportTo → 不进 connection.teleport，
            // 因此绕开了 Sable 那个按源船 pose 改写坐标包的 @WrapOperation 分支。
            //
            // 例外：载具不在搜索盒里（比如玩家骑着一匹探出盒外的马）时，乘客是孤儿，
            // 没有载具会带它走，只能单独传送——那种情况才需要先下船。
            if (entity.isPassenger()) {
                Entity vehicle = entity.getVehicle();
                boolean vehicleInRange = vehicle != null && !vehicle.isRemoved()
                        && search.contains(vehicle.position());
                if (vehicleInRange) {
                    continue;
                }
            }
            Vector3d current = new Vector3d(entity.getX(), entity.getY(), entity.getZ());
            cooldown.observePosition(entity.getUUID(), current, now);
            boolean exitBlocked=cooldown.isBlockedByExitHysteresis(entity.getUUID(),geometry,current,now);
            // 落到"另一扇门"上时冷却不该拦：刚被抛出来的实体正是要立刻再穿一次。
            boolean cooldownBlocked=cooldown.isOnCooldownForCrossing(entity.getUUID(),geometry,now);
            boolean enabled = !cooldownBlocked && !exitBlocked;
            SampleKey sampleKey = new SampleKey(entity.getUUID(), link.id(), sideA);
            SampleState previousState = samples.get(sampleKey);
            PortalPredictionSampler sampler = previousState == null
                    ? new PortalPredictionSampler() : previousState.sampler();
            PortalPredictionSampler.Sample observation=new PortalPredictionSampler.Sample(current,currentFrame,now);
            // Disabled observations still advance all three fields. Plane observations retain all three.
            Optional<PortalPredictionSampler.Sweep> sweep = sampler.observe(endpoint,currentDoorGeometry,observation,
                    entity.getBbWidth(), entity.getBbHeight(), enabled);
            ExitReference exit=exitReferences.get(entity.getUUID());
            ReturnProbe returns=null;
            if(exit!=null && now>=exit.tick() && now-exit.tick()<=TeleportCooldown.HYSTERESIS_MAX_TICKS
                    && exit.dimension().equals(level.dimension())
                    && TeleportCooldown.isSamePortalAperture(exit.geometry(),geometry)) {
                returns=previousState!=null && previousState.returns()!=null && previousState.returns().exit==exit
                        ?previousState.returns():new ReturnProbe(exit);
                Optional<PortalPredictionSampler.Sweep> deferred=observeExitReturn(returns,endpoint,geometry,observation,
                        entity,link,sideA,enabled,shouldDeferReturnSweep(cooldownBlocked,exitBlocked));
                if(sweep.isEmpty())sweep=deferred;
            }
            if (previousState == null) {
                samples.put(sampleKey, new SampleState(sampler, now, returns));
            } else {
                // 同一样本键已存在于表中：原地更新时间/回程探针，免每实体每 tick 新建 SampleState 并重新 put。
                previousState.tick = now;
                previousState.returns = returns;
            }
            if (teleportDebugEnabled()) {
                AeroPortals.LOGGER.info("[teleport-debug] observe entity={} type={} link={} sideA={} tick={} pos={} local={} enabled={} cooldownBlocked={} exitBlocked={} crossing={}",
                        entity.getUUID(),net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()),
                        link.id(), sideA, now, current, geometry.toLocal(current), enabled, cooldownBlocked, exitBlocked,
                        sweep.map(value -> value.crossing().t()).orElse(null));
            }
            boolean restingCrossing = false;
            if (sweep.isEmpty() && enabled && PortalCrossingDetector.isHorizontalDoor(geometry)) {
                // 贴面滞留补判：被上一扇门抛到门面上之后，采样"已经在孔径内"会被幂等守卫一直拒绝，
                // 实机表现是"踩在门面上不触发、跳一下才传"。冷却/迟滞都放行时，这里补一次贴面穿越。
                // 记下"这次是静置补判"：它没有 prev→curr 位移，客户端预测链路结构上给不出确认包
                // （ClientPortalPredictionV3 只有扫掠语义），走握手只会白等一个 witness TTL，
                // 再依赖 fallback 恢复——而 fallback 的落点吸附对混合朝向门对不够用（见
                // {@link #snapCrossFeetToDestination}），实机表现为"站在坑底一动不动，永远不传"。
                double eyeHeight = entity instanceof net.minecraft.world.entity.LivingEntity living
                        ? living.getEyeHeight() : 0.0;
                Optional<PortalCrossingDetector.Crossing> resting = PortalCrossingDetector.detectRestingCrossing(
                        geometry, current, eyeHeight, entity.getBbWidth(), entity.getBbHeight());
                if (resting.isPresent()) {
                    sweep = Optional.of(new PortalPredictionSampler.Sweep(observation, observation, resting.get()));
                    restingCrossing = true;
                }
            }
            if (sweep.isEmpty()) {
                continue;
            }
            PortalCrossingDetector.Crossing crossing = sweep.get().crossing();
            // 判定放在冷却之前：被开关拒掉的一次不该算"过门"，
            // 否则改完配置重启后，站在门里的玩家还得再等一个冷却才过得去。
            ResourceKey<Level> destinationDim = sideA ? link.dimB() : link.dimA();
            if (!isCrossDimensionAllowed(crossDimensionEnabled(), destinationDim.equals(level.dimension()))) {
                notifyCrossDimensionDenied(link, destinationDim);
                continue;
            }
            PortalEndpoint dstEndpoint = sideA ? link.b() : link.a();
            Optional<PortalGeometry> destinationGeometry = dstEndpoint.resolveOrEmpty(links.frameProvider());
            if (destinationGeometry.isEmpty()) {
                if (teleportDebugEnabled()) {
                    AeroPortals.LOGGER.info("[teleport-debug] skip unresolved destination endpoint link={} sideA={} space={}",
                            link.id(), sideA, dstEndpoint.space());
                }
                continue;
            }
            PortalGeometry destination = destinationGeometry.get();
            // 只登记候选，不在遍历过程中立刻传送：跨门的长弦会同时命中多扇门，
            // 必须先收集、再按 t 排序取最小，否则遍历顺序会决定结果。
            Vector3d sourceFeetAtCrossing=current;
            if(sweep.isPresent()) {
                PortalPredictionSampler.Sweep observedSweep=sweep.get();
                Pose previousPose=observedSweep.previous().pose();
                PortalGeometry previousDoor=endpoint.resolve(space->Optional.of(previousPose));
                sourceFeetAtCrossing=PortalCrossingDetector.feetAtCrossing(previousDoor,geometry,
                        observedSweep.previous().feet(),observedSweep.current().feet(),crossing.t());
            }
            // 入射速度由**采样位置差**推导，与穿越判据同源：getDeltaMovement() 在穿越那一 tick
            // 可能已经被原版落地逻辑清零（Block#updateEntityAfterFallOn 把 y 乘 0），
            // 用它算出口速度会让"向下落穿 → 竖门水平冲出"这条设计意图整个落空。
            Vector3d sweepVelocity = null;
            if (sweep.isPresent()) {
                PortalPredictionSampler.Sweep observedSweep = sweep.get();
                double span = observedSweep.current().time() - observedSweep.previous().time();
                if (span > 1.0e-9) {
                    sweepVelocity = new Vector3d(observedSweep.current().feet())
                            .sub(observedSweep.previous().feet()).div(span);
                }
            }
            PendingTeleport candidate = new PendingTeleport(crossing.t(), entity, level, link, sideA,
                    geometry, destination, destinationDim, sourceFeetAtCrossing, restingCrossing, sweepVelocity);
            pending.merge(entity.getUUID(), candidate,
                    (existing, incoming) -> incoming.t() < existing.t() ? incoming : existing);
        }
    }

    /** A real return may cross while exit hysteresis is locked; keep its full evidence, never stale feet. */
    private Optional<PortalPredictionSampler.Sweep> observeExitReturn(ReturnProbe probe,PortalEndpoint endpoint,
            PortalGeometry geometry,PortalPredictionSampler.Sample current,Entity entity,PortalLink link,boolean sideA,
            boolean enabled,boolean blockedByTeleportLock) {
        if(probe.lastObserved!=null && (current.time()-probe.lastObserved.time()!=1.0
                || current.feet().distance(probe.lastObserved.feet())>MAX_CONTINUOUS_STEP)) {
            probe.deferred=null;
            probe.sampler.clear();
        }
        Optional<PortalPredictionSampler.Sweep> crossing=probe.sampler.observe(endpoint,current,
                entity.getBbWidth(),entity.getBbHeight(),true);
        probe.lastObserved=current;
        double orientation=geometry.normal().dot(probe.exit.geometry().normal())<0?-1.0:1.0;
        double exitSide=geometry.signedDistance(current.feet())*probe.exit.sign()*orientation;
        if(exitSide>=-SAMPLE_PLANE_EPSILON)probe.deferred=null; // Returned to the original exit side.
        if(blockedByTeleportLock && crossing.isPresent() && exitSide<-SAMPLE_PLANE_EPSILON) {
            PortalPredictionSampler.Sweep hit=crossing.get();
            PortalGeometry before=endpoint.resolve(space->Optional.of(hit.previous().pose()));
            double beforeOrientation=before.normal().dot(probe.exit.geometry().normal())<0?-1.0:1.0;
            if(before.signedDistance(hit.previous().feet())*probe.exit.sign()*beforeOrientation>SAMPLE_PLANE_EPSILON) {
                probe.deferred=hit;
                PortalTraversalDiagnostics.event("server.return_deferred",0L,entity.getUUID(),link.id(),sideA,
                        "previousTime="+hit.previous().time(),"currentTime="+hit.current().time());
            }
        }
        if(!enabled || probe.deferred==null)return Optional.empty();
        PortalPredictionSampler.Sweep saved=probe.deferred;
        probe.deferred=null;
        PortalTraversalDiagnostics.event("server.return_released",0L,entity.getUUID(),link.id(),sideA,
                "crossingTime="+saved.current().time(),"now="+current.time());
        return Optional.of(saved);
    }

    /**
     * 本 tick 待执行的传送（先收集后执行）。
     *
     * <p>{@code t} 是交点在 {@code prev -> curr} 线段上的归一化位置：越小表示越早被碰到。
     */
    private record PendingTeleport(double t, Entity entity, ServerLevel level, PortalLink link, boolean sideA,
                                   PortalGeometry geometry, PortalGeometry destination, ResourceKey<Level> destinationDim,
                                   Vector3d crossingPoint, boolean resting, Vector3d sourceVelocity) {
        private PendingTeleport {
            crossingPoint=new Vector3d(crossingPoint);
            sourceVelocity=sourceVelocity==null?null:new Vector3d(sourceVelocity);
        }
    }

    /**
     * 按 {@code t} 升序执行本 tick 的传送，每个实体只传一次。
     *
     * <p>传完立刻把该实体的采样刷新到出口落点并终止它本 tick 的后续候选——否则下一 tick 会把
     * "A -> B 的那段预测/长位移"当成一次新的物理过面，再触发 {@code B -> A} 把玩家甩回去。
     */
    private boolean consumePreflightCancellation(ServerPlayer player,PendingTeleport candidate,long now) {
        UUID id=player.getUUID();
        PreflightCancellation cancellation=preflightCancellations.get(id);
        if(cancellation==null)return false;
        if(now>cancellation.expiresAt()) { preflightCancellations.remove(id);return false; }
        if(cancellation.connection()!=player.connection || !cancellation.portalId().equals(candidate.link().id())
                || cancellation.sideA()!=candidate.sideA()
                || cancellation.crossingFeet().distance(candidate.crossingPoint())>1.0e-4)return false;
        preflightCancellations.remove(id);
        pendingWitnesses.remove(id);
        predictionHandshake.cancelPending(id,candidate.link().id(),candidate.sideA());
        PortalTraversalDiagnostics.event("server.preflight_abort_suppressed_witness",0L,id,candidate.link().id(),
                "crossing="+candidate.crossingPoint(),"sourceRecovery="+cancellation.recoveryFeet());
        return true;
    }

    private void applyPendingTeleports(Map<UUID, PendingTeleport> pending, MinecraftServer server) {
        if (pending.isEmpty()) {
            return;
        }
        java.util.List<PendingTeleport> ordered = new java.util.ArrayList<>(pending.values());
        ordered.sort(java.util.Comparator.comparingDouble(PendingTeleport::t));
        long now = server.overworld().getGameTime();
        for (PendingTeleport candidate : ordered) {
            Entity entity = candidate.entity();
            if (entity.isRemoved()) {
                continue;
            }
            if (entity instanceof ServerPlayer player && consumePreflightCancellation(player,candidate,now)) {
                continue;
            }
            if (entity instanceof ServerPlayer player
                    && negotiatesClientConfirmation(candidate.resting(),
                            PortalCrossingDetector.isHorizontalDoor(candidate.geometry()),
                            candidate.destinationDim().equals(candidate.level().dimension()))) {
                boolean predictionSupported = isPredictionEligible(
                        player.connection != null && player.connection.hasChannel(PortalPredictTeleportPayload.TYPE),
                        player.isPassenger(), player.isSleeping(), player.isDeadOrDying());
                PortalPredictionHandshake.TickDecision decision = predictionHandshake.onServerCrossing(
                        player.getUUID(), candidate.link().id(), candidate.sideA(), predictionSupported, now);
                if (decision == PortalPredictionHandshake.TickDecision.ALREADY_CONFIRMED) {
                    pendingWitnesses.remove(player.getUUID());
                    continue;
                }
                if (decision == PortalPredictionHandshake.TickDecision.WAIT_FOR_CONFIRMATION) {
                    ServerGamePacketListenerAccessor access=(ServerGamePacketListenerAccessor)player.connection;
                    if(access.aeroportal$getAwaitingPositionFromClient()!=null || player.isChangingDimension()) {
                        predictionHandshake.cancelPending(player.getUUID());
                        pendingWitnesses.remove(player.getUUID());
                        continue;
                    }
                    pendingWitnesses.compute(player.getUUID(),(id,previous)-> {
                        if(previous!=null && previous.player()==player && previous.connection()==player.connection
                                && previous.epoch()==access.aeroportal$getAwaitingTeleport()
                                && previous.candidate().link().id().equals(candidate.link().id())
                                && previous.candidate().sideA()==candidate.sideA())return previous;
                        PortalTraversalDiagnostics.event("server.witness",0L,player.getUUID(),candidate.link().id(),
                                player.level().dimension().location(),player.position());
                        return new PendingWitness(player,player.connection,access.aeroportal$getAwaitingTeleport(),candidate,
                                vector(player.position()),now);
                    });
                    // The tick is a witness, not permission to reset a negotiated client's position.
                    // Store the live point so the same crossing is not rediscovered on the next tick.
                    refreshSampleAfterTeleport(player.getUUID(), candidate.link(), candidate.sideA(),
                            new Vector3d(player.getX(), player.getY(), player.getZ()), now);
                    continue;
                }
            }
            Vector3d exit = teleport(candidate.level(), entity, candidate.geometry(),
                    candidate.destination(), candidate.destinationDim(), now, vector(entity.position()), false,
                    candidate.crossingPoint(), candidate.sourceVelocity());
            if (exit != null) {
                com.aeroportal.net.FramePulse.send(server, candidate.link());
                refreshSampleAfterTeleport(entity.getUUID(), candidate.link(), candidate.sideA(), exit, now);
                // 单次穿越互斥锁：这条直通分支覆盖跨维度门，以及同维度但 AUTHORITATIVE_TELEPORT
                // 的情形。玩家可能同时还挂着一个更早 tick 建立、尚未过期的 witness（比如客户端
                // 稍后才协商成功，或该 witness 对应一扇不相关的门）。若不在此处清掉，expireWitnesses
                // 之后会把这个陈旧 witness 当作真实候选再做一次独立传送，等效于同一玩家短时间内
                // 被传送两次。直通传送已经权威地消费了这个实体本次穿越，必须让残留 witness 失效。
                if (entity instanceof ServerPlayer teleportedPlayer) {
                    cancelSweepWitness(teleportedPlayer, now);
                }
            }
        }
    }

    private void expireWitnesses(MinecraftServer server) {
        for (UUID id : predictionHandshake.expire(server.overworld().getGameTime())) {
            recoverExpiredWitness(id,server);
        }
    }

    private void recoverExpiredWitness(UUID id,MinecraftServer server) {
        PendingWitness witness=pendingWitnesses.remove(id);
        clearSamplesFor(id);
        if(witness==null) {
            PortalTraversalDiagnostics.event("server.witness_missing",0L,id,"expired owner has no saved candidate");
            return;
        }
        ServerPlayer player=witness.player();
        long now=server.overworld().getGameTime();
        PendingTeleport candidate=witness.candidate();
        PortalTraversalDiagnostics.event("server.witness_expired",0L,id,candidate.link().id(),
                "firstTick="+witness.firstTick(),"now="+now,"source="+witness.sourceFeet(),"current="+player.position());
        ServerGamePacketListenerAccessor access=(ServerGamePacketListenerAccessor)player.connection;
        consumedWitnesses.put(id,new ConsumedWitness(player,witness.connection(),candidate.link().id(),candidate.sideA(),now,false));
        if(player.isRemoved() || player.isDeadOrDying() || player.isSleeping() || player.isPassenger()
                || CreateCompat.isTrainOrPassenger(player)
                || player.connection!=witness.connection() || player.isChangingDimension()
                || player.level()!=candidate.level() || access.aeroportal$getAwaitingTeleport()!=witness.epoch()
                || access.aeroportal$getAwaitingPositionFromClient()!=null
                || !links.get(candidate.link().id()).filter(candidate.link()::equals).isPresent()) {
            PortalTraversalDiagnostics.event("server.witness_cancelled",0L,id,candidate.link().id(),"owner/epoch/level changed");
            return;
        }
        Vector3d current=vector(player.position());
        double elapsed=Math.max(1.0,now-witness.firstTick());
        if(!isFinite(current) || current.distance(witness.sourceFeet())>Math.min(16.0,MAX_CONTINUOUS_STEP*elapsed)) {
            PortalTraversalDiagnostics.event("server.witness_cancelled",0L,id,candidate.link().id(),"reason=discontinuous position",
                    "source="+witness.sourceFeet(),"current="+current,"elapsed="+elapsed);
            return;
        }
        var frame=poseHistory.at(candidate.link(),candidate.sideA(),player.serverLevel().getGameTime(),player.serverLevel().getGameTime());
        if(frame.isEmpty()) {
            PortalTraversalDiagnostics.event("server.witness_cancelled",0L,id,candidate.link().id(),"reason=missing logical pose",
                    "tick="+player.serverLevel().getGameTime());
            return;
        }
        PortalGeometry src=frame.get().source(),dst=frame.get().destination();
        // The player may have backed out while waiting. Do not teleport a return to the original side.
        if(src.signedDistance(current)*candidate.geometry().signedDistance(witness.sourceFeet())<=0) {
            PortalTraversalDiagnostics.event("server.witness_cancelled",0L,id,candidate.link().id(),"reason=backed out",
                    "distance="+src.signedDistance(current),"witnessDistance="+candidate.geometry().signedDistance(witness.sourceFeet()));
            return;
        }
        // 与权威传送同源：优先用采样位置差推导的入射速度，避免"落地那一 tick 的 vy 已被清零"。
        Vector3d incident=candidate.sourceVelocity()!=null
                ?new Vector3d(candidate.sourceVelocity()):vector(player.getDeltaMovement());
        Vector3d velocity=PortalTransform.mapRelativeVelocityForCrossing(src,dst,incident);
        // 出口侧必须按穿越方向定（与 teleport()/handleClientSweep 同一套判据）：点判定会把
        // 脚位仍在源门正面上方的水平地板门穿越误判成从背面进，导致 witness 超时恢复把玩家
        // 送到目标竖门背面。四条传送入口必须统一走 exitSignForCrossing。
        double sign=PortalTransform.exitSignForCrossing(src,dst,current,velocity);
        Vector3d sourceCrossFeet=candidate.crossingPoint();
        Vector3d mappedExit=PortalTransform.mapPlayerFeetViaEye(src,dst,current,player.getEyeHeight());
        // 与权威传送共用同一份吸附：混合朝向门对（地板门 ↔ 竖门）的眼位锚定会把脚位压到门洞外
        // 约 2·eyeHeight，必须再用脚位刚体映射兜底，否则恢复路径每轮都在这里返回 empty 并原地取消。
        var snappedCross=snapCrossFeetToDestination(src,dst,sourceCrossFeet,
                player.getEyeHeight(),player.getBbWidth(),player.getBbHeight());
        var snappedExit=snapMappedFeetToDestination(src,dst,current,
                player.getEyeHeight(),player.getBbWidth(),player.getBbHeight());
        if(snappedCross.isEmpty() || snappedExit.isEmpty()) {
            PortalTraversalDiagnostics.event("server.witness_cancelled",0L,id,candidate.link().id(),"reason=destination aperture obstructed",
                    "mappedExit="+mappedExit,"snappedExit="+snappedExit.orElse(null),"source="+current);
            predictionHandshake.onFallbackApplied(id,candidate.link().id(),candidate.sideA(),now);
            int recovery=hardRecoverCurrent(player);
            consumedWitnesses.put(id,new ConsumedWitness(player,witness.connection(),candidate.link().id(),candidate.sideA(),now,true));
            refreshSampleAfterTeleport(id,candidate.link(),candidate.sideA(),current,now);
            return;
        }
        var exit=PortalExitPlacement.resolveMappedEitherSide(src,dst,snappedExit.orElseThrow(),sign,
                player.getBbWidth(),player.getBbHeight(),point->canPlacePlayer(player,point));
        if(exit.isEmpty()) {
            PortalTraversalDiagnostics.event("server.witness_cancelled",0L,id,candidate.link().id(),
                    player.serverLevel().hasChunkAt(BlockPos.containing(mappedExit.x,mappedExit.y,mappedExit.z))
                            ?"reason=exit obstructed":"reason=destination chunk unavailable",
                    "mappedExit="+new Vec3(mappedExit.x,mappedExit.y,mappedExit.z),"source="+current,
                    PortalTraversalDiagnostics.enabled()?describePlacementCollision(player,mappedExit):"");
            // Bounded safe terminal: an obstructed exit must never be entered, and the witness must not
            // simply vanish (that leaves the negotiated client waiting forever). Recover once on the
            // source side, and let the late declaration receive a tombstone instead of a second crossing.
            predictionHandshake.onFallbackApplied(id,candidate.link().id(),candidate.sideA(),now);
            int recovery=hardRecoverCurrent(player);
            consumedWitnesses.put(id,new ConsumedWitness(player,witness.connection(),candidate.link().id(),
                    candidate.sideA(),now,true));
            refreshSampleAfterTeleport(id,candidate.link(),candidate.sideA(),current,now);
            PortalTraversalDiagnostics.event("server.witness_source_recovery",0L,id,candidate.link().id(),
                    "source="+current,"teleportId="+recovery);
            return;
        }
        // Mark consumed before touching the listener: late declarations can only receive a tombstone result.
        predictionHandshake.onFallbackApplied(id,candidate.link().id(),candidate.sideA(),now);
        consumedWitnesses.put(id,new ConsumedWitness(player,witness.connection(),candidate.link().id(),candidate.sideA(),now,true));
        Vector3d target=exit.get();
        Vector3d look=PortalTransform.rotateDirection(src,dst,vector(player.getLookAngle()));
        float yaw=(float)Math.toDegrees(Math.atan2(-look.x,look.z));
        float pitch=(float)Math.toDegrees(-Math.asin(Math.max(-1.0,Math.min(1.0,look.y))));
        com.aeroportal.compat.SableCompat.clearPlotPosition(player);
        BlockPos anchor=BlockPos.containing(target.x,target.y,target.z);
        player.serverLevel().getChunkSource().addRegionTicket(TicketType.PORTAL,new ChunkPos(anchor),3,anchor);
        player.connection.teleport(target.x,target.y,target.z,yaw,pitch);
        player.setDeltaMovement(velocity.x,velocity.y,velocity.z);
        player.setYHeadRot(yaw);player.setYBodyRot(yaw);
        player.connection.resetPosition();
        player.serverLevel().getChunkSource().move(player);
        refreshSampleAfterTeleport(id,candidate.link(),candidate.sideA(),target,now);
        recordCooldown(player,dst,sign,now);
        com.aeroportal.net.FramePulse.send(server, candidate.link());
        playTeleportFeedback(player.serverLevel(),target);
        PortalTraversalDiagnostics.event("server.fallback",0L,id,candidate.link().id(),player.level().dimension().location(),
                "source="+current,"exit="+target,"awaiting="+access.aeroportal$getAwaitingPositionFromClient(),
                "id="+access.aeroportal$getAwaitingTeleport());
    }

    private void cancelSweepWitness(ServerPlayer player,long now) {
        PendingWitness pending=pendingWitnesses.remove(player.getUUID());
        predictionHandshake.cancelPending(player.getUUID());
        if(pending!=null)consumedWitnesses.put(player.getUUID(),new ConsumedWitness(player,player.connection,
                pending.candidate().link().id(),pending.candidate().sideA(),now,false));
    }

    /**
     * Refresh the sample at the destination aperture after teleporting.
     *
     * <p>Clear stale source-side samples, then seed the <b>opposite</b> side at the actual exit.
     * This is essential for horizontal loops: if a player exits through floor side B but the
     * seed remains keyed to entry side A, the next floor crossing is only a first observation
     * on B and can never form a previous->current sweep.
     */
    private void refreshSampleAfterTeleport(UUID entityId, PortalLink link, boolean entrySideA,
                                            Vector3d exitPos, long now) {
        clearSamplesFor(entityId);
        boolean exitSideA = !entrySideA;
        PortalEndpoint endpoint = exitSideA ? link.a() : link.b();
        Pose frame = links.frameProvider().poseOf(endpoint.space()).orElse(Pose.IDENTITY);
        PortalPredictionSampler sampler = new PortalPredictionSampler();
        sampler.observe(endpoint, new PortalPredictionSampler.Sample(exitPos, frame, now), 0.0, 0.0, false);
        samples.put(new SampleKey(entityId, link.id(), exitSideA), new SampleState(sampler, now,null));
    }

    /** 预测落点与玩家当前位置的最大允许差距（格）。超过说明上报的源点/确认过期或已失步。 */
    public static final double PREDICTION_MAX_PLAYER_DISTANCE = 16.0;

    /** 客户端落点只是校验声明，必须与服务端重算值匹配；不得用它指定权威位置。 */
    public static final double PREDICTION_MAX_CLAIMED_EXIT_ERROR = 0.5;

    /** 上报源点到门平面的最大允许距离（格）。穿门那一刻脚位必然贴着平面，放宽到 2 格覆盖延迟。 */
    public static final double PREDICTION_MAX_PORTAL_DISTANCE = 2.0;

    /**
     * 客户端预测穿门确认：按客户端上报的"穿门前脚位"做权威传送。
     *
     * <p><b>这条路径解决的是"传送感"，不是"能不能传"。</b>原来的链路是服务端每 tick 自己采样、
     * 判定、再等一个 RTT 才让客户端知道，玩家必然先看到自己停在门里、再突然出现在对面。
     * 现在客户端先本地过门（0 延迟），这个包只是让服务端把权威状态对齐到同一个落点。
     *
     * <p><b>信任边界与 IP 一致</b>：客户端只说"我从哪儿穿过去的"，落点由服务端用同一套
     * {@link PortalTransform#mapPosition} 自己算。它能决定的只有"从门平面上哪一点穿过"，
     * 而这一点本来就由它自己的移动决定，不构成新的越权面。
     *
     * <p><b>只处理同维度。</b>跨维度时客户端没有目标维度的 {@code ClientLevel}，无从预测；
     * 那条路径继续走 {@link #handleSide} 的服务端权威传送 + 加载屏抑制。
     */
    /**
     * Cancels a server-side crossing witness when the negotiated client rejected its local exit preflight.
     * The payload is independently revalidated against server-owned portal poses before it can suppress a witness.
     */
    public void handleClientPreflightAbort(ServerPlayer player,PortalPredictPreflightAbortPayload payload) {
        long now=player.serverLevel().getGameTime();
        if(player.connection==null || payload==null || player.isRemoved() || player.isDeadOrDying()
                || player.isSleeping() || player.isPassenger() || player.isChangingDimension()
                || !player.connection.hasChannel(PortalPredictPreflightAbortPayload.TYPE))return;
        PortalLink link=links.get(payload.linkId()).orElse(null);
        if(link==null || !link.dimA().equals(link.dimB())
                || !payload.dimension().equals(player.level().dimension().location())
                || !(payload.sideA()?link.dimA():link.dimB()).equals(player.level().dimension()))return;
        double span=payload.currentTime()-payload.previousTime();
        if(span<0.0 || span>3.0 || payload.previousTime()<now-PortalPoseHistory.MAX_AGE_TICKS
                || payload.currentTime()>now+1.0 || payload.currentTime()<now-PortalPoseHistory.MAX_AGE_TICKS
                || !finiteAbort(payload)
                || payload.previousFeet().distance(payload.currentFeet())
                        >MAX_CONTINUOUS_STEP*Math.max(span,0.05)+1.0e-4
                || payload.currentFeet().distance(vector(player.position()))>PREDICTION_MAX_PLAYER_DISTANCE)return;
        var previous=poseHistory.at(link,payload.sideA(),payload.previousTime(),now);
        var current=poseHistory.at(link,payload.sideA(),payload.currentTime(),now);
        if(previous.isEmpty() || current.isEmpty())return;
        PortalGeometry src=current.get().source(),dst=current.get().destination();
        if(!PortalCrossingDetector.isHorizontalDoor(src))return;
        var crossing=PortalCrossingDetector.detectEyeApertureCrossing(previous.get().source(),src,
                payload.previousFeet(),payload.currentFeet(),player.getEyeHeight(),player.getBbWidth(),player.getBbHeight());
        if(crossing.isEmpty() || crossing.get().local().distance(payload.intersectionLocal())>1.0e-4)return;
        Vector3d crossingFeet=PortalCrossingDetector.feetAtCrossing(previous.get().source(),src,
                payload.previousFeet(),payload.currentFeet(),crossing.get().t());
        UUID id=player.getUUID();
        PreflightCancellation existing=preflightCancellations.get(id);
        if(existing!=null && existing.connection()==player.connection && existing.portalId().equals(link.id())
                && existing.sideA()==payload.sideA() && existing.crossingFeet().distance(crossingFeet)<=1.0e-4
                && now<=existing.expiresAt()) {
            PortalTraversalDiagnostics.event("server.preflight_abort_duplicate",payload.sequence(),id,link.id(),crossingFeet);
            return;
        }
        PreflightCancellation cancellation=new PreflightCancellation(player.connection,link.id(),payload.sideA(),
                crossingFeet,payload.previousFeet(),now+2L);
        preflightCancellations.put(id,cancellation);
        PendingWitness pending=pendingWitnesses.get(id);
        if(pending!=null && pending.player()==player && pending.connection()==player.connection
                && pending.candidate().link().id().equals(link.id()) && pending.candidate().sideA()==payload.sideA()) {
            pendingWitnesses.remove(id);
        }
        predictionHandshake.cancelPending(id,link.id(),payload.sideA());
        int teleportId=-1;
        ServerGamePacketListenerAccessor access=(ServerGamePacketListenerAccessor)player.connection;
        if(access.aeroportal$getAwaitingPositionFromClient()==null
                && payload.previousFeet().distance(vector(player.position()))
                        <=MAX_CONTINUOUS_STEP*Math.max(1.0,span)+1.0e-4
                && canPlacePlayer(player,payload.previousFeet())) {
            teleportId=hardRecoverToSafeSource(player,payload.previousFeet());
        }
        if(teleportId>=0) predictionHandshake.onFallbackApplied(id,link.id(),payload.sideA(),now);
        consumedWitnesses.put(id,new ConsumedWitness(player,player.connection,link.id(),payload.sideA(),now,teleportId>=0));
        clearSamplesFor(id);
        PortalTraversalDiagnostics.event("server.preflight_abort",payload.sequence(),id,link.id(),
                "reason",payload.reason(),"source="+payload.previousFeet()+" -> "+payload.currentFeet(),
                "crossing="+crossingFeet,"sourceRecovery="+payload.previousFeet(),"recovered="+(teleportId>=0),
                "teleportId="+teleportId,"sourceDoor="+src,"targetDoor="+dst);
    }

    private static boolean finiteAbort(PortalPredictPreflightAbortPayload payload) {
        return Double.isFinite(payload.previousTime()) && Double.isFinite(payload.currentTime())
                && isFinite(payload.previousFeet()) && isFinite(payload.currentFeet())
                && isFinite(payload.intersectionLocal());
    }

    /** Swept v3 admission. Only server-owned history and geometry can determine the exit. */
    public PortalPredictionResultPayload handleClientSweep(ServerPlayer player, PortalPredictSweepPayload payload) {
        long now=player.serverLevel().getGameTime();
        if(player.connection==null || payload==null)throw new IllegalArgumentException("Missing traversal connection or payload");
        ServerGamePacketListenerAccessor access=(ServerGamePacketListenerAccessor)player.connection;
        PortalSweepSession session=sweepSessions.computeIfAbsent(player.getUUID(),id->new PortalSweepSession());
        int epoch=access.aeroportal$getAwaitingTeleport();
        var decision=session.inspect(player,player.connection,player.level().dimension().location(),epoch,payload,now);
        if(access.aeroportal$getAwaitingPositionFromClient()!=null) {
            PortalPredictionResultPayload deferred=sweepResult(player,payload,Status.DEFERRED,Reason.AWAITING,new Vector3d(),epoch);
            // Never replace a terminal cached result merely because another owner is now pending.
            if(decision.disposition()==PortalSweepSession.Disposition.NEW)
                session.remember(payload,deferred,epoch,now,false);
            traceSweep("server.deferred",player,payload,Reason.AWAITING,null);
            return deferred;
        }
        if(decision.disposition()==PortalSweepSession.Disposition.MODIFIED
                || decision.disposition()==PortalSweepSession.Disposition.STALE) {
            Reason reason=decision.disposition()==PortalSweepSession.Disposition.MODIFIED?Reason.REPLAY:Reason.STALE;
            traceSweep("server.rejected",player,payload,reason,null);
            return sweepResult(player,payload,Status.REJECTED,reason,new Vector3d(),-1);
        }
        if(decision.disposition()==PortalSweepSession.Disposition.CACHED) {
            // A recovery query after a soft success has nothing to repair: the authoritative position is
            // already the accepted exit, so replaying the original result must not emit a vanilla reset.
            if(payload.recovery() && !session.recoveryApplied(payload.sequence())
                    && decision.result().status()==Status.ACCEPTED) {
                traceSweep("server.recovery_replay",player,payload,decision.result().reason(),player.position());
                return decision.result();
            }
            if(payload.recovery() && !session.recoveryApplied(payload.sequence())) {
                int recovery=hardRecoverCurrent(player);
                PortalPredictionResultPayload recovered=sweepResult(player,payload,Status.RECOVERED,Reason.RECOVERY,new Vector3d(),recovery);
                session.remember(payload,recovered,recovery,now,true);
                traceSweep("server.recovered",player,payload,Reason.RECOVERY,player.position());
                return recovered;
            }
            traceSweep("server.duplicate",player,payload,decision.result().reason(),null);
            return decision.result();
        }
        ConsumedWitness consumed=consumedWitnesses.get(player.getUUID());
        if(consumed!=null && consumed.player()==player && consumed.connection()==player.connection
                && consumed.portalId().equals(payload.linkId()) && consumed.sideA()==payload.sideA()
                && Double.isFinite(payload.currentTime()) && payload.currentTime()<=consumed.consumedAt()
                && payload.currentTime()>=consumed.consumedAt()-PortalPoseHistory.MAX_AGE_TICKS
                && now<=consumed.consumedAt()+PortalPoseHistory.MAX_AGE_TICKS) {
            Status status=consumed.recovered()?Status.RECOVERED:Status.REJECTED;
            Reason reason=consumed.recovered()?Reason.RECOVERY:Reason.STALE;
            PortalPredictionResultPayload terminal=sweepResult(player,payload,status,reason,new Vector3d(),-1);
            session.remember(payload,terminal,epoch,now,true);
            traceSweep("server.recovered",player,payload,reason,player.position());
            return terminal;
        }
        traceSweep("server.received",player,payload,Reason.NONE,null);
        if(player.isRemoved() || player.isDeadOrDying() || player.isSleeping() || player.isPassenger()
                || CreateCompat.isTrainOrPassenger(player)
                || player.isChangingDimension() || !player.connection.hasChannel(PortalPredictSweepPayload.TYPE))
            return rejectSweep(player,payload,session,Reason.INVALID,now,false);
        if(payload.sequence()<=0 || !payload.dimension().equals(player.level().dimension().location())
                || !finiteSweep(payload))return rejectSweep(player,payload,session,Reason.INVALID,now,true);
        double span=payload.currentTime()-payload.previousTime();
        if(span<0 || span>3 || payload.previousTime()<now-PortalPoseHistory.MAX_AGE_TICKS
                || payload.currentTime()>now+1.0 || payload.currentTime()<now-PortalPoseHistory.MAX_AGE_TICKS
                || payload.partialTick()<0 || payload.partialTick()>1)
            return rejectSweep(player,payload,session,Reason.STALE,now,true);
        PortalLink link=links.get(payload.linkId()).orElse(null);
        if(link==null || !(payload.sideA()?link.dimA():link.dimB()).equals(player.level().dimension())
                || !link.dimA().equals(link.dimB()))return rejectSweep(player,payload,session,Reason.GEOMETRY,now,true);
        // Select exactly one logical tick for each sample before checking any intersection.
        var previous=poseHistory.at(link,payload.sideA(),payload.previousTime(),now);
        var current=poseHistory.at(link,payload.sideA(),payload.currentTime(),now);
        var clientOld=poseHistory.at(link,payload.sideA(),Math.floor(payload.currentTime())-1.0,now);
        var ownOld=poseHistory.at(link,payload.sideA(),now-1.0,now);
        if(previous.isEmpty() || current.isEmpty() || clientOld.isEmpty() || ownOld.isEmpty())
            return rejectSweep(player,payload,session,Reason.STALE,now,true);
        PortalGeometry src=current.get().source(),dst=current.get().destination();
        Vector3d previousLocal=previous.get().source().toLocal(payload.previousFeet());
        Vector3d currentLocal=src.toLocal(payload.currentFeet());
        double maxStep=MAX_CONTINUOUS_STEP*Math.max(span,0.05)+1.0e-4;
        Vector3d visual=new Vector3d(payload.renderPreviousFeet()).lerp(payload.mappingFeet(),payload.partialTick());
        if(previousLocal.distance(currentLocal)>maxStep
                || visual.distance(payload.currentFeet())>1.0e-4
                || payload.mappingFeet().distance(payload.currentFeet())>MAX_CONTINUOUS_STEP
                || payload.mappingFeet().distance(payload.renderPreviousFeet())>MAX_CONTINUOUS_STEP
                || payload.mappingFeet().distance(payload.entityPreviousFeet())>MAX_CONTINUOUS_STEP
                || payload.mappingFeet().distance(vector(player.position()))>PREDICTION_MAX_PLAYER_DISTANCE
                || payload.renderPreviousFeet().distance(new Vector3d(player.xo,player.yo,player.zo))>MAX_CONTINUOUS_STEP
                || payload.entityPreviousFeet().distance(new Vector3d(player.xOld,player.yOld,player.zOld))>MAX_CONTINUOUS_STEP)
            return rejectSweep(player,payload,session,Reason.UNREACHABLE,now,true);
        var crossing=PortalCrossingDetector.detectEyeApertureCrossing(previous.get().source(),src,
                payload.previousFeet(),payload.currentFeet(),player.getEyeHeight(),player.getBbWidth(),player.getBbHeight());
        if(crossing.isEmpty() || crossing.get().local().distance(payload.intersectionLocal())>1.0e-4)
            return rejectSweep(player,payload,session,Reason.GEOMETRY,now,true);
        Vector3d sourceCrossFeet=PortalCrossingDetector.feetAtCrossing(previous.get().source(),src,
                payload.previousFeet(),payload.currentFeet(),crossing.get().t());
        // 与权威传送/恢复共用同一份落点吸附：混合朝向门对要退到脚位刚体映射，擦边穿越还要横向内缩。
        var snappedCrossFeet=snapCrossFeetToDestination(src,dst,sourceCrossFeet,
                player.getEyeHeight(),player.getBbWidth(),player.getBbHeight());
        if(snappedCrossFeet.isEmpty())
            return rejectSweep(player,payload,session,Reason.GEOMETRY,now,true);
        if(cooldown.isOnCooldownForCrossing(player.getUUID(),dst,now)
                || cooldown.isBlockedByExitHysteresis(player.getUUID(),src,payload.mappingFeet(),now))
            return rejectSweep(player,payload,session,Reason.COOLDOWN,now,true);
        // The validated client endpoints define the canonical visual phase, never the claimed exit.
        PortalEndpointMapping.State mapped=PortalEndpointMapping.map(clientOld.get().source(),clientOld.get().destination(),src,dst,
                payload.mappingFeet(),payload.renderPreviousFeet(),payload.entityPreviousFeet(),
                payload.partialTick(),player.getEyeHeight());
        // 与权威传送同源：入射速度取客户端上报的两个采样点之差（位置差不会被落地碰撞清零），
        // 时间跨度无效时退回服务端 deltaMovement。
        double sampleSpan=payload.currentTime()-payload.previousTime();
        Vector3d incident=sampleSpan>1.0e-9
                ?new Vector3d(payload.currentFeet()).sub(payload.previousFeet()).div(sampleSpan)
                :vector(player.getDeltaMovement());
        Vector3d velocity=PortalTransform.mapRelativeVelocityForCrossing(src,dst,incident);
        double exitSign=PortalTransform.exitSignForCrossing(src,dst,payload.mappingFeet(),velocity);
        var snappedMappedFeet=fitMappedFeetToDestination(dst,mapped.current(),
                player.getBbWidth(),player.getBbHeight());
        if(snappedMappedFeet.isEmpty())
            return rejectSweep(player,payload,session,Reason.GEOMETRY,now,true);
        var placed=PortalExitPlacement.resolveCrossingEitherSide(src,dst,snappedMappedFeet.get(),exitSign,
                player.getBbWidth(),player.getBbHeight(), Math.hypot(velocity.x, velocity.z),
                point->canPlacePlayer(player.serverLevel(),player,point));
        if(placed.isEmpty()) {
            if(PortalTraversalDiagnostics.enabled()) {
                BlockPos cell=BlockPos.containing(mapped.current().x,mapped.current().y,mapped.current().z);
                PortalTraversalDiagnostics.event("server.placement_failed",0L,player.getUUID(),payload.linkId(),
                        "mapped="+mapped.current(),"loaded="+player.serverLevel().hasChunkAt(cell),
                        "source="+new Vec3(player.getX(),player.getY(),player.getZ()),
                        describePlacementCollision(player,mapped.current()));
            }
            return rejectSweep(player,payload,session,Reason.UNREACHABLE,now,true);
        }
        Vector3d exit=placed.get();
        if(!isFinite(exit) || exit.distance(payload.claimedExit())>PREDICTION_MAX_CLAIMED_EXIT_ERROR)
            return rejectSweep(player,payload,session,Reason.CLAIM,now,true);
        Vector3d clearance=new Vector3d(exit).sub(mapped.current());
        // Our xo/xOld belong to the receive tick's previous simulation step, not the client's old tick.
        Vector3d endpointShift=new Vector3d(mapped.correction()).add(clearance);
        Vector3d renderOld=PortalTransform.mapPlayerFeetViaEye(ownOld.get().source(),ownOld.get().destination(),
                new Vector3d(player.xo,player.yo,player.zo),player.getEyeHeight()).add(endpointShift);
        Vector3d entityOld=PortalTransform.mapPlayerFeetViaEye(ownOld.get().source(),ownOld.get().destination(),
                new Vector3d(player.xOld,player.yOld,player.zOld),player.getEyeHeight()).add(endpointShift);
        PortalTransform.YawPitch rotation=PortalTransform.mapViewAcross(
                src,dst,player.getYRot(),player.getXRot(),player.getYRot());
        float yaw=rotation.yaw(),pitch=rotation.pitch();
        float headYaw=PortalTransform.mapViewAcross(src,dst,player.getYHeadRot(),player.getXRot(),
                player.getYHeadRot()).yaw();
        float bodyYaw=PortalTransform.mapViewAcross(src,dst,player.yBodyRot,0.0F,player.yBodyRot).yaw();
        var previousRotation=PortalTransform.mapViewAcross(src,dst,player.yRotO,player.xRotO,yaw);
        float previousHeadYaw=PortalTransform.mapViewAcross(src,dst,player.yHeadRotO,player.xRotO,headYaw).yaw();
        float previousBodyYaw=PortalTransform.mapViewAcross(src,dst,player.yBodyRotO,0.0F,bodyYaw).yaw();
        var confirmation=predictionHandshake.onClientConfirmation(player.getUUID(),payload.sequence(),payload.linkId(),payload.sideA(),now);
        if(confirmation!=PortalPredictionHandshake.Confirmation.ACCEPTED)
            return rejectSweep(player,payload,session,Reason.REPLAY,now,false);
        pendingWitnesses.remove(player.getUUID());
        softTeleportSweep(player,exit,velocity,yaw,pitch,headYaw,bodyYaw,
                previousRotation.yaw(),previousRotation.pitch(),previousHeadYaw,previousBodyYaw,renderOld,entityOld);
        com.aeroportal.compat.SableCompat.clearPlotPosition(player);
        refreshSampleAfterTeleport(player.getUUID(),link,payload.sideA(),exit,now);
        recordCooldown(player,dst,exitSign,now);
        com.aeroportal.net.FramePulse.send(player.serverLevel().getServer(), link);
        playTeleportFeedback(player.serverLevel(),exit);
        PortalPredictionResultPayload accepted=sweepResult(player,payload,Status.ACCEPTED,Reason.NONE,
                new Vector3d(exit).sub(payload.claimedExit()),-1);
        session.remember(payload,accepted,epoch,now,false);
        traceSweep("server.accepted",player,payload,Reason.NONE,"exit="+exit+" clearance="+clearance);
        return accepted;
    }

    private PortalPredictionResultPayload rejectSweep(ServerPlayer player,PortalPredictSweepPayload payload,
            PortalSweepSession session,Reason reason,long now,boolean recover) {
        int epoch=((ServerGamePacketListenerAccessor)player.connection).aeroportal$getAwaitingTeleport();
        cancelSweepWitness(player,now);
        int teleportId=recover?hardRecoverCurrent(player):-1;
        if(recover)epoch=teleportId;
        PortalPredictionResultPayload rejected=sweepResult(player,payload,Status.REJECTED,reason,new Vector3d(),teleportId);
        session.remember(payload,rejected,epoch,now,recover);
        traceSweep("server.rejected",player,payload,reason,player.position());
        return rejected;
    }

    private static PortalPredictionResultPayload sweepResult(ServerPlayer player,PortalPredictSweepPayload payload,
            Status status,Reason reason,Vector3d correction,int teleportId) {
        return new PortalPredictionResultPayload(payload.sequence(),player.level().dimension().location(),status,reason,correction,teleportId);
    }
    private static boolean finiteSweep(PortalPredictSweepPayload p) {
        return Double.isFinite(p.previousTime()) && Double.isFinite(p.currentTime()) && Double.isFinite(p.partialTick())
                && isFinite(p.previousFeet()) && isFinite(p.currentFeet()) && isFinite(p.mappingFeet())
                && isFinite(p.renderPreviousFeet()) && isFinite(p.entityPreviousFeet())
                && isFinite(p.intersectionLocal()) && isFinite(p.claimedExit());
    }
    private static Vector3d vector(Vec3 value) { return new Vector3d(value.x,value.y,value.z); }
    private static boolean canPlacePlayer(ServerPlayer player,Vector3d point) {
        return canPlacePlayer(player.serverLevel(), player, point);
    }
    private static boolean canPlacePlayer(ServerLevel level, ServerPlayer player, Vector3d point) {
        if(!isFinite(point))return false;
        BlockPos cell=BlockPos.containing(point.x,point.y,point.z);
        // 超远门对的目标区块平时不在内存里：按需加载一次再判净空，而不是"没加载就直接拒绝"。
        if(!level.hasChunkAt(cell) && !ensureChunkForPlacement(level,cell))return false;
        AABB box=player.getBoundingBox().move(point.x-player.getX(),point.y-player.getY(),point.z-player.getZ());
        return level.noCollision(player,box.deflate(1.0e-7));
    }

    /**
     * 有界加载一个落点区块：PORTAL 票据（300 tick 自动过期）+ 同步 FULL 加载。
     *
     * <p>票据等级 {@code 33 - 2 = 31}，即 entity-ticking，落点实体因此能正常参与 tick 与查询；
     * 300 tick 的过期时间保证即使这次穿门失败，也不会把远端区块永久钉在内存里。
     *
     * @return 加载后该位置是否真的可用；失败（超界/生成异常）返回 {@code false}，调用方按不可放置处理
     */
    /**
     * 落点加载票据的有效期（tick）。
     *
     * <p>用有界自定义票据而不是 {@code TicketType.PORTAL}（300 tick）：停服时
     * {@code MinecraftServer#stopServer} 会一直循环到 {@code distanceManager.hasTickets()} 为假，
     * 300 tick 的票据会把停服拖长十几秒。落地之后玩家的区块跟踪票据会接管，60 tick 足够。
     */
    private static final int PLACEMENT_TICKET_TICKS = 60;
    private static final TicketType<BlockPos> PLACEMENT_TICKET =
            TicketType.create("aeroportal_portal_placement", Comparator.comparingLong(BlockPos::asLong),
                    PLACEMENT_TICKET_TICKS);

    public static boolean ensureChunkForPlacement(ServerLevel level,BlockPos cell) {
        ChunkPos chunk=new ChunkPos(cell);
        level.getChunkSource().addRegionTicket(PLACEMENT_TICKET,chunk,2,cell);
        try {
            level.getChunk(chunk.x,chunk.z,net.minecraft.world.level.chunk.status.ChunkStatus.FULL,true);
        } catch(RuntimeException failure) {
            AeroPortals.LOGGER.warn("could not load destination chunk {} for a portal teleport",chunk,failure);
            return false;
        }
        return level.hasChunkAt(cell);
    }
    private static String describePlacementCollision(ServerPlayer player,Vector3d point) {
        AABB box=player.getBoundingBox().move(point.x-player.getX(),point.y-player.getY(),point.z-player.getZ()).deflate(1.0e-7);
        int blockCount=0;
        java.util.List<String> blocks=new java.util.ArrayList<>();
        for(var shape:player.serverLevel().getBlockCollisions(player,box)) {
            if(shape.isEmpty())continue;
            blockCount++;
            if(blocks.size()<4) {
                AABB bounds=shape.bounds();
                BlockPos cell=BlockPos.containing((bounds.minX+bounds.maxX)*.5,(bounds.minY+bounds.maxY)*.5,
                        (bounds.minZ+bounds.maxZ)*.5);
                blocks.add(cell+"="+player.serverLevel().getBlockState(cell)+" bounds="+bounds);
            }
        }
        return "box="+box+" blockShapes="+blockCount+" blocks="+blocks
                +" entityShapes="+player.serverLevel().getEntityCollisions(player,box).size();
    }

    private static int hardRecoverCurrent(ServerPlayer player) {
        // Only callers which have established no awaiting owner may enter here.
        com.aeroportal.compat.SableCompat.clearPlotPosition(player);
        player.connection.teleport(player.getX(),player.getY(),player.getZ(),player.getYRot(),player.getXRot());
        player.connection.resetPosition();
        player.serverLevel().getChunkSource().move(player);
        return ((ServerGamePacketListenerAccessor)player.connection).aeroportal$getAwaitingTeleport();
    }

    private static int hardRecoverToSafeSource(ServerPlayer player,Vector3d sourceFeet) {
        if(player.connection==null
                || ((ServerGamePacketListenerAccessor)player.connection).aeroportal$getAwaitingPositionFromClient()!=null
                || !canPlacePlayer(player,sourceFeet))return -1;
        com.aeroportal.compat.SableCompat.clearPlotPosition(player);
        player.connection.teleport(sourceFeet.x,sourceFeet.y,sourceFeet.z,player.getYRot(),player.getXRot());
        player.setDeltaMovement(Vec3.ZERO);
        player.connection.resetPosition();
        player.serverLevel().getChunkSource().move(player);
        return ((ServerGamePacketListenerAccessor)player.connection).aeroportal$getAwaitingTeleport();
    }
    private static void softTeleportSweep(ServerPlayer player,Vector3d exit,Vector3d velocity,float yaw,float pitch,
            float headYaw,float bodyYaw,float previousYaw,float previousPitch,float previousHeadYaw,float previousBodyYaw,
            Vector3d renderOld,Vector3d entityOld) {
        player.setPos(exit.x,exit.y,exit.z);
        player.setDeltaMovement(velocity.x,velocity.y,velocity.z);
        player.setYRot(yaw); player.setXRot(pitch); player.setYHeadRot(headYaw); player.setYBodyRot(bodyYaw);
        player.xo=renderOld.x; player.yo=renderOld.y; player.zo=renderOld.z;
        player.xOld=entityOld.x; player.yOld=entityOld.y; player.zOld=entityOld.z;
        player.yRotO=previousYaw; player.xRotO=previousPitch;
        player.yHeadRotO=previousHeadYaw; player.yBodyRotO=previousBodyYaw;
        player.connection.resetPosition();
        player.serverLevel().getChunkSource().move(player);
    }
    private static void traceSweep(String phase,ServerPlayer player,PortalPredictSweepPayload payload,Reason reason,Object result) {
        if(!PortalTraversalDiagnostics.enabled())return;
        ServerGamePacketListenerAccessor a=(ServerGamePacketListenerAccessor)player.connection;
        PortalTraversalDiagnostics.event(phase,payload.sequence(),reason,payload.linkId(),player.level().dimension().location(),
                "serverTick="+player.serverLevel().getGameTime(),
                "sampleTimes="+payload.previousTime()+" -> "+payload.currentTime(),
                "source="+payload.previousFeet()+" -> "+payload.currentFeet(),"hit="+payload.intersectionLocal(),
                "mapping="+payload.mappingFeet(),"claim="+payload.claimedExit(),result,
                "ownOld="+new Vec3(player.xo,player.yo,player.zo)+" / "+new Vec3(player.xOld,player.yOld,player.zOld),
                "alpha="+payload.partialTick(),"first="+new Vec3(a.aeroportal$getFirstGoodX(),a.aeroportal$getFirstGoodY(),a.aeroportal$getFirstGoodZ()),
                "last="+new Vec3(a.aeroportal$getLastGoodX(),a.aeroportal$getLastGoodY(),a.aeroportal$getLastGoodZ()),
                "awaiting="+a.aeroportal$getAwaitingPositionFromClient(),"id="+a.aeroportal$getAwaitingTeleport());
    }

    public void handleClientPrediction(ServerPlayer player, long sequence, UUID linkId, boolean sideA,
                                       Vector3d feetBefore, Vector3d claimedExit) {
        if (player.isRemoved() || player.isDeadOrDying() || player.isSleeping() || player.isPassenger()
                || CreateCompat.isTrainOrPassenger(player)
                || !isPredictionEligible(player.connection != null
                        && player.connection.hasChannel(PortalPredictTeleportPayload.TYPE),
                        player.isPassenger(), player.isSleeping(), player.isDeadOrDying())
                || ((ServerGamePacketListenerAccessor) player.connection).aeroportal$getAwaitingPositionFromClient() != null
                || sequence <= 0L || feetBefore == null || claimedExit == null
                || !isFinite(feetBefore) || !isFinite(claimedExit)) {
            return;
        }
        PortalLink link = links.get(linkId).orElse(null);
        if (link == null) {
            return;
        }
        ResourceKey<Level> fromDim = sideA ? link.dimA() : link.dimB();
        ResourceKey<Level> toDim = sideA ? link.dimB() : link.dimA();
        if (!fromDim.equals(player.level().dimension())) {
            return;
        }
        ServerLevel level = player.server.getLevel(fromDim);
        if (level == null) {
            return;
        }
        Optional<PortalGeometry> sourceGeometry = (sideA ? link.a() : link.b())
                .resolveOrEmpty(links.frameProvider());
        if (sourceGeometry.isEmpty()) {
            return;
        }
        PortalGeometry src = sourceGeometry.get();
        long now = level.getGameTime();
        Vector3d srcLocal = src.toLocal(feetBefore);
        boolean insideAperture = PortalCrossingDetector.isInsidePlayerAperture(
                src, srcLocal, player.getBbWidth(), player.getBbHeight());
        boolean blocked = cooldown.isOnCooldown(player.getUUID(), now)
                || cooldown.isBlockedByExitHysteresis(player.getUUID(), src, feetBefore, now);
        if (!fromDim.equals(toDim)) {
            return;
        }
        Optional<PortalGeometry> destinationGeometry = (sideA ? link.b() : link.a())
                .resolveOrEmpty(links.frameProvider());
        if (destinationGeometry.isEmpty()) {
            return;
        }
        PortalGeometry dst = destinationGeometry.get();
        Vec3 current = player.position();
        // 与 teleport()/handleClientSweep/recoverExpiredWitness 同一套判据：混合门对要阻尼，
        // 出口侧要按穿越方向定。V2 协议此前各用了未阻尼的 mapRelativeVelocity 与旧点判定
        // exitSign，是四条传送入口里另一处会把玩家误判送到目标竖门背面的路径。
        Vector3d mappedVelocity = PortalTransform.mapRelativeVelocityForCrossing(src, dst,
                new Vector3d(player.getDeltaMovement().x, player.getDeltaMovement().y,
                        player.getDeltaMovement().z));
        double exitSign = PortalTransform.exitSignForCrossing(src, dst, feetBefore, mappedVelocity);
        Vector3d expectedExit = PortalTransform.mapPlayerFeetViaEye(src,dst,feetBefore,player.getEyeHeight());
        var snappedExpectedExit=PortalExitPlacement.fitOrSnapPlayerFeetToAperture(dst,expectedExit,
                player.getBbWidth(),player.getBbHeight(),PortalExitPlacement.DEFAULT_BOTTOM_SNAP_TOLERANCE);
        if(snappedExpectedExit.isEmpty()) return;
        expectedExit=snappedExpectedExit.get();
        double playerDistance = current.distanceTo(new Vec3(feetBefore.x, feetBefore.y, feetBefore.z));
        double distanceToPredictedExit = current.distanceTo(new Vec3(expectedExit.x, expectedExit.y, expectedExit.z));
        boolean accepted = shouldAcceptPrediction(true, playerDistance,
                Math.abs(src.signedDistance(feetBefore)), insideAperture, blocked, distanceToPredictedExit)
                && claimedExit.distance(new Vector3d(expectedExit)) <= PREDICTION_MAX_CLAIMED_EXIT_ERROR;
        if(teleportDebugEnabled()) AeroPortals.LOGGER.info("[teleport-debug] v2-claim player={} link={} sideA={} source={} local={} playerDistance={} portalDistance={} sourceFit={} targetFit={} blocked={} exitDistance={} claimError={} accepted={}",
                player.getUUID(),linkId,sideA,feetBefore,srcLocal,playerDistance,Math.abs(src.signedDistance(feetBefore)),
                insideAperture,true,blocked,distanceToPredictedExit,claimedExit.distance(new Vector3d(expectedExit)),accepted);
        if (!accepted) {
            return;
        }
        // Sequence/door idempotence is updated only after all geometric and cooldown checks pass.
        expireWitnesses(player.server);
        if (predictionHandshake.onClientConfirmation(player.getUUID(), sequence, linkId, sideA, now)
                != PortalPredictionHandshake.Confirmation.ACCEPTED) {
            return;
        }
        Vector3d exit = teleport(level, player, src, dst, toDim, now, feetBefore, true);
        if(teleportDebugEnabled()) AeroPortals.LOGGER.info("[teleport-debug] v2-result player={} exit={} current={}",player.getUUID(),exit,player.position());
        if (exit != null) {
            pendingWitnesses.remove(player.getUUID());
            // 客户端已经先把自己挪到了门后；服务端这里必须立刻把采样对齐到出口落点，
            // 否则下一 tick 会拿"穿门前旧样本 -> 门后新位置"这段预测位移当成物理过面，
            // 再触发一次 B -> A 把玩家甩回入口门后方。
            com.aeroportal.net.FramePulse.send(level.getServer(), link);
            refreshSampleAfterTeleport(player.getUUID(), link, sideA, exit, now);
        }
    }

    public static boolean isPredictionEligible(boolean channelSupported, boolean passenger,
                                                boolean sleeping, boolean deadOrDying) {
        return channelSupported && !passenger && !sleeping && !deadOrDying;
    }

    private static boolean isFinite(Vector3d value) {
        return Double.isFinite(value.x) && Double.isFinite(value.y) && Double.isFinite(value.z);
    }

    public static boolean shouldAcceptPrediction(boolean sameDimension, double playerDistance,
                                                 double portalDistance, boolean onCooldown) {
        return shouldAcceptPrediction(sameDimension, playerDistance, portalDistance, true, onCooldown);
    }

    /**
     * 预测确认的准入判定（纯函数，供单测直接打真值表）。
     *
     * <p>抽成 static 的理由与 {@link #isCrossDimensionAllowed} 相同：真正的传送路径需要
     * {@code ServerLevel} / {@code ServerPlayer}，纯 JUnit 里造不出来，而"什么样的上报可以接受"
     * 恰恰是最该被钉住的一条规则。
     *
     * @param sameDimension  两侧是否同维度（跨维度不走预测）
     * @param playerDistance 上报源点与玩家当前位置的距离
     * @param portalDistance 上报源点到门平面的距离
     * @param insideAperture 上报源点是否严格落在源门有效内孔 {@code [0, width] × [0, height]} 内
     * @param onCooldown     该玩家是否还在冷却期或出口滞回锁定中
     */
    public static boolean shouldAcceptPrediction(boolean sameDimension, double playerDistance,
                                                 double portalDistance, boolean insideAperture,
                                                 boolean onCooldown) {
        return shouldAcceptPrediction(sameDimension, playerDistance, portalDistance, insideAperture,
                onCooldown, Double.NaN);
    }

    /**
     * 预测确认的准入判定（含"客户端已经落到出口"这一分支）。
     *
     * <p><b>为什么需要 {@code distanceToPredictedExit}：</b>高速飞行时客户端的移动包可能先于
     * 确认包抵达，服务端看到的玩家位置已经在门 B 附近——此时它离上报的源点（门 A 前）可能有
     * 五十多格。只按"离源点不能太远"判定就会把一次合法的高速穿门拒掉，随后把玩家拉回门 A 后方，
     * 也就是橡皮筋。只要玩家要么还在源点附近、要么已经落在预期出口附近，都应当接受。
     *
     * @param distanceToPredictedExit 玩家当前位置到"按源点算出的出口落点"的距离；未知传 {@code NaN}
     */
    public static boolean shouldAcceptPrediction(boolean sameDimension, double playerDistance,
                                                 double portalDistance, boolean insideAperture,
                                                 boolean onCooldown, double distanceToPredictedExit) {
        if (!sameDimension || !insideAperture || onCooldown) {
            return false;
        }
        if (!Double.isFinite(playerDistance) || !Double.isFinite(portalDistance)) {
            return false;
        }
        boolean nearSource = playerDistance <= PREDICTION_MAX_PLAYER_DISTANCE;
        boolean alreadyAtExit = Double.isFinite(distanceToPredictedExit)
                && distanceToPredictedExit <= PREDICTION_MAX_PLAYER_DISTANCE;
        return (nearSource || alreadyAtExit) && portalDistance <= PREDICTION_MAX_PORTAL_DISTANCE;
    }

    /**
     * 跨维度放行判定。
     *
     * <p>抽成 public static 纯函数是刻意的：真正的传送路径要 MinecraftServer / ServerLevel，
     * 纯 JUnit 里构造不出来，而"同维度永远放行、跨维度看开关"这条规则恰恰是最该被钉住的行为。
     * 把规则与 Minecraft 世界状态解耦后，{@code CrossDimensionGateTest} 可以直接打真值表。
     */
    public static boolean isCrossDimensionAllowed(boolean configEnabled, boolean sameDimension) {
        // 同维度不受开关影响：关掉跨维度只应影响"两侧不同维度"的门，
        // 否则船载门在同维度内也会失灵，那属于功能被误杀而不是被禁用。
        return sameDimension || configEnabled;
    }

    /**
     * 读跨维度开关。
     *
     * <p>配置尚未加载时按默认值 true 处理：本键默认就是放行，而在配置加载完成前的早期 tick 里
     * {@code get()} 会抛 IllegalStateException；为一次读配置把整条传送服务打挂不值得。
     */
    private static boolean crossDimensionEnabled() {
        try {
            return AeroPortalsConfig.ENABLE_CROSS_DIMENSION.get();
        } catch (IllegalStateException configNotLoadedYet) {
            return true;
        }
    }

    /** 跨维度被拒的提示：只写一次，见 {@link #crossDimensionDeniedLogged}。 */
    private void notifyCrossDimensionDenied(PortalLink link, ResourceKey<Level> destinationDim) {
        if (crossDimensionDeniedLogged) {
            return;
        }
        crossDimensionDeniedLogged = true;
        AeroPortals.LOGGER.warn(
                "refused cross-dimension teleport through portal {} (destination {}): "
                        + "aeroportal.enableCrossDimension=false, same-dimension portals still work. "
                        + "This is logged once per server run.",
                link.id(), destinationDim.location());
    }

    /**
     * 把「穿越点脚位」映射到目标门洞并吸附到可站立高度。
     *
     * <p><b>为什么需要两条路径：</b>{@link PortalTransform#mapPlayerFeetViaEye} 是眼位连续性契约，
     * 水平↔竖直门对下 {@code R(up)} 与世界 up 不共线，脚位会被压到目标门洞外约 {@code 2·eyeHeight}
     * （=3.24 格）。混合朝向门对时再用脚位刚体映射 {@link PortalTransform#mapPosition} 兜底，
     * 落点才回到门洞内。墙↔墙、地板↔地板永远走第一条分支，行为逐位不变。
     *
     * <p><b>为什么必须抽出来共用：</b>权威传送与 witness 超时恢复原本各写一份，语义还不一致
     * （前者眼位锚定 + 刚体兜底，后者只有刚体）。两份各说各话正是"同一次穿越、两条落点"的来源，
     * 所以这里只留一份实现，两个调用点都打它。
     */
    public static Optional<Vector3d> snapCrossFeetToDestination(PortalGeometry src, PortalGeometry dst,
            Vector3d sourceCrossFeet, double eyeHeight, double width, double height) {
        Vector3d eyeAnchored = PortalTransform.mapPlayerFeetViaEye(src, dst, sourceCrossFeet, eyeHeight);
        Optional<Vector3d> snapped = PortalExitPlacement.fitOrSnapPlayerFeetToAperture(dst, eyeAnchored,
                width, height, PortalExitPlacement.DEFAULT_BOTTOM_SNAP_TOLERANCE);
        if (snapped.isPresent()) {
            return snapped;
        }
        Vector3d rigid = isMixedDoorPair(src, dst)
                ? PortalTransform.mapPosition(src, dst, sourceCrossFeet) : eyeAnchored;
        snapped = PortalExitPlacement.fitOrSnapPlayerFeetToAperture(dst, rigid,
                width, height, PortalExitPlacement.DEFAULT_BOTTOM_SNAP_TOLERANCE);
        if (snapped.isPresent()) {
            return snapped;
        }
        // 第三步：横向内缩。孔径归属是"有重叠"语义，擦边穿越合法，落点必须能横向收进门洞。
        return PortalExitPlacement.fitOrSnapPlayerFeetToAperture(dst,
                PortalExitPlacement.fitPlayerFeetIntoApertureWidth(dst, rigid, width, height),
                width, height, PortalExitPlacement.DEFAULT_BOTTOM_SNAP_TOLERANCE);
    }

    /**
     * 把「已映射到目标侧」的脚位收进目标孔径：纵向底缘吸附 + 横向内缩。
     *
     * <p>客户端预测链路手里的落点本来就是映射后的值（{@code PortalEndpointMapping.map} 的
     * {@code current()}），所以它直接打这里，与服务端权威传送得到逐位相同的落点。
     */
    public static Optional<Vector3d> fitMappedFeetToDestination(PortalGeometry dst, Vector3d mappedFeet,
            double width, double height) {
        return PortalExitPlacement.snapPlayerFeetToBottomEdge(dst, mappedFeet, width, height,
                        PortalExitPlacement.DEFAULT_BOTTOM_SNAP_TOLERANCE)
                .map(feet -> PortalExitPlacement.fitPlayerFeetIntoApertureWidth(dst, feet, width, height));
    }

    /**
     * {@link #snapCrossFeetToDestination} 的「当前脚位」版本：只做底缘吸附，不做整只装入判定。
     *
     * <p>当前脚位可能已经斜向越出孔径（掉落一帧就冲出去了），要求整只装进去会把合法落点判死；
     * 最终能否站人仍由世界碰撞校验（{@link PortalExitPlacement#resolveMapped}）裁决。
     */
    public static Optional<Vector3d> snapMappedFeetToDestination(PortalGeometry src, PortalGeometry dst,
            Vector3d sourceFeet, double eyeHeight, double width, double height) {
        Vector3d eyeAnchored = PortalTransform.mapPlayerFeetViaEye(src, dst, sourceFeet, eyeHeight);
        Optional<Vector3d> snapped = fitMappedFeetToDestination(dst, eyeAnchored, width, height);
        if (snapped.isPresent() || !isMixedDoorPair(src, dst)) {
            return snapped;
        }
        return fitMappedFeetToDestination(dst, PortalTransform.mapPosition(src, dst, sourceFeet), width, height);
    }

    private static boolean isMixedDoorPair(PortalGeometry src, PortalGeometry dst) {
        return PortalCrossingDetector.isHorizontalDoor(src) != PortalCrossingDetector.isHorizontalDoor(dst);
    }

    private Vector3d teleport(ServerLevel level, Entity entity, PortalGeometry src, PortalGeometry dst,
                              ResourceKey<Level> destinationDim, long gameTime) {
        return teleport(level, entity, src, dst, destinationDim, gameTime,
                new Vector3d(entity.getX(), entity.getY(), entity.getZ()));
    }

    /**
     * 带显式源点的传送：客户端预测路径专用。
     *
     * <p><b>为什么必须能指定源点：</b>预测链路里客户端<b>先</b>把自己挪到了门后，服务端手里的
     * 玩家坐标还是"穿门前"的旧值，两者差着一次传送的距离。若这里仍用
     * {@code entity.getX/Y/Z} 去映射，算出来的落点就和客户端本地预测不一样，
     * 玩家会先看到自己到了正确位置、然后被服务端拉回一个门宽——正是要消除的那种"传送感"。
     *
     * <p>用客户端上报的源点并不放宽信任边界：{@code handleClientPrediction} 已经把
     * "源点必须贴着这扇门、且与玩家当前位置相距不远"验过了，客户端能决定的只有
     * "从门平面上哪一点穿过"，而这一点本来就由它自己决定。
     */
    /** @return 传送后的世界落点；未执行（目标维度缺失等）时为 {@code null} */
    /**
     * 是否走"静默落位"（不下发 {@code ClientboundPlayerPositionPacket}）。
     *
     * <p>客户端预测过门时它<b>已经</b>把自己挪到了出口，服务端只需要把权威位置对齐到同一落点。
     * 若此时仍走 {@code ServerPlayer#teleportTo} → {@code connection.teleport}，原版会发一个位置重置包
     * 并把 {@code awaitingPositionFromClient} 置位：客户端插值被清零、期间移动包被丢弃，
     * 表现就是过门瞬间卡一下。静默落位只写服务端状态，客户端的插值增量因此保持连续。
     */
    public static boolean shouldUseSoftTeleport(boolean clientPredicted, boolean sameDimension,
                                                boolean serverPlayer) {
        return clientPredicted && sameDimension && serverPlayer;
    }

    /**
     * 静默落位：只更新服务端权威状态，不发位置重置包。
     *
     * <p>同时把"上一 tick 位置"写成<b>映射后的上一 tick 位置</b>，让插值区间两端都落在门后，
     * 其他客户端看到的也是同一幅位移，不会出现一条横跨两扇门的长拖影。
     */
    private static void softTeleport(ServerPlayer player, Vector3d pos, Vector3d vel,
                                     float yaw, float pitch, float headYaw, float bodyYaw,
                                     float previousYaw, float previousPitch, float previousHeadYaw, float previousBodyYaw,
                                     Vector3d mappedPrevious) {
        player.setPos(pos.x, pos.y, pos.z);
        player.setDeltaMovement(vel.x, vel.y, vel.z);
        player.setYRot(yaw);
        player.setXRot(pitch);
        player.setYHeadRot(headYaw);
        player.setYBodyRot(bodyYaw);
        player.xo = mappedPrevious.x;
        player.yo = mappedPrevious.y;
        player.zo = mappedPrevious.z;
        player.xOld = mappedPrevious.x;
        player.yOld = mappedPrevious.y;
        player.zOld = mappedPrevious.z;
        player.yRotO = previousYaw;
        player.xRotO = previousPitch;
        player.yHeadRotO = previousHeadYaw;
        player.yBodyRotO = previousBodyYaw;
        // Vanilla resets only movement validation bases here; this does not clear awaitingPositionFromClient.
        player.connection.resetPosition();
        // 刻意不调用 connection.teleport(...)：它才是"卡一下"的来源。
    }

    private Vector3d teleport(ServerLevel level, Entity entity, PortalGeometry src, PortalGeometry dst,
                              ResourceKey<Level> destinationDim, long gameTime, Vector3d sourcePos) {
        return teleport(level, entity, src, dst, destinationDim, gameTime, sourcePos, false, null);
    }

    private Vector3d teleport(ServerLevel level, Entity entity, PortalGeometry src, PortalGeometry dst,
                              ResourceKey<Level> destinationDim, long gameTime, Vector3d sourcePos,
                              boolean clientPredicted) {
        return teleport(level,entity,src,dst,destinationDim,gameTime,sourcePos,clientPredicted,null);
    }

    private Vector3d teleport(ServerLevel level, Entity entity, PortalGeometry src, PortalGeometry dst,
                              ResourceKey<Level> destinationDim, long gameTime, Vector3d sourcePos,
                              boolean clientPredicted, Vector3d crossingPoint) {
        return teleport(level, entity, src, dst, destinationDim, gameTime, sourcePos, clientPredicted,
                crossingPoint, null);
    }

    /**
     * @param incidentVelocity 入射速度（每 tick 格，源侧参考系）。{@code null} 时退回
     *        {@code entity.getDeltaMovement()}。调用方应当传"由采样位置差推导"的值：
     *        {@code getDeltaMovement()} 在穿越那一 tick 可能已经被原版落地逻辑清零
     *        （{@code Block#updateEntityAfterFallOn} 把 y 乘 0），用它算出口速度会让
     *        "向下落穿 → 竖门水平冲出"这条设计意图整个落空。
     */
    private Vector3d teleport(ServerLevel level, Entity entity, PortalGeometry src, PortalGeometry dst,
                              ResourceKey<Level> destinationDim, long gameTime, Vector3d sourcePos,
                              boolean clientPredicted, Vector3d crossingPoint, Vector3d incidentVelocity) {
        return teleport(level, entity, src, dst, destinationDim, gameTime, sourcePos, clientPredicted,
                crossingPoint, incidentVelocity, null);
    }

    /** A standing train rider crosses at Create's track pivot, with feet relative to the exit carriage. */
    public boolean transferStandingRider(ServerPlayer player, PortalLink link, Vec3 deckPosition) {
        ServerLevel level = player.serverLevel();
        if (!level.dimension().equals(link.dimA()) || player.isPassenger()
                || player.isChangingDimension() || player.isRemoved() || player.isDeadOrDying()) {
            return false;
        }
        PortalGeometry src = link.a().resolve(links.frameProvider());
        PortalGeometry dst = link.b().resolve(links.frameProvider());
        long now = level.getServer().overworld().getGameTime();
        return teleport(level, player, src, dst, link.dimB(), now, vector(player.position()), false,
                null, new Vector3d(), vector(deckPosition)) != null;
    }

    private Vector3d teleport(ServerLevel level, Entity entity, PortalGeometry src, PortalGeometry dst,
                              ResourceKey<Level> destinationDim, long gameTime, Vector3d sourcePos,
                              boolean clientPredicted, Vector3d crossingPoint, Vector3d incidentVelocity,
                              Vector3d deckPosition) {
        Vector3d pos = new Vector3d(sourcePos);

        // 速度用**相对语义**：getDeltaMovement() 在 Sable 载具上只含实体自身运动，
        // **不含船速**（Sable 靠每 tick 改写位置携带实体，全 jar 没有任何路径把船速写进 dm）。
        // 若按"世界速度"处理并扣掉源侧参考系速度，就会扣掉一个本来不存在的量，
        // 表现为：目标门静止时人以约一倍船速被**反向射出**；同船异基底几何时被弹到 3 倍船速。
        // 正确语义：相对源门的运动被刚体旋转到目标门，过门后相对目标门保持同样的相对运动。
        //   d' = R · d        （推导：w = d + v_src；w' = R·(w − v_src) + v_dst = R·d + v_dst；d' = w' − v_dst = R·d）
        Vec3 delta = entity.getDeltaMovement();
        // 入射速度优先取采样位置差（与穿越判据同源）。**只对 ServerPlayer 生效**：
        // 原版落地逻辑（Block#updateEntityAfterFallOn 把 y 乘 0）清零 vy 是玩家侧的实际缺陷；
        // 物品/其它实体沿用 deltaMovement 的既有语义（testVelocityMagnitudePreservedForStaticPortal
        // 把"穿门前后速度模长不变"钉在实体侧，采样抖动会把静止实体的残差算成入射速度）。
        Vector3d incident = (incidentVelocity != null && entity instanceof ServerPlayer)
                ? new Vector3d(incidentVelocity)
                : new Vector3d(delta.x, delta.y, delta.z);
        Vector3d newVel = PortalTransform.mapRelativeVelocityForCrossing(src, dst, incident);
        // 出口侧按穿越方向定：水平地板门的穿越是脚位锚定的，点判定会把"正面进"误判成"背面进"。
        double exitSign = PortalTransform.exitSignForCrossing(src, dst, pos, newVel);
        ServerLevel target = level.getServer().getLevel(destinationDim);
        if (target == null) {
            return null;
        }
        Vector3d newPos;
        if (deckPosition != null && entity instanceof ServerPlayer rider) {
            if (!canPlacePlayer(target, rider, deckPosition)) {
                return null;
            }
            newPos = deckPosition;
            exitSign = Math.copySign(1.0, dst.signedDistance(deckPosition));
        } else if (entity instanceof ServerPlayer player) {
            // 水平↔竖直门对的"眼位锚定"会把脚位压到门洞之外（竖直偏移≈2·eyeHeight）：
            // 先按原语义试一次，失败再退回脚位刚体映射。墙↔墙与地板↔地板永远走第一条分支，行为不变。
            // 两条吸附都在 {@link #snapCrossFeetToDestination}/{@link #snapMappedFeetToDestination}
            // 里，与 witness 超时恢复共用同一份实现。
            Vector3d sourceCrossFeet = crossingPoint != null ? crossingPoint : pos;
            var snappedCrossFeet = snapCrossFeetToDestination(src, dst, sourceCrossFeet,
                    player.getEyeHeight(), player.getBbWidth(), player.getBbHeight());
            var snappedMappedFeet = snapMappedFeetToDestination(src, dst, pos,
                    player.getEyeHeight(), player.getBbWidth(), player.getBbHeight());
            if(snappedCrossFeet.isEmpty() || snappedMappedFeet.isEmpty()) return null;
            Vector3d mappedFeet=snappedMappedFeet.get();
            BlockPos mappedCell = BlockPos.containing(mappedFeet.x, mappedFeet.y, mappedFeet.z);
            if (!target.hasChunkAt(mappedCell) && !ensureChunkForPlacement(target, mappedCell)) {
                return null;
            }
            // 两侧兜底：约定侧被方块挡住时退到对侧，而不是把"已经穿过去了"判成"什么都没发生"。
            var placed = PortalExitPlacement.resolveCrossingEitherSide(src,dst,mappedFeet,exitSign,
                    player.getBbWidth(),player.getBbHeight(), Math.hypot(newVel.x, newVel.z),
                    point -> canPlacePlayer(target, player, point));
            if (placed.isEmpty()) {
                if(teleportDebugEnabled()) AeroPortals.LOGGER.info("[teleport-debug] player-placement-failed player={} target={} raw={} chunkLoaded={} {}",
                        player.getUUID(),destinationDim,mappedFeet,target.hasChunkAt(mappedCell),describePlacementCollision(player,mappedFeet));
                return null;
            }
            newPos = placed.get();
        } else {
            newPos = PortalTransform.mapExitPosition(
                    src, dst, pos, exitSign, PortalTransform.DEFAULT_EXIT_CLEARANCE,
                    entity.getBbWidth(), entity.getBbHeight());
        }

        // 孤儿乘客兜底：正常情况下列表里根本不会有"载具在范围内的乘客"（循环开头已经跳过），
        // 能走到这里的乘客说明它的载具不在本门附近——那就不存在"被载具带走"这回事，
        // 必须先下船，否则会带着一个留在原地的载具关系穿门。
        if (entity.getVehicle() != null) {
            entity.stopRiding();
        }

        // 速度诊断：默认关闭，-Daeroportal.velocityDebug=true 时才打一行。
        // 没有它的话「过门后速度对不对」只能靠肉眼看，而船载场景根本看不出来。
        // 注意这里服务端不知道两侧参考系速度（传送已改成相对语义、不再读它们），
        // 所以 src_v/dst_v 传 NONE，只记实体侧的量。
        if (com.aeroportal.gametest.VelocityDiagnostics.enabled()) {
            com.aeroportal.gametest.VelocityDiagnostics.log(new com.aeroportal.gametest.VelocityDiagnostics.Crossing(
                    entity.getUUID(),
                    level.dimension().location().toString(),
                    destinationDim.location().toString(),
                    pos,
                    new Vector3d(delta.x, delta.y, delta.z),
                    // 传送已改成相对语义、不再读参考系速度，所以这两格恒为零。
                    // Source 标 WORLD 表示"按定义为零"，不是"降级失败"。
                    new Vector3d(),
                    new Vector3d(),
                    newPos,
                    newVel,
                    com.aeroportal.gametest.VelocityDiagnostics.Source.WORLD,
                    com.aeroportal.gametest.VelocityDiagnostics.Source.WORLD));
        }

        PortalTransform.YawPitch rotation = PortalTransform.mapViewAcross(
                src, dst, entity.getYRot(), entity.getXRot(), entity.getYRot());
        float yaw = rotation.yaw();
        float pitch = rotation.pitch();
        float headYaw = entity instanceof LivingEntity living
                ? PortalTransform.mapViewAcross(src, dst, living.getYHeadRot(), entity.getXRot(), living.getYHeadRot()).yaw()
                : yaw;
        float bodyYaw = entity instanceof LivingEntity living
                ? PortalTransform.mapViewAcross(src, dst, living.yBodyRot, 0.0F, living.yBodyRot).yaw()
                : yaw;
        PortalTransform.YawPitch previousRotation = PortalTransform.mapViewAcross(
                src, dst, entity.yRotO, entity.xRotO, yaw);
        float previousHeadYaw = entity instanceof LivingEntity living
                ? PortalTransform.mapViewAcross(src, dst, living.yHeadRotO, entity.xRotO, headYaw).yaw()
                : previousRotation.yaw();
        float previousBodyYaw = entity instanceof LivingEntity living
                ? PortalTransform.mapViewAcross(src, dst, living.yBodyRotO, 0.0F, bodyYaw).yaw()
                : previousRotation.yaw();

        BlockPos anchor = BlockPos.containing(newPos.x, newPos.y, newPos.z);
        if (destinationDim.equals(level.dimension())) {
            // 同维度远距离传送同样给落点区块挂 PORTAL 票据，确保跨区块落地的实体保持 ENTITY_TICKING。
            // 超远门对的目标区块可能整片未加载：先按需加载，否则 teleportTo 会先落进未生成的地形里。
            ensureChunkForPlacement(level, anchor);
            // 客户端已经预测到同一落点时走静默落位：不重置插值、不丢移动包。
            // 只有当服务端算出的落点与客户端当前位置足够接近时才这么做——否则仍用
            // teleportTo 下发权威位置，让客户端被纠正，避免两边长期错位。
            boolean soft = shouldUseSoftTeleport(clientPredicted, true, entity instanceof ServerPlayer);
            if (soft) {
                softTeleport((ServerPlayer) entity, newPos, newVel, yaw, pitch, headYaw, bodyYaw,
                        previousRotation.yaw(), previousRotation.pitch(), previousHeadYaw, previousBodyYaw,
                        PortalTransform.mapPlayerFeetViaEye(src, dst, sourcePos, ((ServerPlayer) entity).getEyeHeight()));
            } else {
                entity.teleportTo(newPos.x, newPos.y, newPos.z);
                entity.setDeltaMovement(newVel.x, newVel.y, newVel.z);
                entity.setYRot(yaw);
                entity.setXRot(pitch);
                entity.yRotO = previousRotation.yaw();
                entity.xRotO = previousRotation.pitch();
                if (entity instanceof LivingEntity living) {
                    living.setYHeadRot(headYaw);
                    living.setYBodyRot(bodyYaw);
                    living.yHeadRotO = previousHeadYaw;
                    living.yBodyRotO = previousBodyYaw;
                }
            }
            // Sable 可能在这个实体上记着"我在哪艘船的 plot 坐标"；同维度传送后它仍指向旧船，
            // 下一 tick 的 updateSubLevelPosition 会把实体重投影回去（表现为过门后闪回）。
            com.aeroportal.compat.SableCompat.clearPlotPosition(entity);
            clearSamplesFor(entity.getUUID());
            recordCooldown(entity, dst, exitSign, gameTime);
            playTeleportFeedback(level, newPos);
            return newPos;
        }

        target.getChunkSource().addRegionTicket(TicketType.PORTAL, new ChunkPos(anchor), 3, anchor);
        // 在切维数据包发出前先激活客户端抑制窗口，保证 SuppressLoading 包先于 Respawn 包抵达
        notifySuppressLoading(entity);
        Entity moved = entity.changeDimension(new DimensionTransition(target,
                new Vec3(newPos.x, newPos.y, newPos.z),
                new Vec3(newVel.x, newVel.y, newVel.z),
                yaw, pitch, DimensionTransition.DO_NOTHING));
        // changeDimension 在实体无法迁移时返回 null（例如实体已被移除/该维度拒绝），
        // 那种情况不能给反馈——否则玩家会听到"传过去了"的声音却还在原地。
        if (moved != null) {
            if (moved instanceof LivingEntity living) {
                living.setYHeadRot(headYaw);
                living.setYBodyRot(bodyYaw);
                living.yHeadRotO = previousHeadYaw;
                living.yBodyRotO = previousBodyYaw;
            }
            moved.yRotO = previousRotation.yaw();
            moved.xRotO = previousRotation.pitch();
            // 跨维度天然安全（新维度查不到旧船的 plot），但清一下更稳：
            // 万一 changeDimension 保留了实体的 Sable 扩展状态，也不会被拉回。
            com.aeroportal.compat.SableCompat.clearPlotPosition(moved);
            clearSamplesFor(moved.getUUID());
            recordCooldown(moved, dst, exitSign, gameTime);
            if (!moved.getUUID().equals(entity.getUUID())) {
                cooldown.record(entity.getUUID(), gameTime);
                cooldown.recordExit(entity.getUUID(), dst, exitSign, gameTime);
            }
            playTeleportFeedback(target, newPos);
        }
        clearSamplesFor(entity.getUUID());
        return moved != null ? newPos : null;
    }

    /**
     * 传送成功后的音效与粒子反馈。
     *
     * <p>全部走服务端 API，不新增客户端类、也不发自定义 S2C 包：{@code Level#playSound} 在
     * {@code ServerLevel} 上会被 {@code playSeededSound} 广播给附近玩家，
     * {@code ServerLevel#sendParticles} 同样按玩家可见范围下发。既然原版这两条通道已经覆盖了
     * "谁该听到/看到"，再加一层网络包只会多一个注册点——而注册面（AeroPortalsNetwork）
     * 属于并发改动的热点，碰它换不来任何表现上的收益。
     *
     * <p>坐标取实体的落点而非门原点：跨维度时实体已经被塞进目标维度，只有落点才和玩家
     * 实际出现的位置重合；船载门的门框位置每 tick 都在动，用门原点会让反馈漂在门外面。
     *
     * <p>只发一次：本方法仅在"确实执行了传送"的分支里调用（同维度 teleportTo 之后、
     * 跨维度 changeDimension 返回非 null 之后），不参与逐 tick 扫描，所以不会刷屏。
     */
    private static void playTeleportFeedback(ServerLevel level, Vector3d at) {
        // 默认**不播**传送音效：无缝传送门追求的是"走过去就过去了"，
        // 原版 PORTAL_TRAVEL 那声"嗡"会把空间穿越直接打回"用了传送道具"的观感。
        // 门框/过门紫色粒子已彻底移除，保持门洞与边框周围完全清澈无残留粒子。
        if (playTeleportSoundEnabled()) {
            level.playSound(null, at.x, at.y, at.z, SoundEvents.PORTAL_TRAVEL, SoundSource.PLAYERS,
                    FEEDBACK_VOLUME, FEEDBACK_PITCH);
        }
    }

    /**
     * 过门音效开关。
     *
     * <p>配置未加载时（GameTest、数据生成、早期 tick）返回 <b>false</b>：
     * 默认值就是静默，读不到配置也必须静默——这条路径的失败方向只能是"不响"。
     */
    public static boolean playTeleportSoundEnabled() {
        try {
            return AeroPortalsConfig.PLAY_TELEPORT_SOUND.get();
        } catch (IllegalStateException notLoadedYet) {
            return false;
        }
    }

    private static void notifySuppressLoading(Entity entity) {
        if (entity instanceof ServerPlayer serverPlayer) {
            AeroPortalsNetwork.sendSuppressLoading(serverPlayer, LoadingScreenSuppression.DEFAULT_DURATION_TICKS);
            return;
        }
        // 骑乘载具穿门时由载具递归切维，需要顺带通知车上的玩家乘客
        for (Entity passenger : entity.getIndirectPassengers()) {
            if (passenger instanceof ServerPlayer serverPlayer) {
                AeroPortalsNetwork.sendSuppressLoading(serverPlayer, LoadingScreenSuppression.DEFAULT_DURATION_TICKS);
            }
        }
    }

    private void clearSamplesFor(UUID entityId) {
        if (samples.isEmpty()) {
            return;
        }
        samples.keySet().removeIf(key -> key.entityId().equals(entityId));
    }

    private void recordCooldown(Entity entity, PortalGeometry exitPortal, double exitSign, long gameTime) {
        cooldown.record(entity.getUUID(), gameTime);
        cooldown.recordExit(entity.getUUID(), exitPortal, exitSign, gameTime);
        exitReferences.put(entity.getUUID(),new ExitReference(exitPortal,exitSign>=0?1.0:-1.0,gameTime,entity.level().dimension()));
        // 载具带乘客穿门时顺带给所有乘客记录冷却与出口滞回，避免乘客在冷却期内下车立刻被吸回原门
        for (Entity passenger : entity.getIndirectPassengers()) {
            cooldown.record(passenger.getUUID(), gameTime);
            cooldown.recordExit(passenger.getUUID(), exitPortal, exitSign, gameTime);
            exitReferences.put(passenger.getUUID(),new ExitReference(exitPortal,exitSign>=0?1.0:-1.0,gameTime,entity.level().dimension()));
        }
    }

    private void prune(MinecraftServer server) {
        long now = server.overworld().getGameTime();
        Set<UUID> activeIds = new HashSet<>();
        for (PortalLink link : links.all()) {
            activeIds.add(link.id());
        }
        if (!samples.isEmpty()) {
            samples.entrySet().removeIf(e -> now - e.getValue().tick() > SAMPLE_MAX_AGE);
            samples.keySet().removeIf(k -> !activeIds.contains(k.linkId()));
        }
        if (cooldown.size() > 0) {
            cooldown.prune(now);
        }
        if (!exitReferences.isEmpty()) {
            exitReferences.values().removeIf(exit -> now-exit.tick()>TeleportCooldown.HYSTERESIS_MAX_TICKS);
        }
        poseHistory.retain(activeIds);
        if (!sweepSessions.isEmpty()) {
            sweepSessions.values().forEach(session->session.prune(now));
        }
        if (!consumedWitnesses.isEmpty()) {
            consumedWitnesses.entrySet().removeIf(e->now-e.getValue().consumedAt()>PortalPoseHistory.MAX_AGE_TICKS);
        }
        if (!preflightCancellations.isEmpty()) {
            preflightCancellations.entrySet().removeIf(e->now>e.getValue().expiresAt());
        }
    }

    private static AABB boundingBox(PortalGeometry g) {
        Vector3d n = g.normal();
        double minX = Double.MAX_VALUE, minY = Double.MAX_VALUE, minZ = Double.MAX_VALUE;
        double maxX = -Double.MAX_VALUE, maxY = -Double.MAX_VALUE, maxZ = -Double.MAX_VALUE;
        for (int i = 0; i < 4; i++) {
            double u = (i & 1) == 0 ? 0.0 : g.width();
            double v = (i & 2) == 0 ? 0.0 : g.height();
            Vector3d p = new Vector3d(g.origin())
                    .fma(u, g.axisW()).fma(v, g.axisH());
            minX = Math.min(minX, p.x); maxX = Math.max(maxX, p.x);
            minY = Math.min(minY, p.y); maxY = Math.max(maxY, p.y);
            minZ = Math.min(minZ, p.z); maxZ = Math.max(maxZ, p.z);
        }
        // 门是零厚度的，补一点厚度避免 AABB 退化
        return new AABB(minX, minY, minZ, maxX, maxY, maxZ).inflate(0.5);
    }
}
