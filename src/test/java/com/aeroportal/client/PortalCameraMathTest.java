package com.aeroportal.client;

import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.Pose;
import org.joml.Quaterniond;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PortalCameraMathTest {

    private static PortalGeometry a() {
        return new PortalGeometry(new Vector3d(0, 0, 0), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
    }

    private static PortalGeometry b() {
        return new PortalGeometry(new Vector3d(10, 0, 0), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
    }

    @Test
    void testVirtualCameraIsMirrored() {
        Pose cam = new Pose(new Vector3d(1, 1, 2), new Quaterniond());
        Pose virt = PortalCameraMath.virtualCamera(a(), b(), cam);
        assertNotNull(virt);
        assertEquals(11.0, virt.position().x, 1e-9);
        assertEquals(1.0, virt.position().y, 1e-9);
        assertEquals(-2.0, virt.position().z, 1e-9);
    }

    @Test
    void testCameraBehindPortalIsRejected() {
        Pose cam = new Pose(new Vector3d(1, 1, -2), new Quaterniond());
        assertNull(PortalCameraMath.virtualCamera(a(), b(), cam));
    }

    @Test
    void testCameraOnPlaneIsRejected() {
        Pose cam = new Pose(new Vector3d(1, 1, 0), new Quaterniond());
        assertNull(PortalCameraMath.virtualCamera(a(), b(), cam));
    }

    @Test
    void testVirtualCameraLooksThroughDestination() {
        // 真实相机朝 -Z 看向 A；虚拟相机应位于 B 的背面、朝 +Z 看向 B
        Pose cam = new Pose(new Vector3d(1, 1, 2), new Quaterniond());
        Pose virt = PortalCameraMath.virtualCamera(a(), b(), cam);
        assertNotNull(virt);
        Vector3d forward = virt.rotate(new Vector3d(0, 0, -1));
        assertEquals(1.0, forward.z, 1e-9);
        // 虚拟相机在 B 的负侧（背面）——这是构造出来的，不是 bug
        assertTrue(b().signedDistance(virt.position()) < 0.0);
    }
}