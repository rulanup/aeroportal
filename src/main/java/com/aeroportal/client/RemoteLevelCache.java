package com.aeroportal.client;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.dimension.DimensionType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 外来维度的客户端缓存：一个不挂在真实连接上的 {@link ClientLevel}。
 *
 * <p>探针目标：只回答"能不能在没有 {@code ClientPacketListener} 的情况下造出一个能渲染的
 * ClientLevel"。因此这里不接区块数据，只构造对象并报告结果。
 */
public final class RemoteLevelCache {

    private static final Logger LOGGER = LoggerFactory.getLogger("aeroportal-remote");

    private static final Map<String, ClientLevel> LEVELS = new ConcurrentHashMap<>();

    /** 最近一次构造尝试的结果，供冒烟 harness 断言。 */
    public static volatile String lastResult = "none";

    private RemoteLevelCache() {
    }

    static void clear() {
        LEVELS.clear();
        lastResult = "none";
    }

    /** 为一个维度尝试构造远端 ClientLevel；失败时返回 null 并记录原因。 */
    public static ClientLevel getOrCreate(Minecraft minecraft, String dimensionId) {
        ClientLevel existing = LEVELS.get(dimensionId);
        if (existing != null) {
            return existing;
        }
        try {
            ResourceLocation id = ResourceLocation.parse(dimensionId);
            ResourceKey<Level> key = ResourceKey.create(Registries.DIMENSION, id);
            Holder<DimensionType> dimensionType = minecraft.level.registryAccess()
                    .registryOrThrow(Registries.DIMENSION_TYPE)
                    .getHolderOrThrow(
                            minecraft.level.dimensionType().effectsLocation().equals(ResourceLocation.parse("minecraft:overworld"))
                                    ? net.minecraft.world.level.dimension.BuiltinDimensionTypes.OVERWORLD
                                    : net.minecraft.world.level.dimension.BuiltinDimensionTypes.OVERWORLD);

            ClientLevel.ClientLevelData data = new ClientLevel.ClientLevelData(
                    minecraft.level.getDifficulty(),
                    minecraft.level.getLevelData().isHardcore(),
                    false);

            ClientLevel level = new ClientLevel(
                    null,                       // 探针：故意传 null，看 ClientLevel 是否容忍
                    data,
                    key,
                    dimensionType,
                    2,                          // serverSimulationDistance
                    2,                          // serverViewDistance
                    minecraft::getProfiler,
                    minecraft.levelRenderer,
                    false,
                    0L);

            LEVELS.put(dimensionId, level);
            lastResult = "ok " + dimensionId;
            LOGGER.info("created remote ClientLevel for {}", dimensionId);
            return level;
        } catch (Throwable t) {
            lastResult = "failed " + t.getClass().getSimpleName() + ": " + t.getMessage();
            LOGGER.error("failed to create remote ClientLevel for {}", dimensionId, t);
            return null;
        }
    }

    public static int size() {
        return LEVELS.size();
    }
}
