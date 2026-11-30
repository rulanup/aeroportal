package com.aeroportal.portal;

import java.util.UUID;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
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
        return new PortalLink(
                tag.getUUID("id"),
                PortalEndpoint.fromTag(tag.getCompound("a")),
                PortalEndpoint.fromTag(tag.getCompound("b")),
                ResourceKey.create(Registries.DIMENSION, ResourceLocation.parse(tag.getString("dimA"))),
                ResourceKey.create(Registries.DIMENSION, ResourceLocation.parse(tag.getString("dimB"))));
    }
}
