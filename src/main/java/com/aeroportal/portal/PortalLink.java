package com.aeroportal.portal;

import java.util.UUID;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;

/** 一对门。v1 固定双向。 */
public record PortalLink(UUID id, PortalEndpoint a, PortalEndpoint b,
                         ResourceKey<Level> dimA, ResourceKey<Level> dimB) {

    public static PortalLink of(UUID id, PortalEndpoint a, PortalEndpoint b,
                                ResourceKey<Level> dimA, ResourceKey<Level> dimB) {
        return new PortalLink(id, a, b, dimA, dimB);
    }

    public CompoundTag toTag() {
        CompoundTag tag = new CompoundTag();
        tag.putUUID("id", id);
        tag.put("a", a.toTag());
        tag.put("b", b.toTag());
        tag.putString("dimA", dimA.location().toString());
        tag.putString("dimB", dimB.location().toString());
        return tag;
    }

    public static PortalLink fromTag(CompoundTag tag) {
        // 必需字段必须显式校验：缺 a/b 时 getCompound 会返回一个空 CompoundTag，
        // PortalEndpoint.fromTag 再靠 getDouble 默认值补成"原点 0、尺寸 0"的世界门。
        // 那种垃圾门会占住 UUID 并进入传送逻辑，比"读不出来"更难排查。
        requireKey(tag, "id", Tag.TAG_INT_ARRAY);
        requireKey(tag, "a", Tag.TAG_COMPOUND);
        requireKey(tag, "b", Tag.TAG_COMPOUND);
        requireKey(tag, "dimA", Tag.TAG_STRING);
        requireKey(tag, "dimB", Tag.TAG_STRING);
        return new PortalLink(
                tag.getUUID("id"),
                PortalEndpoint.fromTag(tag.getCompound("a")),
                PortalEndpoint.fromTag(tag.getCompound("b")),
                ResourceKey.create(Registries.DIMENSION, ResourceLocation.parse(tag.getString("dimA"))),
                ResourceKey.create(Registries.DIMENSION, ResourceLocation.parse(tag.getString("dimB"))));
    }

    private static void requireKey(CompoundTag tag, String key, int type) {
        if (!tag.contains(key, type)) {
            throw new IllegalArgumentException("portal link entry is missing required field '" + key + "'");
        }
    }
}