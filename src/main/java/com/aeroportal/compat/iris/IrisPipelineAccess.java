package com.aeroportal.compat.iris;

import com.aeroportal.client.RemoteDimensionStateCache;
import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.shaders.Program;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import org.joml.Vector4f;

/** Iris 1.8.14-beta.1, NeoForge 1.21.1. Resolve only when a shader view is requested.
 * All member types stay on JDK reflection/invoke classes so clean javac without Iris compiles cleanly. */
final class IrisPipelineAccess {
    private static Class<?> iris(String name) {
        try {
            return Class.forName("net.irisshaders.iris." + name, false, IrisPipelineAccess.class.getClassLoader());
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException("Missing Iris class " + name, e);
        }
    }

    private static Field field(Class<?> owner, String name) {
        try {
            Field field = owner.getDeclaredField(name);
            field.setAccessible(true);
            return field;
        } catch (ReflectiveOperationException | RuntimeException e) {
            throw new IllegalStateException("Missing Iris field " + name + " on " + owner.getName(), e);
        }
    }

    private static Method method(Class<?> owner, String name, Class<?>... params) {
        try {
            return owner.getMethod(name, params);
        } catch (ReflectiveOperationException e) {
            try {
                Method m = owner.getDeclaredMethod(name, params);
                m.setAccessible(true);
                return m;
            } catch (ReflectiveOperationException nested) {
                throw new IllegalStateException("Missing Iris method " + name + " on " + owner.getName(), e);
            }
        }
    }

    private static Constructor<?> ctor(Class<?> owner, Class<?>... params) {
        try {
            return owner.getConstructor(params);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Missing Iris constructor on " + owner.getName(), e);
        }
    }

    private static Handles.MRef sodiumDeleteHandle() {
        try {
            Class<?> glProgram = Class.forName("net.caffeinemc.mods.sodium.client.gl.shader.GlProgram", false,
                    IrisPipelineAccess.class.getClassLoader());
            return Handles.methodHandle(glProgram.getMethod("delete"));
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Missing Sodium GlProgram.delete", e);
        }
    }

    /**
     * Pure core-reflection wrappers (Field/Method/Constructor with setAccessible(true)).
     * Deliberately avoid MethodHandle/VarHandle unreflecting: JDK unreflect paths ignore the AccessibleObject
     * override flag and re-check JPMS module opens from module aeroportal, which threw IllegalAccessException
     * on Iris private members at runtime. Core Field/Method honor setAccessible(true) (same mechanism as the
     * verified baseline) and typed getBoolean/getInt avoid boxing on hot scalar fields.
     */
    static final class Handles {
        private Handles() {}

        static final class FRef {
            final Field field;
            FRef(Field field) { this.field = field; }
            Object get(Object owner) {
                try { return field.get(owner); } catch (Throwable t) { throw failure(t); }
            }
            void set(Object owner, Object value) {
                try { field.set(owner, value); } catch (Throwable t) { throw failure(t); }
            }
            Object get() { return get(null); }
            void set(Object value) { set(null, value); }
        }

        static final class MRef {
            final Method method;
            final Constructor<?> ctor;
            MRef(Method method) { this.method = method; this.ctor = null; }
            MRef(Constructor<?> ctor) { this.method = null; this.ctor = ctor; }
        }

        static FRef fieldHandle(Field field) {
            try { field.setAccessible(true); return new FRef(field); }
            catch (RuntimeException e) { throw new IllegalStateException("Cannot make field accessible: " + field.getName(), e); }
        }

        static MRef methodHandle(Method method) {
            try { method.setAccessible(true); return new MRef(method); }
            catch (RuntimeException e) { throw new IllegalStateException("Cannot make method accessible: " + method.getName(), e); }
        }

        static MRef constructorHandle(Constructor<?> constructor) {
            try { constructor.setAccessible(true); return new MRef(constructor); }
            catch (RuntimeException e) { throw new IllegalStateException("Cannot make constructor accessible", e); }
        }

        static RuntimeException failure(Throwable failure) {
            Throwable cause = failure instanceof InvocationTargetException && failure.getCause() != null
                    ? failure.getCause() : failure;
            if (cause instanceof RuntimeException runtime) return runtime;
            if (cause instanceof Error error) throw error;
            return new IllegalStateException("Iris reflection invocation failed", cause);
        }

        private static final Object[] NO_ARGS = new Object[0];

        private static Object invoke(MRef handle, Object[] args) {
            try {
                if (handle.ctor != null) {
                    return handle.ctor.newInstance(args);
                }
                if (Modifier.isStatic(handle.method.getModifiers())) {
                    return handle.method.invoke(null, args);
                }
                Object target = args.length > 0 ? args[0] : null;
                Object[] mArgs = args.length > 1 ? Arrays.copyOfRange(args, 1, args.length) : NO_ARGS;
                return handle.method.invoke(target, mArgs);
            } catch (Throwable t) {
                throw failure(t);
            }
        }

        static Object call(MRef handle) { return invoke(handle, NO_ARGS); }
        static Object call(MRef handle, Object a) { return invoke(handle, new Object[]{a}); }
        static Object call(MRef handle, Object a, Object b) { return invoke(handle, new Object[]{a, b}); }
        static Object call(MRef handle, Object a, Object b, Object c) { return invoke(handle, new Object[]{a, b, c}); }
        static Object call(MRef handle, Object a, Object b, Object c, Object d) { return invoke(handle, new Object[]{a, b, c, d}); }
        static Object call(MRef handle, Object a, Object b, Object c, Object d, Object e) { return invoke(handle, new Object[]{a, b, c, d, e}); }

        static boolean getBool(FRef handle, Object owner) {
            try { return handle.field.getBoolean(owner); } catch (Throwable t) { throw failure(t); }
        }
        static void setBool(FRef handle, Object owner, boolean value) {
            try { handle.field.setBoolean(owner, value); } catch (Throwable t) { throw failure(t); }
        }
        static boolean getStaticBool(FRef handle) { return getBool(handle, null); }
        static void setStaticBool(FRef handle, boolean value) { setBool(handle, null, value); }
        static int getInt(FRef handle, Object owner) {
            try { return handle.field.getInt(owner); } catch (Throwable t) { throw failure(t); }
        }
        static void setInt(FRef handle, Object owner, int value) {
            try { handle.field.setInt(owner, value); } catch (Throwable t) { throw failure(t); }
        }
        static Object getObj(FRef handle, Object owner) { return handle.get(owner); }
        static void setObj(FRef handle, Object owner, Object value) { handle.set(owner, value); }
        static Object getStaticObj(FRef handle) { return handle.get(); }
        static void setStaticObj(FRef handle, Object value) { handle.set(value); }
    }

    private static Handles.FRef[] handles(Field[] fields) {
        Handles.FRef[] out = new Handles.FRef[fields.length];
        for (int i = 0; i < fields.length; i++) out[i] = Handles.fieldHandle(fields[i]);
        return out;
    }

    private static List<Field> mutableFields(Class<?> type, boolean statics) {
        List<Field> out = new ArrayList<>();
        for (Field f : type.getDeclaredFields()) {
            if (!Modifier.isFinal(f.getModifiers()) && Modifier.isStatic(f.getModifiers()) == statics) out.add(f);
        }
        return out;
    }

    private final Class<?> irisMain = iris("Iris");
    private final Class<?> managerClass = iris("pipeline.PipelineManager");
    private final Class<?> pipelineClass = iris("pipeline.IrisRenderingPipeline");
    private final Class<?> packClass = iris("shaderpack.ShaderPack");
    private final Class<?> phaseClass = iris("pipeline.WorldRenderingPhase");
    private final Class<?> system = iris("gl.IrisRenderSystem");
    private final Class<?> composite = iris("pipeline.CompositeRenderer");
    private final Class<?> shadows = iris("shadows.ShadowRenderer");
    private final Class<?> gbuffer = iris("layer.GbufferPrograms");
    private final Class<?> immediateClass = iris("vertices.ImmediateState");
    private final Class<?> settingsClass = iris("shaderpack.materialmap.WorldRenderingSettings");
    private final Class<?> stateClass = iris("uniforms.CapturedRenderingState");
    private final Class<?> idClass = iris("shaderpack.materialmap.NamespacedId");
    private final Class<?> ssboClass = field(pipelineClass, "shaderStorageBufferHolder").getType();
    private final Class<?> renderTargetsClass = field(pipelineClass, "renderTargets").getType();
    private final Class<?> finalPassRendererClass = field(pipelineClass, "finalPassRenderer").getType();
    private final Class<?> finalPassClass = field(finalPassRendererClass, "finalPass").getType();
    private final Class<?> sodiumProgramsClass = field(pipelineClass, "sodiumPrograms").getType();
    private final Class<?> computeColorClass = iris("pathways.colorspace.ColorSpaceComputeConverter");
    private final Class<?> fragmentColorClass = iris("pathways.colorspace.ColorSpaceFragmentConverter");

    private final Handles.MRef newIdCtor = Handles.constructorHandle(ctor(idClass, String.class, String.class));
    private final Handles.MRef newPipelineCtor = Handles.constructorHandle(
            ctor(pipelineClass, iris("shaderpack.programs.ProgramSet")));
    private final Handles.MRef getProgramSetMh = Handles.methodHandle(method(packClass, "getProgramSet", idClass));
    private final Handles.MRef getDimensionsMh = Handles.methodHandle(method(packClass, "getDimensionMap"));
    private final Handles.MRef getPhaseMh = Handles.methodHandle(method(pipelineClass, "getPhase"));
    private final Handles.MRef setPhaseMh = Handles.methodHandle(method(pipelineClass, "setPhase", phaseClass));

    private final Handles.FRef packVh = Handles.fieldHandle(field(pipelineClass, "pack"));
    private final Handles.FRef initializedVh = Handles.fieldHandle(field(pipelineClass, "initializedBlockIds"));
    private final Handles.FRef destroyedVh = Handles.fieldHandle(field(pipelineClass, "destroyed"));
    private final Handles.FRef settingsBlockIdsVh = Handles.fieldHandle(field(settingsClass, "blockStateIds"));
    private final Handles.FRef dimensionsVh = Handles.fieldHandle(field(managerClass, "pipelinesPerDimension"));
    private final Handles.FRef ssboVh = Handles.fieldHandle(field(pipelineClass, "shaderStorageBufferHolder"));
    private final Handles.FRef activeBuffersVh = Handles.fieldHandle(field(ssboClass, "ACTIVE_BUFFERS"));
    private final Handles.FRef ownedBuffersVh = Handles.fieldHandle(field(ssboClass, "buffers"));
    private final Handles.MRef destroyBufferMh = Handles.methodHandle(method(iris("gl.buffer.ShaderStorageBuffer"), "destroy"));
    private final Handles.MRef bindBuffersMh = Handles.methodHandle(method(ssboClass, "setupBuffers"));
    private final Handles.FRef targetsVh = Handles.fieldHandle(field(pipelineClass, "renderTargets"));
    private final Handles.FRef fullClearVh = Handles.fieldHandle(field(renderTargetsClass, "fullClearRequired"));
    private final Handles.FRef depthVersionVh = Handles.fieldHandle(field(renderTargetsClass, "cachedDepthBufferVersion"));
    private final Handles.MRef renderShadowsMh = Handles.methodHandle(method(pipelineClass, "renderShadows",
            iris("mixin.LevelRendererAccessor"), net.minecraft.client.Camera.class));
    private final Handles.FRef shadowTargetsVh = Handles.fieldHandle(field(pipelineClass, "shadowRenderTargets"));
    private final Handles.FRef shadowClearsVh = Handles.fieldHandle(field(pipelineClass, "shadowClearPassesFull"));
    private final Handles.MRef clearPassMh = Handles.methodHandle(method(iris("targets.ClearPass"), "execute", Vector4f.class));
    private final Handles.MRef destroyMh = Handles.methodHandle(method(pipelineClass, "destroy"));
    private final Handles.FRef beginVh = Handles.fieldHandle(field(pipelineClass, "beginRenderer"));
    private final Handles.MRef destroyBeginMh = Handles.methodHandle(method(composite, "destroy"));
    private final Handles.FRef setupVh = Handles.fieldHandle(field(pipelineClass, "setup"));
    private final Handles.FRef shadowComputesVh = Handles.fieldHandle(field(pipelineClass, "shadowComputes"));
    private final Handles.FRef finalRendererVh = Handles.fieldHandle(field(pipelineClass, "finalPassRenderer"));
    private final Handles.FRef finalPassVh = Handles.fieldHandle(field(finalPassRendererClass, "finalPass"));
    private final Handles.FRef finalComputesVh = Handles.fieldHandle(field(finalPassClass, "computes"));
    private final Handles.FRef colorSpaceVh = Handles.fieldHandle(field(pipelineClass, "colorSpaceConverter"));
    private final Handles.FRef computeColorVh = Handles.fieldHandle(field(computeColorClass, "program"));
    private final Handles.FRef fragmentColorProgramVh = Handles.fieldHandle(field(fragmentColorClass, "program"));
    private final Handles.FRef fragmentColorFbVh = Handles.fieldHandle(field(fragmentColorClass, "framebuffer"));
    private final Handles.FRef fragmentColorSwapVh = Handles.fieldHandle(field(fragmentColorClass, "swapTexture"));
    private final Handles.MRef destroyResourceMh = Handles.methodHandle(method(iris("gl.GlResource"), "destroy"));
    private final Handles.FRef sodiumProgramsVh = Handles.fieldHandle(field(pipelineClass, "sodiumPrograms"));
    private final Handles.FRef sodiumShadersVh = Handles.fieldHandle(field(sodiumProgramsClass, "shaders"));
    private final Handles.MRef deleteProgramMh = sodiumDeleteHandle();

    final Handles.MRef managerMh = Handles.methodHandle(method(irisMain, "getPipelineManager"));
    final Handles.MRef dimensionMh = Handles.methodHandle(method(irisMain, "getCurrentDimension"));
    final Handles.FRef pipelineVh = Handles.fieldHandle(field(managerClass, "pipeline"));
    final Handles.FRef renderingVh = Handles.fieldHandle(field(pipelineClass, "isRenderingWorld"));
    final Handles.FRef mainBoundVh = Handles.fieldHandle(field(pipelineClass, "isMainBound"));
    final Handles.FRef inShadowVh = Handles.fieldHandle(field(shadows, "ACTIVE"));
    final Handles.FRef immediateVh = Handles.fieldHandle(field(immediateClass, "isRenderingLevel"));
    final Handles.MRef beginLevelMh = Handles.methodHandle(method(pipelineClass, "beginLevelRendering"));
    final Handles.MRef beginHandMh = Handles.methodHandle(method(pipelineClass, "beginHand"));
    final Handles.MRef beginTranslucentsMh = Handles.methodHandle(method(pipelineClass, "beginTranslucents"));
    final Handles.MRef finishLevelMh = Handles.methodHandle(method(pipelineClass, "finalizeLevelRendering"));
    final Handles.MRef bindDefaultMh = Handles.methodHandle(method(pipelineClass, "bindDefault"));
    final Handles.MRef clearUniformsMh = Handles.methodHandle(method(iris("gl.program.ProgramUniforms"), "clearActiveUniforms"));
    final Handles.MRef clearSamplersMh = Handles.methodHandle(method(iris("gl.program.ProgramSamplers"), "clearActiveSamplers"));
    final Handles.MRef restoreBlendMh = Handles.methodHandle(method(iris("gl.blending.BlendModeOverride"), "restore"));

    private final Handles.FRef settingsInstanceVh = Handles.fieldHandle(field(settingsClass, "INSTANCE"));
    private final Handles.FRef capturedInstanceVh = Handles.fieldHandle(field(stateClass, "INSTANCE"));
    private final Handles.FRef counterHandle = Handles.fieldHandle(field(iris("uniforms.SystemTimeUniforms"), "COUNTER"));
    private final Object settings = Handles.getStaticObj(settingsInstanceVh);
    final Object captured = Handles.getStaticObj(capturedInstanceVh);
    final Object counter = Handles.getStaticObj(counterHandle);
    final Handles.FRef modelViewVh = Handles.fieldHandle(field(stateClass, "gbufferModelView"));
    final Handles.FRef projectionVh = Handles.fieldHandle(field(stateClass, "gbufferProjection"));
    final Handles.FRef partialVh = Handles.fieldHandle(field(stateClass, "tickDelta"));
    final Handles.FRef fogVh = Handles.fieldHandle(field(stateClass, "fogColor"));
    final Handles.FRef frameCountVh = Handles.fieldHandle(field(counter.getClass(), "count"));

    private final Handles.FRef[] settingsVars = handles(mutableFields(settingsClass, false).toArray(Field[]::new));
    private final Handles.FRef[] capturedVars = handles(mutableFields(stateClass, false).toArray(Field[]::new));
    private final Handles.FRef[] globalVars;
    private final Handles.FRef[] rendererVars;
    private final Map<String, Object> phases = new HashMap<>();

    // LIFO depth-pooled snapshots: preallocated Object[] arrays are reused on every scope open/close.
    private SavedState[] savedPool = new SavedState[16];
    private int activeStateCount;
    private static final Vector4f WHITE = new Vector4f(1f, 1f, 1f, 1f);

    private static final class FieldSnapshot {
        final Handles.FRef[] vars;
        final Object[] values;
        final Object owner;

        FieldSnapshot(Object owner, Handles.FRef[] vars) {
            this.owner = owner;
            this.vars = vars;
            this.values = new Object[vars.length];
            for (int i = 0; i < vars.length; i++) values[i] = vars[i].get(owner);
        }

        void restore() {
            for (int i = 0; i < vars.length; i++) vars[i].set(owner, values[i]);
        }
    }

    private static final class SavedState {
        final Object[] captured;
        final Object[] globals;
        final Object[] renderer;

        SavedState(int capturedLen, int globalsLen, int rendererLen) {
            captured = new Object[capturedLen];
            globals = new Object[globalsLen];
            renderer = new Object[rendererLen];
        }
    }

    IrisPipelineAccess() {
        List<Field> globals = new ArrayList<>(mutableFields(shadows, true));
        globals.addAll(mutableFields(gbuffer, true));
        globals.addAll(mutableFields(immediateClass, true));
        globals.add(field(system, "backupProjection"));
        globals.add(field(system, "cullingState"));
        globalVars = handles(globals.toArray(Field[]::new));
        // Iris nulls its LevelRenderer pipeline on RETURN, but an exceptional render can bypass that hook.
        List<Field> renderer = new ArrayList<>();
        for (Field f : LevelRenderer.class.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers()) || Modifier.isFinal(f.getModifiers())) continue;
            String type = f.getType().getName();
            if (type.equals("net.irisshaders.iris.pipeline.WorldRenderingPipeline")
                    || type.equals("net.irisshaders.iris.shadows.frustum.fallback.NonCullingFrustum")
                    || type.equals("net.minecraft.client.renderer.RenderBuffers")) renderer.add(f);
        }
        rendererVars = handles(renderer.toArray(Field[]::new));
        for (Object phase : phaseClass.getEnumConstants()) phases.put(((Enum<?>) phase).name(), phase);
        for (int i = 0; i < savedPool.length; i++) savedPool[i] = newSavedState();
    }

    private SavedState newSavedState() {
        return new SavedState(capturedVars.length, globalVars.length, rendererVars.length);
    }

    @SuppressWarnings("unchecked")
    Map<Object, Object> dimensions(Object manager) {
        return (Map<Object, Object>) Handles.getObj(dimensionsVh, manager);
    }

    boolean ready(Object parent) {
        return parent != null && pipelineClass.isInstance(parent)
                && !Handles.getBool(destroyedVh, parent)
                && !Handles.getBool(renderingVh, parent)
                && !Handles.getStaticBool(inShadowVh)
                && Handles.getBool(initializedVh, parent)
                && Handles.getObj(settingsBlockIdsVh, settings) != null;
    }

    int acquireStateSlot() {
        int slot = activeStateCount++;
        if (slot >= savedPool.length) {
            SavedState[] grown = Arrays.copyOf(savedPool, savedPool.length * 2);
            for (int i = savedPool.length; i < grown.length; i++) grown[i] = newSavedState();
            savedPool = grown;
        }
        return slot;
    }

    void releaseStateSlot(int slot) {
        if (activeStateCount > 0) activeStateCount--;
    }

    void saveScopeState(int slot) {
        SavedState state = savedPool[slot];
        for (int i = 0; i < capturedVars.length; i++) state.captured[i] = capturedVars[i].get(captured);
        for (int i = 0; i < globalVars.length; i++) state.globals[i] = globalVars[i].get();
        Object lr = Minecraft.getInstance().levelRenderer;
        for (int i = 0; i < rendererVars.length; i++) state.renderer[i] = rendererVars[i].get(lr);
    }

    void restoreScopeState(int slot) {
        SavedState state = savedPool[slot];
        for (int i = 0; i < capturedVars.length; i++) capturedVars[i].set(captured, state.captured[i]);
        for (int i = 0; i < globalVars.length; i++) globalVars[i].set(state.globals[i]);
        Object lr = Minecraft.getInstance().levelRenderer;
        for (int i = 0; i < rendererVars.length; i++) rendererVars[i].set(lr, state.renderer[i]);
    }

    /** Resolved NamespacedId program-set destination shared by cache keys and pipeline construction. */
    Object resolveProgramKey(Object parentPipeline, ResourceKey<Level> target) {
        Object shaderPack = Handles.getObj(packVh, parentPipeline);
        Object destination = Handles.call(newIdCtor, target.location().getNamespace(), target.location().getPath());
        var mc = Minecraft.getInstance();
        if (mc.level != null && mc.level.dimension().equals(target)) {
            destination = Handles.call(dimensionMh);
        } else if (!((Map<?, ?>) Handles.call(getDimensionsMh, shaderPack)).containsKey(destination)) {
            var remote = RemoteDimensionStateCache.get(target);
            if (remote != null && (remote.effectsId().equals(Level.END.location())
                    || remote.effectsId().equals(Level.NETHER.location()))) {
                destination = Handles.call(newIdCtor, remote.effectsId().getNamespace(), remote.effectsId().getPath());
            }
        }
        return destination;
    }

    Object create(Object parent, Object programKey) {
        Object shaderPack = Handles.getObj(packVh, parent);
        // ShaderInstance.getOrCreate uses only the stage name, shared by all dimensions and shader
        // packs. A child must compile its own (clipped) sources. Program.close also removes by name,
        // so isolate both construction and destruction on the render thread, including Iris's extra stages.
        FieldSnapshot saved = new FieldSnapshot(settings, settingsVars);
        @SuppressWarnings("unchecked")
        List<Object> buffers = (List<Object>) Handles.getStaticObj(activeBuffersVh);
        int kept = buffers.size();
        try (ShaderStages stages = new ShaderStages()) {
            try {
                Object child = Handles.call(newPipelineCtor, Handles.call(getProgramSetMh, shaderPack, programKey));
                Handles.setBool(initializedVh, child, true);
                return child;
            } catch (Throwable failure) {
                stages.discardUnlinked();
                // Iris.forceDeleteBuffers is global. Only discard buffers appended by this constructor.
                while (buffers.size() > kept) {
                    try { Handles.call(destroyBufferMh, buffers.removeLast()); }
                    catch (RuntimeException cleanup) { failure.addSuppressed(cleanup); }
                }
                throw Handles.failure(failure);
            }
        } finally {
            // SodiumPrograms also writes the shared vertex format during construction.
            saved.restore();
        }
    }

    /** Marks RenderTargets depth cache stale so Iris's beginLevelRendering reattaches current main
     * target's depth texture onto existing FBOs without resizing color attachments or recompiling. */
    void markDepthTargetDirty(Object child) {
        Object targets = Handles.getObj(targetsVh, child);
        if (targets != null) Handles.setInt(depthVersionVh, targets, Integer.MIN_VALUE);
    }

    void bindStorage(Object child) {
        Object holder = Handles.getObj(ssboVh, child);
        if (holder != null) Handles.call(bindBuffersMh, holder);
    }

    void clearHistory(Object child) {
        Handles.setBool(fullClearVh, Handles.getObj(targetsVh, child), true);
        // Setting ShadowRenderTargets.fullClearRequired would allocate a new set of clear FBOs
        // every time siblings alternate. Reuse Iris's prebuilt full passes for this view instead.
        Object shadowTargets = Handles.getObj(shadowTargetsVh, child);
        if (shadowTargets != null) {
            for (Object pass : (Iterable<?>) Handles.getObj(shadowClearsVh, child)) {
                Handles.call(clearPassMh, pass, WHITE);
            }
        }
    }

    String phase(Object child) {
        return ((Enum<?>) Handles.call(getPhaseMh, child)).name();
    }

    void phase(Object child, String name) {
        if (name == null) return;
        Object phase = phases.get(name);
        if (phase == null) throw new IllegalArgumentException("Unknown Iris rendering phase " + name);
        if (Handles.call(getPhaseMh, child) != phase) Handles.call(setPhaseMh, child, phase);
    }

    void prepareRemote(Object child) {
        // ShadowViewMixin replaces the local casters. Iris itself still owns both depth textures,
        // the pack's shadow projection, shadowcomp and prepare passes. Balance its profiler popPush.
        Minecraft mc = Minecraft.getInstance();
        var profiler = mc.level.getProfiler();
        profiler.push("portalShadows");
        try {
            Handles.call(renderShadowsMh, child, mc.levelRenderer, mc.gameRenderer.getMainCamera());
        } finally {
            profiler.pop();
        }
        Handles.call(bindDefaultMh, child);
    }

    private void disposeComputes(Object owner, Handles.FRef field) {
        Object[] programs = (Object[]) Handles.getObj(field, owner);
        if (programs != null) {
            for (Object program : programs) {
                if (program != null) Handles.call(destroyResourceMh, program);
            }
        }
    }

    // Iris only frees the converter's previous resources in rebuildProgram. Portal scopes never
    // run finalizeGameRendering, but their constructors still allocate a private converter.
    private void disposeConverter(Object converter) {
        if (converter == null) return;
        if (computeColorClass.isInstance(converter)) {
            Object program = Handles.getObj(computeColorVh, converter);
            if (program != null) Handles.call(destroyResourceMh, program);
        } else if (fragmentColorClass.isInstance(converter)) {
            Object program = Handles.getObj(fragmentColorProgramVh, converter);
            Object framebuffer = Handles.getObj(fragmentColorFbVh, converter);
            int swap = Handles.getInt(fragmentColorSwapVh, converter);
            if (program != null) Handles.call(destroyResourceMh, program);
            if (framebuffer != null) Handles.call(destroyResourceMh, framebuffer);
            if (swap != 0) GlStateManager._deleteTexture(swap);
        }
    }

    void dispose(Object child) {
        if (child == null || Handles.getBool(destroyedVh, child)) return;
        Object manager = Handles.call(managerMh);
        Object active = Handles.getObj(pipelineVh, manager);
        boolean restore = active != child && pipelineClass.isInstance(active) && !Handles.getBool(destroyedVh, active);
        boolean bound = restore && Handles.getBool(mainBoundVh, active);
        try {
            disposeOwned(child);
        } finally {
            // Iris.destroy rebinds the main target and clears indexed SSBO bindings, including
            // slots used by the live parent when an unused view is retired between frames.
            if (restore) {
                Handles.setBool(mainBoundVh, active, bound);
                bindStorage(active);
            }
        }
    }

    private void disposeOwned(Object child) {
        Object storage = Handles.getObj(ssboVh, child);
        if (storage != null) {
            // A failed primary pack switch can call forceDeleteBuffers before our teardown.
            // Those buffers have already freed their native memory. Skip only stale child slots.
            @SuppressWarnings("unchecked")
            List<Object> active = (List<Object>) Handles.getStaticObj(activeBuffersVh);
            Object[] owned = (Object[]) Handles.getObj(ownedBuffersVh, storage);
            if (owned != null) {
                for (int i = 0; i < owned.length; i++) {
                    if (owned[i] != null && !active.contains(owned[i])) owned[i] = null;
                }
            }
        }
        PortalClip.clear(); // GL may reuse a previously deleted program id with a new uniform layout.
        try (ShaderStages ignored = new ShaderStages()) {
            Handles.call(destroyMh, child);
        } finally {
            // This Iris build destroys prepare/deferred/composite but omits begin, standalone
            // compute programs and the per-pipeline Sodium programs. None belongs to the main view.
            Handles.call(destroyBeginMh, Handles.getObj(beginVh, child));
            disposeComputes(child, setupVh);
            disposeComputes(child, shadowComputesVh);
            Object pass = Handles.getObj(finalPassVh, Handles.getObj(finalRendererVh, child));
            if (pass != null) disposeComputes(pass, finalComputesVh);
            disposeConverter(Handles.getObj(colorSpaceVh, child));
            Object sodium = Handles.getObj(sodiumProgramsVh, child);
            if (sodium != null) {
                @SuppressWarnings("unchecked")
                Map<Object, Object> shaders = (Map<Object, Object>) Handles.getObj(sodiumShadersVh, sodium);
                for (Object program : shaders.values()) if (program != null) Handles.call(deleteProgramMh, program);
            }
        }
    }

    private static final class ShaderStages implements AutoCloseable {
        private final Map<Program.Type, Map<String, Program>> parent = new HashMap<>();

        ShaderStages() {
            for (Program.Type type : Program.Type.values()) {
                var stages = type.getPrograms();
                parent.put(type, new HashMap<>(stages));
                stages.clear();
            }
        }

        void discardUnlinked() {
            for (Program.Type type : parent.keySet()) {
                List.copyOf(type.getPrograms().values()).forEach(Program::close);
            }
        }

        @Override public void close() {
            parent.forEach((type, saved) -> {
                var stages = type.getPrograms();
                stages.clear();
                stages.putAll(saved);
            });
        }
    }
}
