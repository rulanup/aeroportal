package com.aeroportal.compat.iris;

import com.aeroportal.compat.sodium.SodiumPortalPass;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Static bytecode-level regression guard for the Phase 10 JPMS bug:
 * Lookup.unreflectVarHandle ignores setAccessible(true) under JPMS and failed on private Iris fields,
 * silently sending every Iris portal view to non-shader placeholder geometry.
 * Headless test cannot load Iris classes, so assert class constant pools of our accessor classes never
 * reference unreflectVarHandle and no declared field on IrisPipelineAccess is a VarHandle.
 */
class MainPhase10IrisAccessRegressionTest {

    private static byte[] classBytes(Class<?> cls) throws Exception {
        String res = "/" + cls.getName().replace('.', '/') + ".class";
        try (InputStream in = cls.getResourceAsStream(res)) {
            assertNotNull(in, "class resource missing: " + res);
            return in.readAllBytes();
        }
    }

    private static void assertNoUnreflectVarHandle(Class<?> cls) throws Exception {
        String latin1 = new String(classBytes(cls), StandardCharsets.ISO_8859_1);
        assertFalse(latin1.contains("unreflectVarHandle"),
                cls.getSimpleName() + " constant pool must not reference unreflectVarHandle (JPMS ignores setAccessible)");
        assertFalse(latin1.contains("unreflectConstructor"),
                cls.getSimpleName() + " constant pool must not reference unreflectConstructor (JPMS ignores setAccessible)");
    }

    @Test
    void irisAndSodiumAccessorClassesNeverUseUnreflectVarHandle() throws Exception {
        assertNoUnreflectVarHandle(IrisPipelineAccess.class);
        assertNoUnreflectVarHandle(SodiumPortalPass.class);
    }

    @Test
    void irisPipelineAccessDeclaresNoVarHandleFieldsOrMethodHandleFields() {
        for (Field f : IrisPipelineAccess.class.getDeclaredFields()) {
            assertNotEquals(java.lang.invoke.VarHandle.class, f.getType(), "field " + f.getName() + " still VarHandle");
            assertNotEquals(java.lang.invoke.MethodHandle.class, f.getType(), "field " + f.getName() + " still MethodHandle");
        }
    }
}
