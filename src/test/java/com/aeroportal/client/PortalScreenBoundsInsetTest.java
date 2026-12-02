package com.aeroportal.client;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * 嵌套子门裁剪窗口的内缩：包围盒取整是多覆盖的，直接拿去裁内层内容就会把像素画到外层门洞之外。
 */
class PortalScreenBoundsInsetTest {

    private static PortalScreenBounds.Bounds bounds(int x, int y, int w, int h) {
        return new PortalScreenBounds.Bounds(x, y, w, h);
    }

    @Test
    void insetsByOnePixelOnEverySide() {
        PortalScreenBounds.Bounds inset = PortalScreenBounds.inset(bounds(100, 200, 300, 160), 1);
        assertEquals(101, inset.x());
        assertEquals(201, inset.y());
        assertEquals(298, inset.width());
        assertEquals(158, inset.height());
    }

    @Test
    void keepsAtLeastOnePixelWhenTheRectIsTiny() {
        PortalScreenBounds.Bounds inset = PortalScreenBounds.inset(bounds(10, 20, 2, 2), 1);
        assertEquals(1, inset.width(), "1 像素宽的门洞不能被内缩成 0（否则整块内容被裁掉）");
        assertEquals(1, inset.height());
        assertEquals(1, PortalScreenBounds.inset(bounds(10, 20, 1, 1), 1).width());
    }

    @Test
    void nonPositiveInsetIsIdentity() {
        PortalScreenBounds.Bounds original = bounds(5, 6, 7, 8);
        assertSame(original, PortalScreenBounds.inset(original, 0));
        assertSame(original, PortalScreenBounds.inset(original, -3));
    }

    @Test
    void nullBoundsStayNull() {
        assertEquals(null, PortalScreenBounds.inset(null, 1));
    }
}
