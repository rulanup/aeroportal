package com.aeroportal.client;

import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalTransform;
import com.aeroportal.portal.Pose;
import org.joml.Quaterniond;
import org.joml.Quaternionf;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PortalCameraMathTest {

    private static PortalGeometry a() {
        return new PortalGeometry(new Vector3d(0, 0, 0), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
    }

    private static PortalGeometry b() {
        return new PortalGeometry(new Vector3d(10, 0, 0), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
    }

    @Test
    void testVirtualCameraIsMirrored() {
        Pose cam = new Pose(new Vector3d(1, 1, 2), new Quaterniond());
        Pose virt = PortalCameraMath.virtualCamera(a(), b(), cam);
        assertNotNull(virt);
        assertEquals(11.0, virt.position().x, 1e-9);
        assertEquals(1.0, virt.position().y, 1e-9);
        assertEquals(-2.0, virt.position().z, 1e-9);
    }

    @Test
    void testCameraBehindPortalIsRejected() {
        Pose cam = new Pose(new Vector3d(1, 1, -2), new Quaterniond());
        assertNull(PortalCameraMath.virtualCamera(a(), b(), cam));
    }

    @Test
    void testCameraOnPlaneIsRejected() {
        Pose cam = new Pose(new Vector3d(1, 1, 0), new Quaterniond());
        assertNull(PortalCameraMath.virtualCamera(a(), b(), cam));
    }

    @Test
    void testVirtualCameraKeepsPitchWhenCameraLooksDown() {
        // 相机在 A 前 2 格、比门心高 2 格，看向门心 —— 真实相机在俯视。
        // 虚拟相机必须同样俯视：两侧高度轴同为 +Y 时，俯仰角不该被翻转。
        Quaternionf camRot = PortalCameraOrientation.toRotation(
                new PortalCameraOrientation.YawPitchRoll(180.0f, 35.0f, 0.0f));
        Pose cam = new Pose(new Vector3d(1, 3.6, 2), new Quaterniond(camRot));
        Vector3d realForward = new Quaternionf(camRot).transform(new Vector3d(0, 0, -1));
        assertTrue(realForward.y < -0.5, "用例前提：真实相机俯视，实测 y=" + realForward.y);

        Pose virt = PortalCameraMath.virtualCamera(a(), b(), cam);
        assertNotNull(virt);
        Vector3d virtualForward = virt.rotate(new Vector3d(0, 0, -1));
        assertTrue(virtualForward.y < -0.5,
                "虚拟相机必须同样俯视，实测 y=" + virtualForward.y);
        assertEquals(realForward.y, virtualForward.y, 1e-6,
                "俯仰分量必须原样保留（绕 H 轴 180° 不改变 y 分量）");
        // 上方向不是恒等的 +Y（相机本身有俯仰），正确的不变量是"上方向原样搬过去"：
        // 竖直分量相同，且仍然朝上（没被翻到下面）。
        Vector3d realUp = new Quaternionf(camRot).transform(new Vector3d(0, 1, 0));
        Vector3d virtualUp = virt.rotate(new Vector3d(0, 1, 0));
        assertEquals(realUp.y, virtualUp.y, 1e-6, "上方向的竖直分量必须原样保留");
        assertTrue(virtualUp.y > 0.0, "虚拟相机的上方向必须仍然朝上，实测 y=" + virtualUp.y);
    }

    @Test
    void testOffCenterCameraOffsetIsParallaxNotShift() {
        // 向侧上方偏离门心：虚拟相机的位置必须是「门心的镜像 + 旋转后的视差」，
        // 而不是把相机整体平移一个固定量。错一个符号，门内画面会整块位移。
        Vector3d srcCenter = new Vector3d(a().origin())
                .fma(a().width() * 0.5, a().axisW())
                .fma(a().height() * 0.5, a().axisH());
        Vector3d offset = new Vector3d()
                .fma(-1.2, a().axisW())
                .fma(0.8, a().axisH())
                .fma(1.5, a().normal());
        Vector3d eye = new Vector3d(srcCenter).add(offset);

        Pose cam = new Pose(eye, new Quaterniond());
        Pose virt = PortalCameraMath.virtualCamera(a(), b(), cam);
        assertNotNull(virt);

        // 期望值直接按定义算：dstCenter + rot(eye - srcCenter)
        Vector3d dstCenter = new Vector3d(b().origin())
                .fma(b().width() * 0.5, b().axisW())
                .fma(b().height() * 0.5, b().axisH());
        Vector3d expected = new Vector3d(dstCenter).add(
                PortalTransform.rotationBetween(a(), b()).transform(new Vector3d(offset)));
        assertEquals(expected.x, virt.position().x, 1e-9);
        assertEquals(expected.y, virt.position().y, 1e-9);
        assertEquals(expected.z, virt.position().z, 1e-9);
        // 偏离量必须被保留（没有被"拉回门心"）
        assertTrue(virt.position().distance(dstCenter) > 1.9,
                "偏离门心的视差必须保留，实测距离=" + virt.position().distance(dstCenter));
    }

    @Test
    void testVirtualCameraLooksThroughDestination() {
        // 真实相机朝 -Z 看向 A；虚拟相机应位于 B 的背面、朝 +Z 看向 B
        Pose cam = new Pose(new Vector3d(1, 1, 2), new Quaterniond());
        Pose virt = PortalCameraMath.virtualCamera(a(), b(), cam);
        assertNotNull(virt);
        Vector3d forward = virt.rotate(new Vector3d(0, 0, -1));
        assertEquals(1.0, forward.z, 1e-9);
        // 虚拟相机在 B 的负侧（背面）——这是构造出来的，不是 bug
        assertTrue(b().signedDistance(virt.position()) < 0.0);
    }

    @Test
    void testDoubleSidedOrientationRendersAndMirrorsFromBackSide() {
        // 观察者站在门 A 的背面（z = -2, signedDistance = -2.0）：
        // 通过 PortalGeometry.facing(eye) 与 dst.flipped()，门法向翻转朝向观察者，
        // 虚拟相机也能从背面正常镜像到目标门前方且保持不为空。
        PortalGeometry src = new PortalGeometry(new Vector3d(0, 0, 0.5),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        PortalGeometry dst = new PortalGeometry(new Vector3d(10, 0, 0.5),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);

        Vector3d backEye = new Vector3d(1, 1.5, -2.0);
        assertTrue(src.signedDistance(backEye) < 0.0);

        PortalGeometry backSrc = src.facing(backEye);
        PortalGeometry backDst = dst.flipped();
        assertTrue(backSrc.signedDistance(backEye) > 0.0);
        assertEquals(-1.0, backSrc.normal().z, 1e-9);

        Pose backCam = new Pose(backEye, new Quaterniond());
        Pose virt = PortalCameraMath.virtualCamera(backSrc, backDst, backCam);
        assertNotNull(virt, "背面观察经双面翻转后必须正常生成虚拟相机");
        assertTrue(backDst.signedDistance(virt.position()) < 0.0,
                "虚拟相机必须落在翻转后目标门背面，面向 -Z 出口前方");
        assertEquals(3.0, virt.position().z, 1e-9);
    }
}