package com.aeroportal.client;

import com.aeroportal.net.PortalTerrainPayload;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 客户端保存的远端维度高度场。 */
public final class RemoteTerrainCache {

    public record Terrain(int baseX, int baseY, int baseZ, int size, byte[] heights) {
    }

    private static final Map<String, Terrain> TERRAIN = new ConcurrentHashMap<>();

    private RemoteTerrainCache() {
    }

    public static void put(PortalTerrainPayload payload) {
        TERRAIN.put(payload.dimension(),
                new Terrain(payload.baseX(), payload.baseY(), payload.baseZ(),
                        payload.size(), payload.heights()));
    }

    public static Terrain get(String dimension) {
        return TERRAIN.get(dimension);
    }

    public static int size() {
        return TERRAIN.size();
    }

    static void clear() {
        TERRAIN.clear();
    }
}
