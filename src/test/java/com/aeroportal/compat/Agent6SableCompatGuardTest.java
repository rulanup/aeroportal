package com.aeroportal.compat;

import static org.junit.jupiter.api.Assertions.*;

import com.aeroportal.portal.FrameSpace;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalLink;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import net.minecraft.world.level.Level;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

/**
 * 验证冻结接口 {@code SableCompat.renderPoseOfSubLevel} 在无 Sable 环境下的安全降级，
 * 以及 SubLevel 保护集 UUID 收集器的正确性（纯 Java，无 Sable 类加载）。
 */
class Agent6SableCompatGuardTest {

    @Test
    void renderPoseOfSubLevelDegradesToEmptyWithoutSable() {
        assertDoesNotThrow(() -> {
            assertTrue(SableCompat.renderPoseOfSubLevel(null).isEmpty());
            assertTrue(SableCompat.renderPoseOfSubLevel(UUID.randomUUID()).isEmpty());
            SableCompat.releaseWorlds(true);
            assertTrue(SableCompat.renderPoseOfSubLevel(UUID.randomUUID()).isEmpty());
        });
    }

    @Test
    void subLevelProtectedSetCollectorExtractsOnlySubLevelEndpointIds() {
        UUID shipA = UUID.randomUUID();
        UUID shipB = UUID.randomUUID();
        PortalEndpoint subA = PortalEndpoint.onSubLevel(shipA, new Vector3d(1, 64, 2),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 4, 5);
        PortalEndpoint subB = PortalEndpoint.onSubLevel(shipB, new Vector3d(10, 70, 20),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 4, 5);
        PortalEndpoint world = PortalEndpoint.world(new Vector3d(0, 64, 0),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 4, 5);

        PortalLink bothSub = PortalLink.of(UUID.randomUUID(), subA, subB, Level.OVERWORLD, Level.OVERWORLD);
        PortalLink mixed = PortalLink.of(UUID.randomUUID(), subA, world, Level.OVERWORLD, Level.OVERWORLD);
        PortalLink worldOnly = PortalLink.of(UUID.randomUUID(), world, world, Level.OVERWORLD, Level.OVERWORLD);

        Set<UUID> out = new HashSet<>();
        SableCompat.collectSubLevelIds(List.of(bothSub, mixed, worldOnly), out);
        assertEquals(Set.of(shipA, shipB), out, "两端与混合端点的 SubLevel UUID 都必须进入保护集");

        // null 列表与含 null 元素的列表都必须安全跳过，不抛异常
        Set<UUID> safe = new HashSet<>();
        assertDoesNotThrow(() -> {
            SableCompat.collectSubLevelIds(null, safe);
            SableCompat.collectSubLevelIds(java.util.Arrays.asList(null, worldOnly), safe);
        });
        assertTrue(safe.isEmpty());

        // 确认确实不是 World 空间
        assertFalse(subA.space() instanceof FrameSpace.World);
    }
}
