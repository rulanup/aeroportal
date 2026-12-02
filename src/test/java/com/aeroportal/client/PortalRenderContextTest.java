package com.aeroportal.client;

import com.aeroportal.portal.PortalGeometry;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PortalRenderContextTest {

    @Test
    void shouldRenderPlayerDefaultRequiresPortalPassSameLevelAndNonSpectator() {
        assertTrue(PortalRenderContext.shouldRenderPlayerDefault(true, true, false));
        assertFalse(PortalRenderContext.shouldRenderPlayerDefault(false, true, false));
        assertFalse(PortalRenderContext.shouldRenderPlayerDefault(true, false, false));
        assertFalse(PortalRenderContext.shouldRenderPlayerDefault(true, true, true));
    }

    @Test
    void shouldRenderPlayerNormallyEnforcesDistanceAndHitboxInFirstPerson() {
        AABB box = new AABB(-0.3, 0.0, -0.3, 0.3, 1.8, 0.3);
        Vec3 eye = new Vec3(0.0, 1.62, 0.0);

        // 距离 <= 1.0 格或虚拟相机落入自身碰撞盒内时抑制，避免贴脸穿帮
        assertFalse(PortalRenderContext.shouldRenderPlayerNormally(true, eye, box, new Vec3(0.0, 1.62, 0.9)));
        assertFalse(PortalRenderContext.shouldRenderPlayerNormally(true, eye, box, new Vec3(0.0, 0.5, 0.0)));
        assertFalse(PortalRenderContext.shouldRenderPlayerNormally(true, eye, box, new Vec3(0.0, 1.62, 1.0)));

        // 距离 > 1.0 格且不在碰撞盒内时放行第三人称模型渲染
        assertTrue(PortalRenderContext.shouldRenderPlayerNormally(true, eye, box, new Vec3(0.0, 1.62, 2.5)));

        // 第三人称始终放行
        assertTrue(PortalRenderContext.shouldRenderPlayerNormally(false, eye, box, new Vec3(0.0, 1.62, 0.2)));
    }

    @Test
    void shouldRenderEntityInPortalCullsOnlyStrictlyBehindDestination() {
        PortalGeometry dst = new PortalGeometry(
                new Vector3d(0.0, 0.0, 0.5),
                new Vector3d(1.0, 0.0, 0.0),
                new Vector3d(0.0, 1.0, 0.0),
                2.0, 3.0);

        // 在门前方
        assertTrue(PortalRenderContext.shouldRenderEntityInPortal(
                dst, new AABB(0.5, 0.5, 1.2, 1.5, 2.0, 2.2), new Vec3(1.0, 0.5, 1.7)));
        // 跨越门面（前侧伸出门外）
        assertTrue(PortalRenderContext.shouldRenderEntityInPortal(
                dst, new AABB(0.5, 0.5, 0.1, 1.5, 2.0, 0.9), new Vec3(1.0, 0.5, 0.5)));
        // 完全落在门面后方
        assertFalse(PortalRenderContext.shouldRenderEntityInPortal(
                dst, new AABB(0.5, 0.5, -1.5, 1.5, 2.0, -0.2), new Vec3(1.0, 0.5, -0.8)));
    }
}
