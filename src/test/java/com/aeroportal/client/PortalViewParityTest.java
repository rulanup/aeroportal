package com.aeroportal.client;

import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalTransform;
import com.aeroportal.portal.Pose;
import org.joml.Matrix4f;
import org.joml.Quaterniond;
import org.joml.Quaternionf;
import org.joml.Vector3d;
import org.joml.Vector4f;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 门内画面的**像素级一致性**回归：虚拟相机看到的每一个点，必须落在它与真实相机
 * 在源世界里的原像**完全相同**的屏幕位置上。
 *
 * <h2>这条不变量为什么等价于"像素级一致"</h2>
 * <p>离屏 FBO 与主视口同尺寸、同投影，门面四边形按 {@code gl_FragCoord.xy/(w,h)} 采样，
 * 所以 FBO 的第 (x,y) 个像素就显示在主画面第 (x,y) 个像素上。于是"门内画面与原版一致"
 * 可以被精确地写成：
 * <pre>
 *   ndc(虚拟相机, P) == ndc(真实相机, mapPosition(dst, src, P))
 * </pre>
 * 对目标世界里的任意点 P 成立。左边是门内看到的位置，右边是"这扇门如果真是一个洞，
 * 你会看到同一个东西的地方"。两者相等 ⇒ 透视角度、地平线高度、地面斜率全部一致。
 *
 * <h2>为什么这条断言能抓到"俯仰角取反"</h2>
 * <p>俯仰取反是绕水平面的一次反射，它会让上式的 y 分量整体反号——只要相机 pitch ≠ 0，
 * 断言立刻失败。反过来，如果有人在旋转链上弄错符号，这里也是最难蒙混过去的地方：
 * 它不是拿公式和自己对拍（那样两边一起错仍然全绿），而是拿**两条独立推导的链路**对拍。
 *
 * <h2>为什么同时钉住"偏离门心"</h2>
 * <p>视差项 {@code destEye = destOrigin + rot(mainEye - srcOrigin)} 只有在相机离开门心时才非零。
 * 正对门心时 {@code mainEye - srcOrigin} 沿法向，旋转后仍然沿法向，错一个符号也看不出来；
 * 一旦向侧上方偏移，任何符号/顺序错误都会变成整块画面的位移。
 */
class PortalViewParityTest {

    private static final Matrix4f PROJECTION =
            new Matrix4f().perspective((float) Math.toRadians(70.0), 16.0f / 9.0f, 0.05f, 1000.0f);

    /** 观察侧：竖直门，法向 +Z（进入侧 z > 0），门面 2x3，原点在左下角。 */
    private static PortalGeometry source() {
        return new PortalGeometry(new Vector3d(0, 0, 0), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
    }

    /** 目的侧：同朝向的门，挪到 (10, 0, 0)。两侧基底一致，相对旋转就是绕 H 轴 180°。 */
    private static PortalGeometry destination() {
        return new PortalGeometry(new Vector3d(10, 0, 0), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
    }

    private static float clamp(double v) {
        return (float) Math.max(-1.0, Math.min(1.0, v));
    }

    /** 与 {@link PortalCameraOrientation#yawPitchFromForward} 同一套约定：yaw 从 -Z 起算，pitch 向下为正。 */
    private static Quaternionf lookAt(Vector3d eye, Vector3d target) {
        Vector3d f = new Vector3d(target).sub(eye).normalize();
        float yaw = (float) Math.toDegrees(Math.atan2(-f.x, f.z));
        float pitch = (float) Math.toDegrees(-Math.asin(clamp(f.y)));
        return PortalCameraOrientation.toRotation(new PortalCameraOrientation.YawPitchRoll(yaw, pitch, 0.0f));
    }

    private static Vector3d faceCenter(PortalGeometry g) {
        return new Vector3d(g.origin())
                .fma(g.width() * 0.5, g.axisW())
                .fma(g.height() * 0.5, g.axisH());
    }

    /** 世界点 → 归一化设备坐标（x, y 就是要比较的屏幕位置；w <= 0 表示在相机背后）。 */
    private static Vector4f ndc(Quaternionf cameraRotation, Vector3d eye, Vector3d world) {
        Matrix4f view = PortalCameraOrientation.viewMatrix(cameraRotation);
        Vector3d rel = new Vector3d(world).sub(eye);
        Vector4f viewSpace = view.transform(new Vector4f((float) rel.x, (float) rel.y, (float) rel.z, 1.0f));
        Vector4f clip = PROJECTION.transform(viewSpace);
        return new Vector4f(clip.x / clip.w, clip.y / clip.w, clip.z / clip.w, clip.w);
    }

    /**
     * 一组"玩家站在哪"的用例：正对门心、向侧上方偏离（任务书给的 -1.2/+0.8/+1.5）、
     * 向另一侧偏离、以及贴得很近。最后一项会放大任何位置误差。
     */
    private static double[][] offsets() {
        return new double[][]{
                {0.0, 0.0, 2.5},
                {-1.2, 0.8, 1.5},
                {1.7, -0.9, 2.6},
                {-0.6, 2.1, 0.6}
        };
    }

    @Test
    void testEveryVisibleDestinationPointKeepsItsScreenPosition() {
        PortalGeometry src = source();
        PortalGeometry dst = destination();
        Vector3d center = faceCenter(src);
        Vector3d normal = src.normal();

        int checked = 0;
        double worst = 0.0;
        for (double[] off : offsets()) {
            Vector3d eye = new Vector3d(center)
                    .fma(off[0], src.axisW())
                    .fma(off[1], src.axisH())
                    .fma(off[2], normal);
            // 看向门心：偏离门心 + 看向门心，本身就构成一个非零俯仰角
            Quaternionf camRot = lookAt(eye, center);
            Pose cam = new Pose(eye, new Quaterniond(camRot));
            Pose virt = PortalCameraMath.virtualCamera(src, dst, cam);
            assertNotNull(virt, "相机在进入侧，虚拟相机必须存在; offset=" + java.util.Arrays.toString(off));
            Quaternionf virtRot = new Quaternionf(virt.rotation());

            // 目标世界里门前方的一片采样点（d > 0 即出口门的进入侧，正是透过门洞看到的那一侧）
            for (double a = -3.0; a <= 3.0; a += 1.0) {
                for (double b = -2.0; b <= 4.0; b += 1.0) {
                    for (double c = 0.6; c <= 12.0; c += 2.0) {
                        Vector3d p = new Vector3d(dst.origin())
                                .fma(dst.width() * 0.5 + a, dst.axisW())
                                .fma(dst.height() * 0.5 + b, dst.axisH())
                                .fma(c, dst.normal());
                        Vector3d preimage = PortalTransform.mapPosition(dst, src, p);
                        // 只有真的落在源门背后的点才是"透过门洞看见"的那些点
                        if (src.signedDistance(preimage) >= 0.0) {
                            continue;
                        }
                        Vector4f seen = ndc(virtRot, virt.position(), p);
                        Vector4f expected = ndc(camRot, eye, preimage);
                        if (seen.w <= 1e-4f || expected.w <= 1e-4f) {
                            continue;
                        }
                        // 只比较"真的可能出现在门洞里"的点：视锥外的点 NDC 量级能到 1e2 以上，
                        // 那里 float 投影矩阵本身的病态就足以产生 1e-4 级偏差，跟对拍对象无关。
                        // 判据用 NDC 而不是距离，是因为 NDC 才是"看不看得见"的定义。
                        if (Math.abs(expected.x) > 4.0 || Math.abs(expected.y) > 4.0
                                || expected.z < -1.0 || expected.z > 1.0) {
                            continue;
                        }
                        double dx = Math.abs(seen.x - expected.x);
                        double dy = Math.abs(seen.y - expected.y);
                        worst = Math.max(worst, Math.max(dx, dy));
                        assertEquals(expected.x, seen.x, 1e-5,
                                "门内横向位置必须与源世界的原像一致; offset=" + java.util.Arrays.toString(off)
                                        + " p=" + p);
                        assertEquals(expected.y, seen.y, 1e-5,
                                "门内纵向位置必须与源世界的原像一致（俯仰取反会在这里整体反号）; offset="
                                        + java.util.Arrays.toString(off) + " p=" + p);
                        checked++;
                    }
                }
            }
        }
        assertTrue(checked > 200, "采样点太少，这条断言就没有区分力; checked=" + checked);
        assertTrue(worst < 1e-5, "最大像素偏差必须为零（浮点误差级），实测 " + worst);
    }

    @Test
    void testLookingDownDoesNotBecomeLookingUp() {
        PortalGeometry src = source();
        PortalGeometry dst = destination();
        Vector3d center = faceCenter(src);

        // 站在门心上方 2.2 格、前方 3 格，看向门心：真实相机必然俯视
        Vector3d eye = new Vector3d(center).fma(2.2, src.axisH()).fma(3.0, src.normal());
        Quaternionf camRot = lookAt(eye, center);
        Vector3d realForward = new Quaternionf(camRot).transform(new Vector3d(0, 0, -1));
        assertTrue(realForward.y < -0.5, "用例前提：真实相机在俯视，实测 y=" + realForward.y);

        Pose virt = PortalCameraMath.virtualCamera(src, dst, new Pose(eye, new Quaterniond(camRot)));
        assertNotNull(virt);
        Vector3d virtualForward = virt.rotate(new Vector3d(0, 0, -1));
        assertTrue(virtualForward.y < -0.5,
                "虚拟相机必须同样俯视（两侧 H 轴同为 +Y 时俯仰不该翻转），实测 y=" + virtualForward.y);
        // 上方向也要跟着转过去，而不是被翻到下面
        Vector3d virtualUp = virt.rotate(new Vector3d(0, 1, 0));
        assertTrue(virtualUp.y > 0.0, "虚拟相机的上方向必须仍然朝上，实测 y=" + virtualUp.y);
    }

    @Test
    void testLookingUpDoesNotBecomeLookingDown() {
        PortalGeometry src = source();
        PortalGeometry dst = destination();
        Vector3d center = faceCenter(src);

        // 蹲在门心下方、仰视门心
        Vector3d eye = new Vector3d(center).fma(-1.2, src.axisH()).fma(2.0, src.normal());
        Quaternionf camRot = lookAt(eye, center);
        Vector3d realForward = new Quaternionf(camRot).transform(new Vector3d(0, 0, -1));
        assertTrue(realForward.y > 0.3, "用例前提：真实相机在仰视，实测 y=" + realForward.y);

        Pose virt = PortalCameraMath.virtualCamera(src, dst, new Pose(eye, new Quaterniond(camRot)));
        assertNotNull(virt);
        assertTrue(virt.rotate(new Vector3d(0, 0, -1)).y > 0.3,
                "虚拟相机必须同样仰视");
    }
}
