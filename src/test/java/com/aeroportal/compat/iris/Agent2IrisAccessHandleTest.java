package com.aeroportal.compat.iris;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests IrisPipelineAccess.Handles reflection wrappers (FRef/MRef) on fake Java classes (no Iris/GL).
 * Updated after Phase 10 found VarHandle unreflect fails under JPMS: wrappers now use core Field/Method.
 */
class Agent2IrisAccessHandleTest {

    public static class FakeTarget {
        public int count = 7;
        public boolean flag = false;
        public float ratio = 1.5f;
        public String label = "init";
        public static boolean staticActive = false;
        public static int staticCounter = 3;

        public FakeTarget() {}
        public FakeTarget(String label) { this.label = label; }

        public int add(int a, int b) { return a + b; }
        public String join(String a, String b) { return a + ":" + b; }
        public int addThree(int a, int b, int c) { return a + b + c; }
        public int addFour(int a, int b, int c, int d) { return a + b + c + d; }
        public void setFlag(boolean value) { this.flag = value; }
        public void bump() { this.count++; }
        public static int twice(int value) { return value * 2; }
        public static int constant99() { return 99; }
        public void fail() { throw new IllegalStateException("boom"); }
    }

    private static Field field(String name) throws Exception {
        Field f = FakeTarget.class.getField(name);
        f.setAccessible(true);
        return f;
    }

    private static Method method(String name, Class<?>... types) throws Exception {
        Method m = FakeTarget.class.getMethod(name, types);
        m.setAccessible(true);
        return m;
    }

    @Test
    void instanceFieldsReadWritePrimitivesAndReferences() {
        FakeTarget target = new FakeTarget();
        IrisPipelineAccess.Handles.FRef count = IrisPipelineAccess.Handles.fieldHandle(field0("count"));
        IrisPipelineAccess.Handles.FRef flag = IrisPipelineAccess.Handles.fieldHandle(field0("flag"));
        IrisPipelineAccess.Handles.FRef label = IrisPipelineAccess.Handles.fieldHandle(field0("label"));

        assertEquals(7, IrisPipelineAccess.Handles.getInt(count, target));
        IrisPipelineAccess.Handles.setInt(count, target, 42);
        assertEquals(42, target.count);

        assertFalse(IrisPipelineAccess.Handles.getBool(flag, target));
        IrisPipelineAccess.Handles.setBool(flag, target, true);
        assertTrue(target.flag);

        IrisPipelineAccess.Handles.setObj(label, target, "hello");
        assertEquals("hello", IrisPipelineAccess.Handles.getObj(label, target));
        assertEquals("hello", target.label);
    }

    private static Field field0(String name) {
        try { return field(name); } catch (Exception e) { throw new RuntimeException(e); }
    }

    @Test
    void staticFieldsReadWritePrimitives() {
        IrisPipelineAccess.Handles.FRef active = IrisPipelineAccess.Handles.fieldHandle(field0("staticActive"));
        IrisPipelineAccess.Handles.FRef counter = IrisPipelineAccess.Handles.fieldHandle(field0("staticCounter"));
        try {
            IrisPipelineAccess.Handles.setStaticBool(active, true);
            assertTrue(IrisPipelineAccess.Handles.getStaticBool(active));
            assertTrue(FakeTarget.staticActive);

            active.set(false); // FRef single-arg set on static field
            assertFalse(FakeTarget.staticActive);
            assertEquals(Integer.valueOf(3), counter.get()); // FRef no-arg get on static int boxes

            counter.set(77); // FRef single-arg set unboxes Integer to static int
            assertEquals(77, FakeTarget.staticCounter);
        } finally {
            FakeTarget.staticActive = false;
            FakeTarget.staticCounter = 3;
        }
    }

    @Test
    void methodWrappersFixedArityCallInstanceStaticAndVoidMethods() {
        FakeTarget target = new FakeTarget();
        IrisPipelineAccess.Handles.MRef add = IrisPipelineAccess.Handles.methodHandle(method0("add", int.class, int.class));
        IrisPipelineAccess.Handles.MRef join = IrisPipelineAccess.Handles.methodHandle(method0("join", String.class, String.class));
        IrisPipelineAccess.Handles.MRef addThree = IrisPipelineAccess.Handles.methodHandle(method0("addThree", int.class, int.class, int.class));
        IrisPipelineAccess.Handles.MRef addFour = IrisPipelineAccess.Handles.methodHandle(method0("addFour", int.class, int.class, int.class, int.class));
        IrisPipelineAccess.Handles.MRef setFlag = IrisPipelineAccess.Handles.methodHandle(method0("setFlag", boolean.class));
        IrisPipelineAccess.Handles.MRef bump = IrisPipelineAccess.Handles.methodHandle(method0("bump"));
        IrisPipelineAccess.Handles.MRef twice = IrisPipelineAccess.Handles.methodHandle(method0("twice", int.class));

        assertEquals(Integer.valueOf(9), IrisPipelineAccess.Handles.call(add, target, 4, 5));
        assertEquals("a:b", IrisPipelineAccess.Handles.call(join, target, "a", "b"));
        assertEquals(Integer.valueOf(12), IrisPipelineAccess.Handles.call(addThree, target, 3, 4, 5));
        assertEquals(Integer.valueOf(10), IrisPipelineAccess.Handles.call(addFour, target, 1, 2, 3, 4));

        assertNull(IrisPipelineAccess.Handles.call(setFlag, target, true));
        assertTrue(target.flag);

        assertNull(IrisPipelineAccess.Handles.call(bump, target));
        assertEquals(8, target.count);

        assertEquals(Integer.valueOf(42), IrisPipelineAccess.Handles.call(twice, 21));

        // Zero-arg overload on a 0-arg static method
        IrisPipelineAccess.Handles.MRef zeroArg = IrisPipelineAccess.Handles.methodHandle(method0("constant99"));
        assertEquals(Integer.valueOf(99), IrisPipelineAccess.Handles.call(zeroArg));
    }

    private static Method method0(String name, Class<?>... types) {
        try { return method(name, types); } catch (Exception e) { throw new RuntimeException(e); }
    }

    @Test
    void constructorHandleCreatesInstances() throws Exception {
        Constructor<?> ctor = FakeTarget.class.getConstructor(String.class);
        IrisPipelineAccess.Handles.MRef ctorHandle = IrisPipelineAccess.Handles.constructorHandle(ctor);
        Object created = IrisPipelineAccess.Handles.call(ctorHandle, "made-by-handle");
        assertNotNull(created);
        assertTrue(created instanceof FakeTarget);
        assertEquals("made-by-handle", ((FakeTarget) created).label);
    }

    @Test
    void heterogeneousVarHandleSnapshotLoopBoxesAndUnboxesPrimitivesLikeSavedState() {
        FakeTarget target = new FakeTarget();
        IrisPipelineAccess.Handles.FRef[] vars = new IrisPipelineAccess.Handles.FRef[] {
                IrisPipelineAccess.Handles.fieldHandle(field0("count")),
                IrisPipelineAccess.Handles.fieldHandle(field0("flag")),
                IrisPipelineAccess.Handles.fieldHandle(field0("ratio")),
                IrisPipelineAccess.Handles.fieldHandle(field0("label"))
        };
        Object[] saved = new Object[vars.length];
        for (int i = 0; i < vars.length; i++) saved[i] = vars[i].get(target);

        target.count = -500;
        target.flag = true;
        target.ratio = 99.25f;
        target.label = "changed";

        for (int i = 0; i < vars.length; i++) vars[i].set(target, saved[i]);
        assertEquals(7, target.count);
        assertFalse(target.flag);
        assertEquals(1.5f, target.ratio, 1.0e-6f);
        assertEquals("init", target.label);

        IrisPipelineAccess.Handles.FRef[] staticVars = new IrisPipelineAccess.Handles.FRef[] {
                IrisPipelineAccess.Handles.fieldHandle(field0("staticCounter")),
                IrisPipelineAccess.Handles.fieldHandle(field0("staticActive"))
        };
        try {
            Object[] sSaved = new Object[staticVars.length];
            for (int i = 0; i < staticVars.length; i++) sSaved[i] = staticVars[i].get();
            FakeTarget.staticCounter = -77;
            FakeTarget.staticActive = true;
            for (int i = 0; i < staticVars.length; i++) staticVars[i].set(sSaved[i]);
            assertEquals(3, FakeTarget.staticCounter);
            assertFalse(FakeTarget.staticActive);
        } finally {
            FakeTarget.staticCounter = 3;
            FakeTarget.staticActive = false;
        }
    }

    @Test
    void failureUnwrapsInvocationTargetExceptionAndRethrowsUnderlyingErrors() {
        IrisPipelineAccess.Handles.MRef fail = IrisPipelineAccess.Handles.methodHandle(method0("fail"));
        FakeTarget target = new FakeTarget();
        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> IrisPipelineAccess.Handles.call(fail, target));
        assertEquals("boom", thrown.getMessage());

        RuntimeException unwrapped = IrisPipelineAccess.Handles.failure(
                new InvocationTargetException(new IllegalArgumentException("inner")));
        assertTrue(unwrapped instanceof IllegalArgumentException);
        assertEquals("inner", unwrapped.getMessage());
    }

    private static final class PrivateHidden {
        private int secret;
        private PrivateHidden(int v) { this.secret = v; }
        private String describe(String suffix) { return "secret=" + secret + suffix; }
    }

    @Test
    void privateMembersAndConstructorOnPrivateClassWorkViaSetAccessible() throws Exception {
        PrivateHidden obj = new PrivateHidden(11);
        Field sf = PrivateHidden.class.getDeclaredField("secret");
        Method sm = PrivateHidden.class.getDeclaredMethod("describe", String.class);
        Constructor<?> sc = PrivateHidden.class.getDeclaredConstructor(int.class);

        IrisPipelineAccess.Handles.FRef fRef = IrisPipelineAccess.Handles.fieldHandle(sf);
        assertEquals(11, IrisPipelineAccess.Handles.getInt(fRef, obj));
        IrisPipelineAccess.Handles.setInt(fRef, obj, 21);
        assertEquals(21, obj.secret);

        IrisPipelineAccess.Handles.MRef mRef = IrisPipelineAccess.Handles.methodHandle(sm);
        assertEquals("secret=21!", IrisPipelineAccess.Handles.call(mRef, obj, "!"));

        IrisPipelineAccess.Handles.MRef cRef = IrisPipelineAccess.Handles.constructorHandle(sc);
        Object made = IrisPipelineAccess.Handles.call(cRef, 99);
        assertEquals(99, IrisPipelineAccess.Handles.getInt(fRef, made));

        // Structural guard: no Handles method declares VarHandle parameter or return type.
        for (Method m : IrisPipelineAccess.Handles.class.getDeclaredMethods()) {
            assertNotEquals(java.lang.invoke.VarHandle.class, m.getReturnType(), m.getName() + " returns VarHandle");
            for (Class<?> pt : m.getParameterTypes()) {
                assertNotEquals(java.lang.invoke.VarHandle.class, pt, m.getName() + " takes VarHandle");
            }
        }
    }
}
