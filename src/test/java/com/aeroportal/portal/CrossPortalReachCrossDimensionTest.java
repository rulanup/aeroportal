package com.aeroportal.portal;

import java.util.List;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 跨维度双段触及校验（{@link CrossPortalReach#evaluate}）的<b>平移不变式</b>——防"坐标混算"。
 *
 * <h2>为什么单靠 {@link CrossPortalReachTest} 不够</h2>
 * <p>那个类在<b>同一帧</b>里摆点（源侧与目标侧共用一套坐标），于是"眼睛到源门面"与
 * "出口门面到目标中心"用哪几个点相减都看不出区别：把 {@code entryPoint} 和 {@code targetCenter}
 * 错配成一段、或者把 {@code eye} 直接与 {@code targetCenter} 相减，在同一帧里都会得到
 * "看起来合理"的数字。真正的跨维度场景里，两侧端点分属<b>两套坐标系</b>（目标维度有自己的
 * 原点），混算会凭空多出百万格量级的偏移，表现为"隔门永远点不动方块"，而所有同帧单测全绿。
 *
 * <h2>四条不变式</h2>
 * <ol>
 *   <li><b>I1</b> {@code entryDistance} 只依赖 {@code (eye, entryPoint)}；</li>
 *   <li><b>I2</b> {@code exitDistance} 只依赖 {@code (exitPoint, targetCenter)}；</li>
 *   <li><b>I3</b> 把<b>远端整帧</b>同时平移任意向量，四个字段逐位不变；</li>
 *   <li><b>I4</b> 用一条真实跨维度形状的用例固定正确读数，并反证"eye - target 混算"
 *       在该场景下会得到 ≥1e6 的读数（即错实现必红）。</li>
 * </ol>
 *
 * <p>断言用<b>位级相等</b>（{@code Double.doubleToLongBits}）而不是 1e-9 容差：不变式要求的是
 * "同一个数"，末位 1ulp 的漂移恰好是"某个坐标被多算了一次"的早期信号，容差会把它抹平。
 * 平移量全部取 {@code 0 / ±1e3 / ±3e7} 这类二进制精确值，且被平移的基点也取精确值
 * （整数或 0.5 的倍数），保证 {@code (a+d)-(b+d)} 在 IEEE754 下<b>精确</b>等于 {@code a-b}——
 * 于是位级相等是可证的强断言，而不是碰运气。
 */
class CrossPortalReachCrossDimensionTest {

    /** 缺省上限：与原版方块交互距离对齐。 */
    private static final double LIMIT = CrossPortalReach.MAX_BLOCK_REACH;

    /**
     * 跨维度两侧坐标原点的量级差（格）。
     *
     * <p>取 1e6 是因为主世界与下界的 8:1 缩放会让"同一个物理位置"在两套坐标里相差百万格以上，
     * 这正是混算坐标时多出来的偏移量级；同时 1e6 是二进制精确值，平移后仍可位级比较。
     */
    private static final double FAR_ORIGIN = 1.0e6;

    /** I3 的平移量：0（对照）、千格级（同维度内的常见偏移）、千万格级（跨维度坐标原点差）。 */
    private static final double[] OFFSETS = {0.0, 1.0e3, -1.0e3, 3.0e7, -3.0e7};

    private static Vector3d v(double x, double y, double z) {
        return new Vector3d(x, y, z);
    }

    /** 把整帧平移 {@code d}（三轴同量平移）：分轴给不同的量会把"平移"变成"缩放"，测到的就不是不变式了。 */
    private static Vector3d shift(Vector3d base, double d) {
        return v(base.x + d, base.y + d, base.z + d);
    }

    /** 位级相等：同一个数，而不是"差得够少"。 */
    private static void assertBitEqual(String what, double expected, double actual) {
        assertEquals(Double.doubleToLongBits(expected), Double.doubleToLongBits(actual),
                what + " 必须逐位相等：expected=" + expected
                        + " (0x" + Long.toHexString(Double.doubleToLongBits(expected)) + ")"
                        + " actual=" + actual
                        + " (0x" + Long.toHexString(Double.doubleToLongBits(actual)) + ")");
    }

    /** 四个字段全部逐位比较：两段距离 + 生效上限 + 判定结果。 */
    private static void assertBudgetBitEqual(String what, CrossPortalReach.Budget expected,
                                             CrossPortalReach.Budget actual) {
        assertBitEqual(what + ".entryDistance", expected.entryDistance(), actual.entryDistance());
        assertBitEqual(what + ".exitDistance", expected.exitDistance(), actual.exitDistance());
        assertBitEqual(what + ".limit", expected.limit(), actual.limit());
        assertEquals(expected.ok(), actual.ok(),
                what + ".ok 必须一致：同样的两段距离 + 同样的上限必然给出同样的判定");
    }

    // ------------------------------------------------------------------ I1：entryDistance 只看眼睛与源门面

    @Test
    void i1EntryDistanceReadsOnlyEyeAndEntry() {
        // 眼睛在源侧门面前 2 格。entryDistance 由 (eye, entryPoint) 唯一决定：
        // 把"远端"（出口点与目标中心）搬到任何地方，这个数都不许动。
        Vector3d eye = v(0, 64, 0);
        Vector3d entry = v(0, 64, 2);

        CrossPortalReach.Budget base = CrossPortalReach.evaluate(eye, entry, v(8, 64, 0.5), v(9.5, 64, 2.0), LIMIT);
        assertBitEqual("基线 entryDistance", 2.0, base.entryDistance());
        assertTrue(base.ok(), "前提：基线是一次合法触及");

        List<Vector3d[]> remoteFrames = List.of(
                // 同帧（对照）
                new Vector3d[]{v(8, 64, 0.5), v(9.5, 64, 2.0)},
                // 目标帧原点偏移百万格：跨维度的真实形状
                new Vector3d[]{v(8 + FAR_ORIGIN, 64, 0.5), v(9.5 + FAR_ORIGIN, 64, 2.0)},
                // 远端在千万格外的角落
                new Vector3d[]{v(-3.0e7, -3.0e7, -3.0e7), v(0, 0, 0)},
                // 远端退化：目标中心坐标是 NaN（姿态过期、维度刚卸载）
                new Vector3d[]{v(Double.NaN, 64, 0), v(Double.NaN, 64, 1)},
                // 远端退化：目标中心是无穷远
                new Vector3d[]{v(8, 64, 0.5), v(Double.POSITIVE_INFINITY, 64, 2.0)});

        for (Vector3d[] remote : remoteFrames) {
            CrossPortalReach.Budget budget = CrossPortalReach.evaluate(eye, entry, remote[0], remote[1], LIMIT);
            assertBitEqual("远端换成 " + remote[0] + " → " + remote[1] + " 之后的 entryDistance",
                    2.0, budget.entryDistance());
        }

        // 唯一例外，且是类注释写明的契约：远端端点**缺失**（null）时 evaluate 在算距离之前
        // 就短路返回 (NaN, NaN, limit, false)，所以 entryDistance 也成了 NaN。
        // 这不是"读了远端坐标"，而是"整笔预算作废"——把缺失当 0 会让坏输入通过校验。
        CrossPortalReach.Budget nullRemote = CrossPortalReach.evaluate(eye, entry, null, v(9.5, 64, 2.0), LIMIT);
        assertTrue(Double.isNaN(nullRemote.entryDistance()),
                "远端缺失时整笔预算作废（两段都报 NaN），这是 CrossPortalReach 类注释写明的契约");
        assertFalse(nullRemote.ok(), "缺失端点不许放行");
    }

    // ------------------------------------------------------------------ I2：exitDistance 只看出口门面与目标

    @Test
    void i2ExitDistanceReadsOnlyExitAndTarget() {
        // 出口点与目标中心都在**目标帧**里：dx=1.5、dz=1.5 → 欧氏 √4.5 ≈ 2.1213。
        Vector3d exit = v(8, 64, 0.5);
        Vector3d target = v(9.5, 64, 2.0);

        CrossPortalReach.Budget base = CrossPortalReach.evaluate(v(0, 64, 0), v(0, 64, 2), exit, target, LIMIT);
        assertEquals(Math.sqrt(4.5), base.exitDistance(), 1e-12, "基线读数应当是 √(1.5²+1.5²)");
        assertTrue(base.ok(), "前提：基线是一次合法触及");
        double expected = base.exitDistance();

        List<Vector3d[]> sourceFrames = List.of(
                // 眼睛贴着源门面（零距离）
                new Vector3d[]{v(0, 64, 2), v(0, 64, 2)},
                // 眼睛退回源维度百万格外
                new Vector3d[]{v(-FAR_ORIGIN, 64, 0), v(0, 64, 2)},
                // 眼睛在源维度千万格外
                new Vector3d[]{v(3.0e7, 64, 0), v(3.0e7, 64, 2)},
                // 眼睛坐标是 NaN
                new Vector3d[]{v(Double.NaN, 64, 0), v(0, 64, 2)},
                // 源门面命中点是无穷远
                new Vector3d[]{v(0, 64, 0), v(Double.POSITIVE_INFINITY, 64, 2)});

        for (Vector3d[] source : sourceFrames) {
            CrossPortalReach.Budget budget = CrossPortalReach.evaluate(source[0], source[1], exit, target, LIMIT);
            assertBitEqual("眼睛/源门面换成 " + source[0] + " → " + source[1] + " 之后的 exitDistance",
                    expected, budget.exitDistance());
        }

        // 同样的例外：源侧端点缺失 → 整笔预算作废（两段都是 NaN）。
        CrossPortalReach.Budget nullSource = CrossPortalReach.evaluate(v(0, 64, 0), null, exit, target, LIMIT);
        assertTrue(Double.isNaN(nullSource.exitDistance()), "源门面缺失时整笔预算作废");
        assertFalse(nullSource.ok());
    }

    // ------------------------------------------------------------------ I3：远端整帧平移不变

    @Test
    void i3TranslatingBothRemoteEndpointsByTheSameVectorIsInvisible() {
        // 同一次伸手，只把"远端那两帧坐标"整体平移 d：d 是目标维度原点的位置。
        // 物理上这是同一次交互，四个字段必须逐位相同——任何"用了绝对坐标"的实现都会在
        // d=3e7 处暴露出末位漂移或直接翻成 false。
        Vector3d eye = v(0, 64, 0);
        Vector3d entry = v(0, 64, 2);
        Vector3d exit = v(8, 64, 0.5);
        Vector3d target = v(9.5, 64, 2.0);

        CrossPortalReach.Budget base = CrossPortalReach.evaluate(eye, entry, exit, target, LIMIT);
        assertTrue(base.ok(), "前提：基线必须合法，否则「平移后仍合法」是空断言");
        assertBitEqual("基线 entryDistance", 2.0, base.entryDistance());
        assertEquals(Math.sqrt(4.5), base.exitDistance(), 1e-12);

        for (double d : OFFSETS) {
            CrossPortalReach.Budget shifted = CrossPortalReach.evaluate(
                    eye, entry, shift(exit, d), shift(target, d), LIMIT);
            assertBudgetBitEqual("远端整帧平移 d=" + d, base, shifted);
        }
    }

    @Test
    void i3TranslatingAlongASingleAxisIsAlsoInvisible() {
        // 上面是"三轴同量"平移；真实场景里两套坐标系常常只差一个轴（例如只有 X 轴缩放/偏移）。
        // 分轴平移必须同样精确——否则"平移不变"只对角向量成立，等于没测。
        Vector3d eye = v(0, 64, 0);
        Vector3d entry = v(0, 64, 2);
        Vector3d exit = v(8, 64, 0.5);
        Vector3d target = v(9.5, 64, 2.0);
        CrossPortalReach.Budget base = CrossPortalReach.evaluate(eye, entry, exit, target, LIMIT);
        assertTrue(base.ok(), "前提：基线必须合法");

        for (double d : OFFSETS) {
            // 仅 X
            CrossPortalReach.Budget alongX = CrossPortalReach.evaluate(eye, entry,
                    v(exit.x + d, exit.y, exit.z), v(target.x + d, target.y, target.z), LIMIT);
            assertBudgetBitEqual("远端仅 X 平移 d=" + d, base, alongX);

            // 仅 Y
            CrossPortalReach.Budget alongY = CrossPortalReach.evaluate(eye, entry,
                    v(exit.x, exit.y + d, exit.z), v(target.x, target.y + d, target.z), LIMIT);
            assertBudgetBitEqual("远端仅 Y 平移 d=" + d, base, alongY);

            // 仅 Z
            CrossPortalReach.Budget alongZ = CrossPortalReach.evaluate(eye, entry,
                    v(exit.x, exit.y, exit.z + d), v(target.x, target.y, target.z + d), LIMIT);
            assertBudgetBitEqual("远端仅 Z 平移 d=" + d, base, alongZ);
        }
    }

    // ------------------------------------------------------------------ I4：真实跨维度场景固定正确读数

    @Test
    void i4ARealCrossDimensionCrossingUsesTheTwoPerSegmentDistances() {
        // 真实跨维度形状：眼睛在源侧门面前 2 格；出口门面与目标方块都落在**目标维度**自己的
        // 坐标系里（下面的数字是目标帧坐标）。正确实现只做两次同帧距离：
        //   眼睛 → 源门面命中点 = 2.0
        //   出口门面 → 目标方块中心 = 1.5
        // 合计 3.5 ≤ 4.5 → 放行。
        CrossPortalReach.Budget budget = CrossPortalReach.evaluate(
                v(0, 65, 0), v(0, 65, 2), v(0, 65, 0), v(0, 65, 1.5), 4.5);

        assertTrue(budget.ok(), "两段 2.0 + 1.5 = 3.5 ≤ 4.5，跨维度伸手必须放行");
        assertBitEqual("entryDistance", 2.0, budget.entryDistance());
        assertBitEqual("exitDistance", 1.5, budget.exitDistance());
        assertBitEqual("total", 3.5, budget.total());
        assertBitEqual("limit", 4.5, budget.limit());

        // 本用例两帧原点恰好重合（exit 与 eye 都是 (0,65,0)），所以"eye - target 混算"在这里
        // 只得到 1.5，看不出错。它钉的是**正确读数**；区分能力在下面那条百万格偏移的用例里。
        assertBitEqual("本用例中 eye 与 target 的混算读数", 1.5, v(0, 65, 0).distance(v(0, 65, 1.5)));
    }

    @Test
    void i4AMixedFrameComparisonWouldBeOffByAMillionBlocks() {
        // 目标帧原点与源帧相距 FAR_ORIGIN。物理形状与上一条完全相同，只是目标帧坐标整体平移——
        // 这正是"两个维度各有自己的坐标原点"的最小可判别模型。
        Vector3d eye = v(0, 65, 0);
        Vector3d entry = v(0, 65, 2);
        Vector3d exit = v(FAR_ORIGIN, 65, 0);
        Vector3d target = v(FAR_ORIGIN, 65, 1.5);

        CrossPortalReach.Budget budget = CrossPortalReach.evaluate(eye, entry, exit, target, 4.5);
        assertTrue(budget.ok(), "两段真实距离仍是 2.0 + 1.5 = 3.5 ≤ 4.5，必须放行");
        assertBitEqual("entryDistance", 2.0, budget.entryDistance());
        assertBitEqual("exitDistance", 1.5, budget.exitDistance());
        assertBitEqual("total", 3.5, budget.total());

        // 反证：错误实现（把源帧的眼睛直接与目标帧的目标中心相减）在这里会得到 ≥1e6 的读数，
        // 被同一条 4.5 上限判死 → 实机表现就是"隔门永远点不动方块"。
        double mixed = eye.distance(target);
        assertTrue(mixed >= 1.0e6,
                "前提：混算坐标在这个场景里必须产生 ≥1e6 的读数，否则本用例区分不出对错；实际=" + mixed);
        assertTrue(mixed > budget.limit(),
                "混算读数 " + mixed + " 远超上限 " + budget.limit() + "，任何混算实现都会把这次合法交互判死");
    }

    // ------------------------------------------------------------------ 两段之和的判定在远端帧里同样成立

    @Test
    void aSumBeyondTheLimitIsRejectedEvenWhenBothSegmentsAreLegal() {
        // 3.0 + 2.0 = 5.0 > 4.5：单段都合法、合计超限。跨维度平移不得改变这个判定。
        CrossPortalReach.Budget local = CrossPortalReach.evaluate(
                v(0, 65, 0), v(0, 65, 3), v(8, 65, 0.5), v(8, 65, 2.5), 4.5);
        CrossPortalReach.Budget remote = CrossPortalReach.evaluate(
                v(0, 65, 0), v(0, 65, 3),
                v(8 + FAR_ORIGIN, 65, 0.5), v(8 + FAR_ORIGIN, 65, 2.5), 4.5);

        for (CrossPortalReach.Budget budget : List.of(local, remote)) {
            assertBitEqual("entryDistance", 3.0, budget.entryDistance());
            assertBitEqual("exitDistance", 2.0, budget.exitDistance());
            assertTrue(budget.entryDistance() <= budget.limit() && budget.exitDistance() <= budget.limit(),
                    "前提：两段各自都在上限内，否则这条用例退化成「单段越界」，测不到合计判定");
            assertFalse(budget.ok(), "合计 5.0 > 4.5，必须拒绝（本地与跨维度都一致）");
        }
        assertBudgetBitEqual("远端整帧平移 1e6 前后", local, remote);
    }

    @Test
    void aSumExactlyAtTheLimitIsStillAllowedInTheRemoteFrame() {
        // 2.0 + 2.5 = 4.5 == 上限。判定是 <=：恰好等于上限必须放行。
        // 跨维度链路里若有任何一处把 <= 写成 <（例如在远端帧里重算后夹取），
        // 玩家就会遇到"贴着 4.5 格的那一格方块点不动"。
        CrossPortalReach.Budget budget = CrossPortalReach.evaluate(
                v(0, 65, 0), v(0, 65, 2),
                v(8 + FAR_ORIGIN, 65, 0.5), v(8 + FAR_ORIGIN, 65, 3.0), 4.5);

        assertBitEqual("entryDistance", 2.0, budget.entryDistance());
        assertBitEqual("exitDistance", 2.5, budget.exitDistance());
        assertBitEqual("total", 4.5, budget.total());
        assertTrue(budget.ok(), "合计恰好 == 上限必须放行（<= 语义），远端帧里同样如此");
    }
}

/**
 * {@code limit} 为 {@code NaN} 时的契约。
 *
 * <p><b>与任务书的差异（如实记录，未按任务书放宽也未按其断言）</b>：任务书要求
 * "limit 为 NaN → {@code ok()==false}"，但当前实现
 * （{@link CrossPortalReach#clampLimit}）把 NaN 当成"配置写错"并<b>退回原版 4.5 格</b>，
 * 且 {@link CrossPortalReachTest#aNaNLimitFallsBackInsteadOfRejectingEverything} 已经钉着
 * 同一个契约（NaN 上限 + 合法两段距离 → ok==true）。两者不可能同时成立：
 * NaN 若直接参与比较，所有 {@code <=} 都为 false，交互会整体失效。
 *
 * <p>所以本类钉住<b>现状</b>，并把"若改成拒绝"必须一并满足的两条写清：
 * ① 不能把 NaN 当成 0 距离或无穷大（那会变成防作弊缺口）；
 * ② 退回值只能是 {@link CrossPortalReach#MAX_BLOCK_REACH}，不能放宽到
 * {@link CrossPortalReach#MAX_LIMIT}。父代理若裁定改契约，只需替换本类，
 * {@link CrossPortalReachCrossDimensionTest} 不用动。
 */
class CrossPortalReachNaNLimitContractTest {

    private static Vector3d v(double x, double y, double z) {
        return new Vector3d(x, y, z);
    }

    @Test
    void aNaNLimitFallsBackToTheVanillaReachSoInRangeCrossingsStillPass() {
        // 目标帧原点偏移百万格——NaN 上限的兜底不该与"哪一帧"有关。
        CrossPortalReach.Budget budget = CrossPortalReach.evaluate(
                v(0, 65, 0), v(0, 65, 2), v(1.0e6, 65, 0), v(1.0e6, 65, 1), Double.NaN);

        assertEquals(CrossPortalReach.MAX_BLOCK_REACH, budget.limit(), 0.0,
                "NaN 上限退回原版 4.5，而不是夹到 0.5（交互整体失效）或 8.0（放宽）");
        assertTrue(budget.ok(), "退回 4.5 后 2.0 + 1.0 = 3.0 必须放行（既有契约，不是本次放宽）");
        assertFalse(Double.isNaN(budget.limit()), "生效上限必须是有限值，否则日志里读不出真正用的是什么");
    }

    @Test
    void aNaNLimitNeverWidensTheBudget() {
        // 反证"NaN 不能被当成无上限"：把第一段推到 4.5 之外，NaN 上限必须拒绝。
        CrossPortalReach.Budget tooLong = CrossPortalReach.evaluate(
                v(0, 65, 0), v(0, 65, 5), v(1.0e6, 65, 0), v(1.0e6, 65, 1), Double.NaN);

        assertTrue(tooLong.entryDistance() > tooLong.limit(), "前提：第一段 5.0 确实超过兜底上限");
        assertFalse(tooLong.ok(), "NaN 上限退回 4.5，第一段 5.0 超限必须拒绝");
        assertTrue(tooLong.limit() <= CrossPortalReach.MAX_LIMIT, "兜底值不得超过全局上界 8.0");
    }
}
