package com.aeroportal.client;

import static org.junit.jupiter.api.Assertions.*;

import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import net.minecraft.core.BlockPos;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

/**
 * 验证 Phase 5 优化后的 {@link PortalApertureVertexConsumer}（懒 misc、去 stream、直接世界坐标构造）
 * 与未优化参考算法在随机/边界四边形上逐顶点、逐属性完全一致，并验证 discard 与上下文栈的空安全。
 */
class Agent6ApertureVertexTest {

    private record MiscCall(VertexFormatElement element, List<Integer> values) {
        static MiscCall of(VertexFormatElement element, int[] values) {
            List<Integer> boxed = new ArrayList<>(values.length);
            for (int v : values) boxed.add(v);
            return new MiscCall(element, List.copyOf(boxed));
        }
    }

    private static final class V {
        final List<Float> pos;
        final List<Integer> color;
        final List<Float> uv;
        final List<Integer> overlay;
        final List<Integer> light;
        final List<Float> normal;
        final List<MiscCall> misc = new ArrayList<>();

        V(float x, float y, float z, int r, int g, int b, int a, float u, float v,
          int ou, int ov, int lu, int lv, float nx, float ny, float nz) {
            pos = List.of(x, y, z);
            color = List.of(r, g, b, a);
            uv = List.of(u, v);
            overlay = List.of(ou, ov);
            light = List.of(lu, lv);
            normal = List.of(nx, ny, nz);
        }

        void sortMisc() {
            misc.sort((m1, m2) -> m1.element().toString().compareTo(m2.element().toString()));
        }
    }

    /** 按 setNormal 收集顶点、随后接收 misc 的捕获器（与现有 PortalApertureVertexConsumerTest 协议一致）。 */
    private static final class Capture implements VertexConsumer {
        final List<V> vertices = new ArrayList<>();
        private float x, y, z, u, v, nx, ny, nz;
        private int r = 255, g = 255, b = 255, a = 255, ou, ov, lu, lv;

        @Override public VertexConsumer addVertex(float x, float y, float z) {
            this.x = x; this.y = y; this.z = z;
            return this;
        }
        @Override public VertexConsumer setColor(int r, int g, int b, int a) {
            this.r = r; this.g = g; this.b = b; this.a = a;
            return this;
        }
        @Override public VertexConsumer setUv(float u, float v) { this.u = u; this.v = v; return this; }
        @Override public VertexConsumer setUv1(int u, int v) { ou = u; ov = v; return this; }
        @Override public VertexConsumer setUv2(int u, int v) { lu = u; lv = v; return this; }
        @Override public VertexConsumer setNormal(float x, float y, float z) {
            nx = x; ny = y; nz = z;
            vertices.add(new V(this.x, this.y, this.z, r, g, b, a, u, v, ou, ov, lu, lv, x, y, z));
            return this;
        }
        @Override public VertexConsumer misc(VertexFormatElement element, int... values) {
            assertFalse(vertices.isEmpty(), "misc must arrive after the current vertex's setNormal");
            vertices.get(vertices.size() - 1).misc.add(MiscCall.of(element, values));
            return this;
        }
    }

    // ---------------- 原始未优化算法的独立参考实现 ----------------

    private static final class RefVertex {
        final Vector3d worldPosition;
        int red = 255, green = 255, blue = 255, alpha = 255;
        float u, v;
        int overlayU, overlayV, lightU, lightV;
        float normalX, normalY, normalZ;
        final Map<VertexFormatElement, int[]> misc = new HashMap<>();

        RefVertex(float x, float y, float z, Vector3d coordinateOrigin) {
            worldPosition = new Vector3d(x + coordinateOrigin.x, y + coordinateOrigin.y, z + coordinateOrigin.z);
        }

        void setNormal(float x, float y, float z) {
            double length = Math.sqrt(x * x + y * y + z * z);
            if (length > 0.0) {
                normalX = (float) (x / length);
                normalY = (float) (y / length);
                normalZ = (float) (z / length);
            }
        }

        static RefVertex interpolate(RefVertex start, RefVertex end, double amount) {
            RefVertex result = new RefVertex(
                    (float) (start.worldPosition.x + (end.worldPosition.x - start.worldPosition.x) * amount),
                    (float) (start.worldPosition.y + (end.worldPosition.y - start.worldPosition.y) * amount),
                    (float) (start.worldPosition.z + (end.worldPosition.z - start.worldPosition.z) * amount),
                    new Vector3d());
            result.red = (int) Math.round(start.red + (end.red - start.red) * amount);
            result.green = (int) Math.round(start.green + (end.green - start.green) * amount);
            result.blue = (int) Math.round(start.blue + (end.blue - start.blue) * amount);
            result.alpha = (int) Math.round(start.alpha + (end.alpha - start.alpha) * amount);
            result.u = (float) (start.u + (end.u - start.u) * amount);
            result.v = (float) (start.v + (end.v - start.v) * amount);
            result.overlayU = (int) Math.round(start.overlayU + (end.overlayU - start.overlayU) * amount);
            result.overlayV = (int) Math.round(start.overlayV + (end.overlayV - start.overlayV) * amount);
            result.lightU = (int) Math.round(start.lightU + (end.lightU - start.lightU) * amount);
            result.lightV = (int) Math.round(start.lightV + (end.lightV - start.lightV) * amount);
            result.setNormal((float) (start.normalX + (end.normalX - start.normalX) * amount),
                    (float) (start.normalY + (end.normalY - start.normalY) * amount),
                    (float) (start.normalZ + (end.normalZ - start.normalZ) * amount));
            start.misc.forEach((element, values) -> {
                int[] endValues = end.misc.get(element);
                if (endValues == null || endValues.length != values.length) {
                    result.misc.put(element, values.clone());
                    return;
                }
                int[] mixed = new int[values.length];
                for (int i = 0; i < values.length; i++) {
                    mixed[i] = (int) Math.round(values[i] + (endValues[i] - values[i]) * amount);
                }
                result.misc.put(element, mixed);
            });
            return result;
        }
    }

    private static final class RefClipper {
        private final VertexConsumer delegate;
        private final PortalApertureClipMath.Plane plane;
        private final Vector3d coordinateOrigin;
        private final boolean seamOnly;
        private final List<RefVertex> quad = new ArrayList<>(4);
        private RefVertex current;

        RefClipper(VertexConsumer delegate, PortalApertureClipMath.Plane plane,
                   Vector3d coordinateOrigin, boolean seamOnly) {
            this.delegate = delegate;
            this.plane = plane;
            this.coordinateOrigin = new Vector3d(coordinateOrigin);
            this.seamOnly = seamOnly;
        }

        void addVertex(float x, float y, float z) {
            finishCurrentVertex();
            current = new RefVertex(x, y, z, coordinateOrigin);
        }

        RefVertex requireCurrent() {
            if (current == null) throw new IllegalStateException("attr before vertex");
            return current;
        }

        void finish() { finishCurrentVertex(); }

        private void finishCurrentVertex() {
            if (current == null) return;
            quad.add(current);
            current = null;
            if (quad.size() == 4) {
                clipAndEmitQuad();
                quad.clear();
            }
        }

        private void clipAndEmitQuad() {
            List<RefVertex> clipped = clipToPlane(quad, plane);
            if (seamOnly) clipped = clipToPlane(clipped, plane.flipped());
            if (clipped.size() < 3) return;
            RefVertex first = clipped.get(0);
            for (int i = 1; i < clipped.size() - 1; i++) {
                RefVertex b = clipped.get(i), c = clipped.get(i + 1);
                emitQuad(first, b, c, c);
            }
        }

        private List<RefVertex> clipToPlane(List<RefVertex> vertices, PortalApertureClipMath.Plane clipPlane) {
            List<Vector3d> positions = vertices.stream().map(v -> v.worldPosition).toList();
            List<PortalApertureClipMath.ClipVertex> clipped = PortalApertureClipMath.clipPolygon(clipPlane, positions);
            if (clipped.size() < 3) return List.of();
            return clipped.stream().map(v -> {
                RefVertex start = vertices.get(v.edgeStart());
                if (v.edgeStart() == v.edgeEnd()) return start;
                RefVertex end = vertices.get(v.edgeEnd());
                return RefVertex.interpolate(start, end, v.interpolation());
            }).toList();
        }

        private void emitQuad(RefVertex a, RefVertex b, RefVertex c, RefVertex d) {
            emitVertex(a); emitVertex(b); emitVertex(c); emitVertex(d);
        }

        private void emitVertex(RefVertex vertex) {
            delegate.addVertex((float) (vertex.worldPosition.x - coordinateOrigin.x),
                            (float) (vertex.worldPosition.y - coordinateOrigin.y),
                            (float) (vertex.worldPosition.z - coordinateOrigin.z))
                    .setColor(vertex.red, vertex.green, vertex.blue, vertex.alpha)
                    .setUv(vertex.u, vertex.v)
                    .setUv1(vertex.overlayU, vertex.overlayV)
                    .setUv2(vertex.lightU, vertex.lightV)
                    .setNormal(vertex.normalX, vertex.normalY, vertex.normalZ);
            vertex.misc.forEach(delegate::misc);
        }
    }

    private static void feedQuad(PortalApertureVertexConsumer consumer, RefClipper ref, Random rng,
                                 PortalApertureClipMath.Plane plane, Vector3d worldCenter,
                                 Vector3d coordinateOrigin, boolean withMisc) {
        // 围绕平面上的已知世界点 worldCenter 撒四边形（坐标相对 coordinateOrigin），
        // 保证大量用例真实跨平面或切到边角，而不是整片落在单侧。
        boolean axisAligned = Math.abs(plane.nx()) + Math.abs(plane.ny()) < 1.0e-9;
        for (int i = 0; i < 4; i++) {
            float x = (float) (worldCenter.x - coordinateOrigin.x + rng.nextGaussian() * 2.5);
            float y = (float) (worldCenter.y - coordinateOrigin.y + rng.nextGaussian() * 2.5);
            float z;
            if (axisAligned) {
                double exactLocalZ = -plane.w() - coordinateOrigin.z;
                z = (i % 2 == 1) ? (float) exactLocalZ
                        : (float) (exactLocalZ + rng.nextGaussian() * 2.0);
            } else {
                z = (float) (worldCenter.z - coordinateOrigin.z + rng.nextGaussian() * 2.5);
            }
            consumer.addVertex(x, y, z);
            ref.addVertex(x, y, z);
            int r = rng.nextInt(256), g = rng.nextInt(256), b = rng.nextInt(256), a = rng.nextInt(256);
            float u = rng.nextFloat() * 2 - 0.5f, v = rng.nextFloat() * 2 - 0.5f;
            int ou = rng.nextInt(256), ov = rng.nextInt(256), lu = rng.nextInt(256), lv = rng.nextInt(256);
            float nx = rng.nextFloat() * 2 - 1, ny = rng.nextFloat() * 2 - 1, nz = rng.nextFloat() * 2 - 1;
            if (i == 0) { nx = 0; ny = 0; nz = 0; } // 零法线分支
            sendAttrs(consumer, r, g, b, a, u, v, ou, ov, lu, lv, nx, ny, nz);
            sendAttrsRef(ref, r, g, b, a, u, v, ou, ov, lu, lv, nx, ny, nz);
            if (withMisc && i != 2) {
                int[] values = {rng.nextInt(1_000_000), rng.nextInt(1000)};
                consumer.misc(VertexFormatElement.UV1, values);
                ref.requireCurrent().misc.put(VertexFormatElement.UV1, values.clone());
            }
            if (withMisc && i % 2 == 0) {
                int[] values = {rng.nextInt(4096), rng.nextInt(4096), rng.nextInt(4096)};
                consumer.misc(VertexFormatElement.COLOR, values);
                ref.requireCurrent().misc.put(VertexFormatElement.COLOR, values.clone());
            }
        }
    }

    private static void sendAttrs(VertexConsumer c, int r, int g, int b, int a, float u, float v,
                                  int ou, int ov, int lu, int lv, float nx, float ny, float nz) {
        c.setColor(r, g, b, a).setUv(u, v).setUv1(ou, ov).setUv2(lu, lv).setNormal(nx, ny, nz);
    }

    private static void sendAttrsRef(RefClipper ref, int r, int g, int b, int a, float u, float v,
                                     int ou, int ov, int lu, int lv, float nx, float ny, float nz) {
        RefVertex cur = ref.requireCurrent();
        cur.red = r; cur.green = g; cur.blue = b; cur.alpha = a;
        cur.u = u; cur.v = v; cur.overlayU = ou; cur.overlayV = ov; cur.lightU = lu; cur.lightV = lv;
        cur.setNormal(nx, ny, nz);
    }

    private static void assertSameOutput(List<V> expected, List<V> actual) {
        assertEquals(expected.size(), actual.size(), "emitted vertex count mismatch");
        for (int i = 0; i < expected.size(); i++) {
            V e = expected.get(i), a = actual.get(i);
            e.sortMisc();
            a.sortMisc();
            assertEquals(e.pos, a.pos, "pos at vertex " + i);
            assertEquals(e.color, a.color, "color at vertex " + i);
            assertEquals(e.uv, a.uv, "uv at vertex " + i);
            assertEquals(e.overlay, a.overlay, "overlay at vertex " + i);
            assertEquals(e.light, a.light, "light at vertex " + i);
            assertEquals(e.normal, a.normal, "normal at vertex " + i);
            assertEquals(e.misc, a.misc, "misc at vertex " + i);
        }
    }

    @Test
    void optimizedConsumerMatchesReferenceAcrossHundredsOfQuads() {
        Random rng = new Random(20261224L);
        for (int trial = 0; trial < 80; trial++) {
            Vector3d origin = trial % 2 == 0
                    ? new Vector3d(32, 64, -16)
                    : new Vector3d(rng.nextDouble() * 80 - 40, rng.nextDouble() * 80, rng.nextDouble() * 50 - 25.375);
            boolean seamOnly = (trial & 2) != 0;
            Vector3d worldCenter = new Vector3d(32.0, 64.0, -16.0);
            PortalApertureClipMath.Plane plane;
            if (trial % 3 == 0) {
                double w = -worldCenter.z + (rng.nextInt(5) - 2) * 0.75;
                plane = new PortalApertureClipMath.Plane(0, 0, 1, w);
            } else {
                double nx = rng.nextGaussian(), ny = rng.nextGaussian(), nz = rng.nextGaussian();
                double len = Math.sqrt(nx * nx + ny * ny + nz * nz);
                nx /= len; ny /= len; nz /= len;
                plane = new PortalApertureClipMath.Plane(nx, ny, nz,
                        -(nx * worldCenter.x + ny * worldCenter.y + nz * worldCenter.z));
            }
            Capture expectedCapture = new Capture();
            Capture actualCapture = new Capture();
            RefClipper ref = new RefClipper(expectedCapture, plane, origin, seamOnly);
            PortalApertureVertexConsumer actual = new PortalApertureVertexConsumer(actualCapture, plane, origin, seamOnly);
            // 每个 consumer 实例内部连续发送多个四边形（batching）
            for (int q = 0; q < 8; q++) {
                feedQuad(actual, ref, rng, plane, worldCenter, origin, (trial & 4) != 0);
            }
            ref.finish();
            actual.finish();
            assertSameOutput(expectedCapture.vertices, actualCapture.vertices);
        }
    }

    @Test
    void blockPosOriginConstructorAndDiscardAreConsistent() {
        BlockPos origin = new BlockPos(32, 64, -16);
        PortalApertureClipMath.Plane plane = new PortalApertureClipMath.Plane(0, 0, 1, 0);
        Capture capture = new Capture();
        PortalApertureVertexConsumer consumer = new PortalApertureVertexConsumer(capture, plane, origin);
        // 未凑满 4 顶点的残块在异常路径被 discard 丢弃，不得影响后续完整四边形
        consumer.addVertex(-1, 0, -5).setColor(1, 2, 3, 4).setUv(0, 0).setNormal(0, 0, 1);
        consumer.addVertex(1, 0, -5);
        consumer.discard();
        // discard 后再给残顶点调属性应像未开顶点一样抛 IllegalStateException，而不是写入后续块
        assertThrows(IllegalStateException.class, () -> consumer.setUv(0.5f, 0.5f));

        // Vertices are relative to sectionOrigin (32,64,-16); world plane z=0 corresponds to local z=+16.
        float[][] quad = {{-2, -1, 14}, {2, -1, 18}, {2, 1, 18}, {-2, 1, 14}};
        for (float[] v : quad) {
            consumer.addVertex(v[0], v[1], v[2]).setColor(10, 20, 30, 40).setUv(0.25f, 0.75f)
                    .setUv1(1, 2).setUv2(3, 4).setNormal(0, 1, 0);
        }
        consumer.finish();
        assertFalse(capture.vertices.isEmpty(), "crossing quad should emit geometry after discard");
        for (V v : capture.vertices) {
            assertEquals(10, v.color.get(0), "stale vertex from before discard must not appear");
        }
    }

    @Test
    void contextStackMethodsAreNullSafeWithoutSectionAndKeepOverloadCompatibility() {
        assertDoesNotThrow(() -> {
            PortalApertureClipContext.beginBlock(new BlockPos(1, 2, 3), false);
            assertNull(PortalApertureClipContext.currentTarget());
            PortalApertureClipContext.setConsumer(null);
            PortalApertureClipContext.endBlock(new BlockPos(1, 2, 3));
            PortalApertureClipContext.endBlock();
            PortalApertureClipContext.endSection();
            PortalApertureClipContext.endSection();
        });
    }
}
