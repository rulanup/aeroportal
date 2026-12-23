package com.aeroportal.net;

import com.aeroportal.AeroPortals;
import com.aeroportal.portal.Pose;
import io.netty.buffer.ByteBuf;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import org.joml.Quaterniond;
import org.joml.Vector3d;

/** Exact server poses, separate from Sable's interpolated camera pose. Only nearby moving links. */
public record PortalPosePayload(ResourceLocation dimension, long tick, Map<UUID, Endpoints> poses)
        implements CustomPacketPayload {
    public static final int MAX_LINKS = 16;
    public static final Type<PortalPosePayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath(AeroPortals.MODID, "moving_portal_poses"));

    public record Endpoints(Pose a, Pose b) {
        public Endpoints {
            a = checkedCopy(a);
            b = checkedCopy(b);
        }

        private static Pose checkedCopy(Pose pose) {
            if (!pose.position().isFinite() || !pose.rotation().isFinite()
                    || Math.abs(pose.rotation().lengthSquared() - 1) > 1.0e-6) {
                throw new IllegalArgumentException("Invalid moving portal pose");
            }
            return new Pose(pose.position(), pose.rotation());
        }
    }

    public PortalPosePayload {
        if (poses.size() > MAX_LINKS) throw new IllegalArgumentException("Too many moving portals");
        poses = Map.copyOf(poses);
    }

    @Override
    public Type<PortalPosePayload> type() {
        return TYPE;
    }

    public static final StreamCodec<ByteBuf, PortalPosePayload> STREAM_CODEC = new StreamCodec<>() {
        @Override
        public void encode(ByteBuf out, PortalPosePayload payload) {
            ResourceLocation.STREAM_CODEC.encode(out, payload.dimension);
            out.writeLong(payload.tick);
            out.writeByte(payload.poses.size());
            payload.poses.forEach((id, samples) -> {
                out.writeLong(id.getMostSignificantBits());
                out.writeLong(id.getLeastSignificantBits());
                writePose(out, samples.a);
                writePose(out, samples.b);
            });
        }

        @Override
        public PortalPosePayload decode(ByteBuf in) {
            var dimension = ResourceLocation.STREAM_CODEC.decode(in);
            long tick = in.readLong();
            int count = in.readUnsignedByte();
            if (count > MAX_LINKS) throw new IllegalArgumentException("Too many moving portals");
            var entries = new LinkedHashMap<UUID, Endpoints>();
            for (int i = 0; i < count; i++) {
                UUID id = new UUID(in.readLong(), in.readLong());
                if (entries.put(id, new Endpoints(readPose(in), readPose(in))) != null) {
                    throw new IllegalArgumentException("Repeated moving portal " + id);
                }
            }
            return new PortalPosePayload(dimension, tick, entries);
        }
    };

    private static void writePose(ByteBuf out, Pose pose) {
        boolean identity = pose.equals(Pose.IDENTITY);
        out.writeBoolean(identity);
        if (identity) return;
        var p = pose.position();
        var q = pose.rotation();
        // Plot coordinates are large. A float conversion here breaks the server's intersection test.
        out.writeDouble(p.x).writeDouble(p.y).writeDouble(p.z);
        out.writeDouble(q.x).writeDouble(q.y).writeDouble(q.z).writeDouble(q.w);
    }

    private static Pose readPose(ByteBuf in) {
        if (in.readBoolean()) return Pose.IDENTITY;
        return new Pose(new Vector3d(in.readDouble(), in.readDouble(), in.readDouble()),
                new Quaterniond(in.readDouble(), in.readDouble(), in.readDouble(), in.readDouble()));
    }
}
