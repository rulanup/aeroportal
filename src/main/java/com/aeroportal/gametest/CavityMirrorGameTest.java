package com.aeroportal.gametest;

import com.aeroportal.AeroPortals;
import com.aeroportal.compat.create.PortalKineticIndex;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalLinkManager;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;
import net.neoforged.neoforge.gametest.GameTestHolder;
import org.joml.Vector3d;

/**
 * 门洞内腔的双向镜像与防刷物品（不依赖 Create）。
 *
 * <p>覆盖整数边界面与半整数中心面两类门几何，验证门洞实际方块格的双向镜像。
 *
 * <p><b>为什么必须验掉落数：</b>镜像清理如果误用 {@code destroyBlock}，
 * 两侧各掉一份就是刷物品；这里直接数实体，把"只掉 1 份"钉成断言。
 */
@GameTestHolder("aeroportal")
public class CavityMirrorGameTest {

    private static final Vector3d AXIS_W = new Vector3d(1, 0, 0);
    private static final Vector3d AXIS_H = new Vector3d(0, 1, 0);

    private static PortalLinkManager links(GameTestHelper helper) {
        PortalLinkManager links = AeroPortals.links();
        helper.assertTrue(links != null, "portal link manager not initialised");
        return links;
    }

    @GameTest(template = "portal_platform", timeoutTicks = 100)
    public static void testBlockMirrorsIntoOppositeCavity(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos base = helper.absolutePos(new BlockPos(2, 1, 2));
        var dim = level.dimension();

        BlockPos cavityA = new BlockPos(base.getX(), base.getY(), base.getZ() - 1);
        BlockPos cavityB = new BlockPos(base.getX() + 1, base.getY(), base.getZ() + 15);

        PortalLinkManager.PortalPair pair = links(helper).createPair(
                PortalEndpoint.world(new Vector3d(base.getX(), base.getY(), base.getZ()), AXIS_W, AXIS_H, 2.0, 3.0),
                PortalEndpoint.world(new Vector3d(base.getX(), base.getY(), base.getZ() + 16.0), AXIS_W, AXIS_H, 2.0, 3.0),
                dim, dim);

        try {
            // 对侧 16 格外，GameTest 不会自动加载那个区块；不先加载，镜像写入会被静默丢弃
            level.getChunk(cavityB.getX() >> 4, cavityB.getZ() >> 4);
            helper.assertTrue(level.isLoaded(cavityB), "partner chunk not loaded: " + cavityB);
            helper.assertTrue(PortalKineticIndex.lookup(level, cavityA) != null,
                    "index has no coupling for " + cavityA);
            helper.assertTrue(PortalKineticIndex.lookup(level, cavityA).partner().equals(cavityB),
                    "index partner mismatch: " + PortalKineticIndex.lookup(level, cavityA).partner()
                            + " != " + cavityB);
            // 用平台里不存在的方块：若放下的状态与原地相同，setBlockState 返回 null，
            // 钩子会按"没有真正改动"跳过，测试就永远看不到镜像。
            level.setBlockAndUpdate(cavityA, Blocks.GOLD_BLOCK.defaultBlockState());
            helper.assertTrue(level.getBlockState(cavityA).is(Blocks.GOLD_BLOCK),
                    "placement itself failed at " + cavityA);

            helper.assertTrue(level.getBlockState(cavityB).is(Blocks.GOLD_BLOCK),
                    "opposite cavity not mirrored, got " + level.getBlockState(cavityB));

            // 反向：拆掉 A 侧，B 侧必须静默消失
            level.destroyBlock(cavityA, true);
            helper.assertTrue(level.getBlockState(cavityB).isAir(),
                    "opposite cavity not cleared, got " + level.getBlockState(cavityB));
            helper.succeed();
        } finally {
            links(helper).removePair(pair.pairId());
        }
    }

    @GameTest(template = "portal_platform", timeoutTicks = 100)
    public static void testBreakingOneSideDropsExactlyOneItem(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos base = helper.absolutePos(new BlockPos(2, 1, 2));
        var dim = level.dimension();

        BlockPos cavityA = new BlockPos(base.getX(), base.getY(), base.getZ() - 1);
        BlockPos cavityB = new BlockPos(base.getX() + 1, base.getY(), base.getZ() + 15);

        PortalLinkManager.PortalPair pair = links(helper).createPair(
                PortalEndpoint.world(new Vector3d(base.getX(), base.getY(), base.getZ()), AXIS_W, AXIS_H, 2.0, 3.0),
                PortalEndpoint.world(new Vector3d(base.getX(), base.getY(), base.getZ() + 16.0), AXIS_W, AXIS_H, 2.0, 3.0),
                dim, dim);

        try {
            level.getChunk(cavityB.getX() >> 4, cavityB.getZ() >> 4);
            level.setBlockAndUpdate(cavityA, Blocks.GOLD_BLOCK.defaultBlockState());
            helper.assertTrue(level.getBlockState(cavityB).is(Blocks.GOLD_BLOCK), "mirror did not form");

            AABB both = new AABB(cavityA).expandTowards(0, 0, 0).minmax(new AABB(cavityB));
            int before = level.getEntitiesOfClass(ItemEntity.class, both.inflate(4.0)).size();

            level.destroyBlock(cavityA, true);

            int after = level.getEntitiesOfClass(ItemEntity.class, both.inflate(4.0)).size();
            helper.assertTrue(after - before == 1,
                    "expected exactly 1 dropped item, got " + (after - before));
            helper.assertTrue(level.getBlockState(cavityB).isAir(), "mirror cell must be empty");
            helper.succeed();
        } finally {
            links(helper).removePair(pair.pairId());
        }
    }

    @GameTest(template = "portal_platform", timeoutTicks = 100)
    public static void testCenteredOppositeFacingDoorsMirrorApertureBlock(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos base = helper.absolutePos(new BlockPos(2, 1, 2));
        var dim = level.dimension();

        BlockPos cavityA = new BlockPos(base.getX(), base.getY(), base.getZ());
        BlockPos cavityB = new BlockPos(base.getX(), base.getY(), base.getZ() + 16);
        BlockPos oldWrongDestination = cavityB.offset(0, 0, 1);
        level.getChunk(cavityB.getX() >> 4, cavityB.getZ() >> 4);

        PortalLinkManager.PortalPair pair = links(helper).createPair(
                PortalEndpoint.world(
                        new Vector3d(base.getX(), base.getY(), base.getZ() + 0.5),
                        AXIS_W, AXIS_H, 2.0, 3.0),
                PortalEndpoint.world(
                        new Vector3d(base.getX() + 2.0, base.getY(), base.getZ() + 16.5),
                        new Vector3d(-1, 0, 0), AXIS_H, 2.0, 3.0),
                dim, dim);

        try {
            helper.assertTrue(level.isLoaded(cavityB), "opposite aperture chunk must be loaded");
            level.setBlockAndUpdate(cavityA, Blocks.GOLD_BLOCK.defaultBlockState());

            helper.assertTrue(level.getBlockState(cavityA).is(Blocks.GOLD_BLOCK),
                    "source aperture placement failed");
            helper.assertTrue(level.getBlockState(cavityB).is(Blocks.GOLD_BLOCK),
                    "centered opposite-facing door must mirror into the actual aperture block");
            helper.assertTrue(level.getBlockState(oldWrongDestination).isAir(),
                    "mirror must not place the block behind the opposite frame");

            AABB both = new AABB(cavityA).minmax(new AABB(cavityB));
            int itemsBefore = level.getEntitiesOfClass(ItemEntity.class, both.inflate(4.0)).size();
            level.destroyBlock(cavityA, true);
            int itemsAfter = level.getEntitiesOfClass(ItemEntity.class, both.inflate(4.0)).size();
            helper.assertTrue(level.getBlockState(cavityB).isAir(),
                    "breaking the source block must clear the mirrored aperture block");
            helper.assertTrue(itemsAfter - itemsBefore == 1,
                    "breaking one centered aperture block must drop exactly one item");
            helper.succeed();
        } finally {
            links(helper).removePair(pair.pairId());
            if (level.isLoaded(cavityA)) {
                level.setBlockAndUpdate(cavityA, Blocks.AIR.defaultBlockState());
            }
            if (level.isLoaded(cavityB)) {
                level.setBlockAndUpdate(cavityB, Blocks.AIR.defaultBlockState());
            }
            if (level.isLoaded(oldWrongDestination)) {
                level.setBlockAndUpdate(oldWrongDestination, Blocks.AIR.defaultBlockState());
            }
        }
    }
}
