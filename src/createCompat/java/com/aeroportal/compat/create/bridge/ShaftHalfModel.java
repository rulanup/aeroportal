package com.aeroportal.compat.create.bridge;

import com.aeroportal.client.PortalApertureClipMath.Plane;
import com.aeroportal.client.PortalApertureVertexConsumer;
import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.engine_room.flywheel.api.model.Model;
import dev.engine_room.flywheel.api.model.Mesh;
import dev.engine_room.flywheel.api.vertex.MutableVertexList;
import dev.engine_room.flywheel.lib.memory.MemoryBlock;
import dev.engine_room.flywheel.lib.model.QuadMesh;
import dev.engine_room.flywheel.lib.model.SimpleModel;
import dev.engine_room.flywheel.lib.model.SimpleQuadMesh;
import dev.engine_room.flywheel.lib.vertex.FullVertexView;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import org.joml.Vector4f;
import org.joml.Vector4fc;

/** Clips the Create shaft's unrotated, vertical Flywheel model at local Y = 0.5. */
public final class ShaftHalfModel {
    private ShaftHalfModel() {
    }

    public static Model clip(Model original, boolean keepUpper) {
        double normal = keepUpper ? 1.0 : -1.0;
        Plane plane = new Plane(0.0, normal, 0.0, -0.5 * normal);
        List<Model.ConfiguredMesh> result = new ArrayList<>(original.meshes().size());
        for (Model.ConfiguredMesh configured : original.meshes()) {
            if (!(configured.mesh() instanceof QuadMesh mesh)) {
                return original;
            }
            QuadMesh clipped = clipMesh(mesh, plane);
            if (clipped != null) {
                result.add(new Model.ConfiguredMesh(configured.material(), clipped));
            }
        }
        return result.isEmpty() ? original : new SimpleModel(result);
    }

    /**
     * Retains the model's configured meshes and materials while collapsing every vertex to the
     * center seam. The backend still owns a valid RotatingInstance/Instancer entry, but every
     * resulting triangle has zero area and contributes no shaft pixels.
     */
    public static Model seamOnly(Model original) {
        List<Model.ConfiguredMesh> result = new ArrayList<>(original.meshes().size());
        for (Model.ConfiguredMesh configured : original.meshes()) {
            Mesh source = configured.mesh();
            if (source.vertexCount() > 0) {
                result.add(new Model.ConfiguredMesh(configured.material(), new SeamMesh(source)));
            }
        }
        return result.isEmpty() ? original : new SimpleModel(result);
    }

    /** Preserves the source mesh's index sequence and all non-position vertex attributes. */
    private static final class SeamMesh implements Mesh {
        private static final Vector4fc BOUNDS = new Vector4f(0.5f, 0.5f, 0.5f, 0.0f);

        private final Mesh source;

        private SeamMesh(Mesh source) {
            this.source = source;
        }

        @Override
        public int vertexCount() {
            return source.vertexCount();
        }

        @Override
        public void write(MutableVertexList output) {
            source.write(output);
            for (int vertex = 0; vertex < source.vertexCount(); vertex++) {
                output.x(vertex, 0.5f);
                output.y(vertex, 0.5f);
                output.z(vertex, 0.5f);
            }
        }

        @Override
        public dev.engine_room.flywheel.api.model.IndexSequence indexSequence() {
            return source.indexSequence();
        }

        @Override
        public int indexCount() {
            return source.indexCount();
        }

        @Override
        public Vector4fc boundingSphere() {
            return BOUNDS;
        }
    }

    private static QuadMesh clipMesh(QuadMesh mesh, Plane plane) {
        int count = mesh.vertexCount();
        if (count == 0) {
            return null;
        }

        MemoryBlock input = MemoryBlock.malloc(count * FullVertexView.STRIDE);
        // A quad clipped against one plane has at most five vertices, emitted as three quads.
        MemoryBlock output = null;
        boolean retained = false;
        try {
            output = MemoryBlock.mallocTracked(3L * count * FullVertexView.STRIDE);
            FullVertexView original = new FullVertexView();
            original.ptr(input.ptr());
            original.vertexCount(count);
            mesh.write(original);

            FullVertexView clipped = new FullVertexView();
            clipped.ptr(output.ptr());
            VertexWriter writer = new VertexWriter(clipped);
            PortalApertureVertexConsumer consumer = new PortalApertureVertexConsumer(writer, plane, BlockPos.ZERO);
            for (int vertex = 0; vertex < count; vertex++) {
                int overlay = original.overlay(vertex);
                int light = original.light(vertex);
                consumer.addVertex(original.x(vertex), original.y(vertex), original.z(vertex))
                        .setColor(Math.round(original.r(vertex) * 255), Math.round(original.g(vertex) * 255),
                                Math.round(original.b(vertex) * 255), Math.round(original.a(vertex) * 255))
                        .setUv(original.u(vertex), original.v(vertex))
                        .setUv1(overlay & 0xffff, overlay >>> 16)
                        .setUv2(light & 0xffff, light >>> 16)
                        .setNormal(original.normalX(vertex), original.normalY(vertex), original.normalZ(vertex));
            }
            consumer.finish();
            if (writer.vertex < 0) {
                return null;
            }
            clipped.vertexCount(writer.vertex + 1);
            clipped.nativeMemoryOwner(output);
            QuadMesh result = new SimpleQuadMesh(clipped);
            retained = true;
            return result;
        } finally {
            input.free();
            if (!retained && output != null) {
                output.free();
            }
        }
    }

    private static final class VertexWriter implements VertexConsumer {
        private final FullVertexView output;
        private int vertex = -1;

        private VertexWriter(FullVertexView output) {
            this.output = output;
        }

        @Override
        public VertexConsumer addVertex(float x, float y, float z) {
            vertex++;
            output.x(vertex, x);
            output.y(vertex, y);
            output.z(vertex, z);
            return this;
        }

        @Override
        public VertexConsumer setColor(int r, int g, int b, int a) {
            output.r(vertex, r / 255.0F);
            output.g(vertex, g / 255.0F);
            output.b(vertex, b / 255.0F);
            output.a(vertex, a / 255.0F);
            return this;
        }

        @Override
        public VertexConsumer setUv(float u, float v) {
            output.u(vertex, u);
            output.v(vertex, v);
            return this;
        }

        @Override
        public VertexConsumer setUv1(int u, int v) {
            output.overlay(vertex, u | v << 16);
            return this;
        }

        @Override
        public VertexConsumer setUv2(int u, int v) {
            output.light(vertex, u | v << 16);
            return this;
        }

        @Override
        public VertexConsumer setNormal(float x, float y, float z) {
            output.normalX(vertex, x);
            output.normalY(vertex, y);
            output.normalZ(vertex, z);
            return this;
        }
    }
}
