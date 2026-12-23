package com.aeroportal.compat.pipe;

import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalLink;
import java.util.List;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PipeLayoutTest {
    private static final PortalEndpoint WALL = PortalEndpoint.world(new Vector3d(-3, 10, 7.5),
            new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 3, 2);
    private static final PortalEndpoint FLOOR = PortalEndpoint.world(new Vector3d(100, 25, -2),
            new Vector3d(1, 0, 0), new Vector3d(0, 0, -1), 3, 2);

    private PortalLink link(PortalEndpoint a, PortalEndpoint b) {
        return PortalLink.of(UUID.randomUUID(), a, b, Level.OVERWORLD, Level.NETHER);
    }

    @Test
    void mapsWallCellsToFloorWithMirroredWidthAndCorrectDepth() {
        var pair = link(WALL, FLOOR);
        var reverse = PortalLink.of(UUID.randomUUID(), pair.pairId(), FLOOR, WALL, Level.NETHER, Level.OVERWORLD);
        var cells = PipeLayout.build(List.of(pair, reverse), true);
        assertEquals(6, cells.size());
        assertEquals(new PipeLayout.Mouth(Level.OVERWORLD, new BlockPos(-3,10,7), Direction.SOUTH), cells.getFirst().first());
        assertEquals(new PipeLayout.Mouth(Level.NETHER, new BlockPos(102,24,-3), Direction.UP), cells.getFirst().second());
        assertEquals(new BlockPos(100,24,-4), cells.getLast().second().cell());
        assertTrue(PipeLayout.build(List.of(reverse), true).contains(
                new PipeLayout.Pair(cells.getFirst().second(), cells.getFirst().first())));
    }

    @Test
    void identicalCoordinatesInDifferentLevelsAreNotTheSamePipe() {
        var pair = link(WALL, WALL);
        var cells = PipeLayout.build(List.of(pair), true);
        assertEquals(6, cells.size());
        assertEquals(cells.get(2).first().cell(), cells.get(2).second().cell());
        assertTrue(PipeLayout.build(List.of(pair), false).isEmpty());
    }

    @Test
    void rejectsFloatingDifferentlySizedAndMovingApertures() {
        var shifted = PortalEndpoint.world(new Vector3d(100.1,25,-2), FLOOR.axisW(), FLOOR.axisH(), 3, 2);
        var smaller = PortalEndpoint.world(FLOOR.localOrigin(), FLOOR.axisW(), FLOOR.axisH(), 2, 2);
        var ship = PortalEndpoint.onSubLevel(UUID.randomUUID(), FLOOR.localOrigin(), FLOOR.axisW(), FLOOR.axisH(), 3, 2);
        assertTrue(PipeLayout.build(List.of(link(WALL, shifted), link(WALL, smaller), link(WALL, ship)), true).isEmpty());
    }
}
