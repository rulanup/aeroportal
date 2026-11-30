package com.aeroportal.client;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.nbt.CompoundTag;

/**
 * 外来维度的区块缓存（原始 NBT）。
 *
 * <p>跨维度透视需要客户端“同时拥有第二个维度”。第一步先把区块数据收下来，
 * 构造 ClientLevel 与渲染留给下一步——这样协议本身可以独立验证。
 */
public final class RemoteChunkStorage {

    private static final Map<String, CompoundTag> CHUNKS = new ConcurrentHashMap<>();

    private RemoteChunkStorage() {
    }

    private static String key(String dimension, int chunkX, int chunkZ) {
        return dimension + "@" + chunkX + "," + chunkZ;
    }

    public static void put(String dimension, int chunkX, int chunkZ, CompoundTag data) {
        CHUNKS.put(key(dimension, chunkX, chunkZ), data);
    }

    public static int size() {
        return CHUNKS.size();
    }

    public static void clear() {
        CHUNKS.clear();
    }
}
