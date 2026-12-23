package com.aeroportal.client;

import static org.junit.jupiter.api.Assertions.*;

import com.aeroportal.portal.PortalGeometry;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

class SameLevelTrainClipTest {
    @Test
    void facingPortalsUseTheCurrentExitPlaneAtEachRecursionDepth() {
        var south = new PortalGeometry(new Vector3d(-2, 64, 0.5), new Vector3d(1, 0, 0),
                new Vector3d(0, 1, 0), 4, 5);
        var north = new PortalGeometry(new Vector3d(2, 64, 40.5), new Vector3d(-1, 0, 0),
                new Vector3d(0, 1, 0), 4, 5);
        assertFalse(PortalRenderContext.isRendering());
        PortalRenderContext.push(south, north, new Vec3(0, 66, 43.5));
        try {
            assertSlice(north, 40.5, -1);
            PortalRenderContext.push(north, south, new Vec3(0, 66, -2.5));
            try {
                assertSlice(south, 0.5, 1);
            } finally {
                PortalRenderContext.pop();
            }
            assertSlice(north, 40.5, -1);
        } finally {
            PortalRenderContext.pop();
        }
        assertFalse(PortalRenderContext.isRendering());
    }

    private static void assertSlice(PortalGeometry exit, double z, int direction) {
        var layer = PortalRenderContext.current();
        assertSame(exit, layer.destination());
        assertTrue(layer.sameDimension());
        Vec3 eye = layer.virtualCameraPos();
        var rotation = new Quaternionf();
        if (direction > 0) {
            rotation.rotateY((float) Math.PI);
        }
        var plane = ObliqueProjection.destinationClipPlane(layer.destination(),
                new Vector3d(eye.x, eye.y, eye.z), rotation, PortalRenderHook.effectiveObliqueForwardOffset(exit, 3));
        assertNotNull(plane);
        assertEquals(0, -3 * plane.z + plane.w, 1e-5);
        assertTrue(-3.01 * plane.z + plane.w > 0);
        assertTrue(-2.99 * plane.z + plane.w < 0);
        // The origin of the exit carriage can still be behind the plane. Its box spans it.
        var anchor = new Vec3(0, 65, z - direction * 2);
        assertTrue(PortalRenderContext.shouldRenderEntityInPortal(exit,
                new AABB(-1, 65, z - 3, 1, 68, z + 3), anchor));
        assertFalse(PortalRenderContext.shouldRenderEntityInPortal(exit,
                new AABB(-1, 65, anchor.z - 1, 1, 68, anchor.z + 1), anchor));
    }
}
