package com.aeroportal.anchor;

import net.neoforged.neoforge.common.ModConfigSpec;

public final class AnchorOptions {
    public static final ModConfigSpec SPEC;
    public static final int[] GRIDS = {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 16, 32, 64};
    private static final ModConfigSpec.IntValue GRID;
    private static final ModConfigSpec.IntValue DISTANCE;
    static {
        var builder = new ModConfigSpec.Builder();
        GRID = builder.comment("Snap divisions per block. Zero disables grid and edge snapping.")
                .defineInRange("anchorGrid", 2, 0, 64);
        DISTANCE = builder.comment("Default target distance when aiming into air.")
                .defineInRange("anchorAirDistance", 5, 2, 32);
        SPEC = builder.build();
    }
    private AnchorOptions() {}
    public static int grid() { return GRID.get(); }
    public static int distance() { return DISTANCE.get(); }
    public static void set(int grid, int distance) {
        GRID.set(grid);
        DISTANCE.set(distance);
        SPEC.save();
    }
}
