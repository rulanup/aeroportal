package com.aeroportal.client;

import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.Pose;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Quaterniond;
import org.joml.Quaternionf;
import org.joml.Vector3d;
import org.joml.Vector3f;
import org.joml.Vector4f;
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
    void shouldRenderPlayerNormallyOnlyHidesWithinPointOneFiveBlocksOfLens() {
        AABB box = new AABB(-0.3, 0.0, -0.3, 0.3, 1.8, 0.3);
        Vec3 eye = new Vec3(0.0, 1.62, 0.0);

        // 仅极端贴脸 <= 0.15 格遮挡镜头时才隐藏，0.3m ~ 3.0m 区间全部稳定放行（不再因 1.0 格阈值或碰撞盒截断闪烁）
        assertFalse(PortalRenderContext.shouldRenderPlayerNormally(true, eye, box, new Vec3(0.0, 1.62, 0.10)));
        assertFalse(PortalRenderContext.shouldRenderPlayerNormally(true, eye, box, new Vec3(0.0, 1.62, 0.15)));

        assertTrue(PortalRenderContext.shouldRenderPlayerNormally(true, eye, box, new Vec3(0.0, 1.62, 0.25)));
        assertTrue(PortalRenderContext.shouldRenderPlayerNormally(true, eye, box, new Vec3(0.0, 1.62, 0.90)));
        assertTrue(PortalRenderContext.shouldRenderPlayerNormally(true, eye, box, new Vec3(0.0, 1.62, 1.00)));
        assertTrue(PortalRenderContext.shouldRenderPlayerNormally(true, eye, box, new Vec3(0.0, 1.62, 2.50)));

        // 第三人称始终放行
        assertTrue(PortalRenderContext.shouldRenderPlayerNormally(false, eye, box, new Vec3(0.0, 1.62, 0.05)));
    }

    @Test
    void localPlayerRemainsVisibleAcrossZeroPointThreeToThreeMetersAndStandardFrustumWithInflate() {
        PortalGeometry dst = new PortalGeometry(
                new Vector3d(0.0, 64.0, 10.5),
                new Vector3d(1.0, 0.0, 0.0),
                new Vector3d(0.0, 1.0, 0.0),
                2.0, 3.0);
        Matrix4f standardProj = new Matrix4f().perspective((float) Math.toRadians(70.0), 16f / 9f, 0.05f, 256f);
        Quaternionf lookTowardPlayer = new Quaternionf().rotationY((float) Math.PI); // 看向 +Z（门前）
        Matrix4f virtView = PortalCameraOrientation.viewMatrix(lookTowardPlayer);
        Vector3d virtEye = new Vector3d(1.0, 65.62, 9.5);
        Frustum standardFrustum = new Frustum(virtView, standardProj);
        standardFrustum.prepare(virtEye.x, virtEye.y, virtEye.z);

        // 连续从 d=0.30 到 d=3.00 走动并擦过门边缘，standardFrustum + inflate(0.25) 与距离阈值均不得间歇闪烁消失
        for (double dist = 0.30; dist <= 3.001; dist += 0.15) {
            double pz = 10.5 + dist;
            AABB box = new AABB(0.7, 64.0, pz - 0.3, 1.3, 65.8, pz + 0.3);
            Vec3 playerEye = new Vec3(1.0, 65.62, pz);
            Vec3 virtCamPos = new Vec3(virtEye.x, virtEye.y, virtEye.z);

            assertTrue(PortalRenderContext.shouldRenderPlayerNormally(true, playerEye, box, virtCamPos),
                    "dist=" + dist + " 不应触发贴脸距离隐藏");
            assertTrue(PortalRenderContext.shouldRenderLocalPlayerInPortal(dst, box, new Vec3(1.0, 64.0, pz)),
                    "dist=" + dist + " 门前玩家不应被背侧裁剪误剔除");
            assertTrue(PortalRenderContext.shouldPassOffscreenFrustum(standardFrustum, box, false),
                    "dist=" + dist + " 未斜切 standardFrustum + inflate(0.25) 必须稳定放行");
        }

        // 相距较远（60 格外）的另一扇门面向玩家时，未斜切 standardFrustum 同样稳定看见门前玩家
        Vector3d farVirtEye = new Vector3d(1.0, 65.62, -50.0);
        Frustum farStandard = new Frustum(virtView, standardProj);
        farStandard.prepare(farVirtEye.x, farVirtEye.y, farVirtEye.z);
        AABB distantPlayerBox = new AABB(0.7, 64.0, 12.2, 1.3, 65.8, 12.8);
        assertTrue(PortalRenderContext.shouldPassOffscreenFrustum(farStandard, distantPlayerBox, false));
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
    void portalRenderLayerCarriesWhetherTheDestinationIsInTheRenderedDimension() {
        PortalRenderContext.clear();
        PortalGeometry source = new PortalGeometry(new Vector3d(0, 0, 0),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        PortalGeometry destination = new PortalGeometry(new Vector3d(0, 0, 10),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        try {
            PortalRenderContext.push(source, destination, new Vec3(1, 1, 12),
                    null, null, null, false);

            assertTrue(PortalRenderContext.isRendering());
            assertFalse(PortalRenderContext.current().sameDimension());

            PortalRenderContext.pop();
            PortalRenderContext.push(source, destination, new Vec3(1, 1, 12),
                    null, null, null, true);
            assertTrue(PortalRenderContext.current().sameDimension());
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

    @Test
    void straightOnAndAngledLocalPlayerRemainsVisibleAtZeroPointTwoToFiveMeters() {
        // 面对面拓扑：源门 A 在 z=10.5 朝向 +Z，目标门 B 在 z=0.5 朝向 +Z（透过 A 直视可见自己镜像）
        PortalGeometry srcA = new PortalGeometry(
                new Vector3d(0.0, 64.0, 10.5),
                new Vector3d(1.0, 0.0, 0.0),
                new Vector3d(0.0, 1.0, 0.0),
                2.0, 3.0);
        PortalGeometry dstB = new PortalGeometry(
                new Vector3d(0.0, 64.0, 0.5),
                new Vector3d(1.0, 0.0, 0.0),
                new Vector3d(0.0, 1.0, 0.0),
                2.0, 3.0);
        Matrix4f standardProj = new Matrix4f().perspective((float) Math.toRadians(70.0), 16f / 9f, 0.05f, 256f);

        // 覆盖 0.2m ~ 5.0m 站位，同时检验正对直视（yaw=180°, pitch=0°）与侧斜看（±15°, ±35°）
        float[] yawOffsets = {0.0f, -15.0f, 15.0f, -35.0f, 35.0f};
        double[] distances = {0.20, 0.50, 1.00, 2.00, 3.50, 5.00};
        for (double dist : distances) {
            double pz = 10.5 + dist;
            Vec3 entityPos = new Vec3(1.0, 64.0, pz);
            Vec3 eyePos = new Vec3(1.0, 65.62, pz);
            AABB box = new AABB(0.7, 64.0, pz - 0.3, 1.3, 65.8, pz + 0.3);

            for (float yawDelta : yawOffsets) {
                Quaternionf camRot = new Quaternionf().rotationYXZ(
                        (float) Math.toRadians(180.0 - (180.0 + yawDelta)), 0.0f, 0.0f);
                Pose virt = PortalCameraMath.virtualCamera(srcA, dstB,
                        new Pose(new Vector3d(eyePos.x, eyePos.y, eyePos.z), new Quaterniond(camRot)));
                assertNotNull(virt);

                Quaternionf virtQ = new Quaternionf(virt.rotation());
                Matrix4f virtView = PortalCameraOrientation.viewMatrix(virtQ);
                Frustum standardFrustum = new Frustum(virtView, standardProj);
                standardFrustum.prepare(virt.position().x, virt.position().y, virt.position().z);
                Vec3 virtCamPos = new Vec3(virt.position().x, virt.position().y, virt.position().z);

                PortalRenderContext.LocalPlayerDecision decision = PortalRenderContext.evaluateLocalPlayerOffscreen(
                        srcA, dstB, standardFrustum, virtCamPos,
                        true, false, true, eyePos, box, box, entityPos, false);

                assertTrue(decision.shouldRender(),
                        "dist=" + dist + " yawDelta=" + yawDelta + " 时 LocalPlayer 必须稳定放行: " + decision);
                assertTrue(decision.defaultOk());
                assertTrue(decision.normallyOk());
                assertTrue(decision.inSource());
                assertTrue(decision.frustumOk());
            }
        }

        // 边界情形：即使实体微跨过出口门背面（inDestination=false），只要物理上仍在入口门前（inSource=true）且在标准视锥内，仍须放行
        PortalGeometry closeDst = new PortalGeometry(
                new Vector3d(0.0, 64.0, 12.0),
                new Vector3d(1.0, 0.0, 0.0),
                new Vector3d(0.0, 1.0, 0.0),
                2.0, 3.0);
        Vec3 frontPos = new Vec3(1.0, 64.0, 11.0); // d_srcA=+0.5（在入口前），d_closeDst=-1.0（在出口背后）
        Vec3 frontEye = new Vec3(1.0, 65.62, 11.0);
        AABB frontBox = new AABB(0.7, 64.0, 10.7, 1.3, 65.8, 11.3);
        Quaternionf lookTowardPlayer = new Quaternionf().rotationY((float) Math.PI); // 看向 +Z
        Frustum frontFrustum = new Frustum(PortalCameraOrientation.viewMatrix(lookTowardPlayer), standardProj);
        frontFrustum.prepare(1.0, 65.62, 8.0);
        PortalRenderContext.LocalPlayerDecision sourceOnlyDecision = PortalRenderContext.evaluateLocalPlayerOffscreen(
                srcA, closeDst, frontFrustum, new Vec3(1.0, 65.62, 8.0),
                true, false, true, frontEye, frontBox, frontBox, frontPos, false);
        assertFalse(sourceOnlyDecision.inDestination());
        assertTrue(sourceOnlyDecision.inSource());
        assertTrue(sourceOnlyDecision.shouldRender(), "物理上位于入口门前时不得被出口背侧检查误剔除");

        // 诊断字符串覆盖 /aeroportal debug dump 的 LocalPlayer shouldRender 与分支状态
        String lpDiag = PortalRenderHook.formatLocalPlayerFilterDiagnostics(
                new PortalRenderContext.LocalPlayerProbe(true, sourceOnlyDecision, true), false, true);
        assertTrue(lpDiag.contains("lpShouldRender=true"));
        assertTrue(lpDiag.contains("lpPassRendered=false"));
        assertTrue(lpDiag.contains("lpSupplemented=true"));
        assertTrue(lpDiag.contains("inSrc=true"));
        assertTrue(lpDiag.contains("inDst=false"));
        assertTrue(lpDiag.contains("frustum=true"));
        assertTrue(lpDiag.contains("secCompiled=true"));
        assertTrue(PortalRenderHook.formatLocalPlayerFilterDiagnostics(
                PortalRenderContext.LocalPlayerProbe.NONE, false, false).startsWith("lpShouldRender=unseen"));
    }

    @Test
    void straightOnOffscreenLocalPlayerSupplementHandlesZeroPointTwoToEightMetersWithLayerDedup() {
        PortalGeometry srcA = new PortalGeometry(
                new Vector3d(0.0, 64.0, 10.5),
                new Vector3d(1.0, 0.0, 0.0),
                new Vector3d(0.0, 1.0, 0.0),
                2.0, 3.0);
        PortalGeometry dstB = new PortalGeometry(
                new Vector3d(0.0, 64.0, 0.5),
                new Vector3d(1.0, 0.0, 0.0),
                new Vector3d(0.0, 1.0, 0.0),
                2.0, 3.0);
        Matrix4f standardProj = new Matrix4f().perspective((float) Math.toRadians(70.0), 16f / 9f, 0.05f, 256f);

        PortalRenderContext.clear();
        try {
            double[] straightDistances = {0.20, 0.50, 1.00, 2.50, 5.00, 8.00};
            for (double dist : straightDistances) {
                double pz = 10.5 + dist;
                Vec3 entityPos = new Vec3(1.0, 64.0, pz);
                Vec3 eyePos = new Vec3(1.0, 65.62, pz);
                AABB box = new AABB(0.7, 64.0, pz - 0.3, 1.3, 65.8, pz + 0.3);
                Quaternionf straightLook = new Quaternionf(); // yaw=180 朝 -Z 正对门面
                Pose virt = PortalCameraMath.virtualCamera(srcA, dstB,
                        new Pose(new Vector3d(eyePos.x, eyePos.y, eyePos.z), new Quaterniond(straightLook)));
                assertNotNull(virt);
                Frustum virtFrustum = new Frustum(
                        PortalCameraOrientation.viewMatrix(new Quaternionf(virt.rotation())), standardProj);
                virtFrustum.prepare(virt.position().x, virt.position().y, virt.position().z);
                Vec3 virtCamPos = new Vec3(virt.position().x, virt.position().y, virt.position().z);

                PortalRenderContext.push(srcA, dstB, virtCamPos, virtFrustum, standardProj, null);
                assertFalse(PortalRenderContext.wasCurrentLayerLocalPlayerRendered());

                PortalRenderContext.LocalPlayerDecision decision = PortalRenderContext.evaluateLocalPlayerOffscreen(
                        srcA, dstB, virtFrustum, virtCamPos,
                        true, false, true, eyePos, box, box, entityPos, false);
                assertTrue(PortalRenderContext.shouldSupplementOffscreenLocalPlayer(
                        PortalRenderContext.wasCurrentLayerLocalPlayerRendered(), decision),
                        "dist=" + dist + " 原版循环跳过时必须触发离屏补画");

                // 模拟原版实体循环或补画完成后置位去重：同一层绝不二次重绘产生重影
                PortalRenderContext.markCurrentLayerLocalPlayerRendered();
                assertTrue(PortalRenderContext.wasCurrentLayerLocalPlayerRendered());
                assertFalse(PortalRenderContext.shouldSupplementOffscreenLocalPlayer(
                        PortalRenderContext.wasCurrentLayerLocalPlayerRendered(), decision),
                        "dist=" + dist + " 已渲染过时必须去重跳过，防止重影");

                // 嵌套内层压栈不污染外层去重标志
                PortalRenderContext.push(srcA, dstB, virtCamPos, virtFrustum, standardProj, null);
                assertFalse(PortalRenderContext.wasCurrentLayerLocalPlayerRendered(),
                        "嵌套新层必须拥有独立的未渲染标记");
                PortalRenderContext.pop();
                assertTrue(PortalRenderContext.wasCurrentLayerLocalPlayerRendered(),
                        "退出嵌套层后外层已渲染标记应保持不变");

                PortalRenderContext.pop();
            }
        } finally {
            PortalRenderContext.clear();
        }
    }

    @Test
    void multiDepthRecursionTriggersIndependentSupplementAndBatchFlushPerLayer() {
        PortalGeometry srcA = new PortalGeometry(
                new Vector3d(0.0, 64.0, 10.5),
                new Vector3d(1.0, 0.0, 0.0),
                new Vector3d(0.0, 1.0, 0.0),
                2.0, 3.0);
        PortalGeometry dstB = new PortalGeometry(
                new Vector3d(0.0, 64.0, 0.5),
                new Vector3d(1.0, 0.0, 0.0),
                new Vector3d(0.0, 1.0, 0.0),
                2.0, 3.0);
        Matrix4f standardProj = new Matrix4f().perspective((float) Math.toRadians(70.0), 16f / 9f, 0.05f, 256f);
        Vec3 entityPos = new Vec3(1.0, 64.0, 13.0);
        Vec3 eyePos = new Vec3(1.0, 65.62, 13.0);
        AABB box = new AABB(0.7, 64.0, 12.7, 1.3, 65.8, 13.3);
        Quaternionf straightLook = new Quaternionf();
        Pose virt = PortalCameraMath.virtualCamera(srcA, dstB,
                new Pose(new Vector3d(eyePos.x, eyePos.y, eyePos.z), new Quaterniond(straightLook)));
        assertNotNull(virt);
        Frustum virtFrustum = new Frustum(
                PortalCameraOrientation.viewMatrix(new Quaternionf(virt.rotation())), standardProj);
        virtFrustum.prepare(virt.position().x, virt.position().y, virt.position().z);
        Vec3 virtCamPos = new Vec3(virt.position().x, virt.position().y, virt.position().z);
        PortalRenderContext.LocalPlayerDecision decision = PortalRenderContext.evaluateLocalPlayerOffscreen(
                srcA, dstB, virtFrustum, virtCamPos,
                true, false, true, eyePos, box, box, entityPos, false);
        assertTrue(decision.shouldRender());

        PortalRenderHook.resetFrameProbes();
        PortalRenderContext.clear();
        java.util.List<String> events = new java.util.ArrayList<>();
        try {
            // 模拟 3 层嵌套传送门递归压栈：depth 1 -> depth 2 -> depth 3
            PortalRenderContext.push(srcA, dstB, virtCamPos, virtFrustum, standardProj, null);
            PortalRenderContext.push(srcA, dstB, virtCamPos, virtFrustum, standardProj, null);
            PortalRenderContext.push(srcA, dstB, virtCamPos, virtFrustum, standardProj, null);

            for (int depth = 3; depth >= 1; depth--) {
                int d = depth;
                PortalRenderContext.Layer activeLayer = PortalRenderContext.current();
                assertNotNull(activeLayer);
                assertFalse(PortalRenderContext.wasCurrentLayerLocalPlayerRendered(),
                        "depth=" + d + " 进入补画前不应被内层标记污染");
                boolean ran = PortalRenderHook.supplementOffscreenLocalPlayerStep(
                        PortalRenderContext.wasCurrentLayerLocalPlayerRendered(),
                        decision,
                        () -> {
                            assertSame(activeLayer, PortalRenderContext.current(),
                                    "绘制必须在当前层仍在栈顶时执行");
                            events.add("draw-" + d);
                        },
                        () -> {
                            assertSame(activeLayer, PortalRenderContext.current(),
                                    "endBatch 刷新必须在解绑/弹栈前于当前层完成");
                            events.add("flush-" + d);
                        },
                        depth == 1);
                assertTrue(ran, "depth=" + d + " 必须独立触发离屏补画与批次刷新");
                // 同层重复调用必须去重跳过
                assertFalse(PortalRenderHook.supplementOffscreenLocalPlayerStep(
                        PortalRenderContext.wasCurrentLayerLocalPlayerRendered(),
                        decision,
                        () -> events.add("dup-draw-" + d),
                        () -> events.add("dup-flush-" + d),
                        depth == 1));
                PortalRenderContext.pop();
            }

            assertEquals(java.util.List.of(
                    "draw-3", "flush-3",
                    "draw-2", "flush-2",
                    "draw-1", "flush-1"), events,
                    "每层必须严格按『先绘制、后立即 endBatch 刷新、互不串帧』顺序执行");
        } finally {
            PortalRenderContext.clear();
            PortalRenderHook.resetFrameProbes();
        }
    }
    @Test
    void localPlayerEntryCrossingRetreatsExitPlaneWithoutLeavingUnifiedObliqueProjection() {
        PortalGeometry exit = new PortalGeometry(
                new Vector3d(0.0, 0.0, 10.0),
                new Vector3d(1.0, 0.0, 0.0),
                new Vector3d(0.0, 1.0, 0.0), 2.0, 3.0);
        Vector3d eye = new Vector3d(1.0, 1.5, 7.0);
        Quaternionf viewRotation = new Quaternionf().rotationY((float) Math.PI);
        Matrix4f projection = new Matrix4f().perspective((float) Math.toRadians(70), 16f / 9f, 0.05f, 256f);

        PortalGeometry entry = new PortalGeometry(new Vector3d(),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        AABB crossingBox = new AABB(0.7, 0.0, -0.2, 1.3, 1.8, 0.4);
        // 入口侧 LocalPlayer 跨平面时，统一斜投影应保留出口后方 0.4 格的身体部分。
        projection = PortalRenderHook.obliqueProjection(projection, entry, exit, eye, viewRotation,
                crossingBox, new Vector3d(1.0, 0.0, 0.1), false);

        Vector3d behindExit = exit.fromLocal(new Vector3d(1.0, 1.5, -0.4));
        Vector3d behindView = new Quaternionf(viewRotation).transform(new Vector3d(behindExit).sub(eye));
        Vector4f clip = projection.transform(new org.joml.Vector4f(
                (float) behindView.x, (float) behindView.y, (float) behindView.z, 1.0f));
        float zNdc = clip.z / clip.w;
        assertTrue(zNdc >= -1.0f,
                "LocalPlayer 门后 0.4 格部分必须留在当前层斜投影可见半空间，实测 zNdc=" + zNdc);
    }

    @Test
    void offscreenProjectionStateUsesExactPortalMatrixAndRejectsParentMatrix() {
        Matrix4f parent = new Matrix4f().perspective((float) Math.toRadians(70.0), 16f / 9f, 0.05f, 256f);
        Matrix4f portal = new Matrix4f(parent).m31(0.27f).m32(-0.11f);

        assertTrue(PortalRenderHook.projectionMatricesEqual(portal, new Matrix4f(portal)),
                "实体全局投影必须与 terrain 传入的离屏投影逐元素一致");
        assertFalse(PortalRenderHook.projectionMatricesEqual(portal, parent),
                "父层/主画面投影不得冒充当前离屏层投影");
    }

    @Test
    void projectionScopeAppliesAndRestoresThreeNestedStatesIncludingSortingOnException() {
        Matrix4f p0 = new Matrix4f().perspective((float) Math.toRadians(70), 16f / 9f, 0.05f, 256f);
        Matrix4f p1 = new Matrix4f(p0).m31(0.2f);
        Matrix4f p2 = new Matrix4f(p1).m32(-0.3f);
        Matrix4f p3 = new Matrix4f(p2).m30(0.4f);
        final PortalRenderHook.ProjectionState[] current = {
                PortalRenderHook.ProjectionState.capture(p0, com.mojang.blaze3d.vertex.VertexSorting.DISTANCE_TO_ORIGIN)
        };
        java.util.function.Supplier<PortalRenderHook.ProjectionState> capture = () -> current[0];
        java.util.function.Consumer<PortalRenderHook.ProjectionState> apply = state -> current[0] =
                PortalRenderHook.ProjectionState.capture(state.projection(), state.sorting());

        try (PortalRenderHook.ProjectionScope s1 = new PortalRenderHook.ProjectionScope(capture, apply,
                PortalRenderHook.ProjectionState.capture(p1, com.mojang.blaze3d.vertex.VertexSorting.ORTHOGRAPHIC_Z));
             PortalRenderHook.ProjectionScope s2 = new PortalRenderHook.ProjectionScope(capture, apply,
                PortalRenderHook.ProjectionState.capture(p2, com.mojang.blaze3d.vertex.VertexSorting.DISTANCE_TO_ORIGIN));
             PortalRenderHook.ProjectionScope s3 = new PortalRenderHook.ProjectionScope(capture, apply,
                PortalRenderHook.ProjectionState.capture(p3, com.mojang.blaze3d.vertex.VertexSorting.ORTHOGRAPHIC_Z))) {
            assertTrue(PortalRenderHook.projectionMatricesEqual(p3, current[0].projection()));
            assertEquals(com.mojang.blaze3d.vertex.VertexSorting.ORTHOGRAPHIC_Z, current[0].sorting());
            throw new IllegalStateException("synthetic nested render failure");
        } catch (IllegalStateException expected) {
            assertEquals("synthetic nested render failure", expected.getMessage());
            assertTrue(PortalRenderHook.projectionMatricesEqual(p0, current[0].projection()));
            assertEquals(com.mojang.blaze3d.vertex.VertexSorting.DISTANCE_TO_ORIGIN, current[0].sorting());
        }
    }

}
