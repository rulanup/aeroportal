package com.aeroportal.client;

import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import org.joml.Vector3d;

/** Clips baked-model quads in world space while preserving and interpolating their vertex data. */
public final class PortalApertureVertexConsumer implements VertexConsumer {

    private final VertexConsumer delegate;
    private final PortalApertureClipMath.Plane plane;
    private final PortalApertureClipMath.Plane flippedPlane;
    private final Vector3d coordinateOrigin;
    private final boolean seamOnly;
    private final List<VertexData> quad = new ArrayList<>(4);
    private VertexData current;

    public PortalApertureVertexConsumer(VertexConsumer delegate,
                                        PortalApertureClipMath.Plane plane,
                                        BlockPos sectionOrigin) {
        this(delegate, plane, new Vector3d(sectionOrigin.getX(), sectionOrigin.getY(), sectionOrigin.getZ()));
    }

    /** Creates a clipper for vertices expressed relative to a fractional world origin. */
    public PortalApertureVertexConsumer(VertexConsumer delegate,
                                        PortalApertureClipMath.Plane plane,
                                        Vector3d coordinateOrigin) {
        this(delegate, plane, coordinateOrigin, false);
    }

    /** Creates a clipper for the zero-volume intersection of two opposed half-spaces. */
    public PortalApertureVertexConsumer(VertexConsumer delegate,
                                        PortalApertureClipMath.Plane plane,
                                        Vector3d coordinateOrigin,
                                        boolean seamOnly) {
        this.delegate = delegate;
        this.plane = plane;
        this.flippedPlane = seamOnly ? plane.flipped() : null;
        this.coordinateOrigin = new Vector3d(coordinateOrigin);
        this.seamOnly = seamOnly;
    }

    @Override
    public VertexConsumer addVertex(float x, float y, float z) {
        finishCurrentVertex();
        current = new VertexData(x, y, z, coordinateOrigin);
        return this;
    }

    @Override
    public VertexConsumer setColor(int red, int green, int blue, int alpha) {
        requireCurrent().setColor(red, green, blue, alpha);
        return this;
    }

    @Override
    public VertexConsumer setUv(float u, float v) {
        requireCurrent().setUv(u, v);
        return this;
    }

    @Override
    public VertexConsumer setUv1(int u, int v) {
        requireCurrent().overlayU = u;
        requireCurrent().overlayV = v;
        return this;
    }

    @Override
    public VertexConsumer setUv2(int u, int v) {
        requireCurrent().lightU = u;
        requireCurrent().lightV = v;
        return this;
    }

    @Override
    public VertexConsumer setNormal(float x, float y, float z) {
        requireCurrent().setNormal(x, y, z);
        return this;
    }

    @Override
    public VertexConsumer misc(VertexFormatElement element, int... values) {
        VertexData vertex = requireCurrent();
        if (vertex.misc == null) {
            vertex.misc = new HashMap<>();
        }
        vertex.misc.put(element, values.clone());
        return this;
    }

    /** Completes the final vertex after the model emitter has sent all of its attributes. */
    public void finish() {
        finishCurrentVertex();
    }

    /** Drops buffered partial vertices without emitting anything (exception / stale frame recovery). */
    public void discard() {
        quad.clear();
        current = null;
    }

    private VertexData requireCurrent() {
        if (current == null) {
            throw new IllegalStateException("Vertex attributes arrived before addVertex");
        }
        return current;
    }

    private void finishCurrentVertex() {
        if (current == null) {
            return;
        }
        quad.add(current);
        current = null;
        if (quad.size() == 4) {
            clipAndEmitQuad();
            quad.clear();
        }
    }

    private void clipAndEmitQuad() {
        List<VertexData> clipped = clipToPlane(quad, plane);
        if (seamOnly) {
            clipped = clipToPlane(clipped, flippedPlane);
        }
        if (clipped.size() < 3) {
            return;
        }

        VertexData first = clipped.get(0);
        for (int i = 1; i < clipped.size() - 1; i++) {
            VertexData b = clipped.get(i);
            VertexData c = clipped.get(i + 1);
            // Section builders use QUADS. A repeated fourth vertex encodes one triangle without
            // shifting the grouping of every baked quad that follows it in the buffer.
            emitQuad(first, b, c, c);
        }
    }

    private List<VertexData> clipToPlane(List<VertexData> vertices,
                                         PortalApertureClipMath.Plane clipPlane) {
        List<Vector3d> positions = new ArrayList<>(vertices.size());
        for (int i = 0; i < vertices.size(); i++) {
            positions.add(vertices.get(i).worldPosition);
        }
        List<PortalApertureClipMath.ClipVertex> clipped =
                PortalApertureClipMath.clipPolygon(clipPlane, positions);
        if (clipped.size() < 3) {
            return List.of();
        }
        List<VertexData> result = new ArrayList<>(clipped.size());
        for (int i = 0; i < clipped.size(); i++) {
            result.add(interpolate(vertices, clipped.get(i)));
        }
        return result;
    }

    private static VertexData interpolate(List<VertexData> vertices,
                                          PortalApertureClipMath.ClipVertex clipped) {
        VertexData start = vertices.get(clipped.edgeStart());
        if (clipped.edgeStart() == clipped.edgeEnd()) {
            return start;
        }
        VertexData end = vertices.get(clipped.edgeEnd());
        return VertexData.interpolate(start, end, clipped.interpolation());
    }

    private void emitQuad(VertexData a, VertexData b, VertexData c, VertexData d) {
        emitVertex(a);
        emitVertex(b);
        emitVertex(c);
        emitVertex(d);
    }

    private void emitVertex(VertexData vertex) {
        delegate.addVertex((float) (vertex.worldPosition.x - coordinateOrigin.x),
                        (float) (vertex.worldPosition.y - coordinateOrigin.y),
                        (float) (vertex.worldPosition.z - coordinateOrigin.z))
                .setColor(vertex.red, vertex.green, vertex.blue, vertex.alpha)
                .setUv(vertex.u, vertex.v)
                .setUv1(vertex.overlayU, vertex.overlayV)
                .setUv2(vertex.lightU, vertex.lightV)
                .setNormal(vertex.normalX, vertex.normalY, vertex.normalZ);
        if (vertex.misc != null) {
            vertex.misc.forEach(delegate::misc);
        }
    }

    private static final class VertexData {
        private final Vector3d worldPosition;
        private int red = 255;
        private int green = 255;
        private int blue = 255;
        private int alpha = 255;
        private float u;
        private float v;
        private int overlayU;
        private int overlayV;
        private int lightU;
        private int lightV;
        private float normalX;
        private float normalY;
        private float normalZ;
        private Map<VertexFormatElement, int[]> misc;

        private VertexData(float x, float y, float z, Vector3d coordinateOrigin) {
            worldPosition = new Vector3d(x + coordinateOrigin.x,
                    y + coordinateOrigin.y, z + coordinateOrigin.z);
        }

        /** 插值交点已在外部换算为世界坐标：直接复用，不再经构造器多 new 一次 Vector3d。 */
        private VertexData(Vector3d worldPosition) {
            this.worldPosition = worldPosition;
        }

        private void setColor(int red, int green, int blue, int alpha) {
            this.red = red;
            this.green = green;
            this.blue = blue;
            this.alpha = alpha;
        }

        private void setUv(float u, float v) {
            this.u = u;
            this.v = v;
        }

        private void setNormal(float x, float y, float z) {
            double length = Math.sqrt(x * x + y * y + z * z);
            if (length > 0.0) {
                normalX = (float) (x / length);
                normalY = (float) (y / length);
                normalZ = (float) (z / length);
            }
        }

        private static VertexData interpolate(VertexData start, VertexData end, double amount) {
            // 与原实现逐位一致：先按 float 截断再 + 0.0 构造世界坐标，不重复偏移 coordinateOrigin。
            VertexData result = new VertexData(new Vector3d(
                    (float) (start.worldPosition.x + (end.worldPosition.x - start.worldPosition.x) * amount) + 0.0,
                    (float) (start.worldPosition.y + (end.worldPosition.y - start.worldPosition.y) * amount) + 0.0,
                    (float) (start.worldPosition.z + (end.worldPosition.z - start.worldPosition.z) * amount) + 0.0));
            result.red = interpolate(start.red, end.red, amount);
            result.green = interpolate(start.green, end.green, amount);
            result.blue = interpolate(start.blue, end.blue, amount);
            result.alpha = interpolate(start.alpha, end.alpha, amount);
            result.u = interpolate(start.u, end.u, amount);
            result.v = interpolate(start.v, end.v, amount);
            result.overlayU = interpolate(start.overlayU, end.overlayU, amount);
            result.overlayV = interpolate(start.overlayV, end.overlayV, amount);
            result.lightU = interpolate(start.lightU, end.lightU, amount);
            result.lightV = interpolate(start.lightV, end.lightV, amount);
            result.setNormal(interpolate(start.normalX, end.normalX, amount),
                    interpolate(start.normalY, end.normalY, amount),
                    interpolate(start.normalZ, end.normalZ, amount));
            if (start.misc != null) {
                start.misc.forEach((element, values) -> {
                    int[] endValues = end.misc == null ? null : end.misc.get(element);
                    Map<VertexFormatElement, int[]> target =
                            result.misc == null ? result.misc = new HashMap<>() : result.misc;
                    if (endValues == null || endValues.length != values.length) {
                        target.put(element, values.clone());
                        return;
                    }
                    int[] mixed = new int[values.length];
                    for (int i = 0; i < values.length; i++) {
                        mixed[i] = interpolate(values[i], endValues[i], amount);
                    }
                    target.put(element, mixed);
                });
            }
            return result;
        }

        private static int interpolate(int start, int end, double amount) {
            return (int) Math.round(start + (end - start) * amount);
        }

        private static float interpolate(float start, float end, double amount) {
            return (float) (start + (end - start) * amount);
        }
    }
}
