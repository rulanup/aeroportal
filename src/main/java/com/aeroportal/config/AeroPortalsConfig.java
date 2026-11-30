package com.aeroportal.config;

import net.neoforged.neoforge.common.ModConfigSpec;

public final class AeroPortalsConfig {

    public static final ModConfigSpec SPEC;
    public static final ModConfigSpec.BooleanValue ENABLE_CROSS_DIMENSION;
    public static final ModConfigSpec.IntValue VIEW_RADIUS_CHUNKS;
    public static final ModConfigSpec.IntValue MAX_VISIBLE_PORTALS;
    public static final ModConfigSpec.IntValue NESTED_RENDER_DEPTH;
    public static final ModConfigSpec.IntValue TELEPORT_COOLDOWN_TICKS;

    static {
        ModConfigSpec.Builder builder = new ModConfigSpec.Builder();
        builder.push("aeroportal");
        ENABLE_CROSS_DIMENSION = builder
                .comment("Allow portals whose two sides are in different dimensions.")
                .define("enableCrossDimension", true);
        VIEW_RADIUS_CHUNKS = builder
                .comment("Chunk radius subscribed around a portal destination (M4).")
                .defineInRange("viewRadiusChunks", 8, 1, 32);
        MAX_VISIBLE_PORTALS = builder
                .comment("Maximum number of portals rendered see-through per frame (M3).")
                .defineInRange("maxVisiblePortals", 4, 1, 32);
        NESTED_RENDER_DEPTH = builder
                .comment("Portal-in-portal recursion depth (M3).")
                .defineInRange("nestedRenderDepth", 1, 0, 4);
        TELEPORT_COOLDOWN_TICKS = builder
                .comment("Ticks during which the same entity cannot be teleported again.")
                .defineInRange("teleportCooldownTicks", 10, 1, 200);
        builder.pop();
        SPEC = builder.build();
    }

    private AeroPortalsConfig() {
    }
}
