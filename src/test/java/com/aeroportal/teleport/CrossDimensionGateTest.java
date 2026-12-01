package com.aeroportal.teleport;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 跨维度开关的放行规则。
 *
 * <p>为什么只测一个静态函数：真正的传送路径要 MinecraftServer / ServerLevel，纯 JUnit 里构造不出来。
 * 所以把判定抽成 {@link PortalTeleportService#isCrossDimensionAllowed(boolean, boolean)}，
 * 让"同维度永远放行、跨维度看开关"这条规则本身可以脱离世界状态被钉住。
 */
class CrossDimensionGateTest {

    @Test
    void sameDimensionIsAlwaysAllowed() {
        // 开关关掉只应拦住跨维度，同维度（船载门最常见的用法）不能被误杀
        assertTrue(PortalTeleportService.isCrossDimensionAllowed(false, true));
        assertTrue(PortalTeleportService.isCrossDimensionAllowed(true, true));
    }

    @Test
    void crossDimensionIsRefusedWhenSwitchIsOff() {
        assertFalse(PortalTeleportService.isCrossDimensionAllowed(false, false));
    }

    @Test
    void crossDimensionIsAllowedWhenSwitchIsOn() {
        assertTrue(PortalTeleportService.isCrossDimensionAllowed(true, false));
    }

    @Test
    void truthTableMatchesSameDimensionOrEnabled() {
        // 穷举两个输入的全部组合，防止以后有人给规则加"特殊情况"却没同步测试
        for (boolean enabled : new boolean[]{true, false}) {
            for (boolean sameDimension : new boolean[]{true, false}) {
                assertEquals(sameDimension || enabled,
                        PortalTeleportService.isCrossDimensionAllowed(enabled, sameDimension),
                        "enabled=" + enabled + ", sameDimension=" + sameDimension);
            }
        }
    }
}
