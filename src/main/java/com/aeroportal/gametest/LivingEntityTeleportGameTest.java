package com.aeroportal.gametest;

import com.aeroportal.AeroPortals;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalLinkManager;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.monster.Zombie;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.gametest.GameTestHolder;
import org.joml.Vector3d;

import java.util.Comparator;

/**
 * 活体实体（LivingEntity）过门的覆盖。
 *
 * <p><b>为什么需要这条测试：</b>现有的跨维度用例用的是 {@code ItemEntity}——它无碰撞、不受重力、
 * 也不走 {@code Entity#collide} 那条路径。而玩家、怪物都是 {@code LivingEntity}，过门时会经过
 * 碰撞求解与位置修正，两者的行为**不能互相推出**。"物品能过门"不等于"玩家能过门"。
 *
 * <p><b>为什么用 Zombie 而不是 ServerPlayer：</b>{@code GameTestHelper} 只有
 * {@code spawn(EntityType, ...)} 与 {@code spawnWithNoFreeWill(Mob, ...)}，**没有造玩家的 API**
 * （javap 确认）。选 Zombie 是因为它走**标准 {@code LivingEntity#travel} 路径**——这一点很关键：
 * 先用过 ArmorStand，但它的 {@code noPhysics} 让位置完全不随 deltaMovement 变化
 * （实测每 tick 设了 -0.5 的速度、位置一动不动），根本模拟不了"走进去"。
 * Zombie 走路、受重力、走碰撞求解，与玩家同一套移动代码；用 {@code spawnWithNoFreeWill} 禁掉 AI，
 * 它就只会按我们给的速度移动。
 *
 * <p><b>它仍然不等于玩家：</b>玩家在服务端的位移来自移动包、deltaMovement 常年接近零；
 * ArmorStand 不受那条路径影响。所以本条测试证明的是"LivingEntity 走得通且速度语义正确"，
 * **不**证明"真玩家客户端观感正确"。后者仍需实机验证。
 */
@GameTestHolder("aeroportal")
public class LivingEntityTeleportGameTest {

    private static final Vector3d AXIS_W = new Vector3d(1, 0, 0);
    private static final Vector3d AXIS_H = new Vector3d(0, 1, 0);
    private static final double WIDTH = 2.0;
    private static final double HEIGHT = 3.0;

    /** 穿门速度：沿 -Z（门的法向反方向）。 */
    private static final double CROSSING_SPEED = 0.5;

    // Only the living4 fixture owns these tickets. Errors and timeouts also release them by expiry.
    private static final TicketType<ChunkPos> RETURN_PATH = TicketType.create(
            "aeroportal_gametest_return_path", Comparator.comparingLong(ChunkPos::toLong), 900);

    @GameTest(template = "portal_platform", timeoutTicks = 200, batch = "living1")
    public static void testLivingEntityCrossesAndKeepsRelativeVelocity(GameTestHelper helper) {
        PortalLinkManager links = AeroPortals.links();
        helper.assertTrue(links != null, "portal link manager not initialised");
        ServerLevel level = helper.getLevel();

        // 两块门面都摆在本结构内，**同维度**：这一条只验活体过门的路径与速度语义，
        // 不叠加跨维度的区块驱动复杂度（那部分已由 ItemEntity 用例覆盖）。
        BlockPos aBase = helper.absolutePos(new BlockPos(1, 1, 1));
        BlockPos bBase = helper.absolutePos(new BlockPos(6, 1, 1));
        Vector3d aOrigin = new Vector3d(aBase.getX(), aBase.getY(), aBase.getZ());
        Vector3d bOrigin = new Vector3d(bBase.getX(), bBase.getY(), bBase.getZ());

        PortalEndpoint a = PortalEndpoint.world(aOrigin, AXIS_W, AXIS_H, WIDTH, HEIGHT);
        // W'=-Z and H'=+Y gives N'=W'×H'=+X; source -Z therefore exits along +X.
        PortalEndpoint b = PortalEndpoint.world(bOrigin, new Vector3d(0, 0, -1), AXIS_H, WIDTH, HEIGHT);
        links.create(a, b, level.dimension(), level.dimension());

        Zombie stand = helper.spawnWithNoFreeWill(EntityType.ZOMBIE, 1, 1, 1);
        stand.setPos(aOrigin.x + 1.0, aOrigin.y + 1.0, aOrigin.z + 0.4);
        stand.setNoGravity(true);
        stand.setInvulnerable(true);
        stand.setDeltaMovement(0, 0, -CROSSING_SPEED);

        // Independent basis derivation above is the oracle; do not call the production velocity mapper here.
        final Vector3d expectedDirection = new Vector3d(1, 0, 0);
        helper.onEachTick(() -> {
            helper.assertTrue(!stand.isRemoved(), "过门实体不应被移除");
            // Observe the previous server tick before issuing more fixture velocity.
            if (stand.position().distanceToSqr(bOrigin.x + 1.0, bOrigin.y + 1.0, bOrigin.z) < 9.0) {
                Vec3 dm = stand.getDeltaMovement();
                Vector3d actual = new Vector3d(dm.x, dm.y, dm.z);
                helper.assertTrue(actual.length() > 0.1,
                        "过门后相对速度不应被清零，实测 " + dm);
                helper.assertTrue(actual.normalize().dot(expectedDirection) > 0.999999,
                        "过门后速度应映射到 +X，实测 " + dm);
                helper.assertTrue(dm.length() <= CROSSING_SPEED + 1e-6,
                        "不应出现被弹射的多余速度，实测 " + dm.length());
                helper.succeed();
                return;
            }
            // Keep moving despite LivingEntity travel drag, but never overwrite a just-mapped result.
            stand.setDeltaMovement(0, 0, -CROSSING_SPEED);
            helper.assertTrue(helper.getTick() < 180,
                    "180 tick 内没有到达目标门；当前 " + stand.position()
                            + " 门 " + bOrigin + " 速度 " + stand.getDeltaMovement());
        });
    }

    @GameTest(template = "portal_platform", timeoutTicks = 200, batch = "living2")
    public static void testLivingEntityDoesNotCrossWithoutVelocity(GameTestHelper helper) {
        PortalLinkManager links = AeroPortals.links();
        helper.assertTrue(links != null, "portal link manager not initialised");
        ServerLevel level = helper.getLevel();

        BlockPos aBase = helper.absolutePos(new BlockPos(1, 1, 1));
        BlockPos bBase = helper.absolutePos(new BlockPos(6, 1, 1));
        Vector3d aOrigin = new Vector3d(aBase.getX(), aBase.getY(), aBase.getZ());
        Vector3d bOrigin = new Vector3d(bBase.getX(), bBase.getY(), bBase.getZ());

        links.create(PortalEndpoint.world(aOrigin, AXIS_W, AXIS_H, WIDTH, HEIGHT),
                PortalEndpoint.world(bOrigin, AXIS_W, AXIS_H, WIDTH, HEIGHT),
                level.dimension(), level.dimension());

        // 静止站在门面旁边（不在门里），速度恒为零：不应被传送。
        // 这条是阴性对照——没有它，"过门"用例可能因为门范围开得过大而假通过。
        Zombie idle = helper.spawnWithNoFreeWill(EntityType.ZOMBIE, 1, 1, 1);
        idle.setPos(aOrigin.x + 1.0, aOrigin.y + 1.0, aOrigin.z - 4.0);
        idle.setNoGravity(true);
        idle.setInvulnerable(true);
        idle.setDeltaMovement(Vec3.ZERO);

        helper.onEachTick(() -> {
            idle.setDeltaMovement(Vec3.ZERO);
            helper.assertTrue(!idle.isRemoved(), "静止的 ArmorStand 不该被移除");
            // 40 tick 内始终没有被搬到 B 侧
            helper.assertTrue(idle.position().distanceToSqr(
                    bOrigin.x + 1.0, bOrigin.y + 1.0, bOrigin.z) > 9.0,
                    "静止实体不该被传送，但它出现在了目标门附近");
            if (helper.getTick() > 40) {
                helper.succeed();
            }
        });
    }

    /**
     * 骑着载具过门时，必须先下船。
     *
     * <p><b>为什么这条防护是必须的（不是洁癖）：</b>Sable 的 {@code ServerPlayerMixin} 用
     * {@code @WrapOperation} 包了 {@code ServerGamePacketListenerImpl.teleport(DDDFF)}，分支是：
     * <pre>
     *   getVehicle() == null            → 原样调用
     *   getContaining(vehicle) == null  → 原样调用
     *   否则                             → absMoveTo(世界坐标)
     *                                     + 手动发 ClientboundPlayerPositionPacket(plot 坐标)
     * </pre>
     * 最后那条用**源船**的 pose 做 {@code transformPositionInverse}；而传送后玩家已经不在那艘船上，
     * 客户端收到的坐标必然是错的。
     *
     * <p>这条测试用矿车 + 僵尸复现"骑着载具"，断言传送后乘客关系已被解除。
     * 它验证的是**我们那一半**（传送前 stopRiding），不验证 Sable 的改写分支本身
     * （那个需要真实子层级，GameTest 里造不出来）。
     */
    /**
     * 骑着载具过门：**乘客跟着载具走**。
     *
     * <p><b>这是本轮定下的语义</b>，理由三条：
     * <ol>
     *   <li>最符合直觉——骑矿车过门，人和车一起到对面；</li>
     *   <li>MC 本身就这么做：{@code Entity#changeDimension} 先 {@code unRide()}、对每个乘客递归
     *       {@code changeDimension}、再 {@code startRiding} 重新骑上；同维度的 {@code teleportTo}
     *       也会 {@code teleportPassengers}；</li>
     *   <li>玩家作为乘客时不走 {@code ServerPlayer#teleportTo} → 不进 {@code connection.teleport}，
     *       因此绕开 Sable 那个按源船 pose 改写坐标包的 {@code @WrapOperation} 分支。</li>
     * </ol>
     *
     * <p><b>为什么之前这条测试时红时绿：</b>传送服务遍历搜索盒内所有实体，乘客与载具都在盒内。
     * 乘客先被处理 → 它自己走一遍；载具先被处理 → 乘客被 MC 带走。结果取决于遍历顺序。
     * 现在循环开头会跳过"载具也在范围内"的乘客，只由载具带它走，顺序不再影响结果。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 200, batch = "living3")
    public static void testRidingPassengerFollowsItsVehicle(GameTestHelper helper) {
        PortalLinkManager links = AeroPortals.links();
        helper.assertTrue(links != null, "portal link manager not initialised");
        ServerLevel level = helper.getLevel();

        BlockPos aBase = helper.absolutePos(new BlockPos(1, 1, 1));
        BlockPos bBase = helper.absolutePos(new BlockPos(6, 1, 1));
        Vector3d aOrigin = new Vector3d(aBase.getX(), aBase.getY(), aBase.getZ());
        Vector3d bOrigin = new Vector3d(bBase.getX(), bBase.getY(), bBase.getZ());

        links.create(PortalEndpoint.world(aOrigin, AXIS_W, AXIS_H, WIDTH, HEIGHT),
                PortalEndpoint.world(bOrigin, AXIS_W, AXIS_H, WIDTH, HEIGHT),
                level.dimension(), level.dimension());

        net.minecraft.world.entity.vehicle.Minecart cart =
                helper.spawn(EntityType.MINECART, 1, 1, 1);
        cart.setPos(aOrigin.x + 1.0, aOrigin.y + 1.0, aOrigin.z + 0.4);
        cart.setNoGravity(true);

        Zombie rider = helper.spawnWithNoFreeWill(EntityType.ZOMBIE, 1, 1, 1);
        rider.setPos(aOrigin.x + 1.0, aOrigin.y + 1.0, aOrigin.z + 0.4);
        rider.setNoGravity(true);
        rider.setInvulnerable(true);
        rider.startRiding(cart, true);
        helper.assertTrue(rider.getVehicle() != null, "前置条件不成立：僵尸没有骑上矿车");

        helper.onEachTick(() -> {
            // 只给载具速度：骑乘实体的位置由载具的 positionRider 决定，
            // 对乘客 setDeltaMovement 不会让它移动（实测过：位置一动不动）。
            if (!cart.isRemoved()) {
                cart.setDeltaMovement(0, 0, -CROSSING_SPEED);
            }
            if (cart.position().distanceToSqr(bOrigin.x + 1.0, bOrigin.y + 1.0, bOrigin.z) < 9.0) {
                // 核心断言：乘客**仍然骑着**载具，且两者都在目标侧——这就是"跟着载具走"。
                helper.assertTrue(rider.getVehicle() != null,
                        "乘客不该被单独传送；它应当由载具带走");
                helper.assertTrue(rider.position().distanceToSqr(
                                bOrigin.x + 1.0, bOrigin.y + 1.0, bOrigin.z) < 16.0,
                        "乘客应当跟着载具到了目标侧，实测 " + rider.position());
                helper.succeed();
            }
            helper.assertTrue(helper.getTick() < 180,
                    "180 tick 内载具没有过门；当前 " + cart.position() + " 速度 " + cart.getDeltaMovement());
        });
    }

    /**
     * P4 双向返回门：僵尸依次穿过正向门（A → B）和反向门（B → A），
     * 验证两次传送各自触发冷却、不发生乒乓回弹，且返回 A 侧时出口朝向正确。
     */
    @GameTest(template = "portal_platform", timeoutTicks = 900, batch = "living4")
    public static void testZombieCrossesBidirectionalPairWithoutPingPong(GameTestHelper helper) {
        PortalLinkManager links = AeroPortals.links();
        helper.assertTrue(links != null, "portal link manager not initialised");
        ServerLevel level = helper.getLevel();

        BlockPos aBase = helper.absolutePos(new BlockPos(1, 1, 1));
        BlockPos bBase = helper.absolutePos(new BlockPos(8, 1, 1));
        Vector3d aOrigin = new Vector3d(aBase.getX(), aBase.getY(), aBase.getZ());
        // B 放成朝向 -Z（axisW = -X），与朝向 +Z（axisW = +X）的 A 门面对面相反：
        // 实体往 -Z 走入 A 后，应从 B 的外侧 (-Z) 继续往 -Z 走出，不会卡回或背对出口。
        Vector3d bOrigin = new Vector3d(bBase.getX() + WIDTH, bBase.getY(), bBase.getZ());

        PortalEndpoint epA = PortalEndpoint.world(aOrigin, AXIS_W, AXIS_H, WIDTH, HEIGHT);
        PortalEndpoint epB = PortalEndpoint.world(bOrigin, new Vector3d(-1, 0, 0), AXIS_H, WIDTH, HEIGHT);
        PortalLinkManager.PortalPair pair = links.createPair(epA, epB, level.dimension(), level.dimension());
        helper.assertTrue(pair.forward().pairId().equals(pair.reverse().pairId()),
                "正反向门必须共享 pairId");
        helper.assertTrue(!pair.forward().id().equals(pair.reverse().id()),
                "正反向门必须拥有独立 linkId");

        int configuredCooldown;
        try {
            configuredCooldown = com.aeroportal.config.AeroPortalsConfig.TELEPORT_COOLDOWN_TICKS.get();
        } catch (IllegalStateException configNotLoadedYet) {
            configuredCooldown = 10;
        }
        final int cooldownTicks = configuredCooldown;

        // B and the walk out to z - 1.5 can fall outside the 5x5 template. At a chunk
        // boundary the zombie then stops ticking even though the test clock advances.
        BlockPos exit = bBase.east();
        var returnChunks = ChunkPos.rangeClosed(new ChunkPos(exit.north(2)), new ChunkPos(exit)).toList();
        returnChunks.forEach(pos -> level.getChunkSource().addRegionTicket(RETURN_PATH, pos, 2, pos));

        Zombie zombie = helper.spawnWithNoFreeWill(EntityType.ZOMBIE, 1, 1, 1);
        zombie.setPos(aOrigin.x + 1.0, aOrigin.y + 1.0, aOrigin.z + 0.4);
        zombie.setNoGravity(true);
        zombie.setInvulnerable(true);
        // 面向 -Z（yaw=180）走入 A 门
        zombie.setYRot(180.0f);
        zombie.setXRot(0.0f);
        zombie.setDeltaMovement(0, 0, -CROSSING_SPEED);

        final int[] phase = {0};
        final long[] arrivedBTick = {0};
        final long[] returnedATick = {0};
        final double midX = (aOrigin.x + bBase.getX()) * 0.5 + 1.0;

        helper.onEachTick(() -> {
            long now = helper.getTick();
            switch (phase[0]) {
                case 0 -> {
                    // 等正向 A -> B 传送完成
                    if (!zombie.isRemoved()) {
                        zombie.setDeltaMovement(0, 0, -CROSSING_SPEED);
                    }
                    if (zombie.getX() > midX) {
                        arrivedBTick[0] = now;
                        phase[0] = 1;
                    }
                    helper.assertTrue(now < 120, "120 tick 内未穿过正向门 A -> B: " + zombie.position());
                }
                case 1 -> {
                    // 刚到达 B 侧后的冷却窗口内：保持向 -Z 走出 B（即使折返也不得在冷却内乒乓）
                    helper.assertTrue(zombie.getX() > midX,
                            "冷却期内发生了 A <-> B 乒乓回弹: " + zombie.position());
                    if (now < arrivedBTick[0] + cooldownTicks + 2) {
                        // 先向外走到 B 外侧 1.5 格并停住，等冷却期结束
                        if (zombie.getZ() > bOrigin.z - 1.5) {
                            zombie.setDeltaMovement(0, 0, -CROSSING_SPEED);
                        } else {
                            zombie.setDeltaMovement(Vec3.ZERO);
                        }
                    } else {
                        // 冷却结束：面向 +Z（进入 B 门）往回走
                        zombie.setYRot(0.0f);
                        zombie.setDeltaMovement(0, 0, CROSSING_SPEED);
                        phase[0] = 2;
                    }
                }
                case 2 -> {
                    // 先读返回后结果，随后仅在仍未过门时继续驱动，避免掩盖生产速度。
                    if (zombie.getX() < midX) {
                        // 已通过反向 Link 返回 A 侧：校验出口速度与朝向都指向 +Z（A 的外法线）
                        Vec3 dm = zombie.getDeltaMovement();
                        helper.assertTrue(dm.z > 0.1, "返回 A 侧时速度应指向 +Z 外侧，实测 " + dm);
                        float normalizedYaw = Math.abs(net.minecraft.util.Mth.wrapDegrees(zombie.getYRot()));
                        helper.assertTrue(normalizedYaw < 15.0f,
                                "返回 A 侧时应面向 +Z 外侧（yaw≈0），实测 " + zombie.getYRot());
                        returnedATick[0] = now;
                        phase[0] = 3;
                    } else if (!zombie.isRemoved()) {
                        zombie.setDeltaMovement(0, 0, CROSSING_SPEED);
                    }
                    helper.assertTrue(now < 720, "720 tick 内未通过反向门 B -> A 返回: " + zombie.position());
                }
                default -> {
                    // 返回 A 侧后继续观察数 tick，确认不再被吸回 B 侧
                    helper.assertTrue(zombie.getX() < midX,
                            "返回 A 侧后发生二次回弹到 B: " + zombie.position());
                    if (now >= returnedATick[0] + 5) {
                        returnChunks.forEach(pos -> level.getChunkSource().removeRegionTicket(RETURN_PATH, pos, 2, pos));
                        helper.succeed();
                    }
                }
            }
        });
    }
}
