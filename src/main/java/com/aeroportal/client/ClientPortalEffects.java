package com.aeroportal.client;

import com.aeroportal.AeroPortals;
import com.aeroportal.config.AeroPortalsConfig;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalFrameProvider;
import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.portal.PortalLinkManager;
import com.aeroportal.portal.Pose;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.resources.ResourceKey;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import org.joml.Vector3d;

/**
 * 客户端门面持续粒子与靠近环境音提示。
 *
 * <p>严格调度在 {@link ClientTickEvent.Post}（独立于渲染管线，绝不插手 {@code MultiBufferSource} 批次）：
 * <ul>
 *   <li>每 {@value #EFFECT_INTERVAL_TICKS} tick 执行一次；</li>
 *   <li><b>门面粒子默认关闭</b>（{@code aeroportal.portalFaceParticles=false}）。门洞是一扇"时空之窗"，
 *       里面持续飘出的紫红色 {@link ParticleTypes#PORTAL} 会直接糊在透视画面上——原版 Immersive Portals
 *       的门内是完全清澈的。只有玩家显式打开配置项时才撒粒子，且仍受
 *       全局单 tick 上限 {@value #MAX_PARTICLES_PER_TICK} 约束；</li>
 *   <li>玩家距离门面小于 {@value #AMBIENT_SOUND_RANGE} 格时，按低频冷却播放低音量
 *       {@link SoundEvents#PORTAL_AMBIENT}。</li>
 * </ul>
 */
@EventBusSubscriber(modid = AeroPortals.MODID, value = Dist.CLIENT)
public final class ClientPortalEffects {

    /** 每 2 tick 调度一次粒子/靠近检查。 */
    public static final int EFFECT_INTERVAL_TICKS = 2;

    /** 门面粒子最大触发距离（格，按到门面矩形的最短距离计）。 */
    public static final double PARTICLE_RANGE = 24.0;

    /** 单次调度全局粒子上限，防止多门同区域导致掉帧。 */
    public static final int MAX_PARTICLES_PER_TICK = 48;

    /** 靠近提示音触发距离（格）。 */
    public static final double AMBIENT_SOUND_RANGE = 4.5;

    /** 低频提示音冷却（tick）：80 tick = 4 秒，避免多门或连续 tick 声音叠响。 */
    public static final int AMBIENT_SOUND_COOLDOWN_TICKS = 80;

    /** 低音量环境音：远低于传送反馈音量 0.5F，不掩盖过门反馈。 */
    public static final float AMBIENT_SOUND_VOLUME = 0.15F;

    /**
     * 无头 Xvfb 冒烟测试（{@code AEROPORTAL_SMOKE=1}）用洋红像素断言门框内外（{@code inside=733 outside=0}）；
     * {@link ParticleTypes#PORTAL} 本身是紫红色，冒烟环境下跳过粒子与音效，避免污染像素断言。
     */
    private static final boolean SMOKE_HARNESS_ACTIVE =
            "1".equals(System.getenv("AEROPORTAL_SMOKE"));

    private static long tickCounter;
    private static long lastSoundTick = -AMBIENT_SOUND_COOLDOWN_TICKS;

    private ClientPortalEffects() {
    }

    @SubscribeEvent
    public static void onClientTick(ClientTickEvent.Post event) {
        if (SMOKE_HARNESS_ACTIVE) {
            return;
        }
        Minecraft minecraft = Minecraft.getInstance();
        ClientLevel level = minecraft.level;
        if (level == null || minecraft.player == null || minecraft.isPaused()) {
            return;
        }

        tickCounter++;
        if (tickCounter % EFFECT_INTERVAL_TICKS != 0) {
            return;
        }

        // 每 2 tick 读一次配置：/reload 之后立即生效，不做静态缓存
        boolean faceParticles = faceParticlesEnabled();
        List<PortalLink> links = ClientPortalCache.links();
        if (links.isEmpty()) {
            return;
        }

        Vec3 eye = minecraft.player.getEyePosition();
        Vector3d playerPos = new Vector3d(eye.x, eye.y, eye.z);
        ResourceKey<Level> dimension = level.dimension();
        PortalFrameProvider frames = frameProvider();
        RandomSource random = level.random;

        int remainingBudget = MAX_PARTICLES_PER_TICK;
        PortalGeometry closestForSound = null;
        double closestSoundDist = AMBIENT_SOUND_RANGE;

        Map<UUID, Integer> pairCounts = new HashMap<>();
        for (PortalLink link : links) {
            if (link != null) {
                pairCounts.merge(link.pairId(), 1, Integer::sum);
            }
        }

        for (PortalLink link : links) {
            if (link == null) {
                continue;
            }
            if (link.dimA().equals(dimension)) {
                PortalGeometry geomA = link.a().resolve(frames);
                double distA = distanceToPortalFace(geomA, playerPos);
                remainingBudget = spawnParticlesIfWithinRange(level, random, geomA, distA, remainingBudget,
                        faceParticles);
                if (distA < closestSoundDist) {
                    closestSoundDist = distA;
                    closestForSound = geomA;
                }
            }
            // 成对双向门的正/反两条 Link 各自以 dimA 为入口；仅单条历史 Link 才额外处理 dimB
            if (pairCounts.getOrDefault(link.pairId(), 1) == 1 && link.dimB().equals(dimension)) {
                PortalGeometry geomB = link.b().resolve(frames);
                double distB = distanceToPortalFace(geomB, playerPos);
                remainingBudget = spawnParticlesIfWithinRange(level, random, geomB, distB, remainingBudget,
                        faceParticles);
                if (distB < closestSoundDist) {
                    closestSoundDist = distB;
                    closestForSound = geomB;
                }
            }
        }

        if (closestForSound != null && tickCounter - lastSoundTick >= AMBIENT_SOUND_COOLDOWN_TICKS) {
            Vector3d soundPos = closestPointOnFace(closestForSound, playerPos);
            float pitch = 0.8F + random.nextFloat() * 0.4F;
            level.playLocalSound(soundPos.x, soundPos.y, soundPos.z,
                    SoundEvents.PORTAL_AMBIENT, SoundSource.BLOCKS,
                    AMBIENT_SOUND_VOLUME, pitch, false);
            lastSoundTick = tickCounter;
        }
    }

    @SubscribeEvent
    public static void onLoggingOut(ClientPlayerNetworkEvent.LoggingOut event) {
        tickCounter = 0;
        lastSoundTick = -AMBIENT_SOUND_COOLDOWN_TICKS;
    }

    /**
     * 门面粒子开关的读取点。
     *
     * <p>配置未加载（早期 tick、数据生成、GameTest）时返回 <b>false</b>：默认值就是关，
     * 读不到配置时也必须是关——这条路径的失败方向只能是"不画"，不能是"画出来挡住门内画面"。
     */
    public static boolean faceParticlesEnabled() {
        try {
            return AeroPortalsConfig.PORTAL_FACE_PARTICLES.get();
        } catch (IllegalStateException notLoadedYet) {
            return false;
        }
    }

    /**
     * 单次调度要撒几粒粒子（纯函数，便于单测）。
     *
     * <p>三个前置条件缺一不可：开关打开、预算还有、门面在 {@value #PARTICLE_RANGE} 格内。
     * 任何一条不满足都返回 0——注意返回的是<b>粒子数</b>而不是"剩余预算"，
     * 调用方据此判断要不要进循环，避免"0 粒也要走一遍随机数"。
     */
    public static int particlesToSpawn(boolean enabled, int remainingBudget, double faceArea, double distance) {
        if (!enabled || remainingBudget <= 0 || !(distance <= PARTICLE_RANGE)) {
            return 0;
        }
        return Math.min(remainingBudget, particlesForFace(faceArea));
    }

    private static int spawnParticlesIfWithinRange(ClientLevel level, RandomSource random,
                                                   PortalGeometry geometry, double distance,
                                                   int remainingBudget, boolean enabled) {
        int count = particlesToSpawn(enabled, remainingBudget,
                geometry.width() * geometry.height(), distance);
        if (count <= 0) {
            return remainingBudget;
        }
        Vector3d normal = geometry.normal();
        for (int i = 0; i < count; i++) {
            double u = random.nextDouble() * geometry.width();
            double v = random.nextDouble() * geometry.height();
            Vector3d pos = geometry.fromLocal(new Vector3d(u, v, 0.0));
            Vector3d offset = new Vector3d()
                    .fma((random.nextDouble() - 0.5) * 0.4, geometry.axisW())
                    .fma((random.nextDouble() - 0.5) * 0.4, geometry.axisH())
                    .fma((random.nextDouble() - 0.5) * 1.0, normal);
            level.addParticle(ParticleTypes.PORTAL, pos.x, pos.y, pos.z, offset.x, offset.y, offset.z);
        }
        return remainingBudget - count;
    }

    /** 点到门面有限矩形 {@code [0, width] x [0, height]} 的最短欧氏距离。 */
    public static double distanceToPortalFace(PortalGeometry geometry, Vector3d point) {
        Vector3d local = geometry.toLocal(point);
        double du = clampOutsideInterval(local.x, 0.0, geometry.width());
        double dv = clampOutsideInterval(local.y, 0.0, geometry.height());
        double dd = local.z;
        return Math.sqrt(du * du + dv * dv + dd * dd);
    }

    /** 门面矩形上离给定点最近的坐标（用于把环境音定位于门面最近处）。 */
    public static Vector3d closestPointOnFace(PortalGeometry geometry, Vector3d point) {
        Vector3d local = geometry.toLocal(point);
        double u = Math.max(0.0, Math.min(geometry.width(), local.x));
        double v = Math.max(0.0, Math.min(geometry.height(), local.y));
        return geometry.fromLocal(new Vector3d(u, v, 0.0));
    }

    /** 按门面积算单次粒子数：小门至少 1 粒，2×3 门 2 粒，大门单面封顶 6 粒。 */
    public static int particlesForFace(double area) {
        if (!(area > 0.0)) {
            return 0;
        }
        return Math.max(1, Math.min(6, (int) Math.round(area / 3.0)));
    }

    private static double clampOutsideInterval(double value, double min, double max) {
        if (value < min) {
            return min - value;
        }
        if (value > max) {
            return value - max;
        }
        return 0.0;
    }

    private static PortalFrameProvider frameProvider() {
        PortalLinkManager manager = AeroPortals.links();
        if (manager != null) {
            return manager.frameProvider();
        }
        return space -> Optional.of(Pose.IDENTITY);
    }
}
