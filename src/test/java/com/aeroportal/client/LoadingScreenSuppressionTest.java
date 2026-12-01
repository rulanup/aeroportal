package com.aeroportal.client;

import com.aeroportal.portal.PortalGeometry;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 跨维度加载屏抑制窗口状态机 & 客户端门面粒子距离/预算纯函数测试。
 */
class LoadingScreenSuppressionTest {

    // -------------------------------------------------------- 抑制窗口状态机

    @Test
    void inactiveByDefaultAndIgnoresEverything() {
        LoadingScreenSuppression suppression = new LoadingScreenSuppression();

        assertFalse(suppression.isActive());
        assertEquals(0, suppression.remainingTicks());
        assertFalse(suppression.tryConsume(true), "未激活时不应拦截加载屏");
        assertFalse(suppression.tryConsume(false));
    }

    @Test
    void consumesOnceOnLoadingScreenAndClearsImmediately() {
        LoadingScreenSuppression suppression = new LoadingScreenSuppression();
        suppression.activate(LoadingScreenSuppression.DEFAULT_DURATION_TICKS);

        assertTrue(suppression.isActive());
        assertEquals(40, suppression.remainingTicks());

        // 窗口内弹出无关界面（如暂停菜单）不应被取消，也不能提前消耗抑制窗口
        assertFalse(suppression.tryConsume(false), "非加载屏不应被拦截或消耗窗口");
        assertTrue(suppression.isActive());
        assertEquals(40, suppression.remainingTicks());

        // 第一次打开目标加载屏：拦截成功并立即清零，防止随后紧接着进原版地狱门被误伤
        assertTrue(suppression.tryConsume(true));
        assertFalse(suppression.isActive());
        assertEquals(0, suppression.remainingTicks());

        // 第二次尝试不再拦截
        assertFalse(suppression.tryConsume(true));
    }

    @Test
    void expiresAutomaticallyAfterDurationTicks() {
        LoadingScreenSuppression suppression = new LoadingScreenSuppression();
        suppression.activate(5);

        for (int i = 0; i < 4; i++) {
            suppression.tick();
            assertTrue(suppression.isActive(), "第 " + (i + 1) + " tick 仍在窗口内");
        }
        suppression.tick();
        assertFalse(suppression.isActive(), "走完 5 tick 后必须自动清零");
        assertEquals(0, suppression.remainingTicks());
        assertFalse(suppression.tryConsume(true), "超时后不应再拦截原版加载屏");
    }

    @Test
    void nonPositiveActivationAndResetAreSafe() {
        LoadingScreenSuppression suppression = new LoadingScreenSuppression();
        suppression.activate(-10);
        assertFalse(suppression.isActive());
        assertEquals(0, suppression.remainingTicks());

        suppression.activate(10);
        suppression.activate(3);
        assertEquals(10, suppression.remainingTicks(), "较短的新激活不该截断更长的已有窗口");

        suppression.reset();
        assertFalse(suppression.isActive());
        assertEquals(0, suppression.remainingTicks());
    }

    // -------------------------------------------------------- 粒子距离与预算

    @Test
    void distanceToPortalFaceUsesFiniteRectangleRatherThanCornerOrigin() {
        PortalGeometry portal = new PortalGeometry(
                new Vector3d(0.0, 64.0, 0.0),
                new Vector3d(1.0, 0.0, 0.0),
                new Vector3d(0.0, 1.0, 0.0),
                10.0, 6.0);

        // 站在门面另一端 (u=9, v=3) 正前方 2 格：离角点 origin 很远，但离门面只有 2.0 格
        double dist = ClientPortalEffects.distanceToPortalFace(portal, new Vector3d(9.0, 67.0, 2.0));
        assertEquals(2.0, dist, 1e-9);

        // 站在门面矩形右上方外侧 (u=13, v=10, d=0)：dx=3, dy=4 -> 距离 5.0
        double cornerDist = ClientPortalEffects.distanceToPortalFace(portal, new Vector3d(13.0, 74.0, 0.0));
        assertEquals(5.0, cornerDist, 1e-9);

        Vector3d closest = ClientPortalEffects.closestPointOnFace(portal, new Vector3d(13.0, 74.0, 2.0));
        assertEquals(10.0, closest.x, 1e-9);
        assertEquals(70.0, closest.y, 1e-9);
        assertEquals(0.0, closest.z, 1e-9);
    }

    @Test
    void particlesForFaceScalesAndCapsWithinBudget() {
        assertEquals(0, ClientPortalEffects.particlesForFace(0.0));
        assertEquals(1, ClientPortalEffects.particlesForFace(1.0));
        assertEquals(2, ClientPortalEffects.particlesForFace(6.0));
        assertEquals(6, ClientPortalEffects.particlesForFace(400.0));
    }
}
