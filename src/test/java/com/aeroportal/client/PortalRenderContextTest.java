package com.aeroportal.client;

import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.Pose;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Quaterniond;
import org.joml.Quaternionf;
import org.joml.Vector3d;
import org.joml.Vector3f;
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

    @Test
    void forceDetachedCameraIsActiveOnlyDuringOffscreenPortalPassAndNeverPollutesMainPass() {
        PortalRenderContext.clear();
        try {
            // 主画面通道（堆栈为空，renderDepth == 0）：绝不干预第一人称与手臂渲染
            assertFalse(PortalRenderContext.isRendering());
            assertFalse(PortalRenderContext.shouldForceDetachedCamera());

            PortalGeometry src = new PortalGeometry(new Vector3d(0, 0, 0),
                    new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
            PortalGeometry dst = new PortalGeometry(new Vector3d(0, 0, 10),
                    new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
            PortalScreenBounds.Bounds outerScissor = new PortalScreenBounds.Bounds(100, 100, 400, 500);
            PortalScreenBounds.Bounds innerScissor = new PortalScreenBounds.Bounds(180, 160, 160, 200);

            assertNull(PortalRenderContext.currentScissorBounds());

            // depth=1 与嵌套 depth=2 离屏通道期间强制 detached，同时逐层传递并还原屏幕裁剪窗口
            PortalRenderContext.push(src, dst, new Vec3(1, 1.5, 12), null, null, outerScissor);
            assertTrue(PortalRenderContext.shouldForceDetachedCamera());
            assertEquals(outerScissor, PortalRenderContext.currentScissorBounds());

            PortalRenderContext.push(src, dst, new Vec3(1, 1.5, 22), null, null, innerScissor);
            assertTrue(PortalRenderContext.shouldForceDetachedCamera());
            assertEquals(innerScissor, PortalRenderContext.currentScissorBounds());

            PortalRenderContext.pop();
            assertTrue(PortalRenderContext.shouldForceDetachedCamera(), "退出内层后外层离屏通道仍应保持 detached");
            assertEquals(outerScissor, PortalRenderContext.currentScissorBounds(), "退出内层后应恢复外层裁剪窗口");

            PortalRenderContext.pop();
            assertFalse(PortalRenderContext.isRendering());
            assertFalse(PortalRenderContext.shouldForceDetachedCamera(), "全部离屏通道结束后主画面必须恢复原状态");
            assertNull(PortalRenderContext.currentScissorBounds());
        } finally {
            PortalRenderContext.clear();
        }
    }

    @Test
    void closeUpCenteredPortalTightensQuadMarginAndObliqueOffsetToAvoidPillarSplit() {
        assertEquals(0.0, PortalSurfaceRenderer.PORTAL_QUAD_EDGE_MARGIN, 1e-9,
                "门面内径边缘必须收紧至 0.0，避免贴近斜看时切入黑曜石柱体");
        PortalGeometry centered = new PortalGeometry(
                new Vector3d(0.0, 64.0, 10.5),
                new Vector3d(1.0, 0.0, 0.0),
                new Vector3d(0.0, 1.0, 0.0),
                2.0, 3.0);
        assertEquals(0.0, PortalRenderHook.effectiveObliqueForwardOffset(centered, 0.25), 1e-9,
                "贴近 .500 居中门框时斜裁剪前推必须归零，防止劈开柱体露出天空缝");
        assertEquals(0.0, PortalRenderHook.effectiveObliqueForwardOffset(centered, 3.0), 1e-9);

        PortalGeometry boundary = new PortalGeometry(
                new Vector3d(0.0, 64.0, 10.0),
                new Vector3d(1.0, 0.0, 0.0),
                new Vector3d(0.0, 1.0, 0.0),
                2.0, 3.0);
        assertEquals(0.0, PortalRenderHook.effectiveObliqueForwardOffset(boundary, 0.4), 1e-9,
                "贴近门面 dist < 0.65 时斜裁剪前推必须归零");
        assertEquals(PortalRenderHook.OBLIQUE_CLIP_FORWARD_OFFSET,
                PortalRenderHook.effectiveObliqueForwardOffset(boundary, 3.0), 1e-9);
    }

    @Test
    void decoupledVirtualViewKeepsLocalPlayerUvOrientationConsistentAcrossMainCameraRotations() {
        // 门 A 在 z=10.5 朝向 +Z（W=+X），门 B 在 z=0.5 朝向 -Z（W=-X）面对面放置：
        // 玩家站在门 A 前方左侧（u=1.6, v=1.0, d=+2.5），即便主相机左/右/仰/俯旋转，
        // 解耦后的离屏虚拟视图（不叠加主相机 frustumMatrix）下门内世界点投影方位与相对视差保持物理一致。
        PortalGeometry srcA = new PortalGeometry(new Vector3d(0.0, 64.0, 10.5),
                new Vector3d(1.0, 0.0, 0.0), new Vector3d(0.0, 1.0, 0.0), 2.0, 3.0);
        PortalGeometry dstB = new PortalGeometry(new Vector3d(2.0, 64.0, 0.5),
                new Vector3d(-1.0, 0.0, 0.0), new Vector3d(0.0, 1.0, 0.0), 2.0, 3.0);

        // 玩家实体位置放在门 A 入口前方：u=1.6（偏左侧）、v=0.8（偏下方）
        Vector3d playerPos = srcA.fromLocal(new Vector3d(1.6, 0.8, 2.5));
        // 远景对照：先给固定主相机位置与旋转，然后只绕 Y/X 旋转主相机 35°（玩家不动）
        Vector3d mainEye = srcA.fromLocal(new Vector3d(1.0, 1.5, 4.0));
        Quaternionf mainRotLookStraight = new Quaternionf().rotationY((float) Math.PI); // 看向 -Z（正对门 A）
        Quaternionf mainRotLookUpRight = new Quaternionf().rotationYXZ((float) (Math.PI + 0.4), -0.35f, 0.0f);

        Pose virt1 = PortalCameraMath.virtualCamera(srcA, dstB, new Pose(mainEye, new Quaterniond(mainRotLookStraight)));
        Pose virt2 = PortalCameraMath.virtualCamera(srcA, dstB, new Pose(mainEye, new Quaterniond(mainRotLookUpRight)));

        // 解耦后使用各自干净的虚拟视图矩阵（不乘外层 savedView）：
        // 同一静态世界点（门 B 中心）与患者身体偏移 relativePos 在两个朝向上的“世界差向量”相同，且不会被 savedView 额外倒转。
        Matrix4f view1 = PortalCameraOrientation.viewMatrix(new Quaternionf(virt1.rotation()));
        Vector3f relPlayer1 = view1.transformDirection(new Vector3d(playerPos).sub(virt1.position()).get(new Vector3f()));
        Vector3d centerB = dstB.fromLocal(new Vector3d(1.0, 1.5, 0.0));
        Vector3f relDoorB1 = view1.transformDirection(new Vector3d(centerB).sub(virt1.position()).get(new Vector3f()));

        // 正对门 A 看向 -Z 时，u=1.6 > 中心 1.0 在玩家/虚拟相机左侧（视图 X < 0），v=0.8 < 1.5 在下方（视图 Y < 0）
        assertTrue(relPlayer1.x < relDoorB1.x, "偏门右侧坐标在解耦视图中不得左↔右翻转: p.x=" + relPlayer1.x + " d.x=" + relDoorB1.x);
        assertTrue(relPlayer1.y < relDoorB1.y, "偏门下方坐标在解耦视图中不得下↔上翻转: p.y=" + relPlayer1.y + " d.y=" + relDoorB1.y);

        // 若未解耦、误把 mainView 叠在 ModelViewStack 上（旧 bug），则 relPlayer1 会绕 Y 旋转 180° 并倒转方位
        Matrix4f buggyCoupledView = PortalCameraOrientation.viewMatrix(mainRotLookStraight).mul(view1);
        Vector3f buggyPlayer = buggyCoupledView.transformDirection(new Vector3d(playerPos).sub(virt1.position()).get(new Vector3f()));
        Vector3f buggyDoorB = buggyCoupledView.transformDirection(new Vector3d(centerB).sub(virt1.position()).get(new Vector3f()));
        assertTrue(buggyPlayer.x > buggyDoorB.x, "回归对比：未解耦叠加主相机矩阵确实会把左右颠倒");

        // 诊断字符串覆盖玩家世界坐标、门局部 (u,v,d)、虚拟相机与解耦标记
        String diag = PortalRenderHook.formatPlayerDiagnostics(
                srcA, dstB, new Vec3(playerPos.x, playerPos.y, playerPos.z), virt2.position(), true);
        assertTrue(diag.contains("playerWorld="));
        assertTrue(diag.contains("playerLocal=(u=1.600,v=0.800,d=2.500)"));
        assertTrue(diag.contains("virtCamWorld="));
        assertTrue(diag.contains("virtCamLocal="));
        assertTrue(diag.contains("mvDecoupled=true"));
    }
}
