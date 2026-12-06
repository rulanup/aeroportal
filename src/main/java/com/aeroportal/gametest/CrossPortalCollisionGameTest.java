package com.aeroportal.gametest;

import com.aeroportal.AeroPortals;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.portal.PortalLinkManager;
import com.mojang.authlib.GameProfile;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.gametest.GameTestHolder;
import org.joml.Vector3d;

/**
 * 跨门碰撞投影：竖直门对着水平草地门时，对侧草方块必须在竖直门内立起一堵实体墙。
 *
 * <h2>这条用例守的是什么</h2>
 * 门里画的是对侧世界，但原版碰撞只看源侧真实方块。90° 映射（竖直↔水平）后，对侧地面在门内
 * 是一堵竖墙，物理上却是空的——玩家直接穿过去。修复把目标侧方块碰撞箱经 {@code PortalTransform}
 * 映射回源空间并裁剪到孔径，加入 {@code Entity#collide} 的候选集合。
 *
 * <h2>为什么用真实 {@link ServerPlayer} 和真实位移</h2>
 * 走的是 {@code Entity#collide} → {@code Entity#collideBoundingBox} 这条原版路径，
 * 纯 JUnit 只能验几何，验不到"位移被裁短"。控制组（目标侧无方块）必须能走过去，
 * 否则说明是别的东西在挡。
 */
@GameTestHolder("aeroportal")
public final class CrossPortalCollisionGameTest {

    private CrossPortalCollisionGameTest() {
    }

    @GameTest(template = "portal_platform", timeoutTicks = 100, batch = "xcollide1")
    public static void mappedGroundBlocksStopThePlayerInFrontOfTheWallGate(GameTestHelper helper) {
        PortalLinkManager links = AeroPortals.links();
        helper.assertTrue(links != null, "portal link manager not initialised");
        BlockPos base = helper.absolutePos(new BlockPos(1, 1, 1));
        int bx = base.getX();
        int by = base.getY();
        int bz = base.getZ();
        ServerLevel level = helper.getLevel();
        ResourceKey<Level> dimension = level.dimension();

        // 竖直门：平面 z = bz+1，孔径 x∈[bx+2,bx+4]、y∈[by+1,by+4]，法向 +Z。
        // 水平门：平面 y = by+1，孔径 x∈[bx+10,bx+12]、z∈[bz+7,bz+10]，法向 +Y。
        PortalLink link = links.create(
                PortalEndpoint.world(new Vector3d(bx + 2, by + 1, bz + 1),
                        new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2.0, 3.0),
                PortalEndpoint.world(new Vector3d(bx + 10, by + 1, bz + 10),
                        new Vector3d(1, 0, 0), new Vector3d(0, 0, -1), 2.0, 3.0),
                dimension, dimension);

        ServerPlayer player = null;
        try {
            for (int x = 0; x <= 14; x++) {
                for (int y = -2; y <= 8; y++) {
                    for (int z = 0; z <= 14; z++) {
                        BlockPos pos = new BlockPos(bx + x, by + y, bz + z);
                        if (!level.getBlockState(pos).isAir()) {
                            level.setBlockAndUpdate(pos, Blocks.AIR.defaultBlockState());
                        }
                    }
                }
            }
            level.getChunk(bx >> 4, bz >> 4);
            level.getChunk((bx + 12) >> 4, (bz + 12) >> 4);

            player = new ServerPlayer(level.getServer(), level,
                    new GameProfile(UUID.randomUUID(), "APCrossCollision"), ClientInformation.createDefault());
            player.setNoGravity(true);

            double free = moveIntoGate(level, player, bx, by, bz);
            helper.assertTrue(free < bz + 1.6,
                    "控制组：目标侧没有地形时玩家应能走到门前，实际 z=" + free);

            // 对侧地面：这块草方块映射回源空间后正好立在竖直门前（z∈[bz+1,bz+2]）。
            level.setBlockAndUpdate(new BlockPos(bx + 10, by, bz + 8), Blocks.GRASS_BLOCK.defaultBlockState());

            double blocked = moveIntoGate(level, player, bx, by, bz);
            helper.assertTrue(blocked > bz + 2.05,
                    "对侧草方块必须挡在竖直门前，实际 z=" + blocked);
            helper.assertTrue(blocked > free + 0.3,
                    "投影墙必须真的缩短位移：blocked=" + blocked + " free=" + free);
            helper.succeed();
        } finally {
            if (player != null) {
                player.discard();
            }
            links.remove(link.id());
        }
    }

    /** 从门前 1.6 格处朝门内推 1.5 格，返回最终 z（格）。 */
    private static double moveIntoGate(ServerLevel level, ServerPlayer player, int bx, int by, int bz) {
        player.setPos(bx + 3.5, by + 1.0, bz + 2.6);
        player.setDeltaMovement(Vec3.ZERO);
        player.move(MoverType.SELF, new Vec3(0.0, 0.0, -1.5));
        return player.getZ();
    }
}
