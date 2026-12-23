package com.aeroportal.compat.create;

import static org.junit.jupiter.api.Assertions.*;

import com.aeroportal.portal.PortalGeometry;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

class PortalRailCurveTest {
    private static final PortalGeometry SOURCE = new PortalGeometry(new Vector3d(0, 64, .5),
            new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 10, 5);
    private static final PortalGeometry EXIT = new PortalGeometry(new Vector3d(30.5, 70, 20),
            new Vector3d(0, 0, -1), new Vector3d(0, 1, 0), 10, 5);

    private static Vec3 p(double x, double z) {
        return new Vec3(x, 64, z);
    }

    @Test
    void tangentEndpointOnlyBindsOnTheAperture() {
        var a = new PortalRailCurve(p(1, 4.5), p(1, 2.5), p(3, .5), p(5, .5));
        var split = a.crossing(SOURCE, EXIT).orElseThrow();
        assertEquals(1, split.t());
        assertEquals(a, split.before());
        assertNull(split.after());
        assertEquals(new Vec3(30.5, 70, 15), split.exit());
        assertTrue(new PortalRailCurve(p(9, 4), p(10, 3), p(11, .5), p(12, .5))
                .crossing(SOURCE, EXIT).isEmpty());
    }

    @Test
    void obliqueIntersectionPreservesBothIndependentHandlesAndYaw() {
        var curve = new PortalRailCurve(p(1, 4.5), p(2, 4.5), p(4, -3.5), p(8, -3.5));
        var cut = curve.crossing(SOURCE, EXIT).orElseThrow();
        assertEquals(.5, cut.t(), 1e-11);
        assertEquals(0, cut.before().end().distanceTo(p(3.375, .5)), 1e-10);
        assertEquals(0, cut.exit().distanceTo(new Vec3(30.5, 70, 13.375)), 1e-10);
        assertEquals(0, cut.after().c1().distanceTo(new Vec3(32.5, 70, 14.5)), 1e-10);
        assertEquals(0, cut.after().c2().distanceTo(new Vec3(34.5, 70, 16)), 1e-10);
        for (int i = 0; i <= 20; i++) {
            double t = i / 20.0;
            assertEquals(0, cut.before().at(t).distanceTo(curve.at(t / 2)), 1e-9);
            Vec3 original = curve.at(.5 + t / 2);
            assertEquals(0, cut.after().at(t).distanceTo(new Vec3(31 - original.z, 70, 10 + original.x)), 1e-9);
        }
    }

    @Test
    void offCenterRootDoesNotSnapToTheHalfBlockGrid() {
        var curve = new PortalRailCurve(p(1, 1.5), p(2, 1.5), p(4, 1.5), p(8, -6.5));
        assertEquals(.5, curve.crossing(SOURCE, EXIT).orElseThrow().t(), 1e-10);
        var linear = new PortalRailCurve(p(1, 1.5), p(2, .5), p(3, -.5), p(4, -1.5));
        assertEquals(1.0 / 3, linear.crossing(SOURCE, EXIT).orElseThrow().t(), 1e-10);
    }

    @Test
    void noRoutesForGrazingCoplanarOrAmbiguousMultipleCrossings() {
        assertTrue(new PortalRailCurve(p(1, 3.5), p(2, -.5), p(4, -.5), p(8, 3.5))
                .crossing(SOURCE, EXIT).isEmpty());
        assertTrue(new PortalRailCurve(p(1, .5), p(2, .5), p(4, .5), p(8, .5))
                .crossing(SOURCE, EXIT).isEmpty());
        assertTrue(new PortalRailCurve(p(1, 1.5), p(2, -3.5), p(4, 4.5), p(8, -.5))
                .crossing(SOURCE, EXIT).isEmpty());
    }
}
