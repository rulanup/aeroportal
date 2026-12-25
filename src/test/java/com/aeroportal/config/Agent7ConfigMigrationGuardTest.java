package com.aeroportal.config;

import java.time.Duration;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeout;

/**
 * 配置迁移保护测试：保证 {@code 0/1→4}、{@code 45→8} 旧值迁移规则不变，
 * 且配置未加载时纯读取回退稳定、无异常风暴。
 */
class Agent7ConfigMigrationGuardTest {

    @Test
    void legacyMigrationRulesRemainUnchanged() {
        assertEquals(4, AeroPortalsConfig.migrateLegacyNestedRenderDepth(0));
        assertEquals(4, AeroPortalsConfig.migrateLegacyNestedRenderDepth(1));
        assertEquals(4, AeroPortalsConfig.migrateLegacyNestedRenderDepth(-5));
        assertEquals(2, AeroPortalsConfig.migrateLegacyNestedRenderDepth(2));
        assertEquals(3, AeroPortalsConfig.migrateLegacyNestedRenderDepth(3));
        assertEquals(4, AeroPortalsConfig.migrateLegacyNestedRenderDepth(4));
        assertEquals(5, AeroPortalsConfig.migrateLegacyNestedRenderDepth(5));
        assertEquals(5, AeroPortalsConfig.migrateLegacyNestedRenderDepth(99));

        assertEquals(8, AeroPortalsConfig.migrateLegacyAdaptiveMinFps(45));
        assertEquals(0, AeroPortalsConfig.migrateLegacyAdaptiveMinFps(0));
        assertEquals(0, AeroPortalsConfig.migrateLegacyAdaptiveMinFps(-10));
        assertEquals(15, AeroPortalsConfig.migrateLegacyAdaptiveMinFps(15));
        assertEquals(AeroPortalsConfig.DEFAULT_NESTED_RENDER_DEPTH, 4);
        assertEquals(AeroPortalsConfig.DEFAULT_ADAPTIVE_RECURSION_MIN_FPS, 8);
    }

    @Test
    void unloadedConfigReadsFallbackRepeatedlyWithoutThrowingOrSlowLoops() {
        // ipDelegationEnabled() is byte-identical to baseline: IP_DELEGATION default is true and NeoForge ConfigValue.get()
        // supplies defaults when spec get() does not throw; IP delegation itself is also gated by mod presence in IpCompat.
        // What must hold here is deterministic non-throwing repeated reads. Depth/FPS fallback to 4 / 8 verified each iteration.
        boolean initialIpDelegation = AeroPortalsConfig.ipDelegationEnabled();
        assertTimeout(Duration.ofSeconds(2), () -> {
            for (int i = 0; i < 2_000; i++) {
                assertEquals(AeroPortalsConfig.DEFAULT_NESTED_RENDER_DEPTH,
                        AeroPortalsConfig.effectiveNestedRenderDepth());
                assertEquals(AeroPortalsConfig.DEFAULT_ADAPTIVE_RECURSION_MIN_FPS,
                        AeroPortalsConfig.effectiveAdaptiveMinFps());
                assertEquals(initialIpDelegation, AeroPortalsConfig.ipDelegationEnabled());
            }
        });
    }
}
