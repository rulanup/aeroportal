package com.aeroportal.portal;

import java.util.UUID;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 旧存档的水平门面停在被 1 格厚门框层的中心（nCoord+0.5），比可行走面低半格，
 * 玩家站在地板上永远差 0.5 格够不到平面（实机 2026-12-06 10:59 日志：signedDistance 恒为 +0.5）。
 * 读取时把这类"水平且停在半格"的平面平移到玩家进入侧的面，竖直门不受影响。
 */
class PortalLinkPlaneNormalizationTest {

    private static final ResourceKey<Level> OVERWORLD =
            ResourceKey.create(Registries.DIMENSION, ResourceLocation.withDefaultNamespace("overworld"));

    @Test
    void legacyFloorLinkPlaneIsMovedFromLayerCenterToWalkableTopFace() {
        PortalEndpoint floor = PortalEndpoint.world(new Vector3d(9203.0, -59.5, 100906.0),
                new Vector3d(1, 0, 0), new Vector3d(0, 0, -1), 2, 3);
        PortalEndpoint wall = PortalEndpoint.world(new Vector3d(9203.0, -59.0, 100902.5),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        PortalLink link = PortalLink.of(UUID.randomUUID(), floor, wall, OVERWORLD, OVERWORLD);

        PortalLink loaded = PortalLink.fromTag(link.toTag());

        assertEquals(-59.0, loaded.a().localOrigin().y, 1e-9,
                "水平门面必须被抬到黑曜石层顶面（-60 层的顶面 = -59.0）");
        assertEquals(100906.0, loaded.a().localOrigin().z, 1e-9, "面内坐标不得改变");
        assertEquals(-59.0, loaded.b().localOrigin().y, 1e-9, "竖直门端点不得被改动");
    }

    @Test
    void ceilingLinkPlaneIsMovedToTheLowerApproachFace() {
        PortalEndpoint ceiling = PortalEndpoint.world(new Vector3d(0.0, 60.5, 0.0),
                new Vector3d(-1, 0, 0), new Vector3d(0, 0, -1), 2, 3);
        PortalLink link = PortalLink.of(UUID.randomUUID(), ceiling, ceiling, OVERWORLD, OVERWORLD);

        PortalLink loaded = PortalLink.fromTag(link.toTag());

        assertEquals(60.0, loaded.a().localOrigin().y, 1e-9,
                "法向朝下的天花板门面必须贴齐该层底面（nCoord）");
    }

    @Test
    void alreadySurfaceFlushHorizontalPlaneStaysUnchanged() {
        PortalEndpoint floor = PortalEndpoint.world(new Vector3d(9203.0, -59.0, 100906.0),
                new Vector3d(1, 0, 0), new Vector3d(0, 0, -1), 2, 3);
        PortalLink link = PortalLink.of(UUID.randomUUID(), floor, floor, OVERWORLD, OVERWORLD);

        PortalLink loaded = PortalLink.fromTag(link.toTag());

        assertEquals(-59.0, loaded.a().localOrigin().y, 1e-9);
    }
}
