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
import net.neoforged.neoforge.gametest.GameTestHolder;
import org.joml.Vector3d;

@GameTestHolder("aeroportal")
public class PortalTeleportGameTest {

    private static final Vector3d AXIS_W = new Vector3d(1, 0, 0);
    private static final Vector3d AXIS_H = new Vector3d(0, 1, 0);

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
}