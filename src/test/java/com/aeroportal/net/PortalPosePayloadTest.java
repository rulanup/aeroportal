package com.aeroportal.net;

import com.aeroportal.portal.Pose;
import io.netty.buffer.Unpooled;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import net.minecraft.resources.ResourceLocation;
import org.joml.Quaterniond;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PortalPosePayloadTest {
    private static final ResourceLocation DIM = ResourceLocation.parse("minecraft:overworld");

    @Test void preservesTwoMountedPosesAndIdentityAtPlotCoordinates() {
        var a = new Pose(new Vector3d(20_481_032.1234567, -53.803242, -20_481_291.13965),
                new Quaterniond().rotateY(1.469));
        var b = new Pose(new Vector3d(32, 107.4, 68), new Quaterniond().rotateX(.33));
        var original = new PortalPosePayload(DIM, 96543211, Map.of(
                new UUID(1, 3), new PortalPosePayload.Endpoints(a, b),
                new UUID(4, 6), new PortalPosePayload.Endpoints(Pose.IDENTITY, a)));
        var bytes = Unpooled.buffer();
        try {
            PortalPosePayload.STREAM_CODEC.encode(bytes, original);
            assertEquals(original, PortalPosePayload.STREAM_CODEC.decode(bytes));
            assertEquals(0, bytes.readableBytes());
        } finally {
            bytes.release();
        }
    }

    @Test void badLengthsDuplicatesAndInvalidTransformsAreRejected() {
        var bytes = Unpooled.buffer();
        try {
            ResourceLocation.STREAM_CODEC.encode(bytes, DIM);
            bytes.writeLong(10).writeByte(PortalPosePayload.MAX_LINKS + 1);
            assertThrows(IllegalArgumentException.class, () -> PortalPosePayload.STREAM_CODEC.decode(bytes));
            bytes.clear();
            ResourceLocation.STREAM_CODEC.encode(bytes, DIM);
            bytes.writeLong(10).writeByte(2);
            for (int i = 0; i < 2; i++) {
                bytes.writeLong(1).writeLong(1).writeBoolean(true).writeBoolean(true);
            }
            assertThrows(IllegalArgumentException.class, () -> PortalPosePayload.STREAM_CODEC.decode(bytes));
            assertThrows(IllegalArgumentException.class, () -> new PortalPosePayload.Endpoints(
                    Pose.IDENTITY, new Pose(new Vector3d(Double.NaN, 1, 2), new Quaterniond())));
            assertThrows(IllegalArgumentException.class, () -> new PortalPosePayload.Endpoints(
                    Pose.IDENTITY, new Pose(new Vector3d(), new Quaterniond(0, 0, 0, 0))));
        } finally {
            bytes.release();
        }
    }

    @Test void packetSizeAndSnapshotOwnershipAreBounded() {
        var map = new LinkedHashMap<UUID, PortalPosePayload.Endpoints>();
        var body = new Pose(new Vector3d(12.25, 4, 5), new Quaterniond());
        for (int i = 0; i < PortalPosePayload.MAX_LINKS; ++i) {
            map.put(new UUID(0, i), new PortalPosePayload.Endpoints(body, body));
        }
        var packet = new PortalPosePayload(DIM, 4, map);
        body.position().zero();
        assertEquals(12.25, packet.poses().get(new UUID(0, 0)).a().position().x);
        map.put(new UUID(1, 1), new PortalPosePayload.Endpoints(body, body));
        assertThrows(IllegalArgumentException.class, () -> new PortalPosePayload(DIM, 4, map));
        assertEquals(PortalPosePayload.MAX_LINKS, packet.poses().size());
        var bytes = Unpooled.buffer();
        try {
            PortalPosePayload.STREAM_CODEC.encode(bytes, packet);
            assertTrue(bytes.readableBytes() <= 2112);
        } finally {
            bytes.release();
        }
    }
}
