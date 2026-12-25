package com.aeroportal.compat.iris;

import com.aeroportal.client.RemoteDimensionState;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.VarHandle;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.client.renderer.culling.Frustum;
import org.joml.Matrix4f;
import org.joml.Vector2i;
import org.joml.Vector3d;
import org.joml.Vector4f;

/** Client render-thread boundary. Children are composed only after their parent finished final.fsh. */
public final class IrisPortal implements AutoCloseable {
    private static volatile IrisPortal current;
    private static volatile boolean shaders;
    private static boolean invalidated;
    private final IrisPortal parent;
    private final Vector4f plane;
    private final RemoteDimensionState state;
    private Vector2i brightness;
    private Vector3d sky;
    private boolean skyAngleCached;
    private float skyAngleValue;
    private IrisPipelines pipeline;
    private boolean transparent;
    private Runnable opaque, translucent;
    private ShadowLayer casters;

    @FunctionalInterface
    public interface ShadowLayer {
        void draw(Matrix4f view, Matrix4f projection, Frustum frustum);
    }

    /** Lazy holder: never initialized on vanilla/unsupported clients. Uses cached handles, zero per-call reflection. */
    private static final class Api {
        static final IrisPipelineAccess.Handles.MRef ENABLED = IrisPipelineAccess.Handles.methodHandle(
                method(irisMain(), "isPackInUseQuick"));
        static final IrisPipelineAccess.Handles.FRef SHADOW = IrisPipelineAccess.Handles.fieldHandle(
                field(shadowClass(), "ACTIVE"));

        private static Class<?> irisMain() {
            try { return Class.forName("net.irisshaders.iris.Iris", false, IrisPortal.class.getClassLoader()); }
            catch (ClassNotFoundException e) { throw new IllegalStateException("Missing Iris class", e); }
        }

        private static Class<?> shadowClass() {
            try { return Class.forName("net.irisshaders.iris.shadows.ShadowRenderer", false, IrisPortal.class.getClassLoader()); }
            catch (ClassNotFoundException e) { throw new IllegalStateException("Missing Iris shadow class", e); }
        }

        private static java.lang.reflect.Method method(Class<?> owner, String name) {
            try { return owner.getMethod(name); }
            catch (NoSuchMethodException e) { throw new IllegalStateException("Missing Iris method " + name, e); }
        }

        private static java.lang.reflect.Field field(Class<?> owner, String name) {
            try { return owner.getField(name); }
            catch (NoSuchFieldException e) { throw new IllegalStateException("Missing Iris field " + name, e); }
        }
    }

    private IrisPortal(Vector4f plane, RemoteDimensionState state) {
        parent = current;
        this.plane = plane;
        this.state = state;
    }

    public void environment(int block, int skyLight, net.minecraft.world.phys.Vec3 skyColor) {
        brightness = new Vector2i(block * 16, skyLight * 16);
        sky = new Vector3d(skyColor.x, skyColor.y, skyColor.z);
    }

    // Returned fields are written once in environment() and never mutated in place; Iris uniform
    // consumers copy values into their own cached vectors (javap verified), so no per-call copy is needed.
    public static Vector2i brightness(Vector2i fallback) {
        return current != null && current.brightness != null ? current.brightness : fallback;
    }

    public static Vector3d sky(Vector3d fallback) {
        return current != null && current.sky != null ? current.sky : fallback;
    }

    /** Used by CelestialMixin: per-pass cached remote sky angle with the exact original formula. */
    public static float celestialSkyAngle(float fallback) {
        IrisPortal pass = current;
        if (pass == null || pass.state == null) return fallback;
        if (pass.skyAngleCached) return pass.skyAngleValue;
        var level = Minecraft.getInstance().level;
        if (level == null) return fallback;
        var type = level.registryAccess().registryOrThrow(Registries.DIMENSION_TYPE).get(pass.state.dimensionTypeId());
        float result = type == null ? fallback : type.timeOfDay(pass.state.dayTime());
        pass.skyAngleValue = result;
        pass.skyAngleCached = true;
        return result;
    }

    public static boolean installed() { return IrisVersion.installed; }
    public static boolean active() { return shaders; }
    public static boolean inView() { return current != null; }
    public static RemoteDimensionState remote() { return current == null ? null : current.state; }
    static Vector4f clipPlane() { return current.plane; }
    public static boolean translucent() { return current != null && current.transparent; }
    public static boolean shadow() {
        if (!IrisVersion.supported) return false;
        return IrisPipelineAccess.Handles.getStaticBool(Api.SHADOW);
    }

    public static String phase() { return inView() ? IrisPipelines.phase() : "NONE"; }
    public static void phase(String phase) { if (inView()) IrisPipelines.phase(phase); }

    public static boolean beginFrame() {
        if (!IrisVersion.supported) return false;
        boolean previous = shaders;
        shaders = (boolean) IrisPipelineAccess.Handles.call(Api.ENABLED);
        boolean reset = invalidated || previous != shaders;
        invalidated = false;
        if (shaders) IrisPipelines.beginFrame();
        return reset;
    }

    public static IrisPortal open(ResourceKey<Level> target, UUID link, int depth,
                                  Vector4f plane, RemoteDimensionState state) {
        IrisPortal pass = new IrisPortal(plane, state);
        current = pass;
        try {
            pass.pipeline = IrisPipelines.open(target, link, depth);
            return pass.pipeline == null ? null : pass;
        } finally {
            if (pass.pipeline == null) current = pass.parent;
        }
    }

    /** A native level pass also needs uncached columns and machines inside its G-buffer. */
    public void layers(Runnable solid, Runnable water, ShadowLayer shadows) {
        casters = shadows;
        opaque = solid;
        translucent = water;
    }

    public static void drawShadow(boolean water, Matrix4f view, Matrix4f projection, Frustum frustum) {
        var pass = current;
        if (pass == null || pass.casters == null) return;
        pass.transparent = water;
        try { pass.casters.draw(view, projection, frustum); }
        finally { pass.transparent = false; }
    }

    public static void drawLayer(boolean water) {
        if (current == null || shadow()) return;
        var pass = current;
        Runnable draw = water ? pass.translucent : pass.opaque;
        if (draw == null) return;
        if (water) pass.translucent = null;
        else pass.opaque = null;
        pass.transparent = water;
        try { draw.run(); }
        finally { pass.transparent = false; }
    }

    /** Called from the Iris teardown hook, before Iris destroys shared GL objects. */
    public static void release() {
        if (!IrisVersion.supported) return;
        invalidated = true;
        shaders = false;
        PortalClip.clear();
        PortalClip.clearPatchCache();
        IrisPipelines.release();
    }

    @Override public void close() {
        try { if (pipeline != null) pipeline.close(); }
        finally {
            opaque = null;
            translucent = null;
            casters = null;
            current = parent;
        }
    }
}
