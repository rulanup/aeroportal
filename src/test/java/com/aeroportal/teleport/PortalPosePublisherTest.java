package com.aeroportal.teleport;

import com.aeroportal.net.PortalPosePayload;
import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.Pose;
import java.util.UUID;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PortalPosePublisherTest {
    @Test void measuresDistanceToTheWholeRectangleIncludingWideHorizontalPortals() {
        var g = new PortalGeometry(new Vector3d(-100, 5, -16), new Vector3d(1, 0, 0),
                new Vector3d(0, 0, -1), 128, 10.5);
        assertEquals(4, PortalPosePublisher.distanceSquared(g, new Vec3(26, 7, -20)));
        assertEquals(13, PortalPosePublisher.distanceSquared(g, new Vec3(30, 5, -13)));
        assertEquals(0, PortalPosePublisher.distanceSquared(g, new Vec3(-100, 5, -26.5)));
    }

    @Test void nearestLinksWinRegardlessOfInsertionOrder() {
        var poses = new PortalPosePayload.Endpoints(Pose.IDENTITY, Pose.IDENTITY);
        var nearest = new PortalPosePublisher();
        nearest.offer(new UUID(1, 0), 49 * 49, poses);
        nearest.offer(new UUID(2, 0), Double.NaN, poses);
        assertTrue(nearest.samples().isEmpty());
        for (int i = 30; i >= 0; i--) nearest.offer(new UUID(0, i), i * i, poses);
        assertEquals(PortalPosePayload.MAX_LINKS, nearest.samples().size());
        for (int i = 0; i < PortalPosePayload.MAX_LINKS; ++i) {
            assertTrue(nearest.samples().containsKey(new UUID(0, i)));
        }
        var tie = new PortalPosePublisher();
        for (int i = 30; i >= 0; i--) tie.offer(new UUID(0, i), 4, poses);
        assertEquals(nearest.samples().keySet(), tie.samples().keySet());
    }
}
