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
 * 水平门面与竖直门面遵守同一条不变量：停在 1 格厚门框的正中心（nCoord + 0.5）。
 *
 * <p>曾经在读档时把"水平且停在半格"的平面抬到方块顶面，结果水平门浮在顶边、
 * 竖直门却在中心，视觉与几何不对称，并且玩家刚擦过洞口边缘就被判定穿越。
 * 这个用例防止该迁移被重新引入。
 */
class PortalLinkCenteredPlaneTest {

    private static final ResourceKey<Level> OVERWORLD =
            ResourceKey.create(Registries.DIMENSION, ResourceLocation.withDefaultNamespace("overworld"));

    @Test
    void floorGatePlaneRoundTripsAtFrameCenter() {
        PortalEndpoint floor = PortalEndpoint.world(new Vector3d(9203.0, -59.5, 100906.0),
                new Vector3d(1, 0, 0), new Vector3d(0, 0, -1), 2, 3);
        PortalLink link = PortalLink.of(UUID.randomUUID(), floor, floor, OVERWORLD, OVERWORLD);

        PortalLink loaded = PortalLink.fromTag(link.toTag());

        assertEquals(-59.5, loaded.a().localOrigin().y, 1e-9,
                "水平门面必须保持门框中心，读档不得把它抬到方块顶面");
        assertEquals(100906.0, loaded.a().localOrigin().z, 1e-9, "面内坐标不得改变");
    }

    @Test
    void verticalGatePlaneRoundTripsAtFrameCenter() {
        PortalEndpoint wall = PortalEndpoint.world(new Vector3d(9203.0, -59.0, 100902.5),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        PortalLink link = PortalLink.of(UUID.randomUUID(), wall, wall, OVERWORLD, OVERWORLD);

        PortalLink loaded = PortalLink.fromTag(link.toTag());

        assertEquals(100902.5, loaded.a().localOrigin().z, 1e-9,
                "竖直门面必须保持门框中心");
    }
}
