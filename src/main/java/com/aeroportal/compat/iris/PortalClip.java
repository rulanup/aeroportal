package com.aeroportal.compat.iris;

import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL20;

/** Clip only destination geometry. An oblique Z row breaks shader packs that reconstruct
 * view-space positions from a symmetric projection and the depth buffer. */
public final class PortalClip {
    private static final String UNIFORM = "aeroportal_ExitPlane";
    private static final Pattern MAIN = Pattern.compile("\\bvoid\\s+main\\s*\\(\\s*(?:void\\s*)?\\)\\s*\\{");

    private static final Object PATCH_LOCK = new Object();
    private static final Map<String, String> PATCH_CACHE = new LinkedHashMap<>(64, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
            return size() > 128;
        }
    };

    private static final Object APPLY_LOCK = new Object();
    private static final Int2IntOpenHashMap LOCATIONS = new Int2IntOpenHashMap(256);
    private static final Int2ObjectOpenHashMap<ClipUniformState> WRITTEN = new Int2ObjectOpenHashMap<>(256);

    private static final class ClipUniformState {
        int location;
        float x, y, z, w;
    }

    static {
        LOCATIONS.defaultReturnValue(-2); // -2 = not queried yet; -1 = uniform absent on program
    }

    private PortalClip() {}

    /** Map dot(plane, eye) >= 0 to a window-space half-space, using positive clip w. */
    public static Vector4f windowPlane(Matrix4f projection, Vector4f eye, int width, int height) {
        if (eye == null || width < 1 || height < 1) return null;
        var p = new Matrix4f(projection).invert().transpose().transform(new Vector4f(eye));
        if (!p.isFinite()) return null;
        return new Vector4f(p.x * 2 / width, p.y * 2 / height, p.z * 2, p.w - p.x - p.y - p.z);
    }

    static String patch(String source) {
        if (source == null || source.contains(UNIFORM)) return source;
        var entry = MAIN.matcher(source);
        if (!entry.find()) return source;
        String header = "\nuniform vec4 " + UNIFORM + ";\n";
        String discard = "\nif (dot(vec4(gl_FragCoord.xyz, 1.0), " + UNIFORM + ") < 0.0) discard;\n";
        return new StringBuilder(source.length() + header.length() + discard.length())
                .append(source, 0, entry.start())
                .append(header)
                .append(source, entry.start(), entry.end())
                .append(discard)
                .append(source, entry.end(), source.length())
                .toString();
    }

    private static String patchedFragment(String source) {
        synchronized (PATCH_LOCK) {
            String hit = PATCH_CACHE.get(source);
            if (hit != null) return hit;
            String created = patch(source);
            PATCH_CACHE.put(source, created);
            return created;
        }
    }

    /** Iris caches transformed shaders across pipelines, so never edit the returned map in place.
     * Returns a fresh HashMap copy on both cache hit and miss. */
    public static Map<?, String> patchCopy(Map<?, String> shaders, String name) {
        if (!IrisPortal.inView() || shaders == null) return shaders;
        String key = name == null ? "" : name.toLowerCase(java.util.Locale.ROOT);
        if (key.contains("shadow") || key.contains("sky") || key.contains("cloud")
                || key.contains("weather") || key.contains("hand")) return shaders;
        for (var stage : shaders.entrySet()) {
            if (stage.getKey() instanceof Enum<?> e && e.name().equals("FRAGMENT") && stage.getValue() != null) {
                String patched = patchedFragment(stage.getValue());
                Map<Object, String> copy = new HashMap<>(shaders);
                copy.put(stage.getKey(), patched);
                return copy;
            }
        }
        return shaders;
    }

    public static void apply() {
        if (!IrisPortal.inView()) return;
        int id = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
        if (id <= 0) return;
        Vector4f plane = IrisPortal.clipPlane();
        boolean disabled = plane == null || IrisPortal.shadow();
        float x = disabled ? 0f : plane.x;
        float y = disabled ? 0f : plane.y;
        float z = disabled ? 0f : plane.z;
        float w = disabled ? 1f : plane.w;
        synchronized (APPLY_LOCK) {
            int slot = LOCATIONS.get(id);
            if (slot == -2) {
                slot = GL20.glGetUniformLocation(id, UNIFORM);
                LOCATIONS.put(id, slot);
            }
            if (slot < 0) return;
            // Only dedupe OUR OWN aeroportal_ExitPlane vec4 for this exact program id + uniform location + value.
            // Program uniform state persists in GL until rewritten/relinked; clear() runs whenever our programs dispose.
            ClipUniformState last = WRITTEN.get(id);
            if (last != null && last.location == slot
                    && last.x == x && last.y == y && last.z == z && last.w == w) return;
            GL20.glUniform4f(slot, x, y, z, w);
            if (last == null) {
                last = new ClipUniformState();
                WRITTEN.put(id, last);
            }
            last.location = slot;
            last.x = x;
            last.y = y;
            last.z = z;
            last.w = w;
        }
    }

    /** Called on child pipeline dispose and global release: clears per-program uniform caches only. */
    static void clear() {
        synchronized (APPLY_LOCK) {
            LOCATIONS.clear();
            WRITTEN.clear();
        }
    }

    /** Called only on global Iris release/pack switch/reload, never on single-slot dispose. */
    static void clearPatchCache() {
        synchronized (PATCH_LOCK) {
            PATCH_CACHE.clear();
        }
    }
}
