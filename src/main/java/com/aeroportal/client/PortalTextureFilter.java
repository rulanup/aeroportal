package com.aeroportal.client;

/**
 * 离屏颜色纹理的采样参数（纯数据契约，便于无 GL 上下文的单测断言）。
 *
 * <h2>为什么必须是 {@code NEAREST} 而不是 {@code LINEAR}</h2>
 * <p>离屏 FBO 与主视口<b>同分辨率</b>，采样坐标是屏幕空间 {@code gl_FragCoord.xy / (w, h)}
 * （见 {@code portal_draw_fb_in_area.fsh}）——一个屏幕像素正好对应一个纹素，本来就是 1:1。
 * 用 {@code LINEAR} 时，纹素中心与像素中心那半个像素的偏移会让门洞边缘的像素混进<b>邻居纹素</b>，
 * 而邻居在门框外侧是背景色（天空/未绘制的清屏色），于是门框顶边/侧边出现一条 1 像素亮线。
 * {@code NEAREST} 让"取哪个纹素"变成确定的一对一，从根上消除这条线。
 *
 * <h2>为什么是 {@code CLAMP_TO_EDGE}</h2>
 * <p>斜门/贴脸时四边形顶点可能投影到纹理边界之外（浮点误差或 {@code DEPTH_CLAMP} 拉出的顶点）。
 * 默认的 {@code REPEAT} 会把对侧边缘的像素绕回来，表现为门框边缘出现一条<b>对侧内容</b>的错位色带；
 * {@code CLAMP_TO_EDGE} 把它钉在最近的一列/一行上，视觉上只会是边缘延展。
 *
 * <p>GL 常量按 OpenGL 规范取值写死，而不是引用 {@code GL11}：这样这个类（连同它的单测）
 * 不需要 GL 上下文，也不需要 LWJGL 在 classpath 上。
 */
public final class PortalTextureFilter {

    /** {@code GL_TEXTURE_2D}。 */
    public static final int TEXTURE_2D = 0x0DE1;
    /** {@code GL_TEXTURE_MAG_FILTER}。 */
    public static final int TEXTURE_MAG_FILTER = 0x2800;
    /** {@code GL_TEXTURE_MIN_FILTER}。 */
    public static final int TEXTURE_MIN_FILTER = 0x2801;
    /** {@code GL_TEXTURE_WRAP_S}。 */
    public static final int TEXTURE_WRAP_S = 0x2802;
    /** {@code GL_TEXTURE_WRAP_T}。 */
    public static final int TEXTURE_WRAP_T = 0x2803;
    /** {@code GL_NEAREST}。 */
    public static final int NEAREST = 0x2600;
    /** {@code GL_CLAMP_TO_EDGE}。 */
    public static final int CLAMP_TO_EDGE = 0x812F;

    /** 参数写入端：生产环境是 {@code GlStateManager::_texParameter}，单测里是记录器。 */
    public interface ParameterSink {
        void set(int pname, int param);
    }

    private PortalTextureFilter() {
    }

    /** 写入 4 个参数：缩小/放大过滤均为 {@code NEAREST}，S/T 环绕均为 {@code CLAMP_TO_EDGE}。 */
    public static void apply(ParameterSink sink) {
        if (sink == null) {
            return;
        }
        sink.set(TEXTURE_MIN_FILTER, NEAREST);
        sink.set(TEXTURE_MAG_FILTER, NEAREST);
        sink.set(TEXTURE_WRAP_S, CLAMP_TO_EDGE);
        sink.set(TEXTURE_WRAP_T, CLAMP_TO_EDGE);
    }
}
