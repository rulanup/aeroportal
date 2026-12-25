package com.aeroportal.config;

import com.aeroportal.AeroPortals;
import net.neoforged.neoforge.common.ModConfigSpec;

/**
 * 本模组的配置项。
 *
 * <p>每个键的注释都标了"读取方"。原因：服务端只读其中一部分，渲染相关的键在服务端是零引用的，
 * 光看 {@code src/main} 里的 grep 结果很容易把它们当成死代码删掉。
 */
public final class AeroPortalsConfig {

    /**
     * 门中门递归深度的默认值：4 层（支持多层套娃递归；低 FPS 时由自适应控制器逐步降至 1 层）。
     */
    public static final int DEFAULT_NESTED_RENDER_DEPTH = 4;

    /** 自适应降低递归深度的 FPS 阈值默认值：低于 8 FPS（对齐 IP）时逐步降至 1 层，低帧下保护最外层正常渲染。 */
    public static final int DEFAULT_ADAPTIVE_RECURSION_MIN_FPS = 8;

    public static final ModConfigSpec SPEC;
    public static final ModConfigSpec.BooleanValue ENABLE_CROSS_DIMENSION;
    public static final ModConfigSpec.IntValue VIEW_RADIUS_CHUNKS;
    public static final ModConfigSpec.IntValue MAX_VISIBLE_PORTALS;
    public static final ModConfigSpec.IntValue NESTED_RENDER_DEPTH;
    public static final ModConfigSpec.IntValue ADAPTIVE_RECURSION_MIN_FPS;
    public static final ModConfigSpec.IntValue TELEPORT_COOLDOWN_TICKS;
    public static final ModConfigSpec.BooleanValue PORTAL_FACE_PARTICLES;
    public static final ModConfigSpec.BooleanValue DEBUG_RENDER_LOG;
    public static final ModConfigSpec.BooleanValue PLAY_TELEPORT_SOUND;
    public static final ModConfigSpec.BooleanValue ENABLE_CAMERA_ROLL;
    public static final ModConfigSpec.BooleanValue IP_DELEGATION;

    static {
        ModConfigSpec.Builder builder = new ModConfigSpec.Builder();
        builder.push("aeroportal");
        ENABLE_CROSS_DIMENSION = builder
                .comment("Allow portals whose two sides are in different dimensions.",
                        "读取方：服务端 PortalTeleportService（判定见 isCrossDimensionAllowed）。",
                        "关闭后：两侧不同维度的门不再传送，且每个服务端实例只记一次 WARN；",
                        "同维度传送完全不受影响。")
                .define("enableCrossDimension", true);
        VIEW_RADIUS_CHUNKS = builder
                .comment("Chunk radius subscribed around a portal destination (M4).",
                        "读取方（归属）：客户端 —— 发起 PortalViewSubscribePayload 时应取本值。",
                        "服务端不读本键：AeroPortalsNetwork.handleSubscribe 只认 payload 里的 radiusChunks 并夹到 1..16。",
                        "客户端订阅路径接上之前（现在 ClientSmokeHarness 写死 2），改这里没有可见效果。")
                .defineInRange("viewRadiusChunks", 8, 1, 32);
        MAX_VISIBLE_PORTALS = builder
                .comment("Maximum number of portals rendered see-through per frame (M3).",
                        "读取方（归属）：客户端渲染 PortalRenderHook —— 每帧最多几扇门做透视。",
                        "服务端零引用：改它不会影响传送、门同步或区块订阅。",
                        "渲染路径接上前它没有可见效果，但不要当死代码删掉。")
                .defineInRange("maxVisiblePortals", 4, 1, 32);
        NESTED_RENDER_DEPTH = builder
                .comment("Portal-in-portal recursion depth (M3).",
                        "读取方（归属）：客户端渲染 PortalRenderHook —— 门中门的重入层数。",
                        "服务端零引用：改它不会影响传送、门同步或区块订阅。",
                        "默认 4：支持多层套娃递归；达上限或低 FPS 降级时渲染纯黑（#000000）虚空兜底。",
                        "0 = 完全不画门内透视；调高会让离屏重入次数按门数指数增长。")
                .defineInRange("nestedRenderDepth", DEFAULT_NESTED_RENDER_DEPTH, 0, 5);
        ADAPTIVE_RECURSION_MIN_FPS = builder
                .comment("Minimum client FPS before nested portal recursion depth steps down adaptively.",
                        "读取方（归属）：客户端渲染 PortalRenderHook / AdaptiveRecursionController。",
                        "默认 8（对齐原版 IP）：低于该 FPS 时逐级降低递归层数（最低降至 1 层，最外层主门仍正常渲染，仅嵌套子门绘制纯黑虚空），回升后自动恢复；0 = 关闭自适应降级。")
                .defineInRange("adaptiveRecursionMinFps", DEFAULT_ADAPTIVE_RECURSION_MIN_FPS, 0, 240);
        TELEPORT_COOLDOWN_TICKS = builder
                .comment("Ticks during which the same entity cannot be teleported again.",
                        "读取方：服务端 AeroPortals（构造 TeleportCooldown 时读取，当前生效）。")
                .defineInRange("teleportCooldownTicks", 10, 1, 200);
        PORTAL_FACE_PARTICLES = builder
                .comment("Emit vanilla purple nether-portal particles across a linked portal's face.",
                        "读取方：客户端 ClientPortalEffects（门面持续粒子）。服务端零引用。",
                        "默认 false：门洞保持清澈的“时空之窗”，与原版 Immersive Portals 一致——",
                        "门面里不该有紫红色粒子遮挡透视画面。",
                        "打开后每 2 tick 按门面积在门面上撒 ParticleTypes.PORTAL，会明显挡住门内视野。")
                .define("portalFaceParticles", false);
        DEBUG_RENDER_LOG = builder
                .comment("Write one render diagnostic snapshot per second to logs/aeroportal-render-debug.log.",
                        "读取方：客户端 PortalRenderDebugLogger#autoLogEnabled。服务端零引用。",
                        "默认 false：诊断日志是排查工具，不是常开功能——它会持续写盘。",
                        "打开后最多 1 次/秒（限频常量 AUTO_INTERVAL_MS）；",
                        "单次抓帧请用 /aeroportal debug dump，它只写下一帧。")
                .define("debugRenderLog", false);
        PLAY_TELEPORT_SOUND = builder
                .comment("Play the vanilla PORTAL_TRAVEL sound when an entity crosses a portal.",
                        "读取方：服务端 PortalTeleportService#playTeleportFeedback。",
                        "默认 false：无缝传送门要的是无感空间穿越，过门时响一声原版传送音效会直接破坏沉浸感。",
                        "粒子反馈不受本开关影响（它只在传送那一 tick 闪一次，是「过门成功了」的视觉确认）。")
                .define("playTeleportSound", false);
        ENABLE_CAMERA_ROLL = builder
                .comment("Immersive-Portals-style camera roll when crossing a portal.",
                        "读取方（归属）：客户端 ClientPortalCameraRollEvents —— 穿门时注入横滚并在 0.4 秒内指数回正。",
                        "服务端零引用；关闭后完全不加 roll，位置与命中不受影响。")
                .define("enableCameraRoll", true);
        IP_DELEGATION = builder
                .comment("Delegate portal rendering, teleportation and collision to Immersive Portals when installed.",
                        "读取方：com.aeroportal.compat.IpCompat#delegating —— 客户端渲染、客户端预测、服务端传送、跨门碰撞四处共用同一个开关。",
                        "探测依据（本地源码 D:/mc-mod/ImmersivePortalsModForNeo 的 neoforge.mods.toml）：",
                        "IP 在同一 jar 内注册 imm_ptl / immersive_portals_core / q_misc_util 三个 modId，任一命中即视为在场。",
                        "开启且检测到 IP 时：aeroportal 停用自家透视渲染、穿门预测、服务端传送与跨门碰撞，",
                        "改由 IP 的传送门实体接管；aeroportal 只保留建门/拆门规则与 Sable 子层级兼容钩子。",
                        "关闭或未装 IP 时：完全走 aeroportal 原生管线，行为与改动前一致。")
                .define("delegateToImmersivePortals", true);
        builder.pop();
        SPEC = builder.build();
    }

    private static volatile boolean legacyDepthWarned;
    private static volatile boolean legacyFpsWarned;

    /**
     * 迁移写回 {@code ConfigValue.set} 连续失败次数保护（最多 3 次，成功后或读到正常值即清零）。
     * 防止极端情况下 {@code set} 持续抛异常时每次渲染调用都重复构造异常栈；写回失败不影响返回值仍走 {@code get()} + 纯函数迁移。
     */
    private static volatile int legacyDepthSetFailures;
    private static volatile int legacyFpsSetFailures;

    /** 连续失败重试上限（非配置缓存，仅计数保护）。 */
    private static final int MAX_LEGACY_SET_FAILURES = 3;

    private AeroPortalsConfig() {
    }

    /**
     * 运行期旧配置迁移修正：若旧版 {@code aeroportal-common.toml} 缓存了 {@code nestedRenderDepth <= 1}，
     * 提示并将生效上限恢复至 {@link #DEFAULT_NESTED_RENDER_DEPTH}（4），避免套娃递归永久卡在 1 层。
     */
    public static int migrateLegacyNestedRenderDepth(int configured) {
        if (configured <= 1) {
            return DEFAULT_NESTED_RENDER_DEPTH;
        }
        return Math.min(5, configured);
    }

    /**
     * 运行期旧配置迁移修正：若旧版 {@code aeroportal-common.toml} 缓存了 {@code adaptiveRecursionMinFps == 45}，
     * 提示并将生效阈值修正为 {@link #DEFAULT_ADAPTIVE_RECURSION_MIN_FPS}（8），防止正常核显帧率被长期降级。
     */
    public static int migrateLegacyAdaptiveMinFps(int configured) {
        if (configured == 45) {
            return DEFAULT_ADAPTIVE_RECURSION_MIN_FPS;
        }
        return Math.max(0, configured);
    }

    /**
     * 是否把传送门行为全权委托给 Immersive Portals。
     *
     * <p>配置未加载（单元测试、专用服务器早期阶段）时返回 {@code false}：
     * 宁可走原生管线，也不要在配置还没读到的时候贸然停掉自家逻辑。
     */
    public static boolean ipDelegationEnabled() {
        try {
            return IP_DELEGATION.get();
        } catch (RuntimeException notLoadedYet) {
            return false;
        }
    }

    /** 读取并修正客户端实际生效的最大递归层数。 */
    public static int effectiveNestedRenderDepth() {
        try {
            int configured = NESTED_RENDER_DEPTH.get();
            int migrated = migrateLegacyNestedRenderDepth(configured);
            if (migrated != configured) {
                if (!legacyDepthWarned) {
                    legacyDepthWarned = true;
                    AeroPortals.LOGGER.warn(
                            "Legacy aeroportal-common.toml nestedRenderDepth={} detected; overriding runtime depth to {}",
                            configured, migrated);
                }
                // 每次仍从 ConfigValue.get() 读取真实配置（不缓存 get 值），仅限制失败 .set 的无限重试风暴。
                if (legacyDepthSetFailures < MAX_LEGACY_SET_FAILURES) {
                    try {
                        NESTED_RENDER_DEPTH.set(migrated);
                        legacyDepthSetFailures = 0;
                    } catch (RuntimeException ignored) {
                        legacyDepthSetFailures++;
                    }
                }
            } else {
                legacyDepthSetFailures = 0;
            }
            return migrated;
        } catch (IllegalStateException notLoadedYet) {
            return DEFAULT_NESTED_RENDER_DEPTH;
        }
    }

    /** 读取并修正客户端实际生效的自适应降级 FPS 阈值。 */
    public static int effectiveAdaptiveMinFps() {
        try {
            int configured = ADAPTIVE_RECURSION_MIN_FPS.get();
            int migrated = migrateLegacyAdaptiveMinFps(configured);
            if (migrated != configured) {
                if (!legacyFpsWarned) {
                    legacyFpsWarned = true;
                    AeroPortals.LOGGER.warn(
                            "Legacy aeroportal-common.toml adaptiveRecursionMinFps={} detected; overriding runtime minFps to {}",
                            configured, migrated);
                }
                if (legacyFpsSetFailures < MAX_LEGACY_SET_FAILURES) {
                    try {
                        ADAPTIVE_RECURSION_MIN_FPS.set(migrated);
                        legacyFpsSetFailures = 0;
                    } catch (RuntimeException ignored) {
                        legacyFpsSetFailures++;
                    }
                }
            } else {
                legacyFpsSetFailures = 0;
            }
            return migrated;
        } catch (IllegalStateException notLoadedYet) {
            return DEFAULT_ADAPTIVE_RECURSION_MIN_FPS;
        }
    }

    /** 诊断提示：若运行期触发过旧配置迁移，返回说明文本；否则返回空串。 */
    public static String legacyOverrideSummary() {
        if (!legacyDepthWarned && !legacyFpsWarned) {
            return "";
        }
        return "legacyConfigMigrated(depth=" + legacyDepthWarned + ",minFps=" + legacyFpsWarned + ")";
    }
}
