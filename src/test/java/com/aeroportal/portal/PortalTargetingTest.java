package com.aeroportal.portal;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 清除功能的"认出哪一扇门"判定。
 *
 * <p>这些判定写错<b>不会崩</b>：准星判定放宽一点会删掉门框外的一扇门，收紧一点会让玩家
 * 怎么点都删不掉；"最近"用错锚点（origin 在门框下沿而不是门面中心）会让半径 3 的 clear
 * 漏掉 5 格外的门。三种错误都只在实机里表现为"这命令有时候不好使"，所以全部钉在纯函数里。
 */
class PortalTargetingTest {

    private static final ResourceKey<Level> OVERWORLD =
            ResourceKey.create(Registries.DIMENSION, ResourceLocation.withDefaultNamespace("overworld"));
    private static final ResourceKey<Level> NETHER =
            ResourceKey.create(Registries.DIMENSION, ResourceLocation.withDefaultNamespace("the_nether"));

    /** 世界坐标系恒等姿态：门端点的 localOrigin 就是世界坐标。 */
    private static final PortalFrameProvider FRAMES = space -> Optional.of(Pose.IDENTITY);

    /** 一扇 2×3 的门，法向 +Z（axisW=+X × axisH=+Y）。 */
    private static PortalGeometry facingPositiveZ(double x, double y, double z) {
        return new PortalGeometry(new Vector3d(x, y, z), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2.0, 3.0);
    }

    private static PortalTargeting.Gate gate(double x, double y, double z, ResourceKey<Level> dimension) {
        return new PortalTargeting.Gate(UUID.randomUUID(), UUID.randomUUID(), dimension, facingPositiveZ(x, y, z));
    }

    /** 法向 +X 的门（axisW=+Z × axisH=+Y）：视线沿 ±Z 走时与它平行，永远不会命中。 */
    private static PortalTargeting.Gate sideGate(double x, double y, double z, ResourceKey<Level> dimension) {
        return new PortalTargeting.Gate(UUID.randomUUID(), UUID.randomUUID(), dimension,
                new PortalGeometry(new Vector3d(x, y, z), new Vector3d(0, 0, 1), new Vector3d(0, 1, 0), 2.0, 3.0));
    }

    private static Vector3d v(double x, double y, double z) {
        return new Vector3d(x, y, z);
    }

    // ------------------------------------------------------------------ 准星判定

    @Test
    void rayThroughTheRectReportsTheDistanceToThePlane() {
        assertEquals(5.0, PortalTargeting.rayHitDistance(facingPositiveZ(0, 64, 0),
                v(1, 65.5, 5), v(0, 0, -1), 8.0), 1e-9);
    }

    @Test
    void rayOutsideTheRectIsAMiss() {
        // u=3 > width 2
        assertEquals(-1.0, PortalTargeting.rayHitDistance(facingPositiveZ(0, 64, 0),
                v(3, 65.5, 5), v(0, 0, -1), 8.0), 1e-9);
        // v=6 > height 3
        assertEquals(-1.0, PortalTargeting.rayHitDistance(facingPositiveZ(0, 64, 0),
                v(1, 70, 5), v(0, 0, -1), 8.0), 1e-9);
        // 下沿之下
        assertEquals(-1.0, PortalTargeting.rayHitDistance(facingPositiveZ(0, 64, 0),
                v(1, 63, 5), v(0, 0, -1), 8.0), 1e-9);
    }

    @Test
    void rayAwayFromThePortalIsAMiss() {
        assertEquals(-1.0, PortalTargeting.rayHitDistance(facingPositiveZ(0, 64, 0),
                v(1, 65.5, 5), v(0, 0, 1), 8.0), 1e-9);
    }

    @Test
    void rayBeyondReachIsAMiss() {
        assertEquals(-1.0, PortalTargeting.rayHitDistance(facingPositiveZ(0, 64, 0),
                v(1, 65.5, 20), v(0, 0, -1), 8.0), 1e-9);
    }

    @Test
    void rayParallelToThePlaneIsAMiss() {
        // 沿 +X 走：与法向 +Z 正交，平面求交无解
        assertEquals(-1.0, PortalTargeting.rayHitDistance(facingPositiveZ(0, 64, 0),
                v(-5, 65.5, 0), v(1, 0, 0), 8.0), 1e-9);
    }

    @Test
    void nonFiniteRayIsAMiss() {
        assertEquals(-1.0, PortalTargeting.rayHitDistance(facingPositiveZ(0, 64, 0),
                v(Double.NaN, 65.5, 5), v(0, 0, -1), 8.0), 1e-9);
        assertEquals(-1.0, PortalTargeting.rayHitDistance(facingPositiveZ(0, 64, 0),
                v(1, 65.5, 5), v(0, 0, 0), 8.0), 1e-9);
    }

    @Test
    void raycastPicksTheNearestGateInTheSameDimension() {
        PortalTargeting.Gate near = gate(0, 64, 0, OVERWORLD);
        PortalTargeting.Gate far = gate(0, 64, -6, OVERWORLD);
        Optional<PortalTargeting.Gate> hit = PortalTargeting.raycast(List.of(far, near), OVERWORLD,
                v(1, 65.5, 5), v(0, 0, -1), 16.0);
        assertTrue(hit.isPresent());
        assertEquals(near.linkId(), hit.get().linkId());
    }

    @Test
    void raycastIgnoresGatesInOtherDimensions() {
        PortalTargeting.Gate netherGate = gate(0, 64, 0, NETHER);
        assertTrue(PortalTargeting.raycast(List.of(netherGate), OVERWORLD,
                v(1, 65.5, 5), v(0, 0, -1), 8.0).isEmpty());
    }

    // ------------------------------------------------------------------ 最近/半径

    @Test
    void nearestUsesTheFaceCenterNotTheOriginCorner() {
        // origin 在 (0,64,0)（门框下沿角点），门面中心在 (1, 65.5, 0)。
        // 观察点取门高中线 (1, 65.5, 3)：到门面中心正好 3.0 格，到 origin 角点是 3.5 格。
        // 半径 3.2 时只有"用门面中心"才会命中——门高 3 格时这正是最容易差一格的地方。
        PortalTargeting.Gate door = gate(0, 64, 0, OVERWORLD);
        assertTrue(PortalTargeting.nearest(List.of(door), OVERWORLD, v(1, 65.5, 3), 3.2).isPresent(),
                "门面中心到观察点 3.0 格，半径 3.2 必须命中（用 origin 角点算是 3.5 格，会漏）");
        assertTrue(PortalTargeting.nearest(List.of(door), OVERWORLD, v(1, 65.5, 3), 2.9).isEmpty(),
                "半径 2.9 时门面中心也在范围外，必须判空");
    }

    @Test
    void pickPrefersTheCrosshairOverTheGateUnderfoot() {
        PortalTargeting.Gate aimed = gate(0, 64, 0, OVERWORLD);
        // 脚边那扇门必须是侧向的：若它也在 z=2 的同一平面上，准星会先命中更近的它，
        // 这条测试就变成"准星命中更近的门"，而不是"准星优先于脚下"。
        PortalTargeting.Gate underfoot = sideGate(1, 64, 2, OVERWORLD);
        Optional<PortalTargeting.Gate> picked = PortalTargeting.pick(List.of(underfoot, aimed), OVERWORLD,
                v(1, 65.5, 5), v(0, 0, -1), v(1, 64, 3), 8.0, 6.0);
        assertTrue(picked.isPresent());
        assertEquals(aimed.linkId(), picked.get().linkId(),
                "准星明确指着一扇门时，不能因为脚边那扇更近就删错");
    }

    @Test
    void pickFallsBackToTheNearestGateWhenNothingIsAimedAt() {
        PortalTargeting.Gate underfoot = gate(0, 64, 2, OVERWORLD);
        Optional<PortalTargeting.Gate> picked = PortalTargeting.pick(List.of(underfoot), OVERWORLD,
                v(1, 65.5, 5), v(0, 0, 1), v(1, 64, 3), 8.0, 6.0);
        assertTrue(picked.isPresent());
        assertEquals(underfoot.linkId(), picked.get().linkId());
    }

    @Test
    void negativeRadiusMeansTheWholeDimension() {
        PortalTargeting.Gate a = gate(0, 64, 0, OVERWORLD);
        PortalTargeting.Gate b = gate(500, 64, 500, OVERWORLD);
        PortalTargeting.Gate other = gate(0, 64, 0, NETHER);
        assertEquals(2, PortalTargeting.withinRadius(List.of(a, b, other), OVERWORLD, v(0, 64, 0), -1.0).size());
    }

    @Test
    void positiveRadiusFiltersByDistanceToTheFaceCenter() {
        PortalTargeting.Gate near = gate(0, 64, 0, OVERWORLD);
        PortalTargeting.Gate far = gate(0, 64, 40, OVERWORLD);
        List<PortalTargeting.Gate> matches =
                PortalTargeting.withinRadius(List.of(near, far), OVERWORLD, v(0, 64, 0), 8.0);
        assertEquals(1, matches.size());
        assertEquals(near.linkId(), matches.get(0).linkId());
    }

    // ------------------------------------------------------------------ 方块联动

    @Test
    void blockOnTheFramePlaneTouchesTheGate() {
        PortalTargeting.Gate door = gate(0, 64, 0, OVERWORLD);
        assertTrue(PortalTargeting.touchesBlock(door, new net.minecraft.core.BlockPos(0, 64, 0),
                PortalTargeting.BLOCK_MARGIN), "门面正好贴在方块边界上时必须算命中");
        assertTrue(PortalTargeting.touchesBlock(door, new net.minecraft.core.BlockPos(0, 64, -1),
                PortalTargeting.BLOCK_MARGIN), "门面背面那一格也要算（门框有两层）");
    }

    @Test
    void blockOutsideTheFrameDoesNotTouchTheGate() {
        PortalTargeting.Gate door = gate(0, 64, 0, OVERWORLD);
        assertFalse(PortalTargeting.touchesBlock(door, new net.minecraft.core.BlockPos(0, 64, 3),
                PortalTargeting.BLOCK_MARGIN), "3 格外与门面无关");
        assertFalse(PortalTargeting.touchesBlock(door, new net.minecraft.core.BlockPos(4, 64, 0),
                PortalTargeting.BLOCK_MARGIN), "门宽只有 2，x=4 已在门框之外");
    }

    // ------------------------------------------------------------------ 门列表展开

    @Test
    void gatesUseTheResolvedWorldGeometry() {
        PortalEndpoint endpoint = PortalEndpoint.onSubLevel(UUID.randomUUID(), v(0, 0, 0),
                v(1, 0, 0), v(0, 1, 0), 2.0, 3.0);
        PortalLink link = PortalLink.of(UUID.randomUUID(), endpoint, endpoint, OVERWORLD, OVERWORLD);
        // 子层级姿态未知 → resolve 按恒等处理（M1 降级路径），门面就在原点
        List<PortalTargeting.Gate> gates = PortalTargeting.gates(List.of(link), FRAMES);
        assertEquals(1, gates.size());
        assertEquals(0.0, gates.get(0).geometry().origin().x, 1e-9);
        assertEquals(1.0, gates.get(0).center().x, 1e-9, "中心 = origin + width/2 * axisW");
    }

    @Test
    void brokenLinkGeometryIsSkippedInsteadOfThrowing() {
        PortalEndpoint bad = PortalEndpoint.world(v(0, 0, 0), v(1, 0, 0), v(0, 1, 0), 0.0, 0.0);
        PortalLink broken = PortalLink.of(UUID.randomUUID(), bad, bad, OVERWORLD, OVERWORLD);
        // 宽高为 0 时 PortalGeometry 构造器抛异常：清除链路必须跳过它，而不是整条链路失败
        assertTrue(PortalTargeting.gates(List.of(broken), FRAMES).isEmpty());
    }
}
