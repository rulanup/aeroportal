package com.aeroportal.compat.sodium;

import com.aeroportal.client.PortalApertureClipMath;
import java.util.ArrayList;
import java.util.List;
import net.caffeinemc.mods.sodium.client.render.frapi.mesh.MutableQuadViewImpl;
import org.joml.Vector3d;

/** Keep the lit vertex attributes in model space. Sodium owns packing, face orientation and sorting. */
public final class ApertureQuad {
    private record Point(float x, float y, float z, float u, float v, int color, int light, float ao) {}

    private final Point[] points;

    private ApertureQuad(Point a, Point b, Point c, Point d) {
        points = new Point[]{a, b, c, d};
    }

    /** Null means the original quad is wholly inside. An empty list rejects the face. */
    public static List<ApertureQuad> clip(PortalApertureClipMath.Plane plane, MutableQuadViewImpl quad,
                                          float[] brightness, double x, double y, double z) {
        List<Vector3d> positions = new ArrayList<>(4);
        int inside = 0;
        for (int i = 0; i < 4; i++) {
            var vertex = new Vector3d(x + quad.x(i), y + quad.y(i), z + quad.z(i));
            positions.add(vertex);
            if (plane.signedDistance(vertex) >= 0) inside++;
        }
        if (inside == 4) return null;
        if (inside == 0) return List.of();
        var polygon = PortalApertureClipMath.clipPolygon(plane, positions);
        if (polygon.size() < 3) return List.of();
        Point[] result = new Point[polygon.size()];
        for (int i = 0; i < result.length; i++) {
            var vertex = polygon.get(i);
            int a = vertex.edgeStart(), b = vertex.edgeEnd();
            float t = (float) vertex.interpolation();
            Vector3d pos = vertex.position().sub(x, y, z);
            result[i] = new Point((float) pos.x, (float) pos.y, (float) pos.z,
                    lerp(quad.u(a), quad.u(b), t), lerp(quad.v(a), quad.v(b), t),
                    interpolateBytes(quad.color(a), quad.color(b), t),
                    interpolateBytes(quad.lightmap(a), quad.lightmap(b), t),
                    lerp(brightness[a], brightness[b], t));
        }
        if (result.length == 4) return List.of(new ApertureQuad(result[0], result[1], result[2], result[3]));
        List<ApertureQuad> triangles = new ArrayList<>(result.length - 2);
        for (int i = 2; i < result.length; i++) {
            triangles.add(new ApertureQuad(result[0], result[i - 1], result[i], result[i]));
        }
        return triangles;
    }

    public float[] write(MutableQuadViewImpl quad) {
        float[] brightness = new float[4];
        for (int i = 0; i < 4; i++) {
            Point p = points[i];
            quad.pos(i, p.x, p.y, p.z).uv(i, p.u, p.v).color(i, p.color).lightmap(i, p.light);
            brightness[i] = p.ao;
        }
        return brightness;
    }

    private static float lerp(float a, float b, float t) {
        return a + (b - a) * t;
    }

    static int interpolateBytes(int a, int b, float t) {
        int result = 0;
        for (int shift = 0; shift < 32; shift += 8) {
            result |= Math.round(lerp((a >>> shift) & 255, (b >>> shift) & 255, t)) << shift;
        }
        return result;
    }
}
