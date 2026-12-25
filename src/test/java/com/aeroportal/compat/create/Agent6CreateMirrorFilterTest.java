package com.aeroportal.compat.create;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 冻结接口契约测试：{@code CreateCompat.shouldStreamEntityMirror} 在无 bridge 时恒 true，
 * {@link CreateCompat.Bridge#shouldStreamEntityMirror} 默认实现返回 true，门面在有 bridge 时正确委托。
 */
class Agent6CreateMirrorFilterTest {

    @BeforeEach
    void resetBridgeBefore() {
        CreateCompat.install(null);
    }

    @AfterEach
    void resetBridgeAfter() {
        CreateCompat.install(null);
    }

    @Test
    void facadeReturnsTrueWithoutBridge() {
        assertFalse(CreateCompat.present());
        assertTrue(CreateCompat.shouldStreamEntityMirror(null),
                "bridge == null 时必须返回 true，保持无 Create 时原有行为 100% 不变");
        assertDoesNotThrow(() -> CreateCompat.shouldStreamEntityMirror(null));
    }

    @Test
    void bridgeDefaultMethodReturnsTrue() throws Exception {
        Method method = CreateCompat.Bridge.class.getMethod("shouldStreamEntityMirror",
                net.minecraft.world.entity.Entity.class);
        assertTrue(method.isDefault(), "Bridge.shouldStreamEntityMirror 必须是 default 方法以免破坏其他 Bridge 实现");
        CreateCompat.Bridge bridge = proxyBridge((proxy, m, args) -> {
            if (m.isDefault()) {
                return InvocationHandler.invokeDefault(proxy, m, args);
            }
            return m.getReturnType() == boolean.class ? Boolean.TRUE : null;
        });
        assertTrue(bridge.shouldStreamEntityMirror(null), "default 分支必须返回 true");
    }

    @Test
    void facadeDelegatesToInstalledBridge() {
        CreateCompat.Bridge rejectAll = proxyBridge((proxy, m, args) ->
                m.getName().equals("shouldStreamEntityMirror") ? Boolean.FALSE : defaultValue(m));
        CreateCompat.install(rejectAll);
        assertTrue(CreateCompat.present());
        assertFalse(CreateCompat.shouldStreamEntityMirror(null), "bridge 返回 false 时门面必须透传 false");

        CreateCompat.Bridge acceptAll = proxyBridge((proxy, m, args) ->
                m.getName().equals("shouldStreamEntityMirror") ? Boolean.TRUE : defaultValue(m));
        CreateCompat.install(acceptAll);
        assertTrue(CreateCompat.shouldStreamEntityMirror(null));
    }

    private static Object defaultValue(Method m) {
        Class<?> r = m.getReturnType();
        if (r == boolean.class) return Boolean.FALSE;
        return null;
    }

    private static CreateCompat.Bridge proxyBridge(InvocationHandler handler) {
        return (CreateCompat.Bridge) Proxy.newProxyInstance(
                Agent6CreateMirrorFilterTest.class.getClassLoader(),
                new Class<?>[]{CreateCompat.Bridge.class}, handler);
    }
}
