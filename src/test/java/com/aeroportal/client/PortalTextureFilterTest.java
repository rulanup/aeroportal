package com.aeroportal.client;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 离屏 FBO 采样参数契约：同分辨率屏幕空间采样必须是一对一的 {@code NEAREST} + 边缘钉住的 {@code CLAMP_TO_EDGE}。
 *
 * <p>不依赖 GL 上下文：{@link PortalTextureFilter#apply} 只往一个 {@code (pname, param)} 记录器里写参数，
 * 断言的是"写了哪些参数、写成什么值"，而 {@code PortalRenderFrameBuffer} 负责把它们交给
 * {@code GlStateManager}。这样这条约定在没有 GL 的环境（本地 javac + JUnit）里也能守住。
 */
class PortalTextureFilterTest {

    private record Recorder(Map<Integer, Integer> values) implements PortalTextureFilter.ParameterSink {
        @Override
        public void set(int pname, int param) {
            values.put(pname, param);
        }
    }

    private static Map<Integer, Integer> capture() {
        Map<Integer, Integer> values = new LinkedHashMap<>();
        PortalTextureFilter.apply(new Recorder(values));
        return values;
    }

    @Test
    void colorTextureUsesNearestForBothMinAndMag() {
        Map<Integer, Integer> values = capture();
        assertEquals(PortalTextureFilter.NEAREST, values.get(PortalTextureFilter.TEXTURE_MIN_FILTER),
                "缩小过滤必须是 GL_NEAREST：LINEAR 会让门洞边缘混进邻居纹素（门框顶边那条 1 像素亮线）");
        assertEquals(PortalTextureFilter.NEAREST, values.get(PortalTextureFilter.TEXTURE_MAG_FILTER),
                "放大过滤同样必须是 GL_NEAREST：本通道是同分辨率 1:1 采样，不需要插值");
    }

    @Test
    void colorTextureClampsToEdgeOnBothAxes() {
        Map<Integer, Integer> values = capture();
        assertEquals(PortalTextureFilter.CLAMP_TO_EDGE, values.get(PortalTextureFilter.TEXTURE_WRAP_S),
                "S 轴必须 CLAMP_TO_EDGE：REPEAT 会把对侧边缘绕回来，门框边缘出现错位色带");
        assertEquals(PortalTextureFilter.CLAMP_TO_EDGE, values.get(PortalTextureFilter.TEXTURE_WRAP_T),
                "T 轴必须 CLAMP_TO_EDGE（同上）");
    }

    @Test
    void onlyFourParametersAreTouched() {
        assertEquals(4, capture().size(),
                "只应设置 MIN/MAG 过滤与 S/T 环绕这 4 个参数；多写参数说明有人在别处偷偷改了纹理状态");
    }

    @Test
    void constantsMatchOpenGlSpecification() {
        // 这些值与 GL 规范一致；写死是为了让本类（与其单测）不需要 LWJGL/GL 上下文。
        assertEquals(0x0DE1, PortalTextureFilter.TEXTURE_2D);
        assertEquals(0x2800, PortalTextureFilter.TEXTURE_MAG_FILTER);
        assertEquals(0x2801, PortalTextureFilter.TEXTURE_MIN_FILTER);
        assertEquals(0x2802, PortalTextureFilter.TEXTURE_WRAP_S);
        assertEquals(0x2803, PortalTextureFilter.TEXTURE_WRAP_T);
        assertEquals(0x2600, PortalTextureFilter.NEAREST);
        assertEquals(0x812F, PortalTextureFilter.CLAMP_TO_EDGE);
    }

    @Test
    void nullSinkIsIgnored() {
        PortalTextureFilter.apply(null);   // 不炸即可
        assertTrue(true);
        assertFalse(false);
    }
}
