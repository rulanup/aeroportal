package com.aeroportal.compat.create.bridge;

import com.simibubi.create.content.trains.graph.DimensionPalette;
import com.simibubi.create.content.trains.graph.TrackNodeLocation.DiscoveredLocation;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

/** Create indexes nodes by the half-block grid. Travel and clipping need the actual point. */
public final class CurveNode extends DiscoveredLocation {
    public static final int WIRE_MARKER = Integer.MIN_VALUE;
    private final Vec3 exact;

    public final Vec3 planeNormal;

    public CurveNode(ResourceKey<Level> dimension, Vec3 exact, Vec3 planeNormal) {
        super(dimension, exact);
        this.exact = exact;
        this.planeNormal = planeNormal;
        forceNode();
    }

    @Override
    public Vec3 getLocation() {
        return exact;
    }

    @Override
    public CompoundTag write(DimensionPalette palette) {
        CompoundTag tag = super.write(palette);
        tag.putDouble("AeroCurveX", exact.x);
        tag.putDouble("AeroCurveY", exact.y);
        tag.putDouble("AeroCurveZ", exact.z);
        tag.putDouble("AeroCurveNormalX", planeNormal.x);
        tag.putDouble("AeroCurveNormalZ", planeNormal.z);
        return tag;
    }

    @Override
    public void send(FriendlyByteBuf buf, DimensionPalette palette) {
        buf.writeVarInt(getX());
        buf.writeShort(getY());
        buf.writeVarInt(getZ());
        buf.writeVarInt(WIRE_MARKER);
        buf.writeVarInt(palette.encode(dimension));
        buf.writeVec3(exact);
        buf.writeVec3(planeNormal);
    }
}
