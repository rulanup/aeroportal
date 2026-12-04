package com.aeroportal.client;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;

/** 按目标维度隔离的远端环境状态。 */
public final class RemoteDimensionStateCache {

    private static final Map<ResourceKey<Level>, RemoteDimensionState> STATES = new ConcurrentHashMap<>();

    private RemoteDimensionStateCache() {
    }

    public static void put(RemoteDimensionState state) {
        STATES.put(state.dimension(), state);
    }

    public static RemoteDimensionState get(ResourceKey<Level> dimension) {
        return STATES.get(dimension);
    }

    public static void clear(ResourceKey<Level> dimension) {
        STATES.remove(dimension);
    }

    public static void clear() {
        STATES.clear();
    }
}
