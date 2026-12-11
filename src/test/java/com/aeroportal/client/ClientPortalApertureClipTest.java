package com.aeroportal.client;

import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ClientPortalApertureClipTest {

    @Test
    void snapshotDiffIncludesRemovedAddedAndReorientedCells() {
        BlockPos removed = new BlockPos(1, 2, 3);
        BlockPos added = new BlockPos(7, 8, 9);
        BlockPos reoriented = new BlockPos(4, 5, 6);
        PortalApertureClipMath.BuildResult previous = new PortalApertureClipMath.BuildResult(
                Map.of(removed, new PortalApertureClipMath.Plane(0, 0, 1, 0),
                        reoriented, new PortalApertureClipMath.Plane(0, 0, 1, -10)), Set.of());
        PortalApertureClipMath.BuildResult next = new PortalApertureClipMath.BuildResult(
                Map.of(added, new PortalApertureClipMath.Plane(0, 0, 1, -20),
                        reoriented, new PortalApertureClipMath.Plane(0, 1, 0, -5)), Set.of());

        assertEquals(Set.of(removed, added, reoriented),
                ClientPortalApertureClip.changedPositions(previous, next));
    }
}
