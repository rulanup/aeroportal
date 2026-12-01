package com.aeroportal.gametest;

import com.aeroportal.AeroPortals;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalLinkManager;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.gametest.GameTestHolder;
import org.joml.Vector3d;

@GameTestHolder("aeroportal")
public class PortalTeleportGameTest {

    private static final Vector3d AXIS_W = new Vector3d(1, 0, 0);
    private static final Vector3d AXIS_H = new Vector3d(0, 1, 0);

    /** 门矩形尺寸：局部 u∈[0,WIDTH]、v∈[0,HEIGHT]，法向 = axisW × axisH = +Z。 */
    private static final double WIDTH = 2.0;
    private static final double HEIGHT = 3.0;

    /**
     * 门矩形右侧但仍在传送服务搜索盒内的横向偏移。
     *
     * <p>搜索盒是「矩形 AABB + 0.5 再 inflate 2.0」，即左右各外扩 2.5 格，所以 u=3.5 仍在扫描范围内：
     * 这样"平面穿越确实被服务看到"与"矩形判定拒绝了它"才能同时成立，测试不会退化成
     * "实体压根不在扫描范围里，所以当然没传送"。
     */
    private static final double OUTSIDE_U = 3.5;

    /** 穿门速度。取得慢，让物品穿过平面前经过若干 tick，采样不会一次跨过整扇门。 */
    private static final double CROSSING_SPEED = 0.5;

    @GameTest(template = "portal_platform", timeoutTicks = 200)
    public static void testStaticPortalTeleportsEntity(GameTestHelper helper) {
        PortalLinkManager links = AeroPortals.links();
        helper.assertTrue(links != null, "portal link manager not initialised");

        BlockPos base = helper.absolutePos(new BlockPos(1, 1, 1));
        Vector3d aOrigin = new Vector3d(base.getX(), base.getY(), base.getZ());
        Vector3d bOrigin = new Vector3d(base.getX() + 16.0, base.getY(), base.getZ());

        ResourceKey<Level> dim = helper.getLevel().dimension();
        links.create(PortalEndpoint.world(aOrigin, AXIS_W, AXIS_H, 2, 3),
                PortalEndpoint.world(bOrigin, AXIS_W, AXIS_H, 2, 3), dim, dim);

        // 用绝对坐标显式放置，避免 spawnItem 的相对坐标语义歧义
        ItemEntity item = helper.spawnItem(Items.STONE, 0.5f, 0.5f, 0.5f);
        item.setPos(aOrigin.x + 1.0, aOrigin.y + 1.0, aOrigin.z + 2.5);
        item.setNoGravity(true);
        item.setDeltaMovement(0, 0, -0.5);

        helper.succeedWhen(() -> {
            helper.assertTrue(item.getX() > base.getX() + 10.0,
                    "entity did not cross the portal: " + item.position());
            helper.assertTrue(item.getDeltaMovement().z > 0.0,
                    "velocity was not mapped: " + item.getDeltaMovement());
        });
    }

    /**
     * 验证门只在矩形内触发：物品沿 -Z 穿过门所在的平面，但落点在矩形右侧（u = 3.5 &gt; WIDTH），
     * 因此必须不被传送，位置始终留在 A 侧。
     *
     * <p>断言拆成两步是为了让失败原因可分辨：先断言 X 一点没动（被传送会跳到 B，即 +16 格），
     * 再断言 Z 确实越过了门平面（否则"没被传送"可能只是因为它还没走到门，测试就是假绿）。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 200)
    public static void testPortalDoesNotTeleportOutsideRect(GameTestHelper helper) {
        PortalLinkManager links = AeroPortals.links();
        helper.assertTrue(links != null, "portal link manager not initialised");

        BlockPos base = helper.absolutePos(new BlockPos(1, 1, 1));
        Vector3d aOrigin = new Vector3d(base.getX(), base.getY(), base.getZ());
        Vector3d bOrigin = new Vector3d(base.getX() + 16.0, base.getY(), base.getZ());

        ResourceKey<Level> dim = helper.getLevel().dimension();
        links.create(PortalEndpoint.world(aOrigin, AXIS_W, AXIS_H, WIDTH, HEIGHT),
                PortalEndpoint.world(bOrigin, AXIS_W, AXIS_H, WIDTH, HEIGHT), dim, dim);

        // v 取 1.0，落在矩形高度内；只有 u 越界，因此唯一的拒绝理由就是矩形判定本身
        final double startX = aOrigin.x + OUTSIDE_U;
        final double startZ = aOrigin.z + 2.5;

        ItemEntity item = helper.spawnItem(Items.STONE, 0.5f, 0.5f, 0.5f);
        item.setPos(startX, aOrigin.y + 1.0, startZ);
        item.setNoGravity(true);
        item.setDeltaMovement(0, 0, -CROSSING_SPEED);

        helper.succeedWhen(() -> {
            // X 是硬断言：横向速度为零，所以只要没被传送，X 必须逐位不变
            helper.assertTrue(Math.abs(item.getX() - startX) < 1e-6,
                    "entity outside the portal rect was teleported: " + item.position());
            // 再确认它真的穿过了门平面，否则上面的断言毫无意义
            helper.assertTrue(item.getZ() < aOrigin.z - 0.5,
                    "entity never reached the portal plane: " + item.position());
        });
    }

    /**
     * 验证静止门（两侧 {@code FrameVelocity.ZERO}）不改变速度模长：穿门后速度模长与穿门前相等。
     *
     * <p>为什么要放一个"对照物品"而不是直接跟 {@code setDeltaMovement} 的初值比：ItemEntity 每 tick
     * 都会把 deltaMovement 乘上空气阻力（0.98），所以穿门后读到的模长必然比初值小一点，直接比初值会
     * 得到一个与传送毫无关系的假红。对照物品与穿门物品同一 tick 生成、同样初速、同样悬空，只是横向
     * 偏到矩形之外因而不会被变换；两者承受的阻力序列完全一致，于是"模长相等"就把
     * "门变换没有额外缩放速度"这件事单独隔离出来了。
     *
     * <p>目标门放在 A 正上方而不是远处，是为了让两个物品始终处在同一区块列里、tick 次数永远相同，
     * 避免"落点区块没加载导致物品停止 tick、对照物品继续衰减"这种与传送无关的偏差。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 200)
    public static void testVelocityMagnitudePreservedForStaticPortal(GameTestHelper helper) {
        PortalLinkManager links = AeroPortals.links();
        helper.assertTrue(links != null, "portal link manager not initialised");

        BlockPos base = helper.absolutePos(new BlockPos(1, 1, 1));
        Vector3d aOrigin = new Vector3d(base.getX(), base.getY(), base.getZ());
        // B 用不同的基底（axisW = +Z），这样速度映射是一次真实的旋转而不是恒等变换；
        // 位置只在同一区块列内上移 8 格，保证两个物品的 tick 环境完全相同。
        Vector3d bOrigin = new Vector3d(base.getX() + 0.5, base.getY() + 8.0, base.getZ() + 0.5);

        ResourceKey<Level> dim = helper.getLevel().dimension();
        links.create(PortalEndpoint.world(aOrigin, AXIS_W, AXIS_H, WIDTH, HEIGHT),
                PortalEndpoint.world(bOrigin, new Vector3d(0, 0, 1), AXIS_H, WIDTH, HEIGHT), dim, dim);

        ItemEntity item = helper.spawnItem(Items.STONE, 0.5f, 0.5f, 0.5f);
        item.setPos(aOrigin.x + 1.0, aOrigin.y + 1.0, aOrigin.z + 2.5);
        item.setNoGravity(true);
        item.setDeltaMovement(0, 0, -CROSSING_SPEED);

        // 换一种物品，杜绝与穿门物品合并的可能
        ItemEntity control = helper.spawnItem(Items.DIRT, 0.5f, 0.5f, 0.5f);
        control.setPos(aOrigin.x + OUTSIDE_U, aOrigin.y + 1.0, aOrigin.z + 2.5);
        control.setNoGravity(true);
        control.setDeltaMovement(0, 0, -CROSSING_SPEED);

        helper.succeedWhen(() -> {
            // 先确认真的穿门了（B 在 A 上方 8 格），否则就是在比两个都没动过的东西
            helper.assertTrue(item.getY() > aOrigin.y + 5.0,
                    "entity has not been teleported yet: " + item.position());
            Vec3 crossed = item.getDeltaMovement();
            Vec3 reference = control.getDeltaMovement();
            helper.assertTrue(Math.abs(crossed.length() - reference.length()) < 1e-6,
                    "portal changed the velocity magnitude: " + crossed.length()
                            + " vs reference " + reference.length());
        });
    }
}
