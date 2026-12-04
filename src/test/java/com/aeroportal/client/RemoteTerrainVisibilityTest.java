package com.aeroportal.client;

import com.aeroportal.portal.PortalGeometry;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.world.phys.AABB;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class RemoteTerrainVisibilityTest {
    @Test
    void reportedRotatedExitKeepsLeftCenterAndRightTerrain() {
        Vector3d eye = new Vector3d(10011.625, -57.380, 100004.757);
        Quaternionf rotation = PortalCameraOrientation.toRotation(
                new PortalCameraOrientation.YawPitchRoll(-1.56f, 23.69f, 0.0f));
        Matrix4f view = PortalCameraOrientation.viewMatrix(rotation);
        Matrix4f base = new Matrix4f().perspective((float) Math.toRadians(70), 1920f / 1129f, 0.05f, 192f);
        PortalGeometry exit = new PortalGeometry(new Vector3d(10011, -59, 100005.5),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        Matrix4f oblique = PortalRenderHook.obliqueProjection(base, null, exit, eye,
                new Quaternionf(rotation).conjugate(), null, null, false);
        Frustum frustum = new Frustum(view, oblique);
        frustum.prepare(eye.x, eye.y, eye.z);
        Frustum baseFrustum = new Frustum(view, base);
        baseFrustum.prepare(eye.x, eye.y, eye.z);
        for (int chunkX : new int[]{624, 625, 626}) {
            AABB terrain = new AABB(chunkX * 16, -64, 100016, chunkX * 16 + 16, -10, 100048);
            assertTrue(baseFrustum.isVisible(terrain), "base projection culled exit terrain: x=" + chunkX);
            assertTrue(frustum.isVisible(terrain), "visible exit terrain was culled: x=" + chunkX);
        }
        assertFalse(frustum.isVisible(new AABB(10000, -64, 99952, 10016, -59, 99968)));
    }
}
