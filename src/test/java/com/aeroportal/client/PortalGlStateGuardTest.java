package com.aeroportal.client;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 模板测试隔离作用域的语义：进入时关闭、退出时<b>恢复成进入前的值</b>、重复关闭幂等。
 *
 * <p>为什么这条必须有测试：模板状态是 GL 全局状态，一旦我们退出时"一律禁用"而不是恢复，
 * 就会把 Immersive Portals 设的遮罩状态弄坏——问题从"多一块悬空黑块"变成"别人的门画错"，
 * 更难查。这条约定只靠人眼在实机里看是看不出来的，必须由状态机断言守住。
 */
class PortalGlStateGuardTest {

    /** 记录 enable 位的假状态端。 */
    private static final class FakeStencil implements PortalGlStateGuard.StencilState {
        boolean enabled;
        final List<Boolean> writes = new ArrayList<>();

        FakeStencil(boolean initial) {
            this.enabled = initial;
        }

        @Override
        public boolean isEnabled() {
            return enabled;
        }

        @Override
        public void setEnabled(boolean value) {
            writes.add(value);
            this.enabled = value;
        }
    }

    @Test
    void suspendsAndRestoresAnEnabledStencilTest() {
        FakeStencil stencil = new FakeStencil(true);
        PortalGlStateGuard guard = PortalGlStateGuard.suspendStencil(stencil);
        assertTrue(guard.active());
        assertFalse(stencil.enabled, "进入离屏通道时必须关闭模板测试");
        assertEquals(List.of(false), stencil.writes);

        guard.close();
        assertTrue(stencil.enabled, "退出时必须把别人的模板测试还回去，否则会破坏 IP 的门洞遮罩");
        assertEquals(List.of(false, true), stencil.writes);
    }

    @Test
    void leavesAnAlreadyDisabledStencilTestAlone() {
        FakeStencil stencil = new FakeStencil(false);
        PortalGlStateGuard guard = PortalGlStateGuard.suspendStencil(stencil);
        assertFalse(stencil.enabled);
        guard.close();
        assertFalse(stencil.enabled, "原本就是关闭的，退出后不该被我们打开");
        assertEquals(List.of(false), stencil.writes, "只在进入时写一次 false，退出时不该再写");
    }

    @Test
    void closeIsIdempotent() {
        FakeStencil stencil = new FakeStencil(true);
        PortalGlStateGuard guard = PortalGlStateGuard.suspendStencil(stencil);
        guard.close();
        guard.close();
        guard.close();
        assertEquals(List.of(false, true), stencil.writes, "重复 close 不得重复写状态");
    }

    @Test
    void nullStateProducesInactiveGuard() {
        PortalGlStateGuard guard = PortalGlStateGuard.suspendStencil(null);
        assertFalse(guard.active(), "状态端缺失时作用域必须是空操作（渲染线程外调用不炸）");
        guard.close();
    }
}
