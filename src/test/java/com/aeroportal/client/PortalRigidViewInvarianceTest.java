package com.aeroportal.client;

import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalTransform;
import com.aeroportal.portal.Pose;
import java.util.ArrayList;
import java.util.List;
import org.joml.Matrix3d;
import org.joml.Matrix4f;
import org.joml.Quaterniond;
import org.joml.Quaternionf;
import org.joml.Vector3d;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 「刚体视角不变性」：主相机<b>只转不动</b>（眼位坐标固定、yaw/pitch/roll 变化）时，
 * 门内画面必须与门框在屏幕上严格锁定——零镜像漂移。
 *
 * <h2>为什么这条不变量就是这个 bug 的验收标准</h2>
 * <p>把门两侧之间的刚体变换记作 {@code T}（{@link PortalTransform#mapPosition}），
 * 离屏通道看到的点 {@code q} 在源世界的原像就是 {@code p = T⁻¹(q)}。门框本身由主通道
 * {@code (V, P)} 投影出来，所以"门内画面与门框锁定"可以精确写成：
 * <pre>
 *   NDC_offscreen(q) == NDC_main(T⁻¹(q))        对任意 q
 * </pre>
 * 其中 {@code NDC_offscreen} 用虚拟相机 {@code (T(E), R·Q)} 与 {@code viewMatrix}，
 * {@code NDC_main} 用真实相机 {@code (E, Q)}。等式成立 ⇔ 两者的相对屏幕位移恒为零，
 * 于是"主相机转 +Δyaw、门内画面反向漂"这种手性错误<b>必然</b>让等式失效。
 *
 * <h2>为什么必须扫 yaw/pitch/roll 全姿态、而不是挑一个"看起来对"的角度</h2>
 * <p>两侧门基底相同时相对旋转是绕 {@code axisH} 的 180°，它与绕竖直轴的偏航<b>可交换</b>：
 * 只测 yaw 的话，{@code R·Q} 与 {@code Q·R} 两种写法给出同一结果，测试没有区分力。
 * 一旦带上 pitch/roll，或者门相对世界是斜的（第三个拓扑），可交换性消失，写反了立刻失败。
 *
 * <h2>为什么容差是 1e-4</h2>
 * <p>链路里只有 float 四元数、float 4x4 矩阵与一次透视除法；实测最坏偏差在 2e-6 量级
 * （见 {@code worstDeviation}），1e-4 既留了两个数量级余量，又远小于一个像素（1080p 下 1 像素 ≈ 1e-3 NDC）。
 *
 * <p>纯数学、只依赖 JOML，可在无 Minecraft 的 JUnit 里跑（{@code tmp/mathharness}）。
 */
class PortalRigidViewInvarianceTest {

    /** 与主通道同构的透视投影：70° 垂直视角、16:9、近 0.05、远 1000。 */
    private static final Matrix4f PROJECTION =
            new Matrix4f().perspective((float) Math.toRadians(70.0), 16.0f / 9.0f, 0.05f, 1000.0f);

    /** NDC 容差：见类注释。 */
    private static final double NDC_TOLERANCE = 1e-4;

    // ------------------------------------------------------------------ 拓扑

    /**
     * 一种门对拓扑。
     *
     * <p>{@code label} 只用于失败信息；判据全部走几何，不看标签。
     */
    private record Topology(String label, PortalGeometry src, PortalGeometry dst) {
    }

    /** 2×3、法向 +Z 的标准门面：局部 {@code (u, v)} ∈ [0,2]×[0,3]，{@code d} 沿法向。 */
    private static PortalGeometry unitDoor(Vector3d origin, Vector3d axisW) {
        return new PortalGeometry(origin, axisW, new Vector3d(0, 1, 0), 2, 3);
    }

    private static List<Topology> topologies() {
        List<Topology> list = new ArrayList<>();
        Vector3d origin = new Vector3d(0, 0, 0);
        Vector3d w = new Vector3d(1, 0, 0);

        // 拓扑 A：两门基底完全相同、只是平移（法向同向）。
        // 由 R·S = D（D = [-W' H' -N']）得 R = rot_Y(π)：绕 axisH 的 180° 翻转，
        // 也就是"从 A 的正面进、从 B 的正面出"的那种面对面双门。
        list.add(new Topology("A 同向双门（R = 绕 H 的 180°）",
                unitDoor(origin, w), unitDoor(new Vector3d(10, 0, 0), w)));

        // 拓扑 B：两门的"进入侧"朝向相反（dst 的 axisW 与法向整体翻转），于是 R = 单位旋转，
        // 几何上就是背对背、相距 10 格、零旋转的双门。
        // 注意：若两侧基底完全相同，R 一定是 180° 而不是单位旋转——"R = 单位"要求 dst 基底是 (-W, H)。
        list.add(new Topology("B 反向双门（R = 单位旋转）",
                unitDoor(origin, w), unitDoor(new Vector3d(0, 0, 10), new Vector3d(-1, 0, 0))));

        // 拓扑 C：门相对世界斜 45°，此时 R 不再与绕竖直轴的偏航可交换，
        // 是"R·Q 还是 Q·R""conj 还是自身"这两类写法唯一能被逼出来的地方。
        double s = Math.sqrt(0.5);
        list.add(new Topology("C 斜门（基底偏航 45°）",
                unitDoor(origin, w),
                unitDoor(new Vector3d(8, 2, -6), new Vector3d(s, 0, -s))));
        return list;
    }

    // ------------------------------------------------------------------ 相机

    /** 与 {@code Camera#setRotation} 同构的主相机四元数。 */
    private static Quaternionf camera(PortalCameraOrientation.YawPitchRoll angles) {
        return PortalCameraOrientation.toRotation(angles);
    }

    private static Quaternionf camera(float yaw, float pitch, float roll) {
        return camera(new PortalCameraOrientation.YawPitchRoll(yaw, pitch, roll));
    }

    /**
     * 眼位：以源门面中心为基准、用<b>源门的局部坐标</b>给出偏移，于是三种拓扑共用同一组"站法"。
     *
     * <p>覆盖任务书要求的三类：贴门面 ~0.5 格、常规 3 格、斜向偏离（含向上/向下与左右）。
     */
    private static List<Vector3d> eyes(PortalGeometry src) {
        double[][] offsets = {
                {0.0, 0.0, 0.5},
                {0.0, 0.0, 3.0},
                {-1.2, 0.8, 1.5},
                {1.7, -0.9, 2.6}
        };
        Vector3d center = faceCenter(src);
        List<Vector3d> eyes = new ArrayList<>();
        for (double[] offset : offsets) {
            eyes.add(new Vector3d(center)
                    .fma(offset[0], src.axisW())
                    .fma(offset[1], src.axisH())
                    .fma(offset[2], src.normal()));
        }
        return eyes;
    }

    /**
     * 姿态网格：yaw/pitch 全交叉（roll = 0），再叠一层 roll ≠ 0 的子集。
     *
     * <p>为什么 roll ≠ 0 不能只测一个角度：roll 与 pitch 在 YXZ 分解里共用同一组三角函数，
     * 分解写反时往往要"两者都非零"才显形。
     */
    private static List<PortalCameraOrientation.YawPitchRoll> poses() {
        float[] yaws = {-170, -90, -45, -10, 0, 10, 45, 90, 170};
        float[] pitches = {-80, -45, -10, 0, 10, 45, 80};
        float[] rolls = {-30, 0, 30};
        List<PortalCameraOrientation.YawPitchRoll> poses = new ArrayList<>();
        for (float yaw : yaws) {
            for (float pitch : pitches) {
                poses.add(new PortalCameraOrientation.YawPitchRoll(yaw, pitch, 0.0f));
            }
        }
        for (float yaw : new float[]{-135, -30, 25, 120}) {
            for (float pitch : new float[]{-60, -20, 15, 55}) {
                for (float roll : new float[]{-30, 30}) {
                    poses.add(new PortalCameraOrientation.YawPitchRoll(yaw, pitch, roll));
                }
            }
        }
        return poses;
    }

    // ------------------------------------------------------------------ 数学

    private static Vector3d faceCenter(PortalGeometry g) {
        return new Vector3d(g.origin())
                .fma(g.width() * 0.5, g.axisW())
                .fma(g.height() * 0.5, g.axisH());
    }

    /** 世界点 → 归一化设备坐标；{@code w <= 0} 表示在相机背后。 */
    private static Vector4f ndc(Quaternionf camRotation, Vector3d eye, Vector3d world) {
        Matrix4f view = PortalCameraOrientation.viewMatrix(camRotation);
        Vector3d rel = new Vector3d(world).sub(eye);
        Vector4f viewSpace = view.transform(new Vector4f((float) rel.x, (float) rel.y, (float) rel.z, 1.0f));
        Vector4f clip = PROJECTION.transform(viewSpace);
        return new Vector4f(clip.x / clip.w, clip.y / clip.w, clip.z / clip.w, clip.w);
    }

    /** 目标世界里"透过门洞真的看得见"的那片点：门面附近、出口进入侧。 */
    private static List<Vector3d> destinationSamples(PortalGeometry dst) {
        List<Vector3d> samples = new ArrayList<>();
        for (double u = -1.5; u <= 1.51; u += 0.75) {
            for (double v = -0.5; v <= 2.51; v += 1.0) {
                for (double d = 1.0; d <= 5.01; d += 1.5) {
                    samples.add(new Vector3d(dst.origin())
                            .fma(dst.width() * 0.5 + u, dst.axisW())
                            .fma(dst.height() * 0.5 + v, dst.axisH())
                            .fma(d, dst.normal()));
                }
            }
        }
        return samples;
    }

    // ------------------------------------------------------------------ 契约 1：NDC 等式

    /**
     * 核心断言：对三种拓扑 × 四个眼位 × 全部姿态，{@code NDC_offscreen(q)} 必须等于
     * {@code NDC_main(T⁻¹(q))}（容差 1e-4）。
     *
     * <p>失败信息里带"最坏的那一个"（拓扑 / 眼位序号 / 姿态 / 点），因为这条等式一旦破，
     * 报一个聚合误差没法定位——必须能直接看出是哪个姿态、哪个点。
     */
    @Test
    void offscreenNdcEqualsMainNdcOfThePreimage() {
        int checked = 0;
        double worst = 0.0;
        String worstCase = "none";

        for (Topology topology : topologies()) {
            PortalGeometry src = topology.src();
            PortalGeometry dst = topology.dst();
            List<Vector3d> samples = destinationSamples(dst);
            int eyeIndex = 0;
            for (Vector3d eye : eyes(src)) {
                for (PortalCameraOrientation.YawPitchRoll pose : poses()) {
                    Quaternionf camRot = camera(pose);
                    Pose virt = PortalCameraMath.virtualCamera(src, dst, new Pose(eye, new Quaterniond(camRot)));
                    assertNotNull(virt, topology.label() + ": 眼位在进入侧，虚拟相机必须存在; eye#" + eyeIndex);
                    Quaternionf virtRot = new Quaternionf(virt.rotation());

                    for (Vector3d q : samples) {
                        Vector3d preimage = PortalTransform.mapPosition(dst, src, q);
                        // 只有真的落在源门背面（透过门洞能看见）的点才参与比较
                        if (src.signedDistance(preimage) >= 0.0) {
                            continue;
                        }
                        Vector4f seen = ndc(virtRot, virt.position(), q);
                        Vector4f expected = ndc(camRot, eye, preimage);
                        if (seen.w() <= 1e-4f || expected.w() <= 1e-4f) {
                            continue;
                        }
                        // 视锥外的点 NDC 量级能到 1e2，那里 float 投影矩阵自身的病态就超过 1e-4，
                        // 与"两条链路是否一致"无关；判据用 NDC 而不是距离，因为 NDC 才是"看不看得见"。
                        if (Math.abs(expected.x()) > 4.0 || Math.abs(expected.y()) > 4.0
                                || expected.z() < -1.0 || expected.z() > 1.0) {
                            continue;
                        }
                        double dx = Math.abs(seen.x() - expected.x());
                        double dy = Math.abs(seen.y() - expected.y());
                        checked++;
                        if (Math.max(dx, dy) > worst) {
                            worst = Math.max(dx, dy);
                            worstCase = topology.label() + " eye#" + eyeIndex + " pose=" + pose
                                    + " q=" + q + " off=(" + seen.x() + "," + seen.y() + ")"
                                    + " main=(" + expected.x() + "," + expected.y() + ")";
                        }
                    }
                }
                eyeIndex++;
            }
        }

        assertTrue(checked > 10000, "采样点太少，这条断言就没有区分力; checked=" + checked);
        assertTrue(worst <= NDC_TOLERANCE,
                "门内画面必须与主通道里同一个世界点的屏幕位置完全一致（零镜像漂移）; 最坏偏差=" + worst
                        + " 超过容差 " + NDC_TOLERANCE + "; " + worstCase);
    }

    // ------------------------------------------------------------------ 契约 2：旋转敏感性方向

    /**
     * 「镜像反向漂」的直接反例断言：主相机绕竖直轴转 {@code +Δyaw} 时，
     * 门内某个世界定点的屏幕 x 位移方向，必须与主通道里它的原像同号、同量。
     *
     * <p>为什么单独钉这一条：NDC 等式是全等的强断言，但"方向反号"是最容易在代码里
     * 悄悄写出来（{@code Q·R} 而非 {@code R·Q}、{@code conj(q)} 而非 {@code q}）且最容易被
     * 人眼概括成"镜像"的缺陷。这里用<b>差分</b>而不是绝对值，所以它对整体平移/缩放不敏感，
     * 只对"响应的符号"敏感——正是实机看到的那种"你往右转、门里往左跑"。
     */
    @Test
    void yawSensitivityKeepsTheSameSignAsTheMainChannel() {
        assertSensitivityIsLocked("yaw", true);
    }

    /** 俯仰方向同样必须同号：抬头/低头时门内画面不能反向爬。 */
    @Test
    void pitchSensitivityKeepsTheSameSignAsTheMainChannel() {
        assertSensitivityIsLocked("pitch", false);
    }

    private static void assertSensitivityIsLocked(String axis, boolean horizontal) {
        final float delta = 5.0f;
        int checked = 0;
        for (Topology topology : topologies()) {
            PortalGeometry src = topology.src();
            PortalGeometry dst = topology.dst();
            // 门内一个固定的世界点：目标门面中心偏右 1 格、偏上 0.5 格、门前 3 格
            Vector3d q = new Vector3d(dst.origin())
                    .fma(dst.width() * 0.5 + 1.0, dst.axisW())
                    .fma(dst.height() * 0.5 + 0.5, dst.axisH())
                    .fma(3.0, dst.normal());
            Vector3d preimage = PortalTransform.mapPosition(dst, src, q);
            assertTrue(src.signedDistance(preimage) < 0.0,
                    topology.label() + ": 用例前提——q 的原像必须落在源门背面（透过门洞可见）");

            int eyeIndex = 0;
            for (Vector3d eye : eyes(src)) {
                // 基准姿态必须"正对门"（yaw≈180 面向 -Z，而三种拓扑的源门法向都是 +Z）：
                // 背对门时原像在相机背后，w<=0 会被跳过，checked 就永远是 0。
                for (float base : horizontal ? new float[]{165, 180, 195} : new float[]{-25, 0, 25}) {
                    for (float sign : new float[]{1.0f, -1.0f}) {
                        float from = base;
                        float to = base + sign * delta;
                        PortalCameraOrientation.YawPitchRoll poseFrom = horizontal
                                ? new PortalCameraOrientation.YawPitchRoll(from, 0.0f, 0.0f)
                                : new PortalCameraOrientation.YawPitchRoll(180.0f, from, 0.0f);
                        PortalCameraOrientation.YawPitchRoll poseTo = horizontal
                                ? new PortalCameraOrientation.YawPitchRoll(to, 0.0f, 0.0f)
                                : new PortalCameraOrientation.YawPitchRoll(180.0f, to, 0.0f);

                        Quaternionf rotFrom = camera(poseFrom);
                        Quaternionf rotTo = camera(poseTo);
                        Pose virtFrom = PortalCameraMath.virtualCamera(src, dst,
                                new Pose(eye, new Quaterniond(rotFrom)));
                        Pose virtTo = PortalCameraMath.virtualCamera(src, dst,
                                new Pose(eye, new Quaterniond(rotTo)));
                        assertNotNull(virtFrom);
                        assertNotNull(virtTo);

                        Vector4f offFrom = ndc(new Quaternionf(virtFrom.rotation()), virtFrom.position(), q);
                        Vector4f offTo = ndc(new Quaternionf(virtTo.rotation()), virtTo.position(), q);
                        Vector4f mainFrom = ndc(rotFrom, eye, preimage);
                        Vector4f mainTo = ndc(rotTo, eye, preimage);
                        if (offFrom.w() <= 1e-4f || offTo.w() <= 1e-4f
                                || mainFrom.w() <= 1e-4f || mainTo.w() <= 1e-4f) {
                            continue;
                        }
                        double offDelta = horizontal ? offTo.x() - offFrom.x() : offTo.y() - offFrom.y();
                        double mainDelta = horizontal ? mainTo.x() - mainFrom.x() : mainTo.y() - mainFrom.y();
                        if (Math.abs(mainDelta) < 1e-6) {
                            continue; // 该姿态下这一点在屏幕上不动，符号无意义
                        }
                        checked++;
                        assertEquals(Math.signum(mainDelta), Math.signum(offDelta),
                                topology.label() + " eye#" + eyeIndex + " " + axis + " " + from + "→" + to
                                        + ": 门内画面必须朝与主通道<b>相同</b>的方向移动"
                                        + "（反向就是实机看到的镜像漂移）; 门内Δ=" + offDelta
                                        + " 主通道Δ=" + mainDelta);
                        assertEquals(mainDelta, offDelta, NDC_TOLERANCE,
                                topology.label() + " eye#" + eyeIndex + " " + axis + " " + from + "→" + to
                                        + ": 位移量也必须相同（差一点就是画面在门框里滑动）");
                    }
                }
                eyeIndex++;
            }
        }
        assertTrue(checked > 40, "差分样本太少，这条断言没有区分力; checked=" + checked);
    }

    // ------------------------------------------------------------------ 契约 3：分解闭环

    /**
     * {@code fromRotation(toRotation(a)) ≈ a}（含 roll）：写进 {@code Camera} 的三元组
     * 必须能原样还原出虚拟相机四元数，否则门内画面（用四元数）与相机对象（用三元组）
     * 会各说各话——实体的朝向广告牌、雾、天空这些读 {@code camera.rotation()} 的子系统就会歪。
     *
     * <p>容差 0.2°：实测最坏 0.06°（YXZ 分解在 pitch 接近 ±90° 时 yaw/roll 耦合，浮点误差被放大），
     * 而 0.2° 在 1080p、70° 视场下约 1 像素，视觉上不可见。
     */
    @Test
    void yawPitchRollDecompositionIsClosed() {
        float[] yaws = {-170, -90, -45, -10, 0, 10, 45, 90, 170, 180};
        float[] pitches = {-89, -80, -45, -10, 0, 10, 45, 80, 89};
        float[] rolls = {-60, -30, 0, 30, 60};
        double worst = 0.0;
        String worstCase = "none";
        for (float yaw : yaws) {
            for (float pitch : pitches) {
                for (float roll : rolls) {
                    PortalCameraOrientation.YawPitchRoll in =
                            new PortalCameraOrientation.YawPitchRoll(yaw, pitch, roll);
                    Quaternionf q = PortalCameraOrientation.toRotation(in);
                    PortalCameraOrientation.YawPitchRoll out = PortalCameraOrientation.fromRotation(q);
                    Quaternionf back = PortalCameraOrientation.toRotation(out);
                    double angle = angleBetweenDegrees(q, back);
                    if (angle > worst) {
                        worst = angle;
                        worstCase = in + " -> " + out;
                    }
                    assertTrue(out.yaw() > -180.0f && out.yaw() <= 180.0f,
                            "分解出的 yaw 必须落在 (-180, 180]; 实测 " + out.yaw() + " for " + in);
                }
            }
        }
        assertTrue(worst <= 0.2,
                "fromRotation 与 toRotation 必须互逆（含 roll）; 最坏角度误差=" + worst + "° @ " + worstCase);
    }

    /** 两个四元数代表的旋转之间的夹角（度）。 */
    private static double angleBetweenDegrees(Quaternionf a, Quaternionf b) {
        double dot = Math.abs((double) a.x() * b.x() + (double) a.y() * b.y()
                + (double) a.z() * b.z() + (double) a.w() * b.w());
        dot = Math.min(1.0, Math.max(-1.0, dot));
        return 2.0 * Math.toDegrees(Math.acos(dot));
    }

    // ------------------------------------------------------------------ 契约 4：与 Camera 侧约定同构

    /**
     * {@code toRotation} 必须逐位复刻 {@code Camera#setRotation}：
     * {@code rotationYXZ(π − yaw, −pitch, −roll)}（弧度）。
     *
     * <p>这条断言的意义不是"再写一遍同一个公式"，而是把<b>外部契约</b>钉在这里：
     * {@code Camera} 侧的符号约定一旦被误改（例如把 {@code -pitch} 写成 {@code +pitch}），
     * 门内画面仍然正确（视图矩阵不信相机），但 {@code camera.rotation()} 会与视图矩阵差
     * 一次翻转——实体的朝向广告牌、雾、天空会跟着反向。没有这条断言，那种改动一路绿灯。
     */
    @Test
    void toRotationReproducesVanillaCameraSetRotation() {
        float[][] cases = {
                {0.0f, 0.0f, 0.0f},
                {90.0f, 0.0f, 0.0f},
                {-37.0f, 23.0f, 0.0f},
                {37.0f, 23.0f, -19.0f},
                {180.0f, -80.0f, 45.0f},
                {-179.5f, 89.0f, -60.0f}
        };
        for (float[] c : cases) {
            PortalCameraOrientation.YawPitchRoll angles =
                    new PortalCameraOrientation.YawPitchRoll(c[0], c[1], c[2]);
            Quaternionf actual = PortalCameraOrientation.toRotation(angles);
            Quaternionf expected = new Quaternionf().rotationYXZ(
                    (float) Math.PI - c[0] * (float) (Math.PI / 180.0),
                    -c[1] * (float) (Math.PI / 180.0),
                    -c[2] * (float) (Math.PI / 180.0));
            assertEquals(expected.x(), actual.x(), 1e-7f, "x 分量 @ " + angles);
            assertEquals(expected.y(), actual.y(), 1e-7f, "y 分量 @ " + angles);
            assertEquals(expected.z(), actual.z(), 1e-7f, "z 分量 @ " + angles);
            assertEquals(expected.w(), actual.w(), 1e-7f, "w 分量 @ " + angles);
        }

        // 语义锚点：yaw=0 面向 +Z（南）、yaw=90 面向 -X（西）、pitch>0 向下、roll=0 时上方向仍是 +Y。
        assertEquals(1.0f, forward(0.0f, 0.0f, 0.0f).z(), 1e-6f, "yaw=0 必须面向 +Z");
        assertEquals(-1.0f, forward(90.0f, 0.0f, 0.0f).x(), 1e-6f, "yaw=90 必须面向 -X");
        assertTrue(forward(0.0f, 30.0f, 0.0f).y() < -0.4f,
                "pitch>0 必须朝下（Minecraft 的 XRot 正方向是低头）; 实测 y="
                        + forward(0.0f, 30.0f, 0.0f).y());
        Vector3f up = camera(0.0f, 0.0f, 0.0f).transform(new Vector3f(0.0f, 1.0f, 0.0f));
        assertEquals(1.0f, up.y(), 1e-6f, "无 roll 时上方向必须仍是 +Y");
    }

    private static Vector3f forward(float yaw, float pitch, float roll) {
        return camera(yaw, pitch, roll).transform(new Vector3f(0.0f, 0.0f, -1.0f));
    }

    /**
     * 视图矩阵必须是相机旋转的<b>逆</b>：相机的朝向 {@code Q·(0,0,-1)} 在视图空间里必须是 {@code (0,0,-1)}，
     * 且相机前方 3 格的点在视图空间里必须是 {@code z = -3}（OpenGL 约定"前方为负 z"）。
     *
     * <p>这两条一起钉住"视图矩阵用 {@code conj(q)} 而不是 {@code q}"：若写成 {@code q}，
     * 相机自身的朝向会被映射到 {@code Q²·(0,0,-1)}，第一个断言立刻失败。
     * 同一条错法在门内画面上的表现就是"主相机往右转、门里往左漂"，所以这个断言是那个 bug 的
     * 最小可失败锚点。
     */
    @Test
    void viewMatrixIsTheInverseOfTheCameraRotation() {
        for (PortalCameraOrientation.YawPitchRoll pose : poses()) {
            Quaternionf rot = camera(pose);
            Matrix4f view = PortalCameraOrientation.viewMatrix(rot);
            Vector3d eye = new Vector3d(1.0, 2.0, 3.0);

            Vector3d forward = new Quaternionf(rot).transform(new Vector3d(0, 0, -1));
            // 方向用 w=0 变换：视图矩阵只有旋转，方向与点在这里只差一次平移
            Vector4f forwardInView = view.transform(new Vector4f(
                    (float) forward.x, (float) forward.y, (float) forward.z, 0.0f));
            assertEquals(0.0, forwardInView.x(), 1e-6, "相机朝向在视图空间的 x 必须为 0 @ " + pose);
            assertEquals(0.0, forwardInView.y(), 1e-6, "相机朝向在视图空间的 y 必须为 0 @ " + pose);
            assertEquals(-1.0, forwardInView.z(), 1e-6, "相机朝向在视图空间必须是 -Z @ " + pose);

            Vector3d ahead = new Vector3d(eye).fma(3.0, forward);
            Vector3d relative = new Vector3d(ahead).sub(eye);
            Vector4f aheadInView = view.transform(new Vector4f(
                    (float) relative.x, (float) relative.y, (float) relative.z, 1.0f));
            assertEquals(-3.0, aheadInView.z(), 1e-6, "相机前方 3 格的点在视图空间必须 z=-3 @ " + pose);
        }
    }

    /**
     * 刚体性：{@code rotationBetween} 必须是真旋转（行列式 +1），且 {@code mapPosition} 的线性部分
     * 必须<b>就是</b>它——否则"虚拟相机位置用 T、旋转用另一个 R"这种不一致会立刻表现为画面在门框里滑动。
     *
     * <p>这里只做一次抽样验证（每个拓扑 8 个点）；穷举版在
     * {@code PortalTransformRotationTest#mapPositionIsTheRigidTransformOfRotationBetween}。
     */
    @Test
    void virtualCameraRotationAndPositionComeFromTheSameRigidTransform() {
        for (Topology topology : topologies()) {
            PortalGeometry src = topology.src();
            PortalGeometry dst = topology.dst();
            Quaterniond r = PortalTransform.rotationBetween(src, dst);
            assertEquals(1.0, new Matrix3d().rotation(r).determinant(), 1e-9,
                    topology.label() + ": 相对变换必须是刚体旋转（det=+1），不能是镜像");

            Vector3d probe = new Vector3d(0.3, 1.1, 2.2);
            Vector3d translation = new Vector3d(PortalTransform.mapPosition(src, dst, probe))
                    .sub(r.transform(new Vector3d(probe)));
            for (double x = -3.0; x <= 3.01; x += 2.0) {
                for (double y = -1.0; y <= 5.01; y += 2.0) {
                    for (double z = -4.0; z <= 6.01; z += 2.0) {
                        Vector3d p = new Vector3d(x, y, z);
                        Vector3d expected = r.transform(new Vector3d(p)).add(translation);
                        assertEquals(0.0, expected.distance(PortalTransform.mapPosition(src, dst, p)), 1e-9,
                                topology.label() + ": mapPosition 必须等于 R·p + t（t 与 p 无关）; p=" + p);
                    }
                }
            }

            // 虚拟相机的旋转与位置必须同源：Q' = R·Q，E' = T(E)
            Vector3d eye = eyes(src).get(1);
            Quaternionf camRot = camera(17.0f, 23.0f, -11.0f);
            Pose virt = PortalCameraMath.virtualCamera(src, dst, new Pose(eye, new Quaterniond(camRot)));
            assertNotNull(virt);
            Quaternionf expectedRotation = new Quaterniond(r)
                    .mul(new Quaterniond(camRot), new Quaterniond())
                    .get(new Quaternionf());
            // 逐分量比较而不是比较夹角：两个 float 四元数的夹角经 acos 放大后能到 0.03°，
            // 那是 float 噪声不是错误，用夹角当判据会误报。
            Quaternionf actualRotation = new Quaternionf(virt.rotation());
            assertEquals(0.0f, Math.abs(expectedRotation.x() - actualRotation.x()), 1e-6f,
                    topology.label() + ": 虚拟相机旋转必须是 R·Q（不是 Q·R）; x");
            assertEquals(0.0f, Math.abs(expectedRotation.y() - actualRotation.y()), 1e-6f,
                    topology.label() + ": 虚拟相机旋转必须是 R·Q（不是 Q·R）; y");
            assertEquals(0.0f, Math.abs(expectedRotation.z() - actualRotation.z()), 1e-6f,
                    topology.label() + ": 虚拟相机旋转必须是 R·Q（不是 Q·R）; z");
            assertEquals(0.0f, Math.abs(expectedRotation.w() - actualRotation.w()), 1e-6f,
                    topology.label() + ": 虚拟相机旋转必须是 R·Q（不是 Q·R）; w");
            assertEquals(0.0, virt.position().distance(PortalTransform.mapPosition(src, dst, eye)), 1e-9,
                    topology.label() + ": 虚拟眼位必须是 T(E)");
        }
    }

    // ------------------------------------------------------------------ 契约 4：眼位与视图旋转必须同源

    /**
     * 反射不可用时的退化路径：相机位置退回 {@code setup} 的结果（{@code T(E)} 再叠一个眼高），
     * 此时视图矩阵的旋转必须跟着退回相机对象的实际姿态，<b>不能</b>继续用 {@code R·Q}。
     *
     * <h2>为什么这条比"手性写反"更隐蔽</h2>
     * <p>{@code PortalCameraPose.apply} 失败时，相机位置与旋转来自两个不同来源：位置是
     * {@code T(E) + (0, eyeHeight, 0)}，旋转若仍取 {@code R·Q}，那么<b>世界平移</b>与
     * <b>世界旋转</b>就不是同一个姿态——离屏画面等于"正确画面 + 一个随相机转动的固定视空间位移"。
     * 主相机转动时这个位移在屏幕上换方向，肉眼看到的就是门内画面相对门框<b>整块滑动</b>，
     * 很容易被概括成"镜像反向漂"。位置偏移本身是静态的（少一点精度），滑动不是。
     *
     * <h2>断言怎么把两种组合分开</h2>
     * <p>取虚拟相机正前方 4 格的点：同源时它必须严格落在屏幕中心（NDC 0,0）；不同源时它必然
     * 偏离中心，而且两个相反 yaw 下的偏离量不同——"随转动变化"才是滑动的判据，静态偏移不会变。
     *
     * <p>这条测试只覆盖数学契约，无法覆盖 {@code PortalRenderHook} 里"按 poseExact 选旋转"那一行
     * （该类依赖 Minecraft，进不了本地直跑器）；那一行由远程 GameTest/CI 与真机 dump 兜底。
     */
    @Test
    void eyeAndViewRotationMustComeFromTheSamePose() {
        final double eyeHeight = 1.62;          // Camera#setup 叠上去的那一个眼高
        final double forwardDistance = 4.0;
        for (Topology topology : topologies()) {
            PortalGeometry src = topology.src();
            PortalGeometry dst = topology.dst();
            Vector3d eye = eyes(src).get(1);
            List<Vector4f> drift = new ArrayList<>();
            // 姿态必须同时扫 pitch：眼高偏移是竖直的，而纯 yaw 旋转绕的就是竖直轴，
            // 竖直偏移在纯 yaw 下是**不动点**（这本身是正确行为，不是缺陷）——只有改变俯仰，
            // 偏移向量才会在视空间里换方向。只扫 yaw 的断言会得出"偏移恒定"的错误结论。
            for (float[] pose : new float[][]{{-60.0f, -30.0f}, {0.0f, 0.0f}, {60.0f, 30.0f}}) {
                float yaw = pose[0];
                float pitch = pose[1];
                Quaternionf camRot = camera(yaw, pitch, 0.0f);
                Pose virt = PortalCameraMath.virtualCamera(src, dst, new Pose(eye, new Quaterniond(camRot)));
                assertNotNull(virt, topology.label() + ": 虚拟相机必须存在; yaw=" + yaw);
                Quaternionf virtRot = new Quaternionf(virt.rotation());
                Vector3d virtForward = new Quaterniond(virtRot).transform(new Vector3d(0, 0, -1));
                Vector3d target = new Vector3d(virt.position()).fma(forwardDistance, virtForward);

                // ① 同源（poseExact = true）：正前方 4 格严格落在屏幕中心
                Vector4f centered = ndc(virtRot, virt.position(), target);
                assertEquals(0.0, Math.hypot(centered.x(), centered.y()), 1e-4,
                        topology.label() + ": 眼位 T(E) 配旋转 R·Q 时正前方 4 格必须在屏幕中心; yaw=" + yaw);

                // ② 不同源（反射失败却仍用 R·Q）：位置差一个眼高，画面整块偏离中心
                Vector3d fallbackEye = new Vector3d(virt.position()).add(0.0, eyeHeight, 0.0);
                Vector4f mismatched = ndc(virtRot, fallbackEye, target);
                drift.add(new Vector4f(mismatched.x(), mismatched.y(), 0.0f, 0.0f));
                assertTrue(Math.hypot(mismatched.x(), mismatched.y()) > 0.05,
                        topology.label() + ": 眼位与旋转不同源时画面必须偏离中心（否则这条断言没有区分力）; yaw=" + yaw);

                // ③ 同源退化（反射失败、视图改用相机实际姿态）：中心点重新锁回屏幕中心。
                //    这里只验证"眼位与旋转成对时中心必然在中心"，与是否丢 roll 无关。
                PortalCameraOrientation.YawPitchRoll flatAngles =
                        PortalCameraOrientation.fromRotation(virtRot);
                Quaternionf flatRotation = camera(new PortalCameraOrientation.YawPitchRoll(
                        flatAngles.yaw(), flatAngles.pitch(), 0.0f));
                Vector3d flatForward = new Quaterniond(flatRotation).transform(new Vector3d(0, 0, -1));
                Vector3d flatTarget = new Vector3d(fallbackEye).fma(forwardDistance, flatForward);
                Vector4f recentered = ndc(flatRotation, fallbackEye, flatTarget);
                assertEquals(0.0, Math.hypot(recentered.x(), recentered.y()), 1e-4,
                        topology.label() + ": 眼位与旋转同源（都取相机对象实际姿态）时中心点必须回到屏幕中心; yaw=" + yaw);
            }
            // ④ 偏移量随相机姿态变化：这正是"滑动"而不是"静态偏移"的判据。
            //    取三组姿态两两之间的最大差异——只看某一对可能恰好相等（竖直偏移在纯 yaw 下就是不动点）。
            double maxShift = 0.0;
            for (int i = 0; i < drift.size(); i++) {
                for (int j = i + 1; j < drift.size(); j++) {
                    double shiftX = drift.get(j).x() - drift.get(i).x();
                    double shiftY = drift.get(j).y() - drift.get(i).y();
                    maxShift = Math.max(maxShift, Math.hypot(shiftX, shiftY));
                }
            }
            assertTrue(maxShift > 0.01,
                    topology.label() + ": 不同姿态下的画面偏移必须不同（静态偏移不会随姿态变化）; maxΔ=" + maxShift);
        }
    }

    // ------------------------------------------------------------------ 契约 5：本地玩家影像的方位

    /**
     * 门内本地玩家影像的<b>方位</b>：玩家站在门的哪一侧，影像就落在门框的哪一侧；绝不左右/上下翻转。
     *
     * <h2>为什么这条值得单独钉</h2>
     * <p>实机反馈"人在门左边、门里显示在右边"。这条断言把它拆成两个可判定的量：
     * 影像相对<b>门框中心在该眼位下的屏幕位置</b>的偏移 {@code (dx, dy)}，与玩家相对门心的
     * 局部偏移 {@code (du, dv)} 必须<b>同号</b>。
     *
     * <p>注意：这里量的是"相对门框"而不是"相对屏幕"。斜着看门时门框本身在屏幕上会偏，
     * 拿屏幕中心当参考会把"门框偏了"误判成"影像翻转"——这正是这类误报的常见来源。
     *
     * <p>同时钉住第二条：<b>实体影像必须与"洞"影像逐位一致</b>（{@code NDC_offscreen(E) == NDC_main(T⁻¹(E))}）。
     * 只要这一条成立，就说明本地玩家走的是和世界同一条变换链，不存在"实体被额外翻了一次"。
     *
     * <p>拓扑：面对面双门（两门轴同向 ⇒ {@code R = 180° 绕 axisH}），也就是玩家最容易看到自己身体的那种摆法。
     */
    @Test
    void localPlayerImageKeepsItsSideInsideThePortalFrame() {
        PortalGeometry src = unitDoor(new Vector3d(0, 0, 0), new Vector3d(1, 0, 0));
        PortalGeometry dst = unitDoor(new Vector3d(0, 0, -4), new Vector3d(1, 0, 0));
        // yaw=180 ⇒ 朝 -Z，正对门（Minecraft 的 yaw=0 朝 +Z，写错就变成背对门，探针会给出无意义的读数）
        Quaternionf camRot = camera(180.0f, 0.0f, 0.0f);
        Vector3d center = faceCenter(src);
        Vector3d base = new Vector3d(center).add(0, 0, 3);

        double[][] offsets = {{0.8, 0.0}, {-0.8, 0.0}, {0.0, 0.9}, {0.0, -0.9}};
        String[] labels = {"门右", "门左", "门上", "门下"};
        for (int k = 0; k < offsets.length; k++) {
            Vector3d eye = new Vector3d(base).add(offsets[k][0], offsets[k][1], 0);
            Pose virt = PortalCameraMath.virtualCamera(src, dst, new Pose(eye, new Quaterniond(camRot)));
            assertNotNull(virt, "眼位在进入侧，虚拟相机必须存在; " + labels[k]);
            Vector4f image = ndc(new Quaternionf(virt.rotation()), virt.position(), eye);
            Vector4f rect = ndc(camRot, eye, center);
            double dx = image.x() - rect.x();
            double dy = image.y() - rect.y();
            if (Math.abs(offsets[k][0]) > 1e-6) {
                assertTrue(dx * offsets[k][0] > 0,
                        "玩家在" + labels[k] + "时影像必须落在门框同一侧（不得左右翻转）; du=" + offsets[k][0]
                                + " dx=" + dx);
            }
            if (Math.abs(offsets[k][1]) > 1e-6) {
                assertTrue(dy * offsets[k][1] > 0,
                        "玩家在" + labels[k] + "时影像必须落在门框同一侧（不得上下翻转）; dv=" + offsets[k][1]
                                + " dy=" + dy);
            }
            // 实体影像 == 洞影像：本地玩家与其它实体走同一条变换链，没有额外翻转
            Vector4f hole = ndc(camRot, eye, PortalTransform.mapPosition(dst, src, eye));
            assertEquals(hole.x(), image.x(), 1e-4,
                    "实体影像必须等于「洞」影像（x）; " + labels[k]);
            assertEquals(hole.y(), image.y(), 1e-4,
                    "实体影像必须等于「洞」影像（y）; " + labels[k]);
        }

        // 世界量不随主相机朝向漂移：虚拟眼位只由 T(E) 决定，与相机旋转无关
        Pose facing = PortalCameraMath.virtualCamera(src, dst,
                new Pose(base, new Quaterniond(camera(180.0f, 0.0f, 0.0f))));
        Pose turned = PortalCameraMath.virtualCamera(src, dst,
                new Pose(base, new Quaterniond(camera(135.0f, 12.0f, 25.0f))));
        assertNotNull(facing);
        assertNotNull(turned);
        assertEquals(0.0, facing.position().distance(turned.position()), 1e-9,
                "虚拟眼位 = T(E)，必须与主相机朝向无关（转视角不该让门内世界整体漂移）");
    }
}
