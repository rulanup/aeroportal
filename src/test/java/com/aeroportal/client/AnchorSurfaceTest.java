package com.aeroportal.client;

import com.aeroportal.portal.PortalGeometry;
import net.minecraft.core.BlockPos;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class AnchorSurfaceTest {
    @Test void finalStripEndsExactlyAtConfirmedDimensions() {
        PortalGeometry g = new PortalGeometry(new Vector3d(100.6, 7, 2.5),
                new Vector3d(1,0,0),new Vector3d(0,1,0),2.25,2.5);
        var q=PortalSurfaceRenderer.cellCorners(g,2,2,0);
        assertEquals(102.85,q[2].x,1e-8);
        assertEquals(9.5,q[2].y,1e-8);
        assertEquals(new BlockPos(102,9,2),PortalSurfaceRenderer.sampleCell(g,2,2));
    }
}
