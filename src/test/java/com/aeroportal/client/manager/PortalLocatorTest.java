package com.aeroportal.client.manager;

import com.aeroportal.anchor.AnchorPlan.Side;
import com.aeroportal.config.AeroPortalsConfig;
import com.aeroportal.manager.ManagerProtocol.End;
import com.aeroportal.manager.ManagerProtocol.Entry;
import com.aeroportal.portal.PortalLink;
import java.util.List;
import java.util.UUID;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PortalLocatorTest {
    private static final String HERE = "minecraft:overworld";

    @Test void arrowUsesCameraYawAndWrapsAcrossNorth() {
        assertEquals(0, PortalLocator.bearing(0, 10, 0), 0.001);
        assertEquals(90, PortalLocator.bearing(-10, 0, 0), 0.001);
        assertEquals(-90, PortalLocator.bearing(10, 0, 0), 0.001);
        assertEquals(180, Math.abs(PortalLocator.bearing(0, -10, 0)), 0.001);
        assertEquals(45, PortalLocator.bearing(10, -10, 540), 0.001);
        assertEquals(-1, PortalLocator.bearing(0, -10, -179), 0.001);
    }

    @Test void rejectsOtherDimensionsMissingPosesAndNonFiniteCoordinates() {
        var ship = UUID.randomUUID();
        var source = new End(HERE, 1, 2, 3, 4, 5, ship, true);
        assertTrue(PortalLocator.usable(source, HERE));
        assertFalse(PortalLocator.usable(source, "minecraft:the_nether"));
        assertFalse(PortalLocator.usable(new End(HERE, 1, 2, 3, 4, 5, ship, false), HERE));
        assertFalse(PortalLocator.usable(new End(HERE, 1, Double.NaN, 3, 4, 5, null, true), HERE));
    }

    @Test void cacheLookupOnlyTracksTheApprovedDirectionUntilRemoved() {
        var a = Side.start(Level.OVERWORLD, UUID.randomUUID(), new Vec3(12, 34, 56))
                .shape(new Vec3(0, 0, 2), new Vec3(0, 4, 0));
        var b = Side.start(Level.OVERWORLD, null, Vec3.ZERO).shape(a.width(), a.height());
        var link = new PortalLink(UUID.randomUUID(), UUID.randomUUID(), a.endpoint(), b.endpoint(), a.dimension(), b.dimension());
        var peer = new PortalLink(UUID.randomUUID(), link.pairId(), b.endpoint(), a.endpoint(), b.dimension(), a.dimension());
        var end = new End(HERE, 0, 0, 0, 2, 4, a.frame(), true);
        var target = new Entry(link.id(), "Gate", end, end, peer.id(), "Exit");
        var found = PortalLocator.findEntrance(target, List.of(peer, link));
        assertEquals(a.frame(), found.frame());
        assertEquals(new Vec3(12, 36, 57), found.center());
        assertNull(PortalLocator.findEntrance(target, List.of(peer)));
        var moved = new PortalLink(link.id(), a.endpoint(), b.endpoint(), Level.NETHER, b.dimension());
        assertNull(PortalLocator.findEntrance(target, List.of(moved)));
    }

    @Test void adaptiveSliderCoversEveryEffectiveSettingExactlyOnce() {
        for (int i = 0; i <= 239; i++) {
            int fps = PortalRenderSettingsScreen.fpsValue(i);
            assertTrue(fps >= 0 && fps <= 240);
            assertEquals(fps, AeroPortalsConfig.migrateLegacyAdaptiveMinFps(fps));
            assertEquals(i, PortalRenderSettingsScreen.fpsIndex(fps));
        }
    }
}
