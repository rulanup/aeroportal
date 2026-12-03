package com.aeroportal.teleport;

import com.aeroportal.AeroPortals;
import com.aeroportal.AeroPortalsNetwork;
import com.aeroportal.net.PortalPredictTeleportPayload;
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
import com.aeroportal.portal.PortalTransform;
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
    private final Map<SampleKey, Sample> samples = new HashMap<>();
    private final PortalPredictionHandshake predictionHandshake = new PortalPredictionHandshake();

    private record SampleKey(UUID entityId, UUID linkId, boolean sideA) {
    }

    private record Sample(Vector3d position, long tick) {
    }

    private static boolean teleportDebugEnabled() {
        return Boolean.getBoolean("aeroportal.teleportDebug");
    }

    /** 动态门姿态与实体位置必须来自相邻服务端 tick，避免 t-2 位置配 t-1 姿态。 */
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
     * <p>判据：当前点恰好落在门平面上、而上一样本明显在某一侧。此时不覆盖样本、只刷新 tick，
     * 于是下一 tick 仍从"已知的哪一侧"出发做跨面判定，既不会丢事件，也不会把平面点本身当成跨越。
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

    /**
     * 上一 tick 的参考系姿态，按「门 + 哪一侧」存。
     *
     * <p>为什么不能按 {@code FrameSpace} 存：同一条船上的两扇门共用同一个 space，
     * 同一 tick 内处理第二条时会读到刚写进去的当前姿态，差分退化成零而丢掉判定。
     */
    private final java.util.Map<FrameKey, Pose> lastFrame = new java.util.HashMap<>();

    /** 「哪扇门的哪一侧」——参考系姿态的快照键。 */
    private record FrameKey(java.util.UUID linkId, boolean sideA) {
    }

    @SubscribeEvent
    public void onServerTick(ServerTickEvent.Post event) {
        MinecraftServer server = event.getServer();
        Collection<PortalLink> allLinks = links.all();
        Map<UUID, Integer> pairCounts = new HashMap<>();
        for (PortalLink link : allLinks) {
            pairCounts.merge(link.pairId(), 1, Integer::sum);
        }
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
        for (UUID expiredPrediction : predictionHandshake.expire(server.overworld().getGameTime())) {
            clearSamplesFor(expiredPrediction);
        }
        prune(server);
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
        // 跨维度传送时源维度会触发 CHANGED_DIMENSION 离开事件，此时不能清掉目标侧防乒乓冷却
        if (entity.getRemovalReason() != Entity.RemovalReason.CHANGED_DIMENSION) {
            cooldown.forget(id);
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
            lastFrame.clear();
            cooldown.clear();
            predictionHandshake.clear();
            return;
        }
        Set<UUID> linksOnDim = new HashSet<>();
        for (PortalLink link : links.all()) {
            if (link.dimA().equals(unloadedDim) || link.dimB().equals(unloadedDim)) {
                linksOnDim.add(link.id());
            }
        }
        lastFrame.keySet().removeIf(k -> linksOnDim.contains(k.linkId()));
        samples.keySet().removeIf(k -> linksOnDim.contains(k.linkId()));
    }

    private void handleSide(MinecraftServer server, PortalLink link, boolean sideA,
                            Map<UUID, PendingTeleport> pending) {
        ServerLevel level = server.getLevel(sideA ? link.dimA() : link.dimB());
        if (level == null) {
            return;
        }
        PortalEndpoint endpoint = sideA ? link.a() : link.b();
        PortalGeometry geometry = endpoint.resolve(links.frameProvider());
        // 声明关注范围：以这扇门的世界位置为中心 32 格。传送每 tick 都要解析几何，
        // 把子层级索引限制在门附近，避免为视野外的船做姿态换算与速度差分。
        com.aeroportal.compat.SableCompat.declareInterestAround(level,
                new Vector3d(geometry.origin()), 32.0);
        // 移动门的判定必须在「门自己的参考系」里做，否则门的位移会被算成实体的位移：
        // 船朝人开来会凭空传送（假阳性），船带着人走会该传不传（假阴性）。
        // 上一 tick 姿态取不到时退化成当前姿态，等价于旧的纯世界坐标行为（首次采样不判定）。
        Pose currentFrame = links.frameProvider().poseOf(endpoint.space()).orElse(Pose.IDENTITY);
        FrameKey frameKey = new FrameKey(link.id(), sideA);
        Pose previousFrame = lastFrame.getOrDefault(frameKey, currentFrame);
        // 先写回再判定：本 tick 后续实体与下一 tick 都用它，且避免同一 tick 内被自己覆盖
        lastFrame.put(frameKey, currentFrame);
        AABB search = boundingBox(geometry).inflate(SEARCH_MARGIN);
        // 高速飞行：本 tick 的位移线段两端都必须被采样到，否则跨面判定会被整段跳过。
        // 盒子按 MAX_CONTINUOUS_STEP 外扩后，单 tick ≤8 格的连续运动至少留下一次"门前样本"。

        long now = server.overworld().getGameTime();
        for (Entity entity : level.getEntitiesOfClass(Entity.class, search)) {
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
            // 防乒乓冷却与出口滞回锁定：未过冷却期或尚未脱离刚穿出的门角滞回区前，清除采样不触发反向穿越
            if (cooldown.isOnCooldown(entity.getUUID(), now)
                    || cooldown.isBlockedByExitHysteresis(entity.getUUID(), geometry, current, now)) {
                if (teleportDebugEnabled() && entity instanceof LivingEntity) {
                    AeroPortals.LOGGER.info("[teleport-debug] clear entity={} link={} sideA={} tick={} local={} cooldown={}",
                            entity.getUUID(), link.id(), sideA, now, geometry.toLocal(current),
                            cooldown.isOnCooldown(entity.getUUID(), now));
                }
                // 被冷却/滞回拦下的这一 tick **不能**把采样整段丢掉：等锁解除时这段跨面已经过去，
                // 判定机会永久消失（实机表现为"该传没传"）。只刷新 tick、保留位置，
                // 让锁解除后的第一 tick 仍能从"跨面前的那一侧"重新判定。
                keepSamplePosition(new SampleKey(entity.getUUID(), link.id(), sideA), now);
                continue;
            }
            SampleKey sampleKey = new SampleKey(entity.getUUID(), link.id(), sideA);
            Sample previous = samples.get(sampleKey);
            if (previous != null && isSampleContinuous(previous.tick(), now)
                    && shouldKeepPreviousSample(geometry.signedDistance(previous.position()),
                            geometry.signedDistance(current))) {
                // 恰好压在门平面上的一 tick 不是跨越事件：保留上一个非零侧位置、只刷新 tick。
                // 若把平面点存成新样本，下一 tick 的 d0 仍是 0，跨面会被永久吞掉。
                samples.put(sampleKey, new Sample(previous.position(), now));
                continue;
            }
            previous = samples.put(sampleKey, new Sample(current, now));
            if (teleportDebugEnabled() && entity instanceof LivingEntity && previous == null) {
                AeroPortals.LOGGER.info("[teleport-debug] first entity={} link={} sideA={} tick={} local={}",
                        entity.getUUID(), link.id(), sideA, now, geometry.toLocal(current));
            }
            if (teleportDebugEnabled() && entity instanceof LivingEntity && previous != null) {
                Vector3d local0 = geometry.toLocal(previous.position());
                Vector3d local1 = geometry.toLocal(current);
                AeroPortals.LOGGER.info("[teleport-debug] entity={} link={} sideA={} tick={} prevTick={} "
                                + "d0={} d1={} u0={} v0={} u1={} v1={} width={} height={} "
                                + "cooldown={} hysteresis={}",
                        entity.getUUID(), link.id(), sideA, now, previous.tick(),
                        local0.z, local1.z, local0.x, local0.y, local1.x, local1.y,
                        geometry.width(), geometry.height(),
                        cooldown.isOnCooldown(entity.getUUID(), now),
                        cooldown.isBlockedByExitHysteresis(entity.getUUID(), geometry, current, now));
            }
            if (previous == null || !isSampleContinuous(previous.tick(), now)) {
                // 只允许相邻 tick 配对，确保位置样本与上一帧门姿态处于同一时间差。
                continue;
            }
            Optional<PortalCrossingDetector.Crossing> crossing = PortalCrossingDetector.detectApertureCrossing(
                    endpoint, links.frameProvider(), previousFrame, previous.position(), current,
                    entity.getBbWidth(), entity.getBbHeight());
            if (crossing.isEmpty()) {
                continue;
            }
            // 判定放在冷却之前：被开关拒掉的一次不该算"过门"，
            // 否则改完配置重启后，站在门里的玩家还得再等一个冷却才过得去。
            ResourceKey<Level> destinationDim = sideA ? link.dimB() : link.dimA();
            if (!isCrossDimensionAllowed(crossDimensionEnabled(), destinationDim.equals(level.dimension()))) {
                notifyCrossDimensionDenied(link, destinationDim);
                continue;
            }
            PortalEndpoint dstEndpoint = sideA ? link.b() : link.a();
            PortalGeometry destination = dstEndpoint.resolve(links.frameProvider());
            // 只登记候选，不在遍历过程中立刻传送：跨门的长弦会同时命中多扇门，
            // 必须先收集、再按 t 排序取最小，否则遍历顺序会决定结果。
            PendingTeleport candidate = new PendingTeleport(crossing.get().t(), entity, level, link, sideA,
                    geometry, destination, destinationDim);
            pending.merge(entity.getUUID(), candidate,
                    (existing, incoming) -> incoming.t() < existing.t() ? incoming : existing);
        }
    }

    /**
     * 本 tick 待执行的传送（先收集后执行）。
     *
     * <p>{@code t} 是交点在 {@code prev -> curr} 线段上的归一化位置：越小表示越早被碰到。
     */
    private record PendingTeleport(double t, Entity entity, ServerLevel level, PortalLink link, boolean sideA,
                                   PortalGeometry geometry, PortalGeometry destination,
                                   ResourceKey<Level> destinationDim) {
    }

    /**
     * 按 {@code t} 升序执行本 tick 的传送，每个实体只传一次。
     *
     * <p>传完立刻把该实体的采样刷新到出口落点并终止它本 tick 的后续候选——否则下一 tick 会把
     * "A -> B 的那段预测/长位移"当成一次新的物理过面，再触发 {@code B -> A} 把玩家甩回去。
     */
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
            if (entity instanceof ServerPlayer player
                    && candidate.destinationDim().equals(candidate.level().dimension())) {
                boolean predictionSupported = isPredictionEligible(
                        player.connection != null && player.connection.hasChannel(PortalPredictTeleportPayload.TYPE),
                        player.isPassenger(), player.isSleeping(), player.isDeadOrDying());
                PortalPredictionHandshake.TickDecision decision = predictionHandshake.onServerCrossing(
                        player.getUUID(), candidate.link().id(), candidate.sideA(), predictionSupported, now);
                if (decision == PortalPredictionHandshake.TickDecision.ALREADY_CONFIRMED) {
                    continue;
                }
                if (decision == PortalPredictionHandshake.TickDecision.WAIT_FOR_CONFIRMATION) {
                    // The tick is a witness, not permission to reset a negotiated client's position.
                    // Store the live point so the same crossing is not rediscovered on the next tick.
                    refreshSampleAfterTeleport(player.getUUID(), candidate.link(), candidate.sideA(),
                            new Vector3d(player.getX(), player.getY(), player.getZ()), now);
                    continue;
                }
            }
            Vector3d exit = teleport(candidate.level(), entity, candidate.geometry(),
                    candidate.destination(), candidate.destinationDim(), now);
            if (exit != null) {
                refreshSampleAfterTeleport(entity.getUUID(), candidate.link(), candidate.sideA(), exit, now);
            }
        }
    }

    /**
     * 传送后把采样刷新到出口落点。
     *
     * <p>清掉该实体残留的所有旧采样（它们还停在入口门那一侧），再写入一条"出口落点"样本：
     * 下一 tick 的线段就从落点开始，不会把这次传送的位移当成新的过面。
     */
    private void refreshSampleAfterTeleport(UUID entityId, PortalLink link, boolean sideA,
                                            Vector3d exitPos, long now) {
        clearSamplesFor(entityId);
        samples.put(new SampleKey(entityId, link.id(), sideA), new Sample(new Vector3d(exitPos), now));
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
    public void handleClientPrediction(ServerPlayer player, long sequence, UUID linkId, boolean sideA,
                                       Vector3d feetBefore, Vector3d claimedExit) {
        if (player.isRemoved() || player.isDeadOrDying() || player.isSleeping() || player.isPassenger()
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
        PortalGeometry src = (sideA ? link.a() : link.b()).resolve(links.frameProvider());
        long now = level.getGameTime();
        Vector3d srcLocal = src.toLocal(feetBefore);
        boolean insideAperture = PortalCrossingDetector.isInsidePlayerAperture(
                src, srcLocal, player.getBbWidth(), player.getBbHeight());
        boolean blocked = cooldown.isOnCooldown(player.getUUID(), now)
                || cooldown.isBlockedByExitHysteresis(player.getUUID(), src, feetBefore, now);
        if (!fromDim.equals(toDim)) {
            return;
        }
        PortalGeometry dst = (sideA ? link.b() : link.a()).resolve(links.frameProvider());
        Vec3 current = player.position();
        Vector3d mappedVelocity = PortalTransform.mapRelativeVelocity(src, dst,
                new Vector3d(player.getDeltaMovement().x, player.getDeltaMovement().y,
                        player.getDeltaMovement().z));
        double exitSign = PortalTransform.exitSign(src, dst, feetBefore, mappedVelocity);
        Vector3d expectedExit = PortalTransform.mapExitPosition(src, dst, feetBefore, exitSign,
                PortalTransform.DEFAULT_EXIT_CLEARANCE, player.getBbWidth(), player.getBbHeight());
        double playerDistance = current.distanceTo(new Vec3(feetBefore.x, feetBefore.y, feetBefore.z));
        double distanceToPredictedExit = current.distanceTo(new Vec3(expectedExit.x, expectedExit.y, expectedExit.z));
        boolean accepted = shouldAcceptPrediction(true, playerDistance,
                Math.abs(src.signedDistance(feetBefore)), insideAperture, blocked, distanceToPredictedExit)
                && claimedExit.distance(new Vector3d(expectedExit)) <= PREDICTION_MAX_CLAIMED_EXIT_ERROR;
        if (!accepted) {
            return;
        }
        // Sequence/door idempotence is updated only after all geometric and cooldown checks pass.
        for (UUID expiredPrediction : predictionHandshake.expire(now)) {
            clearSamplesFor(expiredPrediction);
        }
        if (predictionHandshake.onClientConfirmation(player.getUUID(), sequence, linkId, sideA, now)
                != PortalPredictionHandshake.Confirmation.ACCEPTED) {
            return;
        }
        Vector3d exit = teleport(level, player, src, dst, toDim, now, feetBefore, true);
        if (exit != null) {
            // 客户端已经先把自己挪到了门后；服务端这里必须立刻把采样对齐到出口落点，
            // 否则下一 tick 会拿"穿门前旧样本 -> 门后新位置"这段预测位移当成物理过面，
            // 再触发一次 B -> A 把玩家甩回入口门后方。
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
                                     float yaw, float pitch, Vector3d mappedPrevious) {
        player.setPos(pos.x, pos.y, pos.z);
        player.setDeltaMovement(vel.x, vel.y, vel.z);
        player.setYRot(yaw);
        player.setXRot(pitch);
        player.setYHeadRot(yaw);
        player.setYBodyRot(yaw);
        player.xo = mappedPrevious.x;
        player.yo = mappedPrevious.y;
        player.zo = mappedPrevious.z;
        player.xOld = mappedPrevious.x;
        player.yOld = mappedPrevious.y;
        player.zOld = mappedPrevious.z;
        player.yRotO = yaw;
        player.xRotO = pitch;
        // Vanilla resets only movement validation bases here; this does not clear awaitingPositionFromClient.
        player.connection.resetPosition();
        // 刻意不调用 connection.teleport(...)：它才是"卡一下"的来源。
    }

    private Vector3d teleport(ServerLevel level, Entity entity, PortalGeometry src, PortalGeometry dst,
                              ResourceKey<Level> destinationDim, long gameTime, Vector3d sourcePos) {
        return teleport(level, entity, src, dst, destinationDim, gameTime, sourcePos, false);
    }

    private Vector3d teleport(ServerLevel level, Entity entity, PortalGeometry src, PortalGeometry dst,
                              ResourceKey<Level> destinationDim, long gameTime, Vector3d sourcePos,
                              boolean clientPredicted) {
        Vector3d pos = new Vector3d(sourcePos);

        // 速度用**相对语义**：getDeltaMovement() 在 Sable 载具上只含实体自身运动，
        // **不含船速**（Sable 靠每 tick 改写位置携带实体，全 jar 没有任何路径把船速写进 dm）。
        // 若按"世界速度"处理并扣掉源侧参考系速度，就会扣掉一个本来不存在的量，
        // 表现为：目标门静止时人以约一倍船速被**反向射出**；同船异基底几何时被弹到 3 倍船速。
        // 正确语义：相对源门的运动被刚体旋转到目标门，过门后相对目标门保持同样的相对运动。
        //   d' = R · d        （推导：w = d + v_src；w' = R·(w − v_src) + v_dst = R·d + v_dst；d' = w' − v_dst = R·d）
        Vec3 delta = entity.getDeltaMovement();
        Vector3d newVel = PortalTransform.mapRelativeVelocity(src, dst,
                new Vector3d(delta.x, delta.y, delta.z));
        double exitSign = PortalTransform.exitSign(src, dst, pos, newVel);
        Vector3d newPos = PortalTransform.mapExitPosition(
                src, dst, pos, exitSign, PortalTransform.DEFAULT_EXIT_CLEARANCE,
                entity.getBbWidth(), entity.getBbHeight());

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

        Vec3 look = entity.getLookAngle();
        Vector3d newLook = PortalTransform.rotateDirection(src, dst, new Vector3d(look.x, look.y, look.z));
        float yaw = (float) Math.toDegrees(Math.atan2(-newLook.x, newLook.z));
        float pitch = (float) Math.toDegrees(-Math.asin(Math.max(-1.0, Math.min(1.0, newLook.y))));

        BlockPos anchor = BlockPos.containing(newPos.x, newPos.y, newPos.z);
        if (destinationDim.equals(level.dimension())) {
            // 同维度远距离传送同样给落点区块挂 PORTAL 票据，确保跨区块落地的实体保持 ENTITY_TICKING
            level.getChunkSource().addRegionTicket(TicketType.PORTAL, new ChunkPos(anchor), 3, anchor);
            // 客户端已经预测到同一落点时走静默落位：不重置插值、不丢移动包。
            // 只有当服务端算出的落点与客户端当前位置足够接近时才这么做——否则仍用
            // teleportTo 下发权威位置，让客户端被纠正，避免两边长期错位。
            boolean soft = shouldUseSoftTeleport(clientPredicted, true, entity instanceof ServerPlayer);
            if (soft) {
                softTeleport((ServerPlayer) entity, newPos, newVel, yaw, pitch,
                        PortalTransform.mapPosition(src, dst, sourcePos));
            } else {
                entity.teleportTo(newPos.x, newPos.y, newPos.z);
                entity.setDeltaMovement(newVel.x, newVel.y, newVel.z);
                entity.setYRot(yaw);
                entity.setXRot(pitch);
                if (entity instanceof LivingEntity living) {
                    living.setYHeadRot(yaw);
                    living.setYBodyRot(yaw);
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

        ServerLevel target = level.getServer().getLevel(destinationDim);
        if (target == null) {
            return null;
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

    /**
     * 只刷新样本时间戳、保留其位置。
     *
     * <p>用于"本 tick 被冷却/滞回拦下"的情形：位置不动，下一 tick 仍能构成连续线段，
     * 从而在锁解除后补上这次跨面判定。
     */
    private void keepSamplePosition(SampleKey key, long now) {
        Sample existing = samples.get(key);
        if (existing != null) {
            samples.put(key, new Sample(existing.position(), now));
        }
    }

    private void clearSamplesFor(UUID entityId) {
        samples.keySet().removeIf(key -> key.entityId().equals(entityId));
    }

    private void recordCooldown(Entity entity, PortalGeometry exitPortal, double exitSign, long gameTime) {
        cooldown.record(entity.getUUID(), gameTime);
        cooldown.recordExit(entity.getUUID(), exitPortal, exitSign, gameTime);
        // 载具带乘客穿门时顺带给所有乘客记录冷却与出口滞回，避免乘客在冷却期内下车立刻被吸回原门
        for (Entity passenger : entity.getIndirectPassengers()) {
            cooldown.record(passenger.getUUID(), gameTime);
            cooldown.recordExit(passenger.getUUID(), exitPortal, exitSign, gameTime);
        }
    }

    private void prune(MinecraftServer server) {
        long now = server.overworld().getGameTime();
        samples.entrySet().removeIf(e -> now - e.getValue().tick() > SAMPLE_MAX_AGE);
        cooldown.prune(now);
        Set<UUID> activeIds = new HashSet<>();
        for (PortalLink link : links.all()) {
            activeIds.add(link.id());
        }
        lastFrame.keySet().removeIf(k -> !activeIds.contains(k.linkId()));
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