package com.aeroportal.portal;

import org.joml.Vector3d;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PortalSweptApertureRegressionTest {
    @Test
    void completeSizedDetectorRejectsCrossingWhenTheUprightBoxExtendsBelowTheSill() {
        PortalGeometry door = new PortalGeometry(new Vector3d(), new Vector3d(1,0,0),
                new Vector3d(0,1,0), 2, 3);
        var belowSill = PortalCrossingDetector.detectApertureCrossing(door,
                new Vector3d(1,-0.2,0.2), new Vector3d(1,-0.2,-0.2), 0.6,1.8);
        assertTrue(belowSill.isEmpty(), "the full upright AABB extends beyond the portal sill");

        var centered = PortalCrossingDetector.detectApertureCrossing(door,
                new Vector3d(1,1.0,0.2), new Vector3d(1,1.0,-0.2), 0.6,1.8);
        assertTrue(centered.isPresent(), "a complete upright AABB inside the aperture must cross");
    }
}
