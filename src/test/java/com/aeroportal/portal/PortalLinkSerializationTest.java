package com.aeroportal.portal;

import java.util.UUID;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PortalLinkSerializationTest {

    // 不能用 Level.OVERWORLD：纯 JUnit 没有跑 Bootstrap，加载 Level 会触发静态初始化
    private static final ResourceKey<Level> OVERWORLD_KEY =
            ResourceKey.create(Registries.DIMENSION, ResourceLocation.withDefaultNamespace("overworld"));
    private static final ResourceKey<Level> NETHER_KEY =
            ResourceKey.create(Registries.DIMENSION, ResourceLocation.withDefaultNamespace("the_nether"));

    @Test
    void testLinkCodecRoundTrip() {
        PortalLink link = PortalLink.of(UUID.fromString("00000000-0000-0000-0000-000000000001"),
                PortalEndpoint.world(new Vector3d(1, 2, 3), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3),
                PortalEndpoint.world(new Vector3d(9, 2, 3), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3),
                OVERWORLD_KEY, NETHER_KEY);
        CompoundTag tag = link.toTag();
        assertEquals(link, PortalLink.fromTag(tag));
    }

    @Test
    void testSubLevelEndpointSurvivesCodec() {
        UUID ship = UUID.fromString("00000000-0000-0000-0000-0000000000aa");
        PortalEndpoint endpoint = PortalEndpoint.onSubLevel(ship, new Vector3d(0, 1, 0),
                new Vector3d(0, 0, 1), new Vector3d(0, 1, 0), 2, 3);
        assertEquals(endpoint, PortalEndpoint.fromTag(endpoint.toTag()));
    }
}
