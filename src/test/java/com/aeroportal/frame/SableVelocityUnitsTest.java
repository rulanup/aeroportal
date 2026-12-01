package com.aeroportal.frame;

import com.aeroportal.compat.SableCompat;
import com.aeroportal.portal.FrameVelocity;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.joml.Vector3d;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Sable 直供速度的<b>单位换算</b>与<b>降级路径</b>。
 *
 * <p>这组测试刻意不碰 Sable、也不碰 Minecraft 世界：单测 classpath 里没有 Sable，
 * 也构造不出 {@code ServerLevel}。能纯测的只有两块，而这两块恰好是最容易出错的：
 * <ol>
 *   <li><b>换算方向与倍数</b>：Sable 给「每秒」，我们的契约是「每 tick」。乘 20 还是除 20，
 *       差一次就是 20 倍——而"静止的船"看起来完全正常，这种错误在游戏里几乎不可能靠肉眼发现。</li>
 *   <li><b>取不到就降级</b>：Sable 不在场 / UUID 不认识时必须返回 empty，不能抛异常。
 *       兼容层抛异常会把服务端 tick 或渲染帧带崩，这比"速度为零"严重得多。</li>
 * </ol>
 *
 * <p>"直供真的接上了"这件事没法纯测：它需要真实的 {@code SubLevelAccess} 与物理句柄。
 * 那条只能靠有 Sable 的整合包跑 GameTest/实机验证，见 docs 里的未验证清单。
 */
class SableVelocityUnitsTest {

    private static final double EPS = 1e-9;

    // ------------------------------------------------------------------
    // 单位换算
    // ------------------------------------------------------------------

    @Test
    void testSecondsPerTickIsOneTwentieth() {
        // 这个常数是整条换算链的锚点。Sable 的物理步长写死成 0.05 秒
        // （SubLevelPhysicsSystem#tickPipelinePhysics 的 ldc2_w 0.05d），
        // 所以这里也必须是 0.05，两边不能各自漂移。
        assertEquals(20.0, SableVelocityUnits.TICKS_PER_SECOND, 0.0, "1 秒必须是 20 tick");
        assertEquals(0.05, SableVelocityUnits.SECONDS_PER_TICK, 1e-15, "每 tick 必须是 0.05 秒");
    }

    @Test
    void testPerSecondToPerTickDividesByTwenty() {
        // 20 格/秒 = 1 格/tick。这是最直观的一组数：写反成乘 20 会得到 400，一眼能看出来。
        Vector3d perTick = SableVelocityUnits.perSecondToPerTick(new Vector3d(20.0, 0.0, -40.0));
        assertEquals(1.0, perTick.x, EPS, "20 格/秒 应换算成 1 格/tick");
        assertEquals(0.0, perTick.y, EPS);
        assertEquals(-2.0, perTick.z, EPS, "-40 格/秒 应换算成 -2 格/tick");
    }

    @Test
    void testPerTickToPerSecondMultipliesByTwenty() {
        // 反向断言的意义：只测一个方向时，把 mul 写成 div 也能通过（因为只有一个方向被检查）。
        Vector3d perSecond = SableVelocityUnits.perTickToPerSecond(new Vector3d(1.0, 0.5, 0.0));
        assertEquals(20.0, perSecond.x, EPS);
        assertEquals(10.0, perSecond.y, EPS);
        assertEquals(0.0, perSecond.z, EPS);
    }

    @Test
    void testRoundTripIsIdentity() {
        Vector3d original = new Vector3d(3.25, -7.5, 0.125);
        Vector3d roundTripped = SableVelocityUnits.perSecondToPerTick(
                SableVelocityUnits.perTickToPerSecond(original));
        assertEquals(original.x, roundTripped.x, EPS);
        assertEquals(original.y, roundTripped.y, EPS);
        assertEquals(original.z, roundTripped.z, EPS);
    }

    @Test
    void testConversionDoesNotMutateInput() {
        // 入参是 Sable 返回的 Vector3d（可能是它自己的复用缓冲）。就地改会污染调用方，
        // 而这类错误在"只调用一次"的路径上完全看不出来。
        Vector3d source = new Vector3d(20.0, 20.0, 20.0);
        SableVelocityUnits.perSecondToPerTick(source);
        assertEquals(20.0, source.x, 0.0, "换算不许就地修改入参");
        assertEquals(20.0, source.y, 0.0);
        assertEquals(20.0, source.z, 0.0);
    }

    @Test
    void testNullAndNonFiniteCollapseToZero() {
        // NaN/Inf 一旦流进 entity.setDeltaMovement，实体位置会变成 NaN，
        // 而日志里几乎看不出源头。宁可这一 tick 按静止处理。
        assertEquals(0.0, SableVelocityUnits.perSecondToPerTick(null).length(), 0.0);
        assertEquals(0.0, SableVelocityUnits.perTickToPerSecond(null).length(), 0.0);
        assertEquals(0.0,
                SableVelocityUnits.perSecondToPerTick(new Vector3d(Double.NaN, 0, 0)).length(), 0.0,
                "NaN 必须被拦成零向量，不能原样往下传");
        assertEquals(0.0,
                SableVelocityUnits.perSecondToPerTick(
                        new Vector3d(Double.POSITIVE_INFINITY, 0, 0)).length(), 0.0);
    }

    // ------------------------------------------------------------------
    // 点速度 → 速度场
    // ------------------------------------------------------------------

    @Test
    void testPointVelocityBecomesLinearWithZeroAngular() {
        Vector3d point = new Vector3d(10.0, 64.0, -3.0);
        FrameVelocity frame = SableVelocityUnits.pointVelocityToFrame(new Vector3d(0.0, 0.0, -20.0), point);

        // 点速度已经含了 ω×r 的贡献，所以直接当 linear、angular 置零、center 取该点。
        assertEquals(0.0, frame.linear().x, EPS);
        assertEquals(0.0, frame.linear().y, EPS);
        assertEquals(-1.0, frame.linear().z, EPS, "20 格/秒 应变成 1 格/tick");
        assertEquals(0.0, frame.angular().length(), 0.0, "点速度方案的 angular 必须为零");
        assertEquals(point.x, frame.center().x, 0.0, "center 必须是被采样的那个点");
        assertEquals(point.y, frame.center().y, 0.0);
        assertEquals(point.z, frame.center().z, 0.0);
    }

    @Test
    void testPointVelocityIsExactAtTheSampledPoint() {
        // 语义核心：在采样点上，速度场求值必须等于直供值本身。
        Vector3d point = new Vector3d(-5.0, 70.0, 12.0);
        FrameVelocity frame = SableVelocityUnits.pointVelocityToFrame(new Vector3d(20.0, -20.0, 0.0), point);
        Vector3d atPoint = frame.at(point);
        assertEquals(1.0, atPoint.x, EPS);
        assertEquals(-1.0, atPoint.y, EPS);
        assertEquals(0.0, atPoint.z, EPS);
    }

    @Test
    void testPointVelocityDegradesToTranslationElsewhere() {
        // 这条测试<b>钉住的是已知限制</b>，不是期望行为：
        // 直供给的是单点速度，angular 为零，所以 at(别的点) 只能退化成纯平移，
        // 丢掉了 ω × (p' - p)。写成断言是为了让它"可见"——
        // 将来若有人改成三点采样恢复 ω，这条测试会失败，那正是应该被注意到的时候。
        Vector3d sampled = new Vector3d(0.0, 0.0, 0.0);
        FrameVelocity frame = SableVelocityUnits.pointVelocityToFrame(new Vector3d(20.0, 0.0, 0.0), sampled);
        Vector3d farAway = new Vector3d(100.0, 0.0, 0.0);
        assertEquals(1.0, frame.at(farAway).x, EPS,
                "远点的速度与采样点相同：直供方案不带角速度项（已知限制）");
    }

    @Test
    void testPointVelocityWithNullArgumentsIsZero() {
        assertEquals(FrameVelocity.ZERO, SableVelocityUnits.pointVelocityToFrame(null, new Vector3d()));
        assertEquals(FrameVelocity.ZERO, SableVelocityUnits.pointVelocityToFrame(new Vector3d(), null));
        assertEquals(FrameVelocity.ZERO,
                SableVelocityUnits.pointVelocityToFrame(new Vector3d(Double.NaN, 0, 0), new Vector3d()));
    }

    // ------------------------------------------------------------------
    // 降级路径（不依赖 Sable，也不依赖 Minecraft 世界）
    // ------------------------------------------------------------------

    @Test
    void testVelocityOfSubLevelIsEmptyWithoutSable() {
        // 没有 Sable 时不能返回"零速度场"之外的任何东西，更不能抛异常。
        // 返回 empty 让调用方走 orElse(FrameVelocity.ZERO)，与"世界坐标系端点"同一条路径。
        Optional<FrameVelocity> velocity = assertDoesNotThrow(
                () -> SableCompat.velocityOfSubLevel(UUID.randomUUID()),
                "没有 Sable 时必须安静降级，不能抛异常");
        assertTrue(velocity.isEmpty(), "没有 Sable 时取不到速度，应返回 empty");
    }

    @Test
    void testVelocityOfSubLevelWithNullIdIsEmpty() {
        // 端点 id 来自存档 NBT 与网络 payload，损坏的值会原样传进来。
        assertDoesNotThrow(() -> SableCompat.velocityOfSubLevel(null));
        assertTrue(SableCompat.velocityOfSubLevel(null).isEmpty(), "null id 必须安全返回 empty");
    }

    @Test
    void testVelocityAtRejectsNullArguments() {
        // velocityAt 的第一个分支就是"任一参数为 null → empty"。
        // 这里没法测"Sable 在场但查不到"：单测里构造不出 Level，也没有 Sable。
        // 那一段只能靠有 Sable 的整合包实机验证（见 docs 的未验证清单）。
        assertTrue(SableCompat.velocityAt(null, UUID.randomUUID(), new Vector3d()).isEmpty());
        assertTrue(SableCompat.velocityAt(null, null, new Vector3d()).isEmpty());
        assertTrue(SableCompat.velocityAt(null, UUID.randomUUID(), null).isEmpty());
        assertDoesNotThrow(() -> SableCompat.velocityAt(null, null, null),
                "全 null 也必须安静返回，不能 NPE");
    }
}
