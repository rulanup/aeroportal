package com.aeroportal.client;

import java.util.Random;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 纯无头 JUnit：验证非 Iris 离屏 FBO scissor 纯函数的边界、空交集与"永不裁掉可采样纹素"性质。
 * PortalDrawState.offscreenScissorBounds 不触碰 GL/RenderSystem/Minecraft。
 */
class Agent1ScissorMathTest {

    @Test
    void explicitBoundariesAndNullHandling() {
        assertNull(PortalDrawState.offscreenScissorBounds(null, null, 1920, 1080, 8));
        assertNull(PortalDrawState.offscreenScissorBounds(null, new PortalScreenBounds.Bounds(10, 10, 20, 20), 0, 1080, 8));
        assertNull(PortalDrawState.offscreenScissorBounds(null, new PortalScreenBounds.Bounds(10, 10, 20, 20), 1920, -1, 8));

        // 常规中心小门 + 8px 外扩：不被父窗口限制时保持 8px 余量
        var self = new PortalScreenBounds.Bounds(100, 200, 30, 40);
        var r = PortalDrawState.offscreenScissorBounds(null, self, 1920, 1080, 8);
        assertEquals(new PortalScreenBounds.Bounds(92, 192, 46, 56), r);

        // 贴屏幕左上边缘：外扩被 FBO 边界夹住，不出负坐标
        var corner = PortalDrawState.offscreenScissorBounds(null, new PortalScreenBounds.Bounds(0, 0, 10, 10), 1920, 1080, 8);
        assertEquals(new PortalScreenBounds.Bounds(0, 0, 18, 18), corner);

        // parent 相交在外扩之后：结果绝不越出 parent
        var parent = new PortalScreenBounds.Bounds(50, 50, 40, 40);
        var clipped = PortalDrawState.offscreenScissorBounds(parent, self, 1920, 1080, 8);
        // self 外扩后 [92,138)x[192,248)，与 parent [50,90)x[50,90) 不相交 -> 空交集返回 null
        assertNull(clipped);
        var near = new PortalScreenBounds.Bounds(80, 60, 30, 20);
        var clipped2 = PortalDrawState.offscreenScissorBounds(parent, near, 1920, 1080, 8);
        assertEquals(new PortalScreenBounds.Bounds(72, 52, 18, 36), clipped2);

        // self 为 null 或空矩形时回退父窗口本身（不越出父窗口）
        assertEquals(parent, PortalDrawState.offscreenScissorBounds(parent, null, 1920, 1080, 8));
        assertEquals(parent, PortalDrawState.offscreenScissorBounds(
                parent, new PortalScreenBounds.Bounds(100, 100, 0, 5), 1920, 1080, 8));
    }

    @Test
    void tinyScreenPixelEnumerationNeverLosesAnySampleableTexel() {
        Random rnd = new Random(77L);
        int fbW = 24, fbH = 16;
        for (int trial = 0; trial < 5000; trial++) {
            PortalScreenBounds.Bounds parent = randomBounds(rnd, 40);
            PortalScreenBounds.Bounds self = randomBounds(rnd, 40);
            int margin = trial % 3 == 0 ? 0 : 8;
            PortalScreenBounds.Bounds r = PortalDrawState.offscreenScissorBounds(parent, self, fbW, fbH, margin);
            if (r != null) {
                assertTrue(r.x() >= 0 && r.y() >= 0 && r.width() >= 1 && r.height() >= 1, "非空且尺寸合法");
                assertTrue(r.x() + r.width() <= fbW && r.y() + r.height() <= fbH, "不越出 FBO");
            }
            for (int py = 0; py < fbH; py++) {
                for (int px = 0; px < fbW; px++) {
                    // renderFramebufferQuad 在 withScissor(parentScissor) 下画门洞四边形：
                    // 只有同时落在 self 与 parent（若存在）内的像素才可能是被采样位置。
                    boolean sampled = self != null && self.width() > 0 && self.height() > 0
                            && px >= self.x() && px < self.x() + self.width()
                            && py >= self.y() && py < self.y() + self.height();
                    if (sampled && parent != null) {
                        sampled = px >= parent.x() && px < parent.x() + parent.width()
                                && py >= parent.y() && py < parent.y() + parent.height();
                    }
                    if (sampled) {
                        assertNotNull(r, "存在可采样像素时 scissor 矩形不得为 null（trial=" + trial + "）");
                        assertTrue(px >= r.x() && px < r.x() + r.width()
                                        && py >= r.y() && py < r.y() + r.height(),
                                "scissor 必须覆盖每一个可能被采样的纹素");
                    }
                }
            }
        }
    }

    @Test
    void randomIntervalsSatisfyContainmentAndFboClampingInvariants() {
        Random rnd = new Random(1234567L);
        for (int i = 0; i < 20_000; i++) {
            int fbW = 1 + rnd.nextInt(3840);
            int fbH = 1 + rnd.nextInt(2160);
            PortalScreenBounds.Bounds parent = i % 4 == 0 ? null : randomBounds(rnd, 2000);
            PortalScreenBounds.Bounds self = i % 7 == 0 ? null : randomBounds(rnd, 2000);
            int margin = i % 5 == 0 ? 0 : 8;
            PortalScreenBounds.Bounds r = PortalDrawState.offscreenScissorBounds(parent, self, fbW, fbH, margin);
            if (r == null) {
                continue;
            }
            assertTrue(r.x() >= 0 && r.y() >= 0 && r.width() >= 1 && r.height() >= 1);
            assertTrue(r.x() + r.width() <= fbW && r.y() + r.height() <= fbH);
            if (parent != null) {
                assertTrue(r.x() >= parent.x() && r.y() >= parent.y()
                                && r.x() + r.width() <= parent.x() + parent.width()
                                && r.y() + r.height() <= parent.y() + parent.height(),
                        "r 必须是 parent 的子集");
            }
            if (self != null && self.width() > 0 && self.height() > 0) {
                // 可采样整数像素区间的上下界必须都被 r 包含（若区间内像素落在 FBO 内）。
                long sx0 = Math.max(self.x(), parent != null ? parent.x() : Long.MIN_VALUE);
                long sy0 = Math.max(self.y(), parent != null ? parent.y() : Long.MIN_VALUE);
                long sx1 = Math.min(Math.min((long) self.x() + self.width(), (long) fbW),
                        parent != null ? (long) parent.x() + parent.width() : Long.MAX_VALUE);
                long sy1 = Math.min(Math.min((long) self.y() + self.height(), (long) fbH),
                        parent != null ? (long) parent.y() + parent.height() : Long.MAX_VALUE);
                long loX = Math.max(0L, sx0), loY = Math.max(0L, sy0);
                if (sx1 > loX && sy1 > loY) {
                    assertTrue(r.x() <= loX && r.x() + r.width() >= sx1
                                    && r.y() <= loY && r.y() + r.height() >= sy1,
                            "r 必须完整覆盖 intersect(self, parent, FBO) 的非空像素区间");
                }
            }
        }
    }

    private static PortalScreenBounds.Bounds randomBounds(Random rnd, int range) {
        int x = rnd.nextInt(range * 2) - range / 2;
        int y = rnd.nextInt(range * 2) - range / 2;
        int w = rnd.nextInt(80) - 10; // 含 <=0 空矩形与负宽测试输入
        int h = rnd.nextInt(80) - 10;
        return new PortalScreenBounds.Bounds(x, y, w, h);
    }
}
