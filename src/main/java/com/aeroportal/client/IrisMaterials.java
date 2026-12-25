package com.aeroportal.client;

import com.aeroportal.compat.iris.IrisPortal;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.world.level.block.state.BlockState;

/** Iris extends vanilla BLOCK buffers itself. Supply only the per-block context it cannot infer. */
final class IrisMaterials {
    private IrisMaterials() {}

    static String phase(RenderType layer) {
        if (layer == RenderType.solid()) return "TERRAIN_SOLID";
        if (layer == RenderType.cutoutMipped()) return "TERRAIN_CUTOUT_MIPPED";
        if (layer == RenderType.cutout()) return "TERRAIN_CUTOUT";
        return layer == RenderType.tripwire() ? "TRIPWIRE" : "TERRAIN_TRANSLUCENT";
    }

    static boolean accepts(RenderType layer) {
        return !IrisPortal.inView() || IrisPortal.translucent() != RemoteGpuMesh.opaque(layer);
    }

    // One int per quad. Preserve the signed short used by mc_Entity.x and the section-local
    // source position. Rounding a face vertex to find its owner would select an adjacent block.
    static int pack(int id, boolean fluid, int x, int y, int z) {
        return id << 16 | (fluid ? 4096 : 0) | (x & 15) | (z & 15) << 4 | (y & 15) << 8;
    }

    static int id(int packed) { return packed >> 16; }
    static byte type(int packed) { return (byte) ((packed & 4096) == 0 ? -1 : 1); }
    static int x(int packed) { return packed & 15; }
    static int y(int packed) { return (packed >> 8) & 15; }
    static int z(int packed) { return (packed >> 4) & 15; }

    static int stride() { return Bindings.TERRAIN.getVertexSize(); }

    static Object2IntMap<BlockState> ids() {
        try {
            return (Object2IntMap<BlockState>) Bindings.IDS.invokeExact();
        } catch (Throwable e) {
            throw new IllegalStateException("Cannot read Iris block materials", e);
        }
    }

    static boolean separateAo() {
        try {
            return (boolean) Bindings.SEPARATE_AO.invokeExact();
        } catch (Throwable e) {
            throw new IllegalStateException("Cannot read Iris AO settings", e);
        }
    }

    static boolean disableDirectionalShading() {
        try {
            return (boolean) Bindings.DISABLE_SHADE.invokeExact();
        } catch (Throwable e) {
            throw new IllegalStateException("Cannot read Iris directional shading", e);
        }
    }

    static void begin(VertexConsumer consumer, int packed, int originX, int originY, int originZ) {
        if (!Bindings.BLOCK_BUFFER.isInstance(consumer)) return;
        try {
            Bindings.BEGIN.invokeExact(consumer, id(packed), type(packed), (byte) 0,
                    originX + x(packed), originY + y(packed), originZ + z(packed));
        } catch (Throwable e) {
            throw new IllegalStateException("Cannot begin Iris material", e);
        }
    }

    static void end(VertexConsumer consumer) {
        if (!Bindings.BLOCK_BUFFER.isInstance(consumer)) return;
        try {
            Bindings.END.invokeExact(consumer);
        } catch (Throwable e) {
            throw new IllegalStateException("Cannot end Iris material", e);
        }
    }

    static int blockEntity() {
        try {
            return (int) Bindings.GET_BE.invokeExact();
        } catch (Throwable e) {
            throw new IllegalStateException("Cannot read Iris block entity context", e);
        }
    }

    static void blockEntity(int id) {
        try {
            Bindings.SET_BE.invokeExact(id);
        } catch (Throwable e) {
            throw new IllegalStateException("Cannot update Iris block entity context", e);
        }
    }

    // Resolve only on the first shader pass. Never retain a pipeline or a pack's material map.
    private static final class Bindings {
        static final Class<?> BLOCK_BUFFER;
        static final VertexFormat TERRAIN;
        static final MethodHandle BEGIN, END, IDS, SEPARATE_AO, DISABLE_SHADE, GET_BE, SET_BE;

        static {
            try {
                var lookup = MethodHandles.lookup();
                String root = "net.irisshaders.iris.";
                var formats = Class.forName(root + "vertices.IrisVertexFormats");
                TERRAIN = (VertexFormat) formats.getField("TERRAIN").get(null);
                BLOCK_BUFFER = Class.forName(root + "vertices.BlockSensitiveBufferBuilder");
                var begin = MethodType.methodType(void.class, int.class, byte.class, byte.class,
                        int.class, int.class, int.class);
                BEGIN = lookup.findVirtual(BLOCK_BUFFER, "beginBlock", begin)
                        .asType(begin.insertParameterTypes(0, VertexConsumer.class));
                END = lookup.findVirtual(BLOCK_BUFFER, "endBlock", MethodType.methodType(void.class))
                        .asType(MethodType.methodType(void.class, VertexConsumer.class));
                var settings = Class.forName(root + "shaderpack.materialmap.WorldRenderingSettings");
                Object world = settings.getField("INSTANCE").get(null);
                IDS = lookup.unreflect(settings.getMethod("getBlockStateIds")).bindTo(world);
                SEPARATE_AO = lookup.unreflect(settings.getMethod("shouldUseSeparateAo")).bindTo(world);
                DISABLE_SHADE = lookup.unreflect(settings.getMethod("shouldDisableDirectionalShading")).bindTo(world);
                var captured = Class.forName(root + "uniforms.CapturedRenderingState");
                Object state = captured.getField("INSTANCE").get(null);
                GET_BE = lookup.unreflect(captured.getMethod("getCurrentRenderedBlockEntity")).bindTo(state);
                SET_BE = lookup.unreflect(captured.getMethod("setCurrentBlockEntity", int.class)).bindTo(state);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("Incompatible Iris terrain vertex API", e);
            }
        }
    }
}
