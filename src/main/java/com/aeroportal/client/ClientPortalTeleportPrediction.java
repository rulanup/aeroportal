package com.aeroportal.client;

import com.aeroportal.AeroPortals;
import com.aeroportal.AeroPortalsNetwork;
import com.aeroportal.net.PortalPredictTeleportPayload;
import com.aeroportal.portal.PortalCrossingDetector;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalExitPlacement;
import com.aeroportal.portal.PortalFrameProvider;
import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.portal.PortalTransform;
import com.aeroportal.portal.Pose;
import com.aeroportal.teleport.TeleportCooldown;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RenderFrameEvent;
import org.joml.Vector3d;

/**
 * 客户端即时预测穿门（仅同维度）。
 *
 * <h2>它解决的是什么</h2>
 * <p>原来的链路是纯服务端权威：服务端每 tick 采样判定 → 执行传送 → 发位置包 → 客户端才动。
 * 玩家必然先"停在门里"一个 RTT，再突然出现在对面——这就是"明显的传送感"。
 * 这里让客户端在本地先过门，再发一个确认包让服务端把权威状态对齐到同一落点。
 *
 * <h2>实际帧相位与发送顺序</h2>
 * <p>RenderFrame.Pre 在 camera.setup 前按实际插值眼位换边，原子映射后立即发送声明。
 * 每仿真 tick 另采样补检测，下一 Tick.Pre 最迟在任何出口移动包之前提交未渲染的跨越。
 * 声明始终先于出口移动包；不能退回延迟到下一 Tick.Post 的发送方式。
 * 新端协商 v3 sweep/result；旧 v2 的固定 wire 格式及兼容入口保留。
 *
 * <h2>为什么只做同维度</h2>
 * <p>跨维度时客户端没有目标维度的 {@code ClientLevel}，无法预测；那条路径保持服务端权威
 * + 加载屏抑制。
 *
 * <h2>为什么位置要连着 {@code xo/yo/zo} 一起写</h2>
 * <p>渲染期的玩家位置是 {@code lerp(xo, x, partialTick)}。只改 {@code position} 会让这一帧
 * 从"门这边"插值到"门那边"，表现为一帧拖影。把上一 tick 的脚位也映射过去，
 * 插值区间的两端就都在门后那一侧，画面连续。
 */
@EventBusSubscriber(modid = AeroPortals.MODID, value = Dist.CLIENT)
public final class ClientPortalTeleportPrediction {

    /**
     * 预测后的静默 tick 数。
     *
     * <p>过门后玩家就站在对面门的正面，下一 tick 的检测线段起点仍在门附近；没有冷却时
     * 门框两侧的浮点误差会让它立刻"穿回来"，表现为原地闪烁。
     */
    public static final int COOLDOWN_TICKS = 10;

    /**
     * 采样重置阈值（格）：只有超过这个距离的位移才当成一次性瞬移。
     *
     * <p>创造模式疾跑飞行（含斜向、速度药水）约 {@code 1.1 ~ 4.5} 格/tick，远低于此值；
     * 若把阈值压到十几格以下，高速飞行的一步就会被当成 /tp 而丢掉跨面判定。
     */
    public static final double MAX_STEP_DISTANCE = 12.0;

    private static Vector3d lastFeet;
    private static long lastFeetTick = Long.MIN_VALUE;
    private static final Map<FrameKey, Pose> lastFrame = new HashMap<>();
    private static long tickCounter;
    private static long predictionSequence;
    private static long cooldownUntil = Long.MIN_VALUE;
    private static PortalGeometry lastExitPortal;
    private static double lastExitSign = 1.0;
    private static long lastExitTick = Long.MIN_VALUE;

    /**
     * 刚预测穿出的那扇出口门，以及拒绝反向候选的截止 tick。
     *
     * <p>低 FPS 时一帧内可能补跑多个 tick；预测完 {@code A -> B} 后，玩家位置已经被写成 B 侧落点，
     * 而"上一帧采样"还停在 A 前。若同一次卡顿窗口内再判一次，就会用这段位移触发
     * {@code B -> A}，把玩家甩回入口门后方。锁定到冷却结束即可覆盖整个补帧窗口。
     */
    private static PortalGeometry predictedExitPortal;
    private static long predictedUntilTick = Long.MIN_VALUE;

    private record FrameKey(UUID linkId, boolean sideA) {
    }

    public static void onPortalPoses(com.aeroportal.net.PortalPosePayload payload) {
        ClientPortalPredictionV3.acceptPoses(payload);
    }

    private ClientPortalTeleportPrediction() {
    }

    /**
     * 穿门检测挂在<b>渲染帧开始</b>，而不是 tick 之后。
     *
     * <p><b>为什么必须早于相机计算：</b>{@code GameRenderer#render} 一开始就会
     * {@code camera.setup(...)}，之后整帧的视图矩阵、雾、实体朝向全部由它派生。
     * 只要位置在那一刻之后才改，这一帧渲染出来的就还是"门这边"的视角——玩家看到的是
     * 一帧旧画面接一帧新画面，也就是"传送感"。{@link RenderFrameEvent.Pre} 正好在
     * {@code camera.setup} 之前触发，在这里把位置/插值端点/朝向/速度一次性写完，
     * 同一帧渲染的就是门后的新视角，不再有 1 tick 的视觉跳变。
     *
     * <p><b>为什么确认包在 {@code RenderFrameEvent.Pre} 当帧直发（并在 {@link ClientTickEvent.Pre} 兜底补发）：</b>
     * {@code Minecraft#runTick} 的真实顺序是 {@code tick() → RenderFrameEvent.Pre → gameRenderer.render()}。
     * 本 tick 的 {@code LocalPlayer#tick} 已经先于 {@code RenderFrameEvent.Pre} 发出了旧位置移动包；
     * 若把确认包延后到下一次 {@code ClientTickEvent.Post}，下一次 {@code LocalPlayer#tick} 会抢先发出
     * 新位置移动包导致服务端先收到跨门瞬移而拉回。在 {@code RenderFrameEvent.Pre} 原子改写后立即发送
     * （或在 {@code ClientTickEvent.Pre} 先于下一次 {@code LocalPlayer#tick} 补发），包序恒为：
     * 旧位置移动包 → 预测确认包 → 下 tick 新位置移动包。
     */
    @SubscribeEvent
    public static void onRenderFramePre(RenderFrameEvent.Pre event) {
        detectAndApplyLocally();
    }

    @SubscribeEvent
    public static void onClientTickPre(ClientTickEvent.Pre event) {
        if (ClientPortalPredictionV3.negotiated()) ClientPortalPredictionV3.tickPre();
        flushPendingConfirmation();
    }

    @SubscribeEvent
    public static void onClientTick(ClientTickEvent.Post event) {
        tickCounter++;
        if (ClientPortalPredictionV3.negotiated()) ClientPortalPredictionV3.tickPost();
    }

    /**
     * 本帧是否应当做穿门检测（纯函数，便于单测打真值表）。
     *
     * @param renderingPortalView 离屏渲染期间相机是虚拟的、玩家并没有真的移动，必须跳过
     * @param passenger           乘客由载具带着走，单独传玩家会把它从船上拽下来
     * @param onCooldown          刚过完门，插值端点仍在门附近，再判会立刻穿回来
     * @param hasPrevious         第一帧没有上一位置，只能采样不能判定
     */
    static boolean shouldDetectNow(boolean renderingPortalView, boolean passenger,
                                   boolean onCooldown, boolean hasPrevious) {
        return !renderingPortalView && !passenger && !onCooldown && hasPrevious;
    }

    static boolean isPredictionEligible(boolean passenger, boolean sleeping, boolean deadOrDying) {
        return !passenger && !sleeping && !deadOrDying;
    }

    @SubscribeEvent
    public static void onLoggingOut(ClientPlayerNetworkEvent.LoggingOut event) {
        reset();
    }

    static void reset() {
        ClientPortalPredictionV3.reset();
        lastFeet = null;
        lastFeetTick = Long.MIN_VALUE;
        lastFrame.clear();
        cooldownUntil = Long.MIN_VALUE;
        lastExitPortal = null;
        lastExitSign = 1.0;
        lastExitTick = Long.MIN_VALUE;
        predictedExitPortal = null;
        predictedUntilTick = Long.MIN_VALUE;
        pendingConfirmation = null;
        PortalVisibilityGrace.GLOBAL.reset();
        PortalTerrainBridge.reset();
    }

    /** 检查刚过门后在出口门附近是否仍处于防反弹滞回锁定中（脱离 {@value TeleportCooldown#EXIT_HYSTERESIS_DISTANCE} 格或超时即放行）。 */
    static boolean shouldBlockByExitHysteresis(PortalGeometry candidate, Vector3d currentPos,
                                               PortalGeometry exitPortal, double exitSign, long elapsedTicks) {
        if (exitPortal == null || candidate == null || elapsedTicks < 0
                || elapsedTicks >= TeleportCooldown.HYSTERESIS_MAX_TICKS) {
            return false;
        }
        if (!TeleportCooldown.isSamePortalAperture(exitPortal, candidate)) {
            return false;
        }
        if (elapsedTicks < TeleportCooldown.MIN_ANTI_BOUNCE_TICKS) {
            return true;
        }
        if (currentPos != null) {
            // 与服务端同一判据：按到出口门平面的**绝对距离**解除，不能只认出口那一侧，
            // 否则"从出口往回走进门里"会被当成还没脱离而一直锁定（见 TeleportCooldown#isOutsideExitBand）。
            if (TeleportCooldown.isOutsideExitBand(exitPortal.signedDistance(currentPos))) {
                return false;
            }
        }
        return true;
    }

    private static void observeExitPosition(Vector3d feet) {
        if (lastExitPortal == null) {
            return;
        }
        long elapsed = tickCounter - lastExitTick;
        if (elapsed >= TeleportCooldown.HYSTERESIS_MAX_TICKS) {
            lastExitPortal = null;
            return;
        }
        if (elapsed >= TeleportCooldown.MIN_ANTI_BOUNCE_TICKS) {
            if (TeleportCooldown.isOutsideExitBand(lastExitPortal.signedDistance(feet))) {
                lastExitPortal = null;
            }
        }
    }

    /** 本地检测 + 本地原子更新（渲染帧开始，早于相机计算）。 */
    static void detectAndApplyLocally() {
        if (com.aeroportal.compat.IpCompat.pipelineDelegated()) {
            // IP 全权托管：IP 的传送发生在**每帧渲染前**且以相机（≈眼部）为基准，
            // aeroportal 的脚位预测再抢跑一次就会变成双写位置（IP 先挪、我们再挪），
            // 表现为服务端拉回。这里整段让位，权威落点由 IP 自己同步。
            lastFeet = null;
            lastFeetTick = Long.MIN_VALUE;
            return;
        }
        if (ClientPortalPredictionV3.negotiated()) {
            ClientPortalPredictionV3.render();
            return;
        }
        Minecraft minecraft = Minecraft.getInstance();
        LocalPlayer player = minecraft.player;
        if (player == null || minecraft.level == null) {
            reset();
            return;
        }
        // 离屏渲染期间相机是虚拟的，玩家并没有真的移动；在那里判定会误判。
        if (PortalRenderHook.isRenderingPortalView()) {
            return;
        }
        if (minecraft.getConnection() == null
                || !minecraft.getConnection().hasChannel(PortalPredictTeleportPayload.TYPE)) {
            lastFeet = null;
            lastFeetTick = Long.MIN_VALUE;
            return;
        }
        // 乘客由载具带着走：单独传玩家会把它从船上拽下来。跨维度与同维度的载具路径
        // 都交给服务端 tick 扫描（那边对 isPassenger 有完整处理）。
        if (!isPredictionEligible(player.isPassenger(), player.isSleeping(), player.isDeadOrDying())) {
            lastFeet = null;
            lastFeetTick = Long.MIN_VALUE;
            return;
        }
        Vector3d feet = new Vector3d(player.getX(), player.getY(), player.getZ());
        observeExitPosition(feet);
        if (lastFeet != null && tickCounter - lastFeetTick > 1L) {
            // 丢帧/停渲染后，旧脚位与当前门姿态不再是相邻采样，必须重新建立配对。
            lastFeet = null;
        }
        if (!shouldDetectNow(false, false, tickCounter < cooldownUntil, lastFeet != null)) {
            lastFeet = feet;
            lastFeetTick = tickCounter;
            return;
        }
        if (lastFeet.distanceSquared(feet) > MAX_STEP_DISTANCE * MAX_STEP_DISTANCE) {
            // 只对真正的一次性瞬移（/tp 等 > 12 格）重置采样点，避免形成长弦误穿门。
            // 创造模式疾跑飞行实测 1.1~4.5 格/tick，必须照常参与线段求交，不能当成跳变丢掉。
            lastFeet = feet;
            lastFeetTick = tickCounter;
            return;
        }
        PortalFrameProvider frames = PortalRenderHook.frameProvider();
        java.util.List<PortalCrossingDetector.Candidate<CrossingCandidate>> candidates = new java.util.ArrayList<>();
        for (PortalLink link : ClientPortalCache.links()) {
            if (!link.dimA().equals(link.dimB()) || !link.dimA().equals(minecraft.level.dimension())) {
                continue;
            }
            detectCandidate(player, link, frames, feet).ifPresent(candidates::add);
        }
        // 掉帧补帧时 prev -> curr 可能是一条同时穿过入口门 A 与出口门 B 的长弦。
        // 只认 t 最小（最先碰到）的那一扇：否则遍历顺序一旦先碰到 B，就会执行 B -> A 的
        // 逆向变换，把玩家沿位移反向甩到 A 后方恰好一个门间距处。
        java.util.Optional<CrossingCandidate> earliest = PortalCrossingDetector.firstByRayOrder(candidates);
        if (earliest.isPresent()
                && tryCross(player, earliest.get().link(), frames, feet, earliest.get().crossing())) {
            return;
        }
        lastFeet = feet;
        lastFeetTick = tickCounter;
    }

    /**
     * 在下一次原版 LocalPlayer.tick 发移动包之前补发未送出的旧版声明。
     *
     * <p>RenderFrame.Pre正常当帧直发；这里只补发连接暂不可用的声明。
     * 顺序保持源移动包 → 声明 → 下一次出口移动包。
     */
    static void flushPendingConfirmation() {
        Pending pending = pendingConfirmation;
        if (pending == null) {
            return;
        }
        pendingConfirmation = null;
        AeroPortalsNetwork.sendPrediction(pending.sequence(), pending.linkId(), true,
                pending.preCrossFeet(), pending.predictedExit());
    }

    /** 仅连接暂不可用时待下一次Tick.Pre补发的旧版声明。 */
    private record Pending(long sequence, UUID linkId, Vector3d preCrossFeet, Vector3d predictedExit) {
    }

    private static volatile Pending pendingConfirmation;

    /** 一次候选过面：所属门、交点与射线参数。 */
    private record CrossingCandidate(double t, PortalLink link, PortalCrossingDetector.Crossing crossing) {
    }

    /**
     * 检测某一扇门本帧是否被穿过（只做判定，不产生副作用地传送）。
     *
     * <p>丢帧窗口内若刚刚预测过 {@code A -> B}，则拒绝"从出口门再穿回去"的反向候选：
     * 那时的长位移是补帧造成的位移，不是物理走过门 B，重复触发会把玩家甩回入口门。
     */
    private static Optional<PortalCrossingDetector.Candidate<CrossingCandidate>> detectCandidate(
            LocalPlayer player, PortalLink link, PortalFrameProvider frames, Vector3d feet) {
        PortalEndpoint endpoint = link.a();
        Pose currentFrame = frames.poseOf(endpoint.space()).orElse(Pose.IDENTITY);
        FrameKey key = new FrameKey(link.id(), true);
        Pose previousFrame = lastFrame.getOrDefault(key, currentFrame);
        // 先写回再判定：下一 tick 用当前姿态做"上一 tick"，顺序反了差分恒为零
        lastFrame.put(key, currentFrame);

        PortalGeometry src = endpoint.resolve(frames);
        if (isReverseOfPendingPrediction(src)) {
            return Optional.empty();
        }
        Optional<PortalCrossingDetector.Crossing> crossing =
                PortalCrossingDetector.detectApertureCrossing(endpoint, frames, previousFrame, lastFeet, feet,
                        player.getBbWidth(), player.getBbHeight());
        if (crossing.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new PortalCrossingDetector.Candidate<>(
                crossing.get().t(), new CrossingCandidate(crossing.get().t(), link, crossing.get())));
    }

    /**
     * 该门是否就是"刚预测穿出"的那扇门（即反向）。
     *
     * <p>锁定窗口内拒绝它，防止低 FPS 补帧时用同一段位移再触发一次反向传送。
     */
    private static boolean isReverseOfPendingPrediction(PortalGeometry candidateSource) {
        if (predictedExitPortal == null || candidateSource == null) {
            return false;
        }
        if (tickCounter >= predictedUntilTick && pendingConfirmation == null) {
            return false;
        }
        return TeleportCooldown.isSamePortalAperture(predictedExitPortal, candidateSource);
    }

    private static boolean tryCross(LocalPlayer player, PortalLink link, PortalFrameProvider frames,
                                    Vector3d feet, PortalCrossingDetector.Crossing crossing) {
        if (com.aeroportal.compat.create.CreateCompat.isTrainOrPassenger(player)) return false;
        PortalEndpoint endpoint = link.a();
        PortalGeometry src = endpoint.resolve(frames);
        if (shouldBlockByExitHysteresis(src, feet, lastExitPortal, lastExitSign, tickCounter - lastExitTick)) {
            return false;
        }
        PortalGeometry dst = link.b().resolve(frames);
        Vector3d sourceCrossFeet=PortalCrossingDetector.feetAtCrossing(src,src,lastFeet,feet,crossing.t());
        Vector3d destinationCrossFeet=PortalTransform.mapPlayerFeetViaEye(src,dst,sourceCrossFeet,player.getEyeHeight());
        var snappedCrossFeet=PortalExitPlacement.fitOrSnapPlayerFeetToAperture(dst,destinationCrossFeet,
                player.getBbWidth(),player.getBbHeight(),PortalExitPlacement.DEFAULT_BOTTOM_SNAP_TOLERANCE);
        if(snappedCrossFeet.isEmpty())return false;

        var delta = player.getDeltaMovement();
        // 混合门对必须用阻尼版本（与服务端同口径），否则下落速度会 1:1 变成竖门水平高速。
        Vector3d velocity = PortalTransform.mapRelativeVelocityForCrossing(src, dst,
                new Vector3d(delta.x, delta.y, delta.z));
        double exitSign = PortalTransform.exitSignForCrossing(src, dst, feet, velocity);
        Vector3d eyeMappedFeet = PortalTransform.mapPlayerFeetViaEye(src,dst,feet,player.getEyeHeight());
        var snappedMappedFeet=PortalExitPlacement.fitOrSnapPlayerFeetToAperture(dst,eyeMappedFeet,
                player.getBbWidth(),player.getBbHeight(),PortalExitPlacement.DEFAULT_BOTTOM_SNAP_TOLERANCE);
        if(snappedMappedFeet.isEmpty())return false;
        boolean destinationLoaded=Minecraft.getInstance().level.hasChunkAt(BlockPos.containing(
                snappedMappedFeet.get().x,snappedMappedFeet.get().y,snappedMappedFeet.get().z));
        Optional<Vector3d> placed=destinationLoaded
                ? PortalExitPlacement.resolveCrossing(src,dst,snappedMappedFeet.get(),exitSign,
                    player.getBbWidth(),player.getBbHeight(),Math.hypot(velocity.x,velocity.z),
                    point->Minecraft.getInstance().level.noCollision(player,
                            player.getBoundingBox().move(point.x-feet.x,point.y-feet.y,point.z-feet.z)))
                : Optional.of(new Vector3d(snappedMappedFeet.get()));
        if(placed.isEmpty())return false;
        Vector3d newFeet=placed.get();
        Vector3d rawMappedFeet = eyeMappedFeet;
        Vector3d clearanceShift = new Vector3d(newFeet).sub(rawMappedFeet);
        Vector3d newPreviousFeet = PortalTransform.mapPlayerFeetViaEye(src,dst,
                new Vector3d(player.xo,player.yo,player.zo),player.getEyeHeight()).add(clearanceShift);
        Vector3d newEntityPreviousFeet = PortalTransform.mapPlayerFeetViaEye(src,dst,
                new Vector3d(player.xOld,player.yOld,player.zOld),player.getEyeHeight()).add(clearanceShift);
        var look = player.getLookAngle();
        Vector3d newLook = PortalTransform.rotateDirection(src, dst,
                new Vector3d(look.x, look.y, look.z));

        apply(player, newFeet, newPreviousFeet, newEntityPreviousFeet, velocity, newLook, src, dst);
        PortalTerrainBridge.begin(Minecraft.getInstance(), src, dst, newFeet, link, link.b(), exitSign);

        // 本 tick 的 LocalPlayer#tick 已先于 RenderFrameEvent.Pre 发出了旧位置移动包；
        // 当帧直发确认包（连接未就绪时排队到下一次 ClientTickEvent.Pre 先于移动包补发），
        // 确保服务端按「旧移动包 → 确认包 → 新移动包」顺序对齐，零拉回、零 1-tick 滞后。
        long sequence = ++predictionSequence;
        if (Minecraft.getInstance().getConnection() != null) {
            pendingConfirmation = null;
            AeroPortalsNetwork.sendPrediction(sequence, link.id(), true, feet, newFeet);
        } else {
            pendingConfirmation = new Pending(sequence, link.id(), feet, newFeet);
        }

        cooldownUntil = tickCounter + COOLDOWN_TICKS;
        lastExitPortal = dst;
        lastExitSign = exitSign;
        lastExitTick = tickCounter;
        predictedExitPortal = dst;
        predictedUntilTick = cooldownUntil;
        // 穿门后插值端点必须立刻换成映射后的位置，否则下一 tick 会从旧位置再判一次
        lastFeet = newFeet;
        lastFeetTick = tickCounter;
        return true;
    }

    /**
     * 原子写位置、插值端点、朝向与速度。
     *
     * <p>刻意<b>不</b>调用 {@code setOldPosAndRot()}：它会把 {@code xo/yo/zo} 写成<b>当前位置</b>，
     * 而这里要的是"映射后的上一 tick 位置"——两者差着一次传送的距离，
     * 用错会让过门瞬间的插值区间横跨两扇门。
     */
    static void apply(LocalPlayer player, Vector3d newFeet, Vector3d newPreviousFeet,
                      Vector3d newEntityPreviousFeet, Vector3d velocity, Vector3d look, PortalGeometry src, PortalGeometry dst) {
        // 与服务端同一套映射：水平↔竖直门对不能直接甩刚性 yaw（会硬掰头/翻到万向节附近）。
        PortalTransform.YawPitch rotation=PortalTransform.mapViewAcross(
                src,dst,player.getYRot(),player.getXRot(),player.getYRot());
        float yaw=rotation.yaw();
        float pitch=rotation.pitch();
        float headYaw=PortalTransform.mapViewAcross(src,dst,player.getYHeadRot(),player.getXRot(),
                player.getYHeadRot()).yaw();
        float bodyYaw=PortalTransform.mapViewAcross(src,dst,player.yBodyRot,0.0F,player.yBodyRot).yaw();
        Rotation previous = mapPreviousRotation(src, dst, player.yRotO, player.xRotO, yaw);
        Rotation previousHead = mapPreviousRotation(src, dst, player.yHeadRotO, player.xRotO, headYaw);
        Rotation previousBody = mapPreviousRotation(src, dst, player.yBodyRotO, 0.0F, bodyYaw);

        player.setPos(newFeet.x, newFeet.y, newFeet.z);
        player.xo = newPreviousFeet.x;
        player.yo = newPreviousFeet.y;
        player.zo = newPreviousFeet.z;
        player.xOld = newEntityPreviousFeet.x;
        player.yOld = newEntityPreviousFeet.y;
        player.zOld = newEntityPreviousFeet.z;

        player.setDeltaMovement(velocity.x, velocity.y, velocity.z);

        player.setYRot(yaw);
        player.setXRot(pitch);
        player.yRotO = previous.yaw();
        player.xRotO = previous.pitch();
        player.setYHeadRot(headYaw);
        player.yHeadRotO = previousHead.yaw();
        player.setYBodyRot(bodyYaw);
        player.yBodyRotO = previousBody.yaw();
    }

    /** MAIN-thread network result; an old transaction cannot overwrite a new player/world. */
    public static void acceptPredictionResult(com.aeroportal.net.PortalPredictionResultPayload result) {
        ClientPortalPredictionV3.result(result);
    }

    /** Observes native correction completion without changing its teleport ID or ACK ownership. */
    public static void onAuthoritativePosition(int teleportId) {
        ClientPortalPredictionV3.authoritativePosition(teleportId);
    }

    record Rotation(float yaw, float pitch) { }

    /** Map the old angular endpoint as well as the new one; unwrap yaw across +/-180. */
    static Rotation mapPreviousRotation(PortalGeometry src, PortalGeometry dst,
                                         float yaw, float pitch, float currentYaw) {
        double yawRadians = Math.toRadians(yaw);
        double pitchRadians = Math.toRadians(pitch);
        Vector3d oldLook = new Vector3d(-Math.sin(yawRadians) * Math.cos(pitchRadians),
                -Math.sin(pitchRadians), Math.cos(yawRadians) * Math.cos(pitchRadians));
        Vector3d mapped = PortalTransform.rotateDirection(src, dst, oldLook);
        PortalTransform.YawPitch mappedAngles = PortalTransform.lookAngles(mapped, currentYaw);
        return new Rotation(unwrapPreviousYaw(currentYaw, mappedAngles.yaw()), mappedAngles.pitch());
    }

    static float unwrapPreviousYaw(float current, float previous) {
        float delta = (previous - current) % 360.0F;
        if (delta >= 180.0F) delta -= 360.0F;
        if (delta < -180.0F) delta += 360.0F;
        return current + delta;
    }
}
