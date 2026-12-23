package com.aeroportal.compat.create;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.aeroportal.compat.create.PortalRailLayout.Mouth;
import com.aeroportal.compat.create.PortalRailLayout.RailPosition;
import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalLink;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

class PortalRailLayoutTest {
    private static final PortalEndpoint SOUTH_DOOR = PortalEndpoint.world(
            new Vector3d(10, 70, 20.5), new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 1, 3);
    private static final RailPosition SOURCE_RAIL = new RailPosition(Level.OVERWORLD, new BlockPos(10, 70, 21));

    @Test
    void mapsNorthboundEntryToTheOutsideOfAnEastFacingExit() {
        PortalEndpoint eastDoor = PortalEndpoint.world(
                new Vector3d(30.5, 80, 42), new Vector3d(0, 0, -1), new Vector3d(0, 1, 0), 1, 3);

        var crossing = frontCrossing(eastDoor);

        assertEquals(new Mouth(SOURCE_RAIL, Direction.NORTH), crossing.first());
        assertEquals(new Mouth(new RailPosition(Level.NETHER, new BlockPos(31, 80, 41)), Direction.WEST),
                crossing.second());
    }

    @Test
    void mapsNorthboundEntryToTheOutsideOfANorthFacingExit() {
        PortalEndpoint northDoor = PortalEndpoint.world(
                new Vector3d(32, 80, 40.5), new Vector3d(-1, 0, 0), new Vector3d(0, 1, 0), 1, 3);

        assertEquals(new Mouth(new RailPosition(Level.NETHER, new BlockPos(31, 80, 39)), Direction.SOUTH),
                frontCrossing(northDoor).second());
    }

    @Test
    void mapsSameLevelMouthsWithoutConfusingTheTwoEnds() {
        assertSameLevelExit(new Vector3d(800, 80, 20.5), new Vector3d(1, 0, 0),
                new BlockPos(800, 80, 21), Direction.NORTH);
        assertSameLevelExit(new Vector3d(30.5, 80, 42), new Vector3d(0, 0, -1),
                new BlockPos(31, 80, 41), Direction.WEST);
        assertSameLevelExit(new Vector3d(32, 80, 40.5), new Vector3d(-1, 0, 0),
                new BlockPos(31, 80, 39), Direction.SOUTH);
    }

    private static void assertSameLevelExit(Vector3d origin, Vector3d width, BlockPos rail, Direction inward) {
        PortalEndpoint exit = PortalEndpoint.world(origin, width, new Vector3d(0, 1, 0), 1, 3);
        var link = PortalLink.of(UUID.randomUUID(), SOUTH_DOOR, exit, Level.OVERWORLD, Level.OVERWORLD);
        var routes = PortalRailLayout.between(link);
        assertEquals(6, routes.size());
        var crossing = routes.stream().filter(c -> c.first().rail().equals(SOURCE_RAIL)).findFirst().orElseThrow();
        var destination = new RailPosition(Level.OVERWORLD, rail);
        assertEquals(new Mouth(destination, inward), crossing.other(SOURCE_RAIL));
        assertEquals(new Mouth(SOURCE_RAIL, Direction.NORTH), crossing.other(destination));
    }

    @Test
    void rejectsCoincidentAndMovingEndpoints() {
        var sameWorld = PortalLink.of(UUID.randomUUID(), SOUTH_DOOR, SOUTH_DOOR, Level.OVERWORLD, Level.OVERWORLD);
        PortalEndpoint moving = PortalEndpoint.onSubLevel(UUID.randomUUID(), SOUTH_DOOR.localOrigin(),
                SOUTH_DOOR.axisW(), SOUTH_DOOR.axisH(), SOUTH_DOOR.width(), SOUTH_DOOR.height());
        var movingLink = PortalLink.of(UUID.randomUUID(), SOUTH_DOOR, moving, Level.OVERWORLD, Level.NETHER);

        assertTrue(PortalRailLayout.between(sameWorld).isEmpty());
        assertTrue(PortalRailLayout.between(movingLink).isEmpty());
    }

    @Test
    void rejectsAnExitThatWouldSnapOntoADifferentRailCenter() {
        PortalEndpoint offGrid = PortalEndpoint.world(
                new Vector3d(30.5, 80, 42.25), new Vector3d(0, 0, -1), new Vector3d(0, 1, 0), 1, 3);
        PortalLink link = PortalLink.of(UUID.randomUUID(), SOUTH_DOOR, offGrid, Level.OVERWORLD, Level.NETHER);

        assertTrue(PortalRailLayout.between(link).isEmpty());
    }

    private static PortalRailLayout.Crossing frontCrossing(PortalEndpoint exit) {
        PortalLink link = PortalLink.of(UUID.randomUUID(), SOUTH_DOOR, exit, Level.OVERWORLD, Level.NETHER);
        return PortalRailLayout.between(link).stream().filter(crossing -> crossing.first().rail().equals(SOURCE_RAIL))
                .findFirst().orElseThrow();
    }
}
