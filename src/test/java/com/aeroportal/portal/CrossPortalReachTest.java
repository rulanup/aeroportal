package com.aeroportal.portal;

import com.aeroportal.AeroPortals;
import java.util.List;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 穿门触及预算（{@link CrossPortalReach}）的<b>双段距离</b>判定。
 *
 * <p>这类判定写错<b>不会崩</b>，只会让"隔门挖方块"变成两种隐性故障：判宽了是防作弊缺口
 * （客户端报一个假目标，服务端照单全收），判严了是玩家"明明就在门边却点不动方块"。
 * 两者都只在实机里表现为"这功能有时候不好使"，所以全部钉在纯函数上。
 *
 * <p>本类只覆盖两段距离的结算与上限夹取；"无效/已拆除门"的拒绝语义在同文件的
 * {@link CrossPortalReachInvalidGateTest} 里。
 */
class CrossPortalReachTest {

    /** 缺省上限：与原版方块交互距离对齐，避免"同一个方块隔门就能挖更远"。 */
    private static final double LIMIT = CrossPortalReach.MAX_BLOCK_REACH;

    private static Vector3d v(double x, double y, double z) {
        return new Vector3d(x, y, z);
    }

    /**
     * 把两段距离摆成两条正交轴：eye→entry 沿 +X，exit→target 沿 +Z。
     *
     * <p>单轴摆放让 {@code d1}/{@code d2} 与坐标一一对应，用例里写的数字就是被测距离，
     * 不会出现"我以为摆了 3 格其实是 3.16 格"的错位。
     */
    private static CrossPortalReach.Budget eval(double d1, double d2, double limit) {
        return CrossPortalReach.evaluate(v(0, 0, 0), v(d1, 0, 0), v(0, 0, 0), v(0, 0, d2), limit);
    }

    // ------------------------------------------------------------------ 合法路径

    @Test
    void aCrossingInsideBothSegmentsIsAllowed() {
        // 基线：d1=2、d2=1、合计 3，全都远在上限内。任何"加严防作弊"的改动都不许把正常伸手判死。
        CrossPortalReach.Budget budget = CrossPortalReach.evaluate(
                v(0, 0, 0), v(0, 0, 2), v(10, 0, 0), v(10, 0, 1), LIMIT);
        assertEquals(2.0, budget.entryDistance(), 1e-12);
        assertEquals(1.0, budget.exitDistance(), 1e-12);
        assertEquals(3.0, budget.total(), 1e-12);
        assertEquals(LIMIT, budget.limit(), 1e-12);
        assertTrue(budget.ok(), "d1=2、d2=1 合计 3 < 4.5，必须放行");
    }

    @Test
    void aZeroLengthCrossingIsAllowed() {
        // 贴面点击：眼睛正好在门面命中点上，目标方块中心正好是出口点。这是合法的零距离交互，
        // 不能被防作弊逻辑误伤——把 0 当"非法输入"会让站在门框里点方块永远失效。
        CrossPortalReach.Budget budget = CrossPortalReach.evaluate(
                v(1, 64, 0), v(1, 64, 0), v(10, 64, 0), v(10, 64, 0), LIMIT);
        assertEquals(0.0, budget.total(), 0.0);
        assertTrue(budget.ok(), "零距离是贴面点击，不是作弊");
    }

    // ------------------------------------------------------------------ 双段之和（防作弊核心）

    @Test
    void bothSegmentsLegalButTheirSumIsNotIsRejected() {
        // 防作弊核心：d1=3.0、d2=2.0 各自都 <= 4.5，但合计 5.0 > 4.5。
        // 只卡单段的实现会在这里放行"贴着门伸手 + 过门再伸 2 格"的绕行，
        // 而玩家真正感受到的"手臂长度"是两段之和。
        CrossPortalReach.Budget budget = eval(3.0, 2.0, LIMIT);
        assertEquals(3.0, budget.entryDistance(), 1e-12);
        assertEquals(2.0, budget.exitDistance(), 1e-12);
        assertEquals(5.0, budget.total(), 1e-12);
        assertTrue(budget.entryDistance() <= LIMIT && budget.exitDistance() <= LIMIT,
                "前提：两段各自都在上限内，否则这条用例就退化成「单段越界」，测不到合计判定");
        assertFalse(budget.ok(), "单段合法但合计 5.0 > 4.5，必须拒绝");
    }

    @Test
    void aSingleSegmentBeyondTheLimitIsRejected() {
        // d1=5.0 意味着手已经伸出门框 5 格（玩家自己都够不到）。注意：距离非负时
        // "d1 > 上限"必然蕴含"d1+d2 > 上限"，所以这条用例同时被合计判定拦住——
        // 想单独证明单段分支有效需要负距离，而 distance() 不会返回负值。
        CrossPortalReach.Budget budget = eval(5.0, 0.1, LIMIT);
        assertEquals(5.0, budget.entryDistance(), 1e-12);
        assertEquals(0.1, budget.exitDistance(), 1e-12);
        assertFalse(budget.ok(), "第一段 5.0 已经超过 4.5");
    }

    @Test
    void aSumExactlyAtTheLimitIsAllowed() {
        // 判定用的是 <=：合计恰好等于上限必须放行，否则 4.5 的手臂长度永远差最后一点点，
        // 表现为"贴着 4.5 格的那一格方块点不到"。
        CrossPortalReach.Budget budget = eval(2.25, 2.25, LIMIT);
        assertEquals(4.5, budget.total(), 0.0, "2.25 与 4.5 都是二进制精确值，这里不需要容差");
        assertTrue(budget.ok(), "合计恰好 == 上限必须放行（<= 语义）");
    }

    @Test
    void aSumJustOverTheLimitIsRejected() {
        // 越过上限哪怕 0.0001 也必须拒绝，否则"<= 边界"就形同虚设。
        CrossPortalReach.Budget budget = eval(2.25, 2.2501, LIMIT);
        assertTrue(budget.total() > LIMIT, "前提：合计确实超过上限");
        assertFalse(budget.ok(), "合计超过上限一点点也必须拒绝");
    }

    @Test
    void reachUsesEuclideanDistanceNotPerAxisDelta() {
        // eye=(0,0,0) → entry=(3,4,0)：欧氏 5.0，但分轴最大只有 4.0。
        // 用"分轴差值"实现的话这一段只有 4.0（<= 4.5），斜向 5 格伸手会被放行。
        CrossPortalReach.Budget budget = CrossPortalReach.evaluate(
                v(0, 0, 0), v(3, 4, 0), v(0, 0, 0), v(0, 0, 0), LIMIT);
        assertEquals(5.0, budget.entryDistance(), 1e-12);
        assertFalse(budget.ok(), "3-4-5 斜向 5.0 格必须按欧氏距离拒绝");
    }

    // ------------------------------------------------------------------ 上限夹取

    @Test
    void clampLimitKeepsTheConfiguredLimitInsideItsBounds() {
        // 上限来自配置/属性，写错一个数量级（45 或 0.05）不该让交互整个失效或变成"隔墙取物"。
        assertEquals(0.5, CrossPortalReach.clampLimit(0.0), 0.0, "0 会被抬到下界 0.5");
        assertEquals(0.5, CrossPortalReach.clampLimit(-1.0), 0.0, "负数同样抬到下界");
        assertEquals(8.0, CrossPortalReach.clampLimit(100.0), 0.0, "过大值压到上界 8.0");
        assertEquals(8.0, CrossPortalReach.clampLimit(Double.POSITIVE_INFINITY), 0.0,
                "+Inf 夹到上界，而不是原样返回让所有距离都合法");
        assertEquals(0.5, CrossPortalReach.clampLimit(Double.NEGATIVE_INFINITY), 0.0);
        assertEquals(4.5, CrossPortalReach.clampLimit(4.5), 0.0, "区间内的值必须原样返回");
        assertEquals(CrossPortalReach.MIN_LIMIT, CrossPortalReach.clampLimit(CrossPortalReach.MIN_LIMIT), 0.0);
        assertEquals(CrossPortalReach.MAX_LIMIT, CrossPortalReach.clampLimit(CrossPortalReach.MAX_LIMIT), 0.0);
    }

    @Test
    void clampLimitFallsBackToTheVanillaReachForNaN() {
        // NaN 无法比较（min/max 都返回 NaN），必须显式兜底；退回原版 4.5 是唯一
        // "不比原版更宽"的中性取值——夹到 0.5 会让交互整体失效，夹到 8.0 是放宽。
        assertEquals(CrossPortalReach.MAX_BLOCK_REACH, CrossPortalReach.clampLimit(Double.NaN), 0.0);
    }

    @Test
    void theBudgetReportsTheClampedLimitNotTheRequestedOne() {
        // Budget.limit 是日志与调参的唯一读数：报原始请求值会让"配了 100 却只走 8"无从查起。
        CrossPortalReach.Budget budget = eval(1.0, 1.0, 100.0);
        assertEquals(CrossPortalReach.MAX_LIMIT, budget.limit(), 0.0);
        assertTrue(budget.ok());
    }

    @Test
    void aNaNLimitFallsBackInsteadOfRejectingEverything() {
        // 若 clamp 缺失，NaN 会让所有 <= 比较为 false，交互整体失效：
        // 配置手滑一次就变成"隔门点不动任何方块"，而且没有任何日志线索。
        CrossPortalReach.Budget budget = eval(2.0, 1.0, Double.NaN);
        assertEquals(CrossPortalReach.MAX_BLOCK_REACH, budget.limit(), 0.0);
        assertTrue(budget.ok(), "NaN 上限退回 4.5 后，d1+d2=3 必须仍然放行");
    }

    @Test
    void aTinyConfiguredLimitStillAllowsPointBlankInteraction() {
        // 配置成 0（或负）时上限被抬到 0.5：贴面点击仍要能用，
        // 否则"手滑写个 0"就把整个跨门交互关掉了，而玩家只会看到"点了没反应"。
        CrossPortalReach.Budget budget = eval(0.2, 0.2, 0.0);
        assertEquals(CrossPortalReach.MIN_LIMIT, budget.limit(), 0.0);
        assertTrue(budget.ok(), "上限被抬到 0.5，合计 0.4 的贴面点击仍要放行");
    }

    // ------------------------------------------------------------------ 非法输入

    @Test
    void aNaNEndpointIsRejectedAndKeepsTheNonFiniteTotal() {
        // 把非法输入当成 0 距离是唯一能绕过触及上限的路径，所以 NaN 必须一路带到
        // total()（非有限）并让 ok=false，而不是被"净化"成 0。
        CrossPortalReach.Budget fromEye = CrossPortalReach.evaluate(
                v(Double.NaN, 0, 0), v(0, 0, 2), v(10, 0, 0), v(10, 0, 1), LIMIT);
        assertFalse(fromEye.ok(), "眼睛坐标含 NaN 时不能当成 0 距离放行");
        assertFalse(Double.isFinite(fromEye.total()), "NaN 必须保留在 total() 里，不能被吞掉");

        CrossPortalReach.Budget fromEntry = CrossPortalReach.evaluate(
                v(0, 0, 0), v(Double.NaN, 0, 2), v(10, 0, 0), v(10, 0, 1), LIMIT);
        assertFalse(fromEntry.ok());
        assertFalse(Double.isFinite(fromEntry.total()));

        // 出口侧同样不能漏：NaN 只出现在 exit 上时 d1 是有限值，
        // 只校验 entryDistance 的实现会把这一路放过去。
        CrossPortalReach.Budget fromExit = CrossPortalReach.evaluate(
                v(0, 0, 0), v(0, 0, 2), v(Double.NaN, 0, 0), v(10, 0, 1), LIMIT);
        assertFalse(fromExit.ok());
        assertFalse(Double.isFinite(fromExit.total()));
    }

    @Test
    void aMissingEndpointIsRejectedWithoutThrowing() {
        // 门被拆掉、维度刚卸载、姿态查不到时，handler 拿到的端点可能就是 null：
        // 抛 NPE 会让整条包处理链崩掉，静默放行则是防作弊缺口。要求是"拒绝且不抛"。
        Vector3d eye = v(0, 0, 0);
        Vector3d entry = v(0, 0, 2);
        Vector3d exit = v(10, 0, 0);
        Vector3d target = v(10, 0, 1);
        List<CrossPortalReach.Budget> budgets = List.of(
                CrossPortalReach.evaluate(null, entry, exit, target, LIMIT),
                CrossPortalReach.evaluate(eye, null, exit, target, LIMIT),
                CrossPortalReach.evaluate(eye, entry, null, target, LIMIT),
                CrossPortalReach.evaluate(eye, entry, exit, null, LIMIT));
        for (CrossPortalReach.Budget budget : budgets) {
            assertFalse(budget.ok(), "缺任一端点都不能放行");
            assertFalse(Double.isFinite(budget.total()), "缺失端点不能被当成 0 距离");
            assertEquals(LIMIT, budget.limit(), 0.0, "缺端点时上限仍要报出真正生效的值，便于日志排查");
        }
    }

    @Test
    void anInfiniteDistanceIsRejected() {
        // 1e300 的平方溢出成 Infinity：这一路的距离是 Inf 而不是 NaN，
        // 只判 isNaN 的实现会漏掉它，所以必须用 isFinite。
        CrossPortalReach.Budget budget = CrossPortalReach.evaluate(
                v(1e300, 0, 0), v(-1e300, 0, 0), v(0, 0, 0), v(0, 0, 0), LIMIT);
        assertEquals(Double.POSITIVE_INFINITY, budget.entryDistance(), 0.0);
        assertFalse(budget.ok(), "无穷远不是「合法距离」，必须拒绝");
        assertFalse(Double.isFinite(budget.total()));
    }

    // ------------------------------------------------------------------ total() 语义

    @Test
    void totalIsExactlyTheSumOfBothSegments() {
        // total() 只供日志与调参：它必须等于两段之和，不能偷偷夹紧、加权或把上限掺进来。
        CrossPortalReach.Budget budget = eval(1.5, 2.0, LIMIT);
        assertEquals(budget.entryDistance() + budget.exitDistance(), budget.total(), 1e-12);
        assertEquals(3.5, budget.total(), 1e-12);
        assertTrue(budget.ok());
    }
}

/**
 * 「无效/已拆除门」在触及判定上的拒绝语义。
 *
 * <p>与 {@link CrossPortalReachTest} 分开：那个类测的是"距离算得对不对"，这个类测的是
 * "门的记录已经没了的时候，判定不能因为输入退化而放行"。服务端 handler 的链路是
 * 先 {@code AeroPortals.links()} 再取门端点，任一步为空都必须短路。
 */
class CrossPortalReachInvalidGateTest {

    private static Vector3d v(double x, double y, double z) {
        return new Vector3d(x, y, z);
    }

    @Test
    void theLinkManagerIsAbsentUntilTheServerStarts() {
        // PortalLinkManager 只在 AeroPortals#onServerStarted 里创建，而纯单测 JVM 里
        // 没有服务器启动事件 → links() 必须是 null。这条断言钉的是服务端 handler 的
        // 判空义务：任何在 links() 为 null 时直接解引用（.all()/.get()）的交互处理路径
        // 都会以 NPE 结束，而"门刚被拆掉 / 维度刚卸载"正是最容易踩到它的时机。
        assertNull(AeroPortals.links(),
                "单测环境没有服务器启动事件，门列表必须是 null；handler 必须先判空再解引用");
    }

    @Test
    void aRemovedDoorThatLeavesNullEndpointsNeverPasses() {
        // 门被拆掉后，记录已删、姿态也查不到，handler 最可能拿到"两端都为空"的退化输入。
        // 要求：不抛异常、不把空端点当 0 距离、ok 必须是 false。
        CrossPortalReach.Budget bothNull = CrossPortalReach.evaluate(v(0, 0, 0), null, null, v(0, 0, 1), 4.5);
        assertFalse(bothNull.ok(), "两端都空时必须拒绝");
        assertFalse(Double.isFinite(bothNull.total()), "空端点不能被当成 0 距离");

        // 对照：端点齐全但姿态是 NaN（子层级姿态过期、世界刚卸载）同样不能放行。
        CrossPortalReach.Budget stale = CrossPortalReach.evaluate(
                v(0, 0, 0), v(0, 0, 2), v(Double.NaN, 0, 0), v(Double.NaN, 0, 1), 4.5);
        assertFalse(stale.ok(), "姿态 NaN 时不许放行");
        assertFalse(Double.isFinite(stale.total()));
    }
}
