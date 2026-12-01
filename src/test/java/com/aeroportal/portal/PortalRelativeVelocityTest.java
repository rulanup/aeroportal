package com.aeroportal.portal;

import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link PortalTransform#mapRelativeVelocity} 的语义锁定，外加 {@link PortalTransform#mapVelocity}
 * 在"入参其实是相对速度"时的<b>实际</b>输出（诊断记录，不是期望行为）。
 *
 * <p>为什么两类断言必须成对写：{@code mapVelocity} 的失败方式<b>取决于两扇门的相对朝向</b>。
 * 同一对几何里，一个场景恰好正确、另一个场景恰好错误——
 * <pre>
 *   R = I（两门面对面）      ：同船静止 → 0（碰巧对）；目标静止 → -v_src（反向射出，错）
 *   R = diag(-1,1,-1)（同基底）：同船静止 → 2·v_src（弹射，错）；目标静止 → +v_src（碰巧对）
 * </pre>
 * 只写一个用例永远发现不了问题：换一对门，错的那个就变成对的了。
 *
 * <p>单位统一为「格 / tick」（与 {@code Entity#getDeltaMovement()} 同制）。船速取
 * {@link #SHIP} = 0.5 格/tick = 10 格/秒，便于把"被弹射"换算成玩家能感知的量。
 */
class PortalRelativeVelocityTest {

    /** 船速 0.5 格/tick。下面所有具体数值都围绕它展开。 */
    private static final double SHIP = 0.5;

    /** 源门：原点，W=+X、H=+Y ⇒ N=+Z，2×3。 */
    private static PortalGeometry unit() {
        return new PortalGeometry(new Vector3d(), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
    }

    /**
     * 目标门与源门<b>面对面</b>：W=-X、H=+Y ⇒ N=-Z。
     *
     * <p>这种配对下 {@code R = I}（三个基向量各映射到自己），是"同一艘船上对开的两扇门"
     * 最常见的形态，也是"扣错参考系"最不容易被发现的形态——同船场景碰巧正确。
     */
    private static PortalGeometry opposed() {
        return new PortalGeometry(new Vector3d(10, 0, 0), new Vector3d(-1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
    }

    /** 目标门与源门<b>同基底</b>（N 同为 +Z）⇒ {@code R = diag(-1, 1, -1)}，即绕 Y 轴 180°。 */
    private static PortalGeometry sameBasis() {
        return new PortalGeometry(new Vector3d(10, 0, 0), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
    }

    /** 与源门垂直（N=+X）的目标门。 */
    private static PortalGeometry perpendicular() {
        return new PortalGeometry(new Vector3d(10, 5, 0), new Vector3d(0, 0, -1), new Vector3d(0, 1, 0), 2, 3);
    }

    /** 偏航 45° 的目标门。 */
    private static PortalGeometry yaw45() {
        double s = Math.sqrt(0.5);
        return new PortalGeometry(new Vector3d(10, 4, -3), new Vector3d(s, 0, -s), new Vector3d(0, 1, 0), 2, 3);
    }

    /** 纯平移参考系：ω=0，任意点速度相同（船上"点在采样点"时 SableVelocityUnits 就产出这个形状）。 */
    private static FrameVelocity translating(double x, double y, double z) {
        return new FrameVelocity(new Vector3d(x, y, z), new Vector3d(), new Vector3d());
    }

    // =========================================================== 推荐语义（mapRelativeVelocity）

    /**
     * 场景一：目标门与源门在<b>同一艘船</b>上，实体相对船静止（deltaMovement = 0）。
     *
     * <p>正确结果是 0：人过门后仍然站在甲板上。旋转是线性映射，0 在任何 R 下都映到 0，
     * 所以这条与两门朝向无关——这正是"不传参考系速度"换来的鲁棒性。
     */
    @Test
    void sameShipRestStaysAtRest() {
        Vector3d d = new Vector3d();

        for (PortalGeometry dst : new PortalGeometry[] {opposed(), sameBasis(), perpendicular(), yaw45()}) {
            Vector3d out = PortalTransform.mapRelativeVelocity(unit(), dst, d);
            assertEquals(0.0, out.length(), 1e-9,
                    "同船静止必须映射为 0（相对船静止），实际 " + out);
        }
    }

    /**
     * 场景二：<b>目标门静止</b>、实体相对船静止。
     *
     * <p>推荐语义给出 0：过门后人相对目标（静止）参考系也静止，<b>不会被反向射出</b>。
     * 旧路径在这里给出 {@code -R·v_src}（面对面几何下就是 {@code -v_src}），见
     * {@link #legacyReversesEjectionOntoStaticDestination()}。
     */
    @Test
    void staticDestinationDoesNotEjectBackwards() {
        // 船沿 -Z 走；实体相对船静止 ⇒ deltaMovement = 0。
        // 关键点：这里<b>不</b>把船速塞进 relative —— 那是旧路径的错，正是本用例要否定的东西。
        Vector3d out = PortalTransform.mapRelativeVelocity(unit(), opposed(), new Vector3d());

        assertEquals(0.0, out.length(), 1e-9, "目标静止时不应把实体反向射出，实际 " + out);
        // 反向断言：绝不能出现"被船速反向射出"的那个值（面对面几何下旧路径给 z = +0.5）
        assertTrue(out.z() <= 1e-9, "不应出现 +Z 方向的反向射出速度，实际 z=" + out.z());
    }

    /**
     * 场景三：<b>船朝人开</b>（源侧静止、目标侧参考系以 0.5 格/tick 迎面驶来）。
     *
     * <p>人在世界里站着不动（deltaMovement = 0）。推荐语义给出 0：人落到甲板上就是"跟着船走"，
     * 世界速度恰好等于船速；旧路径会再叠一次船速，人相对甲板以 0.5 格/tick 滑出去
     * （10 格/秒，几 tick 就滑出船尾），即"被弹射"。
     */
    @Test
    void approachingShipDoesNotCatapult() {
        Vector3d out = PortalTransform.mapRelativeVelocity(unit(), opposed(), new Vector3d());
        assertEquals(0.0, out.length(), 1e-9, "船朝人开时不应给实体额外速度，实际 " + out);

        // 即使人自己还在走，相对速度的模长也必须守恒（只是被旋转），不能被叠加成 1.0
        Vector3d walking = new Vector3d(0, 0, 0.5);
        Vector3d walked = PortalTransform.mapRelativeVelocity(unit(), opposed(), walking);
        assertEquals(walking.length(), walked.length(), 1e-9,
                "走路速度的模长应守恒（0.5），实际 " + walked.length());
        assertTrue(walked.length() < 0.75, "不应被叠上船速变成弹射速度，实际 " + walked);
    }

    /** 语义就是"相对速度按两门间的旋转搬过去"：逐分量等于 {@code R·d}。 */
    @Test
    void equalsPortalRotationOfRelativeVelocity() {
        Vector3d[] samples = {
                new Vector3d(0.5, 0, 0),
                new Vector3d(0, 0.5, 0),
                new Vector3d(0, 0, -0.5),
                new Vector3d(0.2, -0.3, 0.7)
        };
        for (PortalGeometry dst : new PortalGeometry[] {opposed(), sameBasis(), perpendicular(), yaw45()}) {
            for (Vector3d d : samples) {
                Vector3d expected = PortalTransform.rotateDirection(unit(), dst, d);
                Vector3d actual = PortalTransform.mapRelativeVelocity(unit(), dst, d);
                assertEquals(0.0, actual.distance(expected), 1e-12,
                        "应与 rotateDirection 完全一致: d=" + d);
            }
        }
    }

    /** 刚体旋转不缩放：模长守恒（这条把"旋转不缩放"的前提钉在速度路径上，不只是姿态路径上）。 */
    @Test
    void preservesSpeedMagnitude() {
        Vector3d d = new Vector3d(0.3, -0.4, 0.5);
        for (PortalGeometry dst : new PortalGeometry[] {opposed(), sameBasis(), perpendicular(), yaw45()}) {
            assertEquals(d.length(), PortalTransform.mapRelativeVelocity(unit(), dst, d).length(), 1e-9,
                    "模长必须守恒");
        }
    }

    /** 往返两次回到原值（等宽门才成立；这里两侧都是 2×3）。 */
    @Test
    void roundTripIsIdentity() {
        Vector3d d = new Vector3d(0.4, 0.1, -0.6);
        for (PortalGeometry dst : new PortalGeometry[] {opposed(), sameBasis(), perpendicular(), yaw45()}) {
            Vector3d there = PortalTransform.mapRelativeVelocity(unit(), dst, d);
            Vector3d back = PortalTransform.mapRelativeVelocity(dst, unit(), there);
            assertEquals(0.0, back.distance(d), 1e-9, "往返应回到原速度");
        }
    }

    /** 两侧参考系都静止时，新旧两条路径必须给出同一个结果（保证本函数是严格扩展，不是另一套语义）。 */
    @Test
    void agreesWithLegacyWhenBothFramesAreStatic() {
        Vector3d v = new Vector3d(0.1, 0.2, -0.3);
        for (PortalGeometry dst : new PortalGeometry[] {opposed(), sameBasis(), perpendicular(), yaw45()}) {
            Vector3d legacy = PortalTransform.mapVelocity(unit(), dst, new Vector3d(), v,
                    FrameVelocity.ZERO, FrameVelocity.ZERO);
            Vector3d relative = PortalTransform.mapRelativeVelocity(unit(), dst, v);
            assertEquals(0.0, legacy.distance(relative), 1e-12, "静止门时两条路径必须一致");
        }
    }

    /** 不修改入参（纯函数）：调用后原向量必须原样。 */
    @Test
    void doesNotMutateArgument() {
        Vector3d d = new Vector3d(0.25, -0.5, 0.75);
        Vector3d copy = new Vector3d(d);
        PortalTransform.mapRelativeVelocity(unit(), yaw45(), d);
        assertEquals(0.0, d.distance(copy), 0.0, "入参不应被改动");
    }

    // =========================================== 诊断记录：旧路径（mapVelocity）在真实入参下的输出
    // 以下断言锁定的是"当前行为"，用于证明问题存在、以及证明它<b>随几何变化</b>。
    // 它们不是期望行为——接线修好后这些断言应当被改写/删除。

    /** 旧路径 · 同船 + 面对面几何：碰巧给出 0。这就是问题长期没被发现的原因。 */
    @Test
    void legacyIsAccidentallyCorrectForOpposedPairing() {
        FrameVelocity ship = translating(0, 0, -SHIP);
        Vector3d out = PortalTransform.mapVelocity(unit(), opposed(), new Vector3d(),
                new Vector3d(), ship, ship); // 入参 v 是"相对船"的 0
        assertEquals(0.0, out.length(), 1e-9, "面对面几何下同船场景碰巧正确，实际 " + out);
    }

    /** 旧路径 · 同船 + 同基底几何：给出 2·v_src，世界速度 3 倍船速。 */
    @Test
    void legacyDoublesShipSpeedForSameBasisPairing() {
        FrameVelocity ship = translating(0, 0, -SHIP);
        Vector3d out = PortalTransform.mapVelocity(unit(), sameBasis(), new Vector3d(),
                new Vector3d(), ship, ship);
        // R·(-v) + v = v - R·v = (0,0,-0.5) - (0,0,+0.5) = (0,0,-1.0)
        assertEquals(0.0, out.x(), 1e-9);
        assertEquals(-2 * SHIP, out.z(), 1e-9, "同基底几何下同船场景被弹射成 2 倍船速，实际 " + out);
        // 世界速度 = deltaMovement + 船速 = -1.0 + (-0.5) = -1.5 = 3 倍船速
        assertEquals(-3 * SHIP, out.z() + ship.linear().z(), 1e-9, "世界速度达到 3 倍船速");
    }

    /** 旧路径 · 目标静止 + 面对面几何：给出 -v_src，实体被以船速反向射出。 */
    @Test
    void legacyReversesEjectionOntoStaticDestination() {
        FrameVelocity ship = translating(0, 0, -SHIP);
        Vector3d out = PortalTransform.mapVelocity(unit(), opposed(), new Vector3d(),
                new Vector3d(), ship, FrameVelocity.ZERO);
        // R·(0 - v) + 0 = -v = (0,0,+0.5)：船往 -Z 走，人却朝 +Z 飞
        assertEquals(SHIP, out.length(), 1e-9, "反向射出的模长等于船速（0.5 格/tick = 10 格/秒）");
        assertEquals(+SHIP, out.z(), 1e-9, "方向与船速相反（被反向射出），实际 " + out);
    }

    /** 旧路径 · 目标静止 + 同基底几何：又碰巧给出 +v_src。 */
    @Test
    void legacyIsAccidentallyCorrectForSameBasisStaticDestination() {
        FrameVelocity ship = translating(0, 0, -SHIP);
        Vector3d out = PortalTransform.mapVelocity(unit(), sameBasis(), new Vector3d(),
                new Vector3d(), ship, FrameVelocity.ZERO);
        assertEquals(-SHIP, out.z(), 1e-9, "同基底几何下目标静止碰巧正确，实际 " + out);
    }

    /** 旧路径 · 船朝人开（源静止、目标船 0.5）：输出等于船速，世界速度翻倍 = 被弹射。 */
    @Test
    void legacyCatapultsWhenShipApproaches() {
        FrameVelocity approaching = translating(0, 0, -SHIP);
        Vector3d out = PortalTransform.mapVelocity(unit(), opposed(), new Vector3d(),
                new Vector3d(), FrameVelocity.ZERO, approaching);
        assertEquals(-SHIP, out.z(), 1e-9, "输出被塞进一整个船速，实际 " + out);
        // 世界速度 = deltaMovement + 目标船速 = -0.5 + (-0.5) = -1.0 = 2 倍船速
        assertEquals(-2 * SHIP, out.z() + approaching.linear().z(), 1e-9,
                "世界速度是船速的两倍，人相对甲板以 0.5 格/tick 滑出");
    }
}
