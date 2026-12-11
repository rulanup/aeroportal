package com.aeroportal.client;

import com.mojang.blaze3d.vertex.VertexConsumer;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PortalApertureVertexConsumerTest {

    @Test
    void bakedModelClippingIsRestrictedToNonBlockEntityGeometry() {
        assertFalse(PortalApertureClipContext.shouldClipBakedModel(true),
                "block-entity geometry is shared with the main world and must not be baked-clipped");
        assertTrue(PortalApertureClipContext.shouldClipBakedModel(false));
    }

    @Test
    void clipsBakedQuadInWorldSpaceAndInterpolatesVertexAttributes() {
        BlockPos sectionOrigin = new BlockPos(32, 64, -16);
        PortalApertureClipMath.Plane plane = new PortalApertureClipMath.Plane(0, 0, 1, 0);
        CapturingVertexConsumer output = new CapturingVertexConsumer();
        PortalApertureVertexConsumer clipped = new PortalApertureVertexConsumer(
                output, plane, sectionOrigin);

        addVertex(clipped, -1, -1, 15, 0, 0.0F);
        addVertex(clipped, 1, -1, 17, 100, 1.0F);
        addVertex(clipped, 1, 1, 17, 200, 1.0F);
        addVertex(clipped, -1, 1, 15, 0, 0.0F);
        clipped.finish();

        assertEquals(8, output.vertices.size(), "the clipped polygon is emitted as two valid quad triangles");
        assertTrue(output.vertices.stream().allMatch(vertex -> vertex.z + sectionOrigin.getZ() >= -1.0e-6),
                "no emitted vertex may remain in the negative half-space");
        CapturedVertex cutVertex = output.vertices.stream()
                .filter(vertex -> Math.abs(vertex.z + sectionOrigin.getZ()) <= 1.0e-6
                        && Math.abs(vertex.x + sectionOrigin.getX() - 32.0) <= 1.0e-6
                        && Math.abs(vertex.y + sectionOrigin.getY() - 63.0) <= 1.0e-6)
                .findFirst()
                .orElseThrow(() -> new AssertionError("expected the lower clipping-edge intersection"));
        assertEquals(50, cutVertex.red);
        assertEquals(0.5F, cutVertex.u, 1.0e-6F);
    }

    @Test
    void cameraRelativeKineticVerticesUseTheExactCameraWorldOrigin() {
        double cameraZ = 10.25;
        org.joml.Vector3d exactCameraOrigin = new org.joml.Vector3d(0.5, 0.5, cameraZ);
        PortalApertureClipMath.Plane plane = new PortalApertureClipMath.Plane(0, 0, 1, -10.5);
        CapturingVertexConsumer output = new CapturingVertexConsumer();
        PortalApertureVertexConsumer clipped = new PortalApertureVertexConsumer(
                output, plane, exactCameraOrigin);

        // KBER's posed vertices are camera-relative: world z=10.25 and 10.75 become 0 and 0.5.
        addVertex(clipped, -0.5F, -0.5F, 0.0F, 0, 0.0F);
        addVertex(clipped, 0.5F, -0.5F, 0.5F, 100, 1.0F);
        addVertex(clipped, 0.5F, 0.5F, 0.5F, 200, 1.0F);
        addVertex(clipped, -0.5F, 0.5F, 0.0F, 0, 0.0F);
        clipped.finish();

        assertTrue(output.vertices.stream().anyMatch(vertex -> Math.abs(vertex.z - 0.25F) <= 1.0e-6F),
                "the world plane z=10.5 intersects camera-relative vertices at z=0.25");
    }

    @Test
    void seamOnlyClipEmitsNoAreaFromAQuadCrossingThePortalPlane() {
        PortalApertureClipMath.Plane plane = new PortalApertureClipMath.Plane(0, 0, 1, 0);
        CapturingVertexConsumer output = new CapturingVertexConsumer();
        PortalApertureVertexConsumer clipped = new PortalApertureVertexConsumer(
                output, plane, new org.joml.Vector3d(), true);

        addVertex(clipped, -1.0F, -1.0F, -1.0F, 0, 0.0F);
        addVertex(clipped, 1.0F, -1.0F, 1.0F, 100, 1.0F);
        addVertex(clipped, 1.0F, 1.0F, 1.0F, 200, 1.0F);
        addVertex(clipped, -1.0F, 1.0F, -1.0F, 0, 0.0F);
        clipped.finish();

        assertTrue(output.vertices.isEmpty(),
                "opposed half-spaces leave only a zero-area line and emit no shaft surface");
    }

    private static void addVertex(PortalApertureVertexConsumer consumer,
                                  float x, float y, float z, int red, float u) {
        consumer.addVertex(x, y, z)
                .setColor(red, 0, 0, 255)
                .setUv(u, 0.25F)
                .setUv1(0, 0)
                .setUv2(240, 240)
                .setNormal(0.0F, 0.0F, 1.0F);
    }

    private record CapturedVertex(float x, float y, float z, int red, int green, int blue, int alpha,
                                  float u, float v, int overlayU, int overlayV,
                                  int lightU, int lightV, float normalX, float normalY, float normalZ) {
    }

    private static final class CapturingVertexConsumer implements VertexConsumer {
        private final List<CapturedVertex> vertices = new ArrayList<>();
        private float x;
        private float y;
        private float z;
        private int red;
        private int green;
        private int blue;
        private int alpha;
        private float u;
        private float v;
        private int overlayU;
        private int overlayV;
        private int lightU;
        private int lightV;

        @Override
        public VertexConsumer addVertex(float x, float y, float z) {
            this.x = x;
            this.y = y;
            this.z = z;
            return this;
        }

        @Override
        public VertexConsumer setColor(int red, int green, int blue, int alpha) {
            this.red = red;
            this.green = green;
            this.blue = blue;
            this.alpha = alpha;
            return this;
        }

        @Override
        public VertexConsumer setUv(float u, float v) {
            this.u = u;
            this.v = v;
            return this;
        }

        @Override
        public VertexConsumer setUv1(int u, int v) {
            this.overlayU = u;
            this.overlayV = v;
            return this;
        }

        @Override
        public VertexConsumer setUv2(int u, int v) {
            this.lightU = u;
            this.lightV = v;
            return this;
        }

        @Override
        public VertexConsumer setNormal(float x, float y, float z) {
            vertices.add(new CapturedVertex(this.x, this.y, this.z, red, green, blue, alpha,
                    u, v, overlayU, overlayV, lightU, lightV, x, y, z));
            return this;
        }
    }
}
