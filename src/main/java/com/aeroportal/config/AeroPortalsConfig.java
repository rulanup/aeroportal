package com.aeroportal.config;

import net.neoforged.neoforge.common.ModConfigSpec;

/**
 * 本模组的配置项。
 *
 * <p>每个键的注释都标了"读取方"。原因：服务端只读其中一部分，渲染相关的键在服务端是零引用的，
 * 光看 {@code src/main} 里的 grep 结果很容易把它们当成死代码删掉。
 */
public final class AeroPortalsConfig {

    public static final ModConfigSpec SPEC;
    public static final ModConfigSpec.BooleanValue ENABLE_CROSS_DIMENSION;
    public static final ModConfigSpec.IntValue VIEW_RADIUS_CHUNKS;
    public static final ModConfigSpec.IntValue MAX_VISIBLE_PORTALS;
    public static final ModConfigSpec.IntValue NESTED_RENDER_DEPTH;
    public static final ModConfigSpec.IntValue TELEPORT_COOLDOWN_TICKS;
    public static final ModConfigSpec.BooleanValue PORTAL_FACE_PARTICLES;
    public static final ModConfigSpec.BooleanValue DEBUG_RENDER_LOG;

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
                        "渲染路径接上前它没有可见效果，但不要当死代码删掉。")
                .defineInRange("nestedRenderDepth", 1, 0, 4);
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
        builder.pop();
        SPEC = builder.build();
    }

    private AeroPortalsConfig() {
    }
}
