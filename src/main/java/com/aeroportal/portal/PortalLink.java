package com.aeroportal.portal;

import java.util.UUID;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import org.joml.Vector3d;

/** 一对门（单条有向记录；双向门由共享 {@code pairId} 的正/反两条记录组成）。 */
public record PortalLink(UUID id, UUID pairId, PortalEndpoint a, PortalEndpoint b,
                         ResourceKey<Level> dimA, ResourceKey<Level> dimB) {

    public PortalLink {
        if (pairId == null) {
            pairId = id;
        }
    }

    public PortalLink(UUID id, PortalEndpoint a, PortalEndpoint b,
                      ResourceKey<Level> dimA, ResourceKey<Level> dimB) {
        this(id, id, a, b, dimA, dimB);
    }

    public static PortalLink of(UUID id, PortalEndpoint a, PortalEndpoint b,
                                ResourceKey<Level> dimA, ResourceKey<Level> dimB) {
        return new PortalLink(id, id, a, b, dimA, dimB);
    }

    public static PortalLink of(UUID id, UUID pairId, PortalEndpoint a, PortalEndpoint b,
                                ResourceKey<Level> dimA, ResourceKey<Level> dimB) {
        return new PortalLink(id, pairId, a, b, dimA, dimB);
    }

    public CompoundTag toTag() {
        CompoundTag tag = new CompoundTag();
        tag.putUUID("id", id);
        tag.putUUID("pairId", pairId);
        tag.put("a", a.toTag());
        tag.put("b", b.toTag());
        tag.putString("dimA", dimA.location().toString());
        tag.putString("dimB", dimB.location().toString());
        return tag;
    }

    /**
     * 旧存档把水平门面停在 1 格厚门框层的中心（nCoord + 0.5），比可行走面低半格。
     *
     * <p>实机（2026-12-06 10:59）：门面 -59.5、黑曜石层顶面 -59.0、玩家脚位 -59.0，
     * 511 个采样 signedDistance 恒为 +0.5、crossing 恒为 false —— 脚永远够不到平面。
     * 读取时把"水平且停在半格"的平面平移到法向所指的进入面；竖直墙门（法向水平）不动。
     */
    static PortalEndpoint normalizePlaneToEntryFace(PortalEndpoint endpoint) {
        Vector3d normal = new Vector3d(endpoint.axisW()).cross(endpoint.axisH());
        if (!(normal.lengthSquared() > 1.0e-12)) {
            return endpoint;
        }
        normal.normalize();
        if (Math.abs(normal.y) <= 0.99) {
            return endpoint;
        }
        Vector3d origin = new Vector3d(endpoint.localOrigin());
        double along = origin.dot(normal);
        double fraction = along - Math.floor(along);
        if (Math.abs(fraction - 0.5) > 1.0e-6) {
            return endpoint;
        }
        // 法向已经指向进入侧（扫描器会把 axisW 翻向玩家），因此沿法向推进半格就落在进入面上。
        origin.fma(0.5, normal);
        return new PortalEndpoint(endpoint.space(), origin, endpoint.axisW(), endpoint.axisH(),
                endpoint.width(), endpoint.height());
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
        UUID id = tag.getUUID("id");
        // 旧存档没有 pairId 字段时退回各自 id，保证向后兼容
        UUID pairId = tag.contains("pairId", Tag.TAG_INT_ARRAY) ? tag.getUUID("pairId") : id;
        return new PortalLink(
                id,
                pairId,
                normalizePlaneToEntryFace(PortalEndpoint.fromTag(tag.getCompound("a"))),
                normalizePlaneToEntryFace(PortalEndpoint.fromTag(tag.getCompound("b"))),
                ResourceKey.create(Registries.DIMENSION, ResourceLocation.parse(tag.getString("dimA"))),
                ResourceKey.create(Registries.DIMENSION, ResourceLocation.parse(tag.getString("dimB"))));
    }

    private static void requireKey(CompoundTag tag, String key, int type) {
        if (!tag.contains(key, type)) {
            throw new IllegalArgumentException("portal link entry is missing required field '" + key + "'");
        }
    }
}