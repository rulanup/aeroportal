package com.aeroportal.compat.create;

import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalLink;
import java.util.List;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PortalLiftRouteTest {
    @Test
    void aBeltSectionOnlyHasASecondPoseWhenItSpansTheActualCut() {
        var motor = new BlockPos(2, -30, 0);
        var pair = PortalLiftPathTest.link(gate(0, -59.5, 5, 1), gate(23, -49.5, 6, -1));
        var route = PortalLiftRoute.find(List.of(pair), Level.OVERWORLD, motor).orElseThrow();
        assertNull(route.otherBeltShaft(29.5));
        assertNull(route.otherBeltShaft(30.5));
        assertSame(route.shafts().get(1), route.otherBeltShaft(29.51));
        assertSame(route.shafts().get(1), route.otherBeltShaft(30));
        assertSame(route.shafts().get(0), route.otherBeltShaft(30.01));
        for (int f = 0; f < 100; f++) {
            int supplemental = 0;
            for (int i = 0; i < 40; i++) {
                double d = i + f / 100.0;
                var other = route.otherBeltShaft(d);
                if (other == null) continue;
                assertNotSame(route.segment(d), other);
                supplemental++;
            }
            assertEquals(f == 50 ? 0 : 1, supplemental);
        }
    }

    @Test
    void beltProjectionNeverCrossesClientWorlds() {
        var pair = PortalLink.of(UUID.randomUUID(), gate(0, -59.5, 5, 1), gate(23, -49.5, 6, -1),
                Level.OVERWORLD, Level.NETHER);
        var route = PortalLiftRoute.find(List.of(pair), Level.OVERWORLD, new BlockPos(2, -30, 0)).orElseThrow();
        assertNull(route.otherBeltShaft(29.75));
        assertNull(route.otherBeltShaft(30.25));
    }

    @Test
    void localBeltRecyclerDoesNotMirrorBetweenTwoShaftsOfAForeignLevel() {
        var first = PortalLink.of(UUID.randomUUID(), gate(0, -59.5, 5, 1), gate(23, -49.5, 6, -1),
                Level.OVERWORLD, Level.NETHER);
        var second = PortalLink.of(UUID.randomUUID(), gate(18, -59.5, 6, 1), gate(63, 55.5, -3, -1),
                Level.NETHER, Level.NETHER);
        var route = PortalLiftRoute.find(List.of(first, second), Level.OVERWORLD,
                new BlockPos(2, -30, 0)).orElseThrow();
        assertEquals(2, route.hops().size());
        assertEquals(39.5, route.hops().getLast().ropeCut());
        assertNull(route.otherBeltShaft(39.75));
        assertNull(route.otherBeltShaft(40.25));
    }

    private static PortalEndpoint gate(int x, double y, int z, int sign) {
        return PortalEndpoint.world(new Vector3d(x, y, z), new Vector3d(sign, 0, 0),
                new Vector3d(0, 0, -1), 5, 5);
    }

    @Test
    void twoGatesShareMotorOffsetsAndMapTheLandingOutsideTheAperture() {
        var motor = new BlockPos(2, -30, 0);
        var one = PortalLiftPathTest.link(gate(0, -59.5, 5, 1), gate(23, -49.5, 6, -1));
        var two = PortalLink.of(UUID.randomUUID(), gate(18, -59.5, 6, 1), gate(63, 55.5, -3, -1),
                Level.OVERWORLD, Level.NETHER);
        var reverse = PortalLink.of(UUID.randomUUID(), one.pairId(), one.b(), one.a(), one.dimB(), one.dimA());
        var links = List.of(two, reverse, one);
        var route = PortalLiftRoute.find(links, Level.OVERWORLD, motor, 100).orElseThrow();
        assertEquals(2, route.hops().size());
        assertEquals(0, route.index(29));
        assertEquals(1, route.index(29.1));
        assertEquals(1, route.index(39));
        assertEquals(2, route.index(39.1));
        assertEquals(new Vec3(20, -58, 1), route.anchor(37));
        assertEquals(new Vec3(60, 50, -8), route.anchor(44));
        var last = route.shafts().get(2);
        assertEquals(Level.NETHER, last.dimension());
        assertEquals(125, last.rise());
        assertEquals(new BlockPos(60, 50, -9), last.mapBlock(new BlockPos(2, -75, -1)));
        assertEquals(Direction.SOUTH, last.rotate(Direction.SOUTH));
        assertEquals(1, PortalLiftRoute.find(links, Level.OVERWORLD, motor, 35).orElseThrow().hops().size());
        assertEquals(2, route.index(44));
        assertEquals(0, route.index(3));
    }

    @Test
    void followOnlyExitsBelowTheLastArrivalAndComposeTurns() {
        var first = PortalLiftPathTest.link(gate(0, 70.5, 5, 1), PortalEndpoint.world(
                new Vector3d(100, 120.5, 205), new Vector3d(0, 0, -1), new Vector3d(1, 0, 0), 5, 5));
        var second = PortalLink.of(UUID.randomUUID(), gate(100, 110.5, 205, 1), PortalEndpoint.world(
                new Vector3d(300, 80.5, 305), new Vector3d(0, 0, -1), new Vector3d(1, 0, 0), 5, 5),
                Level.OVERWORLD, Level.NETHER);
        var above = PortalLiftPathTest.link(gate(100, 124.5, 205, 1), gate(30, 50.5, 30, -1));
        var route = PortalLiftRoute.find(List.of(above, first, second), Level.OVERWORLD, new BlockPos(2, 80, 2)).orElseThrow();
        var last = route.shafts().getLast();
        assertEquals(Direction.WEST, last.rotate(Direction.EAST));
        assertEquals(new BlockPos(300, 85, 302), last.mapBlock(new BlockPos(4, 65, 2)));
        assertEquals(2, route.hops().size());
        assertEquals(1, route.fitting(List.of(new BlockPos(0,0,0))).index(12));
    }
}
