package com.aeroportal.portal;

import org.joml.Vector3d;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

class PortalExitPlacementTest {
    private final PortalGeometry a=new PortalGeometry(new Vector3d(),new Vector3d(1,0,0),new Vector3d(0,1,0),2,3);
    private final PortalGeometry b=new PortalGeometry(new Vector3d(32,0,0),new Vector3d(1,0,0),new Vector3d(0,1,0),2,3);
    @Test
    void verticalAabbSupportProjectsWorldVerticalHeightOntoArbitraryDoorAxes() {
        assertEquals(0.3, PortalTransform.verticalAabbSupport(new Vector3d(0, 0, 1), 0.6, 1.8), 1e-12,
                "水平门面内水平轴 ay=0 时，竖直玩家盒投影半径应为半宽 0.3");
        assertEquals(0.9, PortalTransform.verticalAabbSupport(new Vector3d(0, 1, 0), 0.6, 1.8), 1e-12,
                "竖直世界轴的投影半径应为玩家半高");
        assertEquals(0.5 * (0.6 * Math.sqrt(0.5) + 1.8 * Math.sqrt(0.5)),
                PortalTransform.verticalAabbSupport(new Vector3d(Math.sqrt(0.5), Math.sqrt(0.5), 0), 0.6, 1.8), 1e-12);
    }

    @Test
    void playerFeetMappedViaEyePreserveEyeAcrossWallFloorAndCeiling() {
        PortalGeometry wall = new PortalGeometry(new Vector3d(), new Vector3d(1, 0, 0),
                new Vector3d(0, 1, 0), 2, 3);
        PortalGeometry floor = new PortalGeometry(new Vector3d(10, 64, 0), new Vector3d(1, 0, 0),
                new Vector3d(0, 0, 1), 2, 3);
        PortalGeometry ceiling = new PortalGeometry(new Vector3d(-10, 80, 0), new Vector3d(-1, 0, 0),
                new Vector3d(0, 0, 1), 2, 3);
        Vector3d feet = wall.fromLocal(new Vector3d(1, 0.9, 0));
        double eyeHeight = 1.62;
        for (PortalGeometry dst : new PortalGeometry[]{floor, ceiling}) {
            Vector3d feetOut = PortalTransform.mapPlayerFeetViaEye(wall, dst, feet, eyeHeight);
            Vector3d eyeInMapped = PortalTransform.mapPosition(wall, dst, new Vector3d(feet).add(0, eyeHeight, 0));
            Vector3d eyeOut = new Vector3d(feetOut).add(0, eyeHeight, 0);
            assertEquals(0.0, eyeInMapped.distance(eyeOut), 1e-10, "eye position must be the mapped rigid point");
            Vector3d roundTrip = PortalTransform.mapPlayerFeetViaEye(dst, wall, feetOut, eyeHeight);
            assertEquals(0.0, roundTrip.distance(feet), 1e-9, "eye-anchored mapping must invert for equal apertures");
        }
    }

    @Test
    void clearPlayerExitMapsEyeExactlyAndFitsHorizontalOneByOneAperture() {
        PortalGeometry wall = new PortalGeometry(new Vector3d(), new Vector3d(1, 0, 0),
                new Vector3d(0, 1, 0), 1, 3);
        PortalGeometry floor = new PortalGeometry(new Vector3d(20, 64, 0), new Vector3d(1, 0, 0),
                new Vector3d(0, 0, 1), 1, 3);
        Vector3d sourceFeet = wall.fromLocal(new Vector3d(0.5, 0.9, -0.2));
        double eyeHeight = 1.62;
        assertTrue(PortalExitPlacement.isPlayerApertureFit(
                new PortalGeometry(new Vector3d(), new Vector3d(1,0,0), new Vector3d(0,0,1), 1, 1),
                new PortalGeometry(new Vector3d(), new Vector3d(1,0,0), new Vector3d(0,0,1), 1, 1)
                        .fromLocal(new Vector3d(.5,.5,0)), .6, 1.8),
                "centered 1x1 floor aperture supports world-vertical AABB with .3 half-width on both in-plane axes");
        Vector3d expectedEye = PortalTransform.mapPosition(wall, floor,
                new Vector3d(sourceFeet).add(0, eyeHeight, 0));
        Vector3d exitFeet = PortalExitPlacement.resolvePlayer(wall, floor, sourceFeet, eyeHeight, 1.0,
                0.6, 1.8, ignored -> true).orElseThrow();
        assertEquals(0.0, new Vector3d(exitFeet).add(0, eyeHeight, 0).distance(expectedEye), 1e-10,
                "a clear horizontal aperture must not add arbitrary vertical clearance or change eye position");
    }

    @Test
    void verticalExitSnapsSmallBottomOverhangToTheAperturePlane() {
        PortalGeometry wall = new PortalGeometry(new Vector3d(10, -59.0, 0),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        Vector3d mappedFeet = wall.fromLocal(new Vector3d(1, -0.04, 0));

        Vector3d snapped = PortalExitPlacement.fitOrSnapPlayerFeetToAperture(wall, mappedFeet,
                0.6, 1.8, 1.0).orElseThrow();
        assertEquals(-59.0, snapped.y, 1e-9, "0.04 below the target sill must snap to local v=0");
        assertTrue(PortalExitPlacement.isPlayerApertureFit(wall, snapped, 0.6, 1.8));
        assertTrue(PortalExitPlacement.resolveMapped(wall, snapped, 1.0, 0.6, 1.8,
                point -> point.y >= -59.0).isPresent(), "a clear snapped sill must remain placeable");
    }

    @Test
    void wallFloorPairMapsFeetPointAtMinusZeroPointZeroFourAndSnapsToBottomEdge() {
        PortalGeometry floor = new PortalGeometry(new Vector3d(0, -59.5, 0),
                new Vector3d(1, 0, 0), new Vector3d(0, 0, -1), 2, 3);
        PortalGeometry wall = new PortalGeometry(new Vector3d(10, -59.0, 0),
                new Vector3d(-1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        Vector3d sourceFeet = floor.fromLocal(new Vector3d(1, 1.58, 0));
        Vector3d rawMappedFeet = PortalTransform.mapPlayerFeetViaEye(floor, wall, sourceFeet, 1.62);
        assertEquals(-59.04, rawMappedFeet.y, 1.0e-8,
                "fixture must match the measured wall-floor bottom overhang");

        Vector3d snapped = PortalExitPlacement.fitOrSnapPlayerFeetToAperture(wall, rawMappedFeet, .6, 1.8, 1.0)
                .orElseThrow(() -> new AssertionError("bottom overhang must fit within configured tolerance"));
        Vector3d landing = PortalExitPlacement.resolveMapped(wall, snapped, 1.0, .6, 1.8,
                point -> point.y >= -59.0).orElseThrow(
                () -> new AssertionError("collision-free snapped wall exit must be placeable"));
        assertEquals(-59.0, landing.y, 1.0e-8, "landing feet must be snapped to destination local v=0");
    }

    @Test
    void floorToWallEyeMappingUsesSharedSillPlacementPipeline() {
        PortalGeometry floor = new PortalGeometry(new Vector3d(0, -59.5, 0),
                new Vector3d(1, 0, 0), new Vector3d(0, 0, -1), 2, 3);
        PortalGeometry wall = new PortalGeometry(new Vector3d(10, -59.0, 0),
                new Vector3d(-1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        Vector3d sourceFeet = floor.fromLocal(new Vector3d(1, 1.58, 0));
        Vector3d raw = PortalTransform.mapPlayerFeetViaEye(floor, wall, sourceFeet, 1.62);
        assertEquals(-59.04, raw.y, 1.0e-8);
        Vector3d snapped = PortalExitPlacement.fitOrSnapPlayerFeetToAperture(wall, raw, .6, 1.8, 1.0).orElseThrow();
        Vector3d resolved = PortalExitPlacement.resolveMapped(wall, snapped, 1.0, .6, 1.8,
                point -> point.y >= -59.0).orElseThrow();
        assertEquals(-59.0, resolved.y, 1.0e-8,
                "only the small target-bottom overhang is absorbed; landing is on local v=0");
    }

    @Test
    void bottomSnapFollowsWorldBottomWhenWallHeightAxisPointsDownward() {
        PortalGeometry invertedWall = new PortalGeometry(new Vector3d(10, -59.0, 0),
                new Vector3d(1, 0, 0), new Vector3d(0, -1, 0), 2, 3);
        Vector3d belowBottom = invertedWall.fromLocal(new Vector3d(1, 3.04, 0));
        Vector3d snapped=PortalExitPlacement.fitOrSnapPlayerFeetToAperture(invertedWall,belowBottom,.6,1.8,1.0)
                .orElseThrow();
        assertEquals(-62.0,snapped.y,1.0e-8,"world-bottom edge is local v=height when axisH points downward");
        assertTrue(PortalExitPlacement.isPlayerApertureFit(invertedWall,snapped,.6,1.8));
    }

    @Test
    void verticalExitRejectsBottomOverhangBeyondTolerance() {
        PortalGeometry wall = new PortalGeometry(new Vector3d(10, -59.0, 0),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        Vector3d mappedFeet = wall.fromLocal(new Vector3d(1, -1.01, 0));
        assertTrue(PortalExitPlacement.fitOrSnapPlayerFeetToAperture(wall, mappedFeet,
                0.6, 1.8, 1.0).isEmpty(), "a 1.01-block overhang must not be clamped through the frame");
    }

    @Test
    void verticalExitSnapDoesNotBypassARealCollision() {
        PortalGeometry wall = new PortalGeometry(new Vector3d(10, -59.0, 0),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        Vector3d mappedFeet = wall.fromLocal(new Vector3d(1, -0.09, 0));
        Vector3d snapped = PortalExitPlacement.fitOrSnapPlayerFeetToAperture(wall, mappedFeet,
                0.6, 1.8, 1.0).orElseThrow();
        assertTrue(PortalExitPlacement.resolveMapped(wall, snapped, 1.0, 0.6, 1.8,
                point -> false).isEmpty(), "aperture snap must not override the actual collision result");
    }

    @Test
    void playerExitRejectsApertureTooNarrowForProjectedBox() {
        PortalGeometry wall = new PortalGeometry(new Vector3d(), new Vector3d(1, 0, 0),
                new Vector3d(0, 1, 0), 1, 3);
        PortalGeometry narrowFloor = new PortalGeometry(new Vector3d(20, 64, 0), new Vector3d(1, 0, 0),
                new Vector3d(0, 0, 1), 0.5, 3);
        assertFalse(PortalExitPlacement.isPlayerApertureFit(narrowFloor,
                narrowFloor.fromLocal(new Vector3d(.25,1.5,0)), .6, 1.8),
                "a width 0.5 floor aperture cannot contain a vertical box with 0.3 half-width across the aperture width");
        assertTrue(PortalExitPlacement.resolvePlayer(wall, narrowFloor, wall.fromLocal(new Vector3d(.25,.9,0)),
                1.62, 1.0, .6, 1.8, ignored -> true).isPresent(),
                "collision placement is separate from the independent aperture-fit decision");
    }

    @Test void clearExitKeepsPointZeroTwoDepthWithoutPointThreePush() {
        var exit=PortalExitPlacement.resolve(a,b,new Vector3d(1,0,-.02),.6,1.8,p->true).orElseThrow();
        assertEquals(33,exit.x,1e-12);assertEquals(0,exit.y,1e-12);assertEquals(.02,exit.z,1e-12);
    }
    @Test void realObstructionRequiresOnlyItsMinimumNormalCorrection() {
        var exit=PortalExitPlacement.resolve(a,b,new Vector3d(1,0,-.02),.6,1.8,p->p.z>=.075).orElseThrow();
        assertEquals(.075,exit.z,1e-5);
    }
    @Test void blockedDestinationIsRejectedRatherThanReturningAnEmbeddedEndpoint() {
        assertTrue(PortalExitPlacement.resolve(a,b,new Vector3d(1,0,-.02),.6,1.8,p->false).isEmpty());
    }
    @ParameterizedTest @ValueSource(doubles={.05,.5,.95})
    void clearPlacementRetainsDistinctOldEndpointsAndCameraPhase(double alpha) {
        Vector3d old=new Vector3d(.8,.2,.3),current=new Vector3d(1,.25,-.2);
        Vector3d mappedOld=PortalTransform.mapPosition(a,b,old);
        Vector3d mappedCurrent=PortalExitPlacement.resolve(a,b,current,.6,1.8,p->true).orElseThrow();
        Vector3d camera=new Vector3d(mappedOld).lerp(mappedCurrent,alpha);
        Vector3d expected=new Vector3d(33.2-.2*alpha,.2+.05*alpha,-.3+.5*alpha);
        assertTrue(camera.distance(expected)<1e-10);
        assertTrue(camera.distance(PortalTransform.mapPosition(a,b,new Vector3d(old).lerp(current,alpha)))<1e-10);
    }
}
