package com.aeroportal.teleport;

import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalTransform;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 客户端预测穿门的准入判定真值表。
 *
 * <p>为什么把这条规则抽成纯函数并单独测：真正的传送路径需要 {@code ServerLevel} /
 * {@code ServerPlayer}，纯 JUnit 造不出来；而"什么样的上报可以接受"是这条链路唯一的
 * 安全边界——放宽一格，客户端就能凭一个包把自己送到任意位置。
 */
class PortalPredictionGateTest {

    @Test
    void acceptsAPlainSameDimensionCrossing() {
        assertTrue(PortalTeleportService.shouldAcceptPrediction(true, 0.5, 0.1, false));
        // 边界值本身应当通过：延迟 16 格、贴面 2 格
        assertTrue(PortalTeleportService.shouldAcceptPrediction(true, 16.0, 2.0, false));
    }

    @Test
    void rejectsCrossDimensionPredictions() {
        // 跨维度客户端没有目标 ClientLevel，无从预测；这条路径必须走服务端权威
        assertFalse(PortalTeleportService.shouldAcceptPrediction(false, 0.5, 0.1, false));
    }

    @Test
    void rejectsWhileOnCooldown() {
        // 冷却期内重复上报会让玩家在两扇门之间来回闪
        assertFalse(PortalTeleportService.shouldAcceptPrediction(true, 0.5, 0.1, true));
    }

    @Test
    void rejectsWhenTheReportedSourceIsTooFarFromThePlayer() {
        // 超过 16 格说明上报的源点与玩家实际位置对不上（伪造或严重不同步）
        assertFalse(PortalTeleportService.shouldAcceptPrediction(true, 16.001, 0.1, false));
    }

    @Test
    void rejectsWhenTheReportedSourceIsNotNearThePortalPlane() {
        // 穿门那一刻脚位必然贴着平面；离平面太远说明它不是"刚穿过去"
        assertFalse(PortalTeleportService.shouldAcceptPrediction(true, 0.5, 2.001, false));
    }

    @Test
    void rejectsNonFiniteInput() {
        // NaN 会让所有比较都返回 false，若这里放行就等于绕过全部距离校验
        assertFalse(PortalTeleportService.shouldAcceptPrediction(true, Double.NaN, 0.1, false));
        assertFalse(PortalTeleportService.shouldAcceptPrediction(true, 0.5, Double.POSITIVE_INFINITY, false));
    }

    @Test
    void rejectsPredictionOutsideStrictApertureBounds() {
        assertFalse(PortalTeleportService.shouldAcceptPrediction(true, 0.5, 0.1, false, false));
        assertTrue(PortalTeleportService.shouldAcceptPrediction(true, 0.5, 0.1, true, false));
    }

    @Test
    void acceptsHighSpeedPredictionWhenTheClientAlreadyReachedTheExit() {
        // 门对相距 64 格：客户端先预测到 B，服务端此时看到的玩家位置可能已经在出口附近。
        assertTrue(PortalTeleportService.shouldAcceptPrediction(true, 64.0, 0.4, true, false, 0.5),
                "已在预期出口附近的预测必须被接受，否则会橡皮筋拉回门 A 后方");
        // 源点仍必须贴着门面：离门面太远一律拒绝
        assertFalse(PortalTeleportService.shouldAcceptPrediction(true, 64.0, 2.5, true, false, 0.5));
        // 既不在源点、也不在出口：仍拒绝（保留原有防伪造边界）
        assertFalse(PortalTeleportService.shouldAcceptPrediction(true, 64.0, 0.4, true, false, 64.0));
        // 还贴着源点：照旧接受
        assertTrue(PortalTeleportService.shouldAcceptPrediction(true, 2.0, 0.4, true, false, 64.0));
        // 冷却/跨维度仍一票否决
        assertFalse(PortalTeleportService.shouldAcceptPrediction(true, 64.0, 0.4, true, true, 0.5));
        assertFalse(PortalTeleportService.shouldAcceptPrediction(false, 64.0, 0.4, true, false, 0.5));
    }

    @Test
    void onlyAdjacentServerSamplesMayUseThePreviousFramePose() {
        // 动态门姿态按 tick 更新；位置样本若跳过一 tick，不能与上一帧姿态配对。
        assertTrue(PortalTeleportService.isSampleContinuous(10L, 11L));
        assertFalse(PortalTeleportService.isSampleContinuous(10L, 12L));
        assertFalse(PortalTeleportService.isSampleContinuous(12L, 10L));
    }

    @Test
    void onlyEligiblePlayersUseThePredictionHandshake() {
        assertTrue(PortalTeleportService.isPredictionEligible(true, false, false, false));
        assertFalse(PortalTeleportService.isPredictionEligible(true, true, false, false),
                "passengers never send local prediction and must retain authoritative teleport");
        assertFalse(PortalTeleportService.isPredictionEligible(true, false, true, false));
        assertFalse(PortalTeleportService.isPredictionEligible(true, false, false, true));
        assertFalse(PortalTeleportService.isPredictionEligible(false, false, false, false));
    }

    @Test
    void softTeleportOnlyForPredictedSameDimensionPlayers() {
        // 客户端已预测到同一落点 → 只对齐服务端状态，不下发位置重置包（避免过门卡顿）
        assertTrue(PortalTeleportService.shouldUseSoftTeleport(true, true, true));
        // 服务端权威路径（没有客户端预测）仍必须下发位置包，否则客户端不会动
        assertFalse(PortalTeleportService.shouldUseSoftTeleport(false, true, true));
        // 跨维度必须走 changeDimension，不能静默落位
        assertFalse(PortalTeleportService.shouldUseSoftTeleport(true, false, true));
        // 非玩家实体没有"客户端预测"这回事
        assertFalse(PortalTeleportService.shouldUseSoftTeleport(true, true, false));
    }

    @Test
    void mappedPreviousPositionKeepsTheSameInterpolationDelta() {
        PortalGeometry src = new PortalGeometry(new Vector3d(0, 64, 0),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        PortalGeometry dst = new PortalGeometry(new Vector3d(64, 64, 0),
                new Vector3d(-1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        Vector3d previous = new Vector3d(1.0, 65.0, 0.4);
        Vector3d current = new Vector3d(1.0, 65.0, -0.2);

        Vector3d mappedPrevious = PortalTransform.mapPosition(src, dst, previous);
        Vector3d mappedCurrent = PortalTransform.mapPosition(src, dst, current);

        // 门变换是刚体变换：映射后"上一 tick 位置 → 本 tick 位置"的位移模长必须与过门前一致。
        // 静默落位正是靠这一点保持插值增量连续，不会出现横跨两扇门的长拖影。
        assertEquals(previous.distance(current), mappedPrevious.distance(mappedCurrent), 1e-9,
                "映射后的插值增量必须与过门前同幅");
        assertTrue(mappedPrevious.distance(mappedCurrent) > 0.0);
    }

    @Test
    void cooldownAndExitHysteresisAreIndependentTeleportLocks() {
        assertTrue(PortalTeleportService.shouldDeferReturnSweep(true, false),
                "a real return crossing during cooldown-only lock must be retained");
        assertTrue(PortalTeleportService.shouldDeferReturnSweep(false, true),
                "a real return crossing during exit-distance hysteresis must be retained");
        assertFalse(PortalTeleportService.shouldDeferReturnSweep(false, false),
                "when no teleport lock blocks execution the sweep should execute immediately");
    }

    @Test
    void continuousStepLimitCoversCreativeFlight() {
        // 创造模式疾跑飞行（含速度药水）实测 1.1~4.5 格/tick；上限必须留足余量，
        // 否则一步跨过门面会被当成 /tp 跳变而丢弃跨面判定。
        assertTrue(PortalTeleportService.MAX_CONTINUOUS_STEP >= 8.0,
                "单 tick 连续位移上限过小，高速飞行会被误判为瞬移：" + PortalTeleportService.MAX_CONTINUOUS_STEP);
    }

    @Test
    void planeSampleKeepsTheLastOffPlaneSideSoTheFollowingCrossingIsNotLost() {
        // 恰好压在门平面上的一 tick 不是跨越（PortalCrossingDetector 用 d0*d1 >= 0 拒绝），
        // 但它也**不能**被存成新样本：那样下一 tick 的 d0 仍是 0，跨面事件被永久吞掉，
        // 实体看起来径直穿过了门却没有任何反应。所以要保留上一个非零侧位置、只刷新 tick。
        assertTrue(PortalTeleportService.shouldKeepPreviousSample(0.32, 0.0));
        assertTrue(PortalTeleportService.shouldKeepPreviousSample(-0.18, 1.0e-9));

        // 真正的过面（两侧都有明显距离）交给检测器判定，不在这里吞掉。
        assertFalse(PortalTeleportService.shouldKeepPreviousSample(0.32, -0.18));
        // 上一 tick 本来就在平面上时没有"哪一侧"可保留，只能按普通采样处理。
        assertFalse(PortalTeleportService.shouldKeepPreviousSample(0.0, -0.5));
        assertFalse(PortalTeleportService.shouldKeepPreviousSample(0.0, 0.0));
    }
}
