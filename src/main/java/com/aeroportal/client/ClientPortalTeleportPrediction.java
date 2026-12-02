package com.aeroportal.client;

import com.aeroportal.AeroPortals;
import com.aeroportal.AeroPortalsNetwork;
import com.aeroportal.portal.PortalCrossingDetector;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalFrameProvider;
import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.portal.PortalTransform;
import com.aeroportal.portal.Pose;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import org.joml.Vector3d;

/**
 * 客户端即时预测穿门（仅同维度）。
 *
 * <h2>它解决的是什么</h2>
 * <p>原来的链路是纯服务端权威：服务端每 tick 采样判定 → 执行传送 → 发位置包 → 客户端才动。
 * 玩家必然先"停在门里"一个 RTT，再突然出现在对面——这就是"明显的传送感"。
 * 这里让客户端在本地先过门，再发一个确认包让服务端把权威状态对齐到同一落点。
 *
 * <h2>为什么挂在 {@link ClientTickEvent.Post}</h2>
 * <p>顺序很关键：{@code Minecraft#tick} 里玩家的移动包（{@code ServerboundMovePlayerPacket}）
 * 是在 {@code LocalPlayer#tick} 末尾发出的，而本事件在整轮 tick <b>之后</b>才跑。
 * 于是时序恒为：本 tick 的移动包（旧位置）→ 我们的确认包 → 下 tick 的移动包（新位置）。
 * TCP 保证服务端按这个顺序处理，所以它先执行权威传送，再收到"新位置"的移动包——
 * 差值只剩下一 tick 的正常位移，不会触发原版"移动过快"的拉回。
 * 若改在 tick <b>之前</b>动位置，移动包会先带着新位置到达，服务端看到的是一次瞬移。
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

    private static Vector3d lastFeet;
    private static final Map<FrameKey, Pose> lastFrame = new HashMap<>();
    private static long tickCounter;
    private static long cooldownUntil = Long.MIN_VALUE;

    private record FrameKey(UUID linkId, boolean sideA) {
    }

    private ClientPortalTeleportPrediction() {
    }

    @SubscribeEvent
    public static void onClientTick(ClientTickEvent.Post event) {
        tick();
    }

    @SubscribeEvent
    public static void onLoggingOut(ClientPlayerNetworkEvent.LoggingOut event) {
        reset();
    }

    static void reset() {
        lastFeet = null;
        lastFrame.clear();
        cooldownUntil = Long.MIN_VALUE;
    }

    static void tick() {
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
        // 乘客由载具带着走：单独传玩家会把它从船上拽下来。跨维度与同维度的载具路径
        // 都交给服务端 tick 扫描（那边对 isPassenger 有完整处理）。
        if (player.isPassenger()) {
            lastFeet = null;
            return;
        }
        tickCounter++;
        Vector3d feet = new Vector3d(player.getX(), player.getY(), player.getZ());
        if (lastFeet == null) {
            lastFeet = feet;
            return;
        }
        if (tickCounter < cooldownUntil) {
            lastFeet = feet;
            return;
        }
        PortalFrameProvider frames = PortalRenderHook.frameProvider();
        for (PortalLink link : ClientPortalCache.links()) {
            if (!link.dimA().equals(link.dimB()) || !link.dimA().equals(minecraft.level.dimension())) {
                continue;
            }
            if (tryCross(player, link, frames, feet)) {
                return;
            }
        }
        lastFeet = feet;
    }

    private static boolean tryCross(LocalPlayer player, PortalLink link, PortalFrameProvider frames,
                                    Vector3d feet) {
        PortalEndpoint endpoint = link.a();
        Pose currentFrame = frames.poseOf(endpoint.space()).orElse(Pose.IDENTITY);
        FrameKey key = new FrameKey(link.id(), true);
        Pose previousFrame = lastFrame.getOrDefault(key, currentFrame);
        // 先写回再判定：下一 tick 用当前姿态做"上一 tick"，顺序反了差分恒为零
        lastFrame.put(key, currentFrame);

        Optional<PortalCrossingDetector.Crossing> crossing =
                PortalCrossingDetector.detect(endpoint, frames, previousFrame, lastFeet, feet);
        if (crossing.isEmpty()) {
            return false;
        }

        PortalGeometry src = endpoint.resolve(frames);
        PortalGeometry dst = link.b().resolve(frames);

        Vector3d newFeet = PortalTransform.mapPosition(src, dst, feet);
        Vector3d newPreviousFeet = PortalTransform.mapPosition(src, dst, lastFeet);
        var delta = player.getDeltaMovement();
        Vector3d velocity = PortalTransform.mapRelativeVelocity(src, dst,
                new Vector3d(delta.x, delta.y, delta.z));
        var look = player.getLookAngle();
        Vector3d newLook = PortalTransform.rotateDirection(src, dst,
                new Vector3d(look.x, look.y, look.z));

        apply(player, newFeet, newPreviousFeet, velocity, newLook);

        // 上报的是"穿门前的脚位"：落点由服务端自己算，保证两侧逐位一致。
        AeroPortalsNetwork.sendPrediction(link.id(), true, feet);

        cooldownUntil = tickCounter + COOLDOWN_TICKS;
        // 穿门后插值端点必须立刻换成映射后的位置，否则下一 tick 会从旧位置再判一次
        lastFeet = newFeet;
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
                      Vector3d velocity, Vector3d look) {
        player.setPos(newFeet.x, newFeet.y, newFeet.z);
        player.xo = newPreviousFeet.x;
        player.yo = newPreviousFeet.y;
        player.zo = newPreviousFeet.z;
        player.xOld = newPreviousFeet.x;
        player.yOld = newPreviousFeet.y;
        player.zOld = newPreviousFeet.z;

        player.setDeltaMovement(velocity.x, velocity.y, velocity.z);

        float yaw = (float) Math.toDegrees(Math.atan2(-look.x, look.z));
        float pitch = (float) Math.toDegrees(-Math.asin(Math.max(-1.0, Math.min(1.0, look.y))));
        player.setYRot(yaw);
        player.setXRot(pitch);
        player.yRotO = yaw;
        player.xRotO = pitch;
        player.setYHeadRot(yaw);
        player.setYBodyRot(yaw);
    }
}
