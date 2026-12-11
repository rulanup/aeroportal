package com.aeroportal.portal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.aeroportal.compat.SableCompat;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import org.joml.Quaterniond;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

/**
 * 物理化重绑的两条契约：
 * <ol>
 *   <li><b>数学</b>：{@code World 端点 -> 子层级端点} 之后再 {@code resolve}，世界几何必须<b>逐分量</b>
 *       回到原值（门不能跳变）。这里不碰 Sable 本体，只测 {@link SableCompat#toSubLevelEndpoint}
 *       的纯数学部分——逆错一个 {@code rotationPoint} 项就会整体偏移一个 pivot，静态看很难发现。</li>
 *   <li><b>数据</b>：替换必须按<b>端点</b>覆盖正/反向两条记录，而不是只改扫到的那一条。</li>
 * </ol>
 */
class PortalRebindTest {

    private static final UUID SHIP = UUID.fromString("00000000-0000-0000-0000-0000000000b1");
    private static final ResourceKey<Level> OVERWORLD =
            ResourceKey.create(Registries.DIMENSION, ResourceLocation.parse("minecraft:overworld"));
    private static final ResourceKey<Level> NETHER =
            ResourceKey.create(Registries.DIMENSION, ResourceLocation.parse("minecraft:the_nether"));

    private static PortalFrameProvider frames(Pose pose) {
        return space -> space instanceof FrameSpace.SubLevel sub && sub.id().equals(SHIP)
                ? Optional.of(pose)
                : Optional.empty();
    }

    private static PortalEndpoint worldDoor(Vector3d origin, Vector3d axisW, Vector3d axisH) {
        return PortalEndpoint.world(origin, axisW, axisH, 2.0, 3.0);
    }

    private static void assertGeometryEquals(PortalGeometry expected, PortalGeometry actual) {
        assertVector(expected.origin(), actual.origin(), "origin");
        assertVector(expected.axisW(), actual.axisW(), "axisW");
        assertVector(expected.axisH(), actual.axisH(), "axisH");
        assertEquals(expected.width(), actual.width(), 0.0, "width");
        assertEquals(expected.height(), actual.height(), 0.0, "height");
        assertVector(expected.normal(), actual.normal(), "normal");
    }

    private static void assertVector(Vector3d expected, Vector3d actual, String label) {
        // 远端 plot 坐标（~2.8e4）经四元数往返会有 ~1e-11 的浮点误差；
        // 这里用 1e-6，仍远小于用户要求的 1e-4，同时不会被大坐标的舍入误报。
        assertEquals(expected.x, actual.x, 1e-6, label + ".x");
        assertEquals(expected.y, actual.y, 1e-6, label + ".y");
        assertEquals(expected.z, actual.z, 1e-6, label + ".z");
    }

    // ---- 数学：回环 ----

    @Test
    void rebindRoundTripsThroughRotatedPose() {
        Pose pose = new Pose(new Vector3d(100, 64, -20), new Quaterniond().rotateY(Math.toRadians(90)));
        PortalEndpoint world = worldDoor(new Vector3d(12.5, 70.25, -3.75),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0));

        PortalEndpoint rebound = SableCompat.toSubLevelEndpoint(SHIP, pose, world);

        assertInstanceOf(FrameSpace.SubLevel.class, rebound.space(), "重绑后必须换成子层级坐标系");
        assertEquals(SHIP, ((FrameSpace.SubLevel) rebound.space()).id());
        assertEquals(world.width(), rebound.width(), 0.0);
        assertEquals(world.height(), rebound.height(), 0.0);

        assertGeometryEquals(world.resolve(space -> Optional.of(Pose.IDENTITY)), rebound.resolve(frames(pose)));
    }

    /**
     * 关键用例：{@code rotationPoint} 非零。若实现直接照抄
     * {@code Pose3dc.transformPositionInverse}，回环会差一个 {@code R⁻¹·rp}。
     */
    @Test
    void rebindRoundTripsWhenRotationPointIsNotZero() {
        Quaterniond rotation = new Quaterniond().rotateY(Math.toRadians(37))
                .mul(new Quaterniond().rotateX(Math.toRadians(-11)));
        Pose pose = Pose.fromRotatedAbout(new Vector3d(10, 64, -5), rotation, new Vector3d(2, 1, -3));
        PortalEndpoint world = worldDoor(new Vector3d(-4.25, 66.5, 18.75),
                new Vector3d(0, 0, -1), new Vector3d(0, 1, 0));

        PortalEndpoint rebound = SableCompat.toSubLevelEndpoint(SHIP, pose, world);

        assertGeometryEquals(world.resolve(space -> Optional.of(Pose.IDENTITY)), rebound.resolve(frames(pose)));
    }

    @Test
    void rebindUnderIdentityPoseIsAPureTranslation() {
        Pose pose = new Pose(new Vector3d(3, -2, 7), new Quaterniond());
        PortalEndpoint world = worldDoor(new Vector3d(11, 5, -1),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0));

        PortalEndpoint rebound = SableCompat.toSubLevelEndpoint(SHIP, pose, world);

        assertVector(new Vector3d(8, 7, -8), rebound.localOrigin(), "localOrigin");
        assertVector(new Vector3d(1, 0, 0), rebound.axisW(), "axisW");
        assertVector(new Vector3d(0, 1, 0), rebound.axisH(), "axisH");
        assertGeometryEquals(world.resolve(space -> Optional.of(Pose.IDENTITY)), rebound.resolve(frames(pose)));
    }

    /** 轴必须归一化：{@link PortalGeometry} 的构造器会拒绝长度不为 1 的轴。 */
    @Test
    void rebindNormalizesAxes() {
        Pose pose = new Pose(new Vector3d(), new Quaterniond().rotateZ(Math.toRadians(23)));
        PortalEndpoint world = worldDoor(new Vector3d(0, 0, 0),
                new Vector3d(3, 0, 0), new Vector3d(0, 2, 0));

        PortalEndpoint rebound = SableCompat.toSubLevelEndpoint(SHIP, pose, world);

        assertEquals(1.0, rebound.axisW().length(), 1e-12);
        assertEquals(1.0, rebound.axisH().length(), 1e-12);
        // 归一化不改变方向：resolve 出来的世界轴仍与原始方向一致
        PortalGeometry resolved = rebound.resolve(frames(pose));
        assertVector(new Vector3d(1, 0, 0), resolved.axisW(), "axisW");
        assertVector(new Vector3d(0, 1, 0), resolved.axisH(), "axisH");
    }

    // ---- 数据：端点替换 ----

    @Test
    void farPlotOffsetWithRotationRoundTripsAndNeverLeaksPlotCoordinates() {
        UUID ship = UUID.fromString("00000000-0000-0000-0000-00000000c0de");
        Vector3d plot = new Vector3d(27848.225, -24139.97224, -25623.294);
        Vector3d world = new Vector3d(2051.0, -180.0, 123.0);
        Quaterniond rotation = new Quaterniond()
                .rotateY(Math.toRadians(37))
                .mul(new Quaterniond().rotateX(Math.toRadians(-19)));
        // Sable 的 logical -> world 公式：world = position + R*plot（scale=1, rp=0）。
        Pose pose = new Pose(new Vector3d(world).sub(rotation.transform(new Vector3d(plot))), rotation);

        PortalEndpoint local = PortalEndpoint.onSubLevel(ship, plot,
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2.0, 3.0);
        PortalGeometry resolved = local.resolve(space -> Optional.of(pose));
        assertVector(world, resolved.origin(), "plot must resolve back to the main-world projection");
        assertTrue(resolved.origin().y > -2048 && resolved.origin().y < 2048,
                "resolved portal Y must be a legal world coordinate, got " + resolved.origin().y);

        PortalEndpoint rebound = SableCompat.toSubLevelEndpoint(ship, pose,
                worldDoor(world, new Vector3d(1, 0, 0), new Vector3d(0, 1, 0)));
        assertVector(plot, rebound.localOrigin(), "world -> sublevel must recover the plot-local origin");
        assertGeometryEquals(worldDoor(world, new Vector3d(1, 0, 0), new Vector3d(0, 1, 0))
                        .resolve(space -> Optional.of(Pose.IDENTITY)),
                rebound.resolve(space -> Optional.of(pose)));
    }

    @Test
    void subLevelEndpointWithoutPoseIsNotResolvedToPlotCoordinates() {
        PortalEndpoint local = PortalEndpoint.onSubLevel(SHIP,
                new Vector3d(27848.225, -24139.97224, -25623.294),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2.0, 3.0);

        assertTrue(local.resolveOrEmpty(space -> Optional.empty()).isEmpty(),
                "missing sublevel pose must fail closed, never fall back to plot coordinates");
        assertTrue(local.resolveOrEmpty(space -> Optional.of(Pose.IDENTITY)).isPresent(),
                "an explicitly supplied pose must still resolve");
    }

    @Test
    void rebindLinkReplacesBothEndpointsAcrossForwardAndReverse() {
        PortalEndpoint a = worldDoor(new Vector3d(0.5, 64, 0.5), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0));
        PortalEndpoint b = worldDoor(new Vector3d(10.5, 70, 0.5), new Vector3d(-1, 0, 0), new Vector3d(0, 1, 0));
        UUID pairId = UUID.randomUUID();
        PortalLink forward = PortalLink.of(UUID.randomUUID(), pairId, a, b, OVERWORLD, NETHER);
        PortalLink reverse = PortalLink.of(UUID.randomUUID(), pairId, b, a, NETHER, OVERWORLD);

        PortalEndpoint rebA = PortalEndpoint.onSubLevel(SHIP, new Vector3d(1, 2, 3),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2.0, 3.0);

        PortalLink fwd = PortalLinkManager.rebindLink(forward, a, rebA);
        PortalLink rev = PortalLinkManager.rebindLink(reverse, a, rebA);

        assertNotNull(fwd, "正向记录的 a 侧必须被替换");
        assertNotNull(rev, "反向记录的 b 侧（同一个端点）也必须被替换");
        assertEquals(rebA, fwd.a());
        assertEquals(b, fwd.b(), "另一侧不能被误改");
        assertEquals(b, rev.a(), "另一侧不能被误改");
        assertEquals(rebA, rev.b());
        // 元数据原样保留
        assertEquals(forward.id(), fwd.id());
        assertEquals(pairId, fwd.pairId());
        assertEquals(OVERWORLD, fwd.dimA());
        assertEquals(NETHER, fwd.dimB());
    }

    @Test
    void rebindLinkReturnsNullWhenNothingMatches() {
        PortalEndpoint a = worldDoor(new Vector3d(0, 64, 0), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0));
        PortalEndpoint b = worldDoor(new Vector3d(10, 64, 0), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0));
        PortalLink link = PortalLink.of(UUID.randomUUID(), a, b, OVERWORLD, OVERWORLD);

        PortalEndpoint unrelated = worldDoor(new Vector3d(99, 99, 99),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0));
        PortalEndpoint replacement = PortalEndpoint.onSubLevel(SHIP, new Vector3d(),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2.0, 3.0);

        assertNull(PortalLinkManager.rebindLink(link, unrelated, replacement),
                "没有匹配端点时必须返回 null（调用方据此避免无谓的写回/广播）");
        assertNull(PortalLinkManager.rebindLink(null, a, replacement));
        assertNull(PortalLinkManager.rebindLink(link, null, replacement));
    }

    @Test
    void rebindLinkReplacesBothSidesWhenTheyAreEqual() {
        // 退化但合法的输入：a 与 b 恰好是同一个端点。一次替换必须同时覆盖两侧。
        PortalEndpoint same = worldDoor(new Vector3d(1, 2, 3), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0));
        PortalLink link = PortalLink.of(UUID.randomUUID(), same, same, OVERWORLD, OVERWORLD);
        PortalEndpoint replacement = PortalEndpoint.onSubLevel(SHIP, new Vector3d(),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2.0, 3.0);

        PortalLink rebound = PortalLinkManager.rebindLink(link, same, replacement);

        assertNotNull(rebound);
        assertSame(replacement, rebound.a());
        assertSame(replacement, rebound.b());
    }

    /** 已经是子层级端点的记录不会被再次重绑（幂等性）。 */
    @Test
    void rebindLinkLeavesSubLevelEndpointsAlone() {
        PortalEndpoint shipA = PortalEndpoint.onSubLevel(SHIP, new Vector3d(1, 2, 3),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2.0, 3.0);
        PortalEndpoint world = worldDoor(new Vector3d(10, 64, 0), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0));
        PortalLink link = PortalLink.of(UUID.randomUUID(), shipA, world, OVERWORLD, OVERWORLD);

        PortalEndpoint another = PortalEndpoint.onSubLevel(UUID.randomUUID(), new Vector3d(),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2.0, 3.0);

        assertNull(PortalLinkManager.rebindLink(link, another, another),
                "子层级端点不参与按 World 端点的替换");
        PortalLink changed = PortalLinkManager.rebindLink(link, world, another);
        assertNotNull(changed);
        assertEquals(shipA, changed.a(), "已重绑的一侧保持不变");
        assertEquals(another, changed.b());
    }

    @Test
    void rebindServiceConstantsAreBounded() {
        // 锁定"不是每 tick 全量"这条设计约束，防止以后被改成每 tick 扫全部门
        assertTrue(PortalRebindService.INTERVAL_TICKS >= 20);
        assertTrue(PortalRebindService.MAX_LINKS_PER_RUN > 0);
        assertTrue(PortalRebindService.MAX_LINKS_PER_RUN <= 16);
    }
}
