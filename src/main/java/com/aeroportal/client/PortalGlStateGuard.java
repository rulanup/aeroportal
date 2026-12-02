package com.aeroportal.client;

/**
 * 离屏通道的模板测试隔离作用域：进入时保存并<b>临时关闭</b> {@code GL_STENCIL_TEST}，退出时原样恢复。
 *
 * <h2>为什么必须隔离</h2>
 * <p>本模组自己不用模板，但同一进程里的 Immersive Portals 用模板缓冲做门洞遮罩，并且它也会在
 * 渲染管线里挂钩子。若它在我们离屏 {@code renderLevel} 期间留下"模板测试开启 + 引用值非零"的状态，
 * 我们画的门面四边形与 {@code renderVoidQuad} 的纯黑遮罩就会被模板测试<b>整块丢弃或整块放行</b>——
 * 实机表现就是门旁边多出一块悬空黑块，或本该是纯黑兜底的地方透出后面的世界。
 *
 * <p>保存/恢复而不是"一律禁用"：退出后必须把别人（IP、Sable、Veil）设的状态还回去，
 * 否则我们这一帧就把它们的遮罩逻辑弄坏了，问题只是从"黑块"变成"别人的门画错"。
 *
 * <p><b>为什么写成作用域对象 + 可注入的状态端</b>：模板状态是 GL 全局状态，
 * 单测没法开 GL 上下文；把"读/写是否启用"抽成 {@link StencilState}，就能用假实现断言
 * "进入时关、退出时恢复成原值、重复关闭幂等"这三条语义。
 *
 * <p>注意：本类只负责 <b>enable 位</b>。函数/引用值/掩码在 enable 为 false 时不参与判定，
 * 关闭期间它们不需要保存；重新 enable 时它们仍是原来的值（我们没动过）。
 */
public final class PortalGlStateGuard implements AutoCloseable {

    /** 模板测试的读/写端（生产环境包 {@code GL11#glIsEnabled} + {@code GlStateManager}）。 */
    public interface StencilState {
        boolean isEnabled();

        void setEnabled(boolean enabled);
    }

    private final StencilState state;
    private final boolean restoreTo;
    private boolean closed;

    private PortalGlStateGuard(StencilState state, boolean restoreTo) {
        this.state = state;
        this.restoreTo = restoreTo;
    }

    /**
     * 进入作用域：记录当前 enable 位并关闭模板测试。
     *
     * @param state 状态端；{@code null} 时返回空作用域（渲染线程外的调用不炸）
     */
    public static PortalGlStateGuard suspendStencil(StencilState state) {
        if (state == null) {
            return new PortalGlStateGuard(null, false);
        }
        boolean wasEnabled = state.isEnabled();
        state.setEnabled(false);
        return new PortalGlStateGuard(state, wasEnabled);
    }

    /** 作用域内是否真的接管了状态（{@code false} 表示状态端缺失，close 是空操作）。 */
    public boolean active() {
        return this.state != null;
    }

    /** 退出作用域：恢复进入前的 enable 位。重复调用无副作用。 */
    @Override
    public void close() {
        if (this.closed || this.state == null) {
            this.closed = true;
            return;
        }
        this.closed = true;
        if (this.restoreTo) {
            this.state.setEnabled(true);
        }
    }
}
