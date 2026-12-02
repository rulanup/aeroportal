package com.aeroportal.client;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 门面持续粒子必须**默认关闭**。
 *
 * <p>这条用例钉的是一个真实的实机缺陷：激活后的传送门平面内不断飘出紫色
 * {@code ParticleTypes.PORTAL}，直接糊在透视画面上，门洞看起来是"一锅紫雾"而不是
 * 一扇清澈的时空之窗——原版 Immersive Portals 的门内是完全干净的。
 *
 * <p>断言写成纯函数是因为真正要钉住的不是"某个字段的值"，而是三条前置条件的组合语义：
 * 开关关着就一粒都不许撒；开着才按面积给量；距离超了也给 0。
 */
class ClientPortalEffectsTest {

    @Test
    void testDisabledByDefaultMeansNoParticlesAtAll() {
        // 门就在眼前、预算充足、面积不小 —— 只要开关关着就必须是 0
        assertEquals(0, ClientPortalEffects.particlesToSpawn(false, 48, 6.0, 0.0),
                "开关关闭时一粒粒子都不许撒");
        assertEquals(0, ClientPortalEffects.particlesToSpawn(false, 48, 100.0, 1.0),
                "开关关闭与面积无关");
    }

    @Test
    void testConfigFallsBackToOffWhenNotLoaded() {
        // 单测环境里配置从未被 FML 加载：读不到配置时必须回落到"关"。
        // 这条路径的失败方向只能是"不画"——绝不能因为读不到配置就默认打开。
        assertTrue(!ClientPortalEffects.faceParticlesEnabled(),
                "配置未加载时必须回落到关闭（门洞保持清澈）");
    }

    @Test
    void testEnabledStillRespectsBudgetRangeAndDistance() {
        // 2x3 门 = 6 格² → particlesForFace(6) = round(6/3) = 2
        assertEquals(2, ClientPortalEffects.particlesToSpawn(true, 48, 6.0, 2.0),
                "开门时按面积给量");
        // 预算比面积给量小时取预算
        assertEquals(1, ClientPortalEffects.particlesToSpawn(true, 1, 6.0, 2.0),
                "全局预算必须生效");
        assertEquals(0, ClientPortalEffects.particlesToSpawn(true, 0, 6.0, 2.0),
                "预算耗尽后不再撒");
        // 超出触发距离
        assertEquals(0,
                ClientPortalEffects.particlesToSpawn(true, 48, 6.0, ClientPortalEffects.PARTICLE_RANGE + 0.01),
                "超出 PARTICLE_RANGE 后不再撒");
        assertEquals(2,
                ClientPortalEffects.particlesToSpawn(true, 48, 6.0, ClientPortalEffects.PARTICLE_RANGE),
                "正好在 PARTICLE_RANGE 上仍然撒（边界闭区间），数量仍按面积给");
    }
}
