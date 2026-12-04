package com.aeroportal.client;

import com.aeroportal.net.PortalDimensionStatePayload;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;

/** 远端维度的不可变构建、光照与天空环境快照。 */
public record RemoteDimensionState(ResourceKey<Level> dimension, int minBuildHeight, int height,
                                   ResourceLocation dimensionTypeId, ResourceLocation effectsId,
                                   boolean hasSkyLight, boolean hasCeiling, boolean ultraWarm,
                                   float ambientLight, long gameTime, long dayTime,
                                   float rainLevel, float thunderLevel) {

    public static RemoteDimensionState fromPayload(PortalDimensionStatePayload payload) {
        ResourceKey<Level> dimension = ResourceKey.create(Registries.DIMENSION,
                ResourceLocation.parse(payload.dimension()));
        return new RemoteDimensionState(dimension, payload.minBuildHeight(), payload.height(),
                ResourceLocation.parse(payload.dimensionType()), ResourceLocation.parse(payload.effects()),
                payload.hasSkyLight(), payload.hasCeiling(), payload.ultraWarm(), payload.ambientLight(),
                payload.gameTime(), payload.dayTime(), payload.rainLevel(), payload.thunderLevel());
    }
}
