package com.aeroportal.portal;

import org.joml.Vector3d;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PortalSweptApertureRegressionTest {
    @Test
    void completeSizedDetectorAcceptsTorsoWhenFeetAreBelowTheSill() {
        PortalGeometry door = new PortalGeometry(new Vector3d(), new Vector3d(1,0,0),
                new Vector3d(0,1,0), 2, 3);
        var hit = PortalCrossingDetector.detectApertureCrossing(door,
                new Vector3d(1,-0.2,0.2), new Vector3d(1,-0.2,-0.2), 0.6,1.8);
        assertTrue(hit.isPresent(), "point-only rectangle check must not discard a legal torso crossing");
        assertEquals(-0.2, hit.orElseThrow().local().y, 1e-10);
    }
}
