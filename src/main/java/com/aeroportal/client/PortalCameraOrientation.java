package com.aeroportal.client;

import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Quaternionfc;
import org.joml.Vector3f;

/**
 * 虚拟相机姿态 ↔ Minecraft 相机三元组（yaw/pitch/roll）的换算，以及视图矩阵的构造。
 *
 * <p><b>为什么需要这个类</b>：{@code Camera} 只有一个能把姿态写进去的入口——
 * {@code setRotation(yaw, pitch, roll)}（NeoForge 21.1 的签名从 2 参扩到 3 参，第三参就是 roll），
 * 它内部按
 * <pre>rotation = rotationYXZ(π − yaw, −pitch, −roll)</pre>
 * 生成四元数（见 {@code Camera#setRotation}）。
 * YXZ 欧拉角能覆盖整个 SO(3)，所以「按同一约定分解」可以无损表达任意四元数，**包括 roll**。
 *
 * <p><b>旧实现丢的就是这个 roll</b>：它用 {@code atan2(-forward.x, forward.z)} /
 * {@code -asin(forward.y)} 从朝向向量反解 yaw/pitch，roll 恒为 0。
 * 轴对齐的门，虚拟相机恰好没有 roll 分量（门面里的"宽"沿世界 X、"高"沿世界 Y，
 * 镜像变换把上方向映射回上方向），所以那样写看不出问题；
 * 一旦门相对世界是斜的（任意平面必然如此：两侧基底之间的相对旋转是一个任意旋转），
 * 门内画面会绕视线歪掉，斜裁剪面也会跟着错位。
 * 这里的分解是同一件事的完整版本，并且与 {@code Camera#setRotation} 逐项对齐（有闭环断言）。
 *
 * <p>纯数学、只依赖 JOML，可以在没有客户端的 JUnit 里断言（{@code PortalCameraRollTest}）。
 */
public final class PortalCameraOrientation {

    /** Minecraft 相机三元组，单位**度**。roll 只在 NeoForge 的 3 参 {@code setRotation} 里存在。 */
    public record YawPitchRoll(float yaw, float pitch, float roll) {
    }

    private static final float DEG_TO_RAD = (float) (Math.PI / 180.0);
    private static final float RAD_TO_DEG = (float) (180.0 / Math.PI);

    private PortalCameraOrientation() {
    }

    /**
     * 复刻 {@code Camera#setRotation(float, float, float)} 的四元数构造。
     *
     * <p>一行不改地照抄上游公式（{@code rotationYXZ(π − yaw, −pitch, −roll)}），
     * 这样"三元组 → 四元数"这一步与游戏里发生的完全一致；
     * 测试用它把分解结果再变回四元数，形成闭环断言。
     */
    public static Quaternionf toRotation(YawPitchRoll angles) {
        return new Quaternionf().rotationYXZ(
                (float) Math.PI - angles.yaw() * DEG_TO_RAD,
                -angles.pitch() * DEG_TO_RAD,
                -angles.roll() * DEG_TO_RAD);
    }

    /**
     * 相机四元数 → 三元组，与 {@link #toRotation} 互逆（浮点误差内）。
     *
     * <p>JOML 的 {@code getEulerAnglesYXZ} 给出 (x, y, z) 使
     * {@code q = rotationYXZ(y, x, z)}；把它与 {@code Camera#setRotation} 的
     * {@code rotationYXZ(π − yaw, −pitch, −roll)} 逐项对齐，就得到
     * {@code yaw = π − y}、{@code pitch = −x}、{@code roll = −z}（弧度换角度）。
     *
     * <p>欧拉分解在 pitch = ±90° 附近有奇异（yaw 与 roll 耦合），但**不会丢信息**：
     * 任意一组解还原出来的旋转都等于原四元数，视觉上没有区别；
     * 真到那一步，画面只剩"抬头看天"，roll 无意义。
     */
    public static YawPitchRoll fromRotation(Quaternionfc rotation) {
        Quaternionf q = new Quaternionf(rotation);
        if (!(q.lengthSquared() > 1e-12f)) {
            // 零四元数（或 NaN）：给一组中性解，别让 NaN 顺着矩阵传下去
            return new YawPitchRoll(0.0f, 0.0f, 0.0f);
        }
        q.normalize();
        Vector3f euler = q.getEulerAnglesYXZ(new Vector3f());
        return new YawPitchRoll(
                normalizeDegrees(((float) Math.PI - euler.y) * RAD_TO_DEG),
                -euler.x * RAD_TO_DEG,
                -euler.z * RAD_TO_DEG);
    }

    /**
     * 旧路径（只表达朝向，**不含 roll**）：从朝向向量反解 yaw/pitch。
     *
     * <p>仍然需要它：幽灵实体这条通道只有 {@code setYRot/setXRot} 两个自由度，
     * 反射不可用时整个姿态就靠它（宁可歪一点也不崩）。
     * 诊断字符串也用同一套数值，方便和旧日志对照。
     * 测试 {@code PortalCameraRollTest} 拿它与 {@link #fromRotation} 对比，
     * 证明"压平"在 roll ≠ 0 时确实会转歪——这就是那个 bug 的回归锚点。
     */
    public static YawPitchRoll yawPitchFromForward(Quaternionfc rotation) {
        Vector3f forward = new Quaternionf(rotation).transform(new Vector3f(0.0f, 0.0f, -1.0f));
        float yaw = (float) Math.toDegrees(Math.atan2(-forward.x, forward.z));
        float pitch = (float) Math.toDegrees(-Math.asin(clamp(forward.y, -1.0f, 1.0f)));
        return new YawPitchRoll(yaw, pitch, 0.0f);
    }

    /**
     * 相机四元数 → 视图矩阵。
     *
     * <p>与 {@code GameRenderer} 里的 {@code new Matrix4f().rotation(camera.rotation().conjugate())}
     * 完全同构：视图矩阵只有旋转，平移由 {@code LevelRenderer} 用相机位置抵消。
     * 独立成方法，是为了让渲染代码和单测都只走这一条构造路径。
     *
     * <h2>为什么只能取 {@code conj(q)}，不能取 {@code q}</h2>
     * <p>{@code q} 是"相机局部 → 世界"的旋转（{@code Camera#setRotation} 正是拿它旋转
     * {@code FORWARDS/UP/LEFT} 得到世界方向），视图矩阵是它的逆，所以只能共轭。
     * 写成 {@code q} 等价于把视图矩阵换成转置：门内画面整体反向旋转，实机表现就是
     * "主相机往右转、门里往左漂"。锚点：
     * {@code PortalRigidViewInvarianceTest#viewMatrixIsTheInverseOfTheCameraRotation}。
     *
     * <h2>门内画面为什么能"锁"在门框上（与虚拟相机旋转的配合）</h2>
     * <p>设门两侧的刚体变换为 {@code T(x) = R·x + t}（{@link com.aeroportal.portal.PortalTransform#mapPosition}），
     * 主相机为 {@code (E, Q)}，虚拟相机取 {@code (T(E), R·Q)}。把两者代进视图矩阵：
     * <pre>
     *   V  = rotation(conj(Q))     = R_Qᵀ
     *   V' = rotation(conj(R·Q))   = (R_R·R_Q)ᵀ = R_Qᵀ·R_Rᵀ = V·R_Rᵀ = V·T⁻¹(线性部分)
     * </pre>
     * 于是对任意世界点 {@code q} 都有
     * {@code NDC_offscreen(q) == NDC_main(T⁻¹(q))}——门内每一个像素都落在"这扇门如果是洞、
     * 你会看到同一个东西"的位置上，也就是画面与门框严格锁定、零镜像漂移。
     *
     * <p>这条推导里有两个"只能这样"：
     * <ol>
     *   <li>虚拟相机的旋转必须是 {@code R·Q}，不能是 {@code Q·R}——两者只在 {@code R} 与 {@code Q}
     *       可交换时相同；门斜 45° 或相机带俯仰时立刻分道扬镳。</li>
     *   <li>旋转与位置必须<b>同源</b>：位置用 {@code T(E)}、旋转却用别的变换，会让画面在门框里
     *       滑动（这正是 {@code PortalRigidViewInvarianceTest} 的整类断言在守的东西）。</li>
     * </ol>
     */
    public static Matrix4f viewMatrix(Quaternionfc cameraRotation) {
        return new Matrix4f().rotation(new Quaternionf(cameraRotation).conjugate());
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }

    /** 归一到 (-180, 180]：欧拉分解可能落在 0..360，直接写进相机不好读也不好比对。 */
    private static float normalizeDegrees(float degrees) {
        if (!Float.isFinite(degrees)) {
            return 0.0f;
        }
        float wrapped = degrees % 360.0f;
        if (wrapped <= -180.0f) {
            wrapped += 360.0f;
        } else if (wrapped > 180.0f) {
            wrapped -= 360.0f;
        }
        return wrapped;
    }
}
