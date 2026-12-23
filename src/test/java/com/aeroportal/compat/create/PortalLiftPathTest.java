package com.aeroportal.compat.create;

import static org.junit.jupiter.api.Assertions.*;

import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.portal.PortalTransform;
import java.util.List;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

class PortalLiftPathTest {
    private static final BlockPos MOTOR = new BlockPos(2, 80, 2);
    private static final PortalEndpoint A = PortalEndpoint.world(new Vector3d(0, 70.5, 5),
            new Vector3d(1, 0, 0), new Vector3d(0, 0, -1), 5, 5);
    private static final PortalEndpoint B = PortalEndpoint.world(new Vector3d(100, 120.5, 205),
            new Vector3d(0, 0, -1), new Vector3d(1, 0, 0), 5, 5);
    private static final PortalLink PAIR = link(A, B);

    static PortalLink link(PortalEndpoint a, PortalEndpoint b) {
        return PortalLink.of(UUID.randomUUID(), a, b, Level.OVERWORLD, Level.OVERWORLD);
    }

    @Test
    void followingCameraCrossesBeforeTheStandingPassengerAndKeepsTheShaftRotation() {
        var route = PortalLiftRoute.find(List.of(PAIR), Level.OVERWORLD, MOTOR).orElseThrow();
        var view = PortalLiftCamera.map(route, 50, new Vec3(102, 118, 202),
                new Vec3(101.5, 120.2, 203.5), new Vec3(98.75, 123, 203.5));
        assertNotNull(view);
        assertEquals(PAIR.pairId(), view.pair());
        assertTrue(view.looksThrough(PAIR));
        var reverse = PortalLink.of(UUID.randomUUID(), PAIR.pairId(), B, A, Level.OVERWORLD, Level.OVERWORLD);
        assertFalse(view.looksThrough(reverse));
        assertFalse(view.looksThrough(link(A, B)));
        assertTrue(view.above());
        assertEquals(120.5, view.plane());
        assertEquals(73.0, view.position().y, 1.e-8);
        var look = view.rotation().transform(new org.joml.Vector3f(0, 0, 1));
        assertEquals(1, look.x, 1.e-6);
        assertTrue(view.protrudes(119.0, 120.7));
        assertFalse(view.protrudes(118, 120.5));
    }

    @Test
    void eyesCanCrossBeforeTheCarAnchorInBothDirections() {
        var route = PortalLiftRoute.find(List.of(PAIR), Level.OVERWORLD, MOTOR).orElseThrow();
        var up = PortalLiftCamera.map(route, 50, new Vec3(102, 119.95, 202),
                new Vec3(102.5, 122, 202.5), new Vec3(102.5, 125, 202.5));
        assertNotNull(up);
        assertEquals(75, up.position().y, 1.e-8);
        var down = PortalLiftCamera.map(route, 0, new Vec3(2, 70.1, 2),
                new Vec3(2.5, 72, 2.5), new Vec3(2.5, 69, 2.5));
        assertNotNull(down);
        assertEquals(119, down.position().y, 1.e-8);
        assertFalse(down.looksThrough(PAIR));
        assertTrue(down.looksThrough(PortalLink.of(UUID.randomUUID(), PAIR.pairId(), B, A,
                Level.OVERWORLD, Level.OVERWORLD)));
        assertFalse(down.above());
        assertTrue(down.protrudes(70.4, 72.1));
        assertFalse(down.protrudes(70.5, 72.1));
    }

    @Test
    void followingCameraRespectsTheFiniteOpeningAndReturnsToOrdinaryView() {
        var route = PortalLiftRoute.find(List.of(PAIR), Level.OVERWORLD, MOTOR).orElseThrow();
        var car = new Vec3(102, 117, 202);
        var focus = new Vec3(100.05, 119.5, 202.5);
        assertNull(PortalLiftCamera.map(route, 50, car, focus, new Vec3(97, 121.5, 202.5)));
        assertNull(PortalLiftCamera.map(route, 50, car, focus, new Vec3(101, 120.5, 202.5)));
        assertNull(PortalLiftCamera.map(route, 50, car, focus, new Vec3(101, 119.8, 202.5)));
        assertNull(PortalLiftCamera.map(route, 0, new Vec3(2, 71, 2), new Vec3(2, 73, 2), new Vec3(2, 76, 2)));
    }

    @Test
    void firstPersonEyeAndFocusCanCoincideAndDoNotDivideByZero() {
        var route = PortalLiftRoute.find(List.of(PAIR), Level.OVERWORLD, MOTOR).orElseThrow();
        var car = new Vec3(102, 118.1, 202);
        var eye = new Vec3(101.5, 120.725, 203.5);
        var v = PortalLiftCamera.map(route, 50, car, eye, eye);
        assertNotNull(v);
        assertEquals(70.725, v.position().y, 1.e-9);
        assertTrue(v.rotation().isFinite());
        var below = new Vec3(101.5, 120.32, 203.5);
        assertNull(PortalLiftCamera.map(route, 50, car, below, below));
    }

    @Test
    void noProjectionForAnUnrelatedOrCrossDimensionCar() {
        var route = PortalLiftRoute.find(List.of(PAIR), Level.OVERWORLD, MOTOR).orElseThrow();
        var cross = PortalLink.of(UUID.randomUUID(), A, B, Level.OVERWORLD, Level.NETHER);
        var across = PortalLiftRoute.find(List.of(cross), Level.OVERWORLD, MOTOR).orElseThrow();
        var player = new Vec3(102.5, 120.3, 202.5);
        var eye = new Vec3(102.5, 123, 202.5);
        assertNull(PortalLiftCamera.map(route, 49, new Vec3(102, 118, 202), player, eye));
        assertNull(PortalLiftCamera.map(route, 50, new Vec3(103, 118, 202), player, eye));
        assertNull(PortalLiftCamera.map(across, 50, new Vec3(102, 118, 202), player, eye));
    }

    @Test
    void cameraUsesTheUprightReturnTransformWhenBothClickedFacesPointUp() {
        var opposite = B.resolveOrEmpty(null).orElseThrow().flipped();
        var other = PortalEndpoint.world(opposite.origin(), opposite.axisW(), opposite.axisH(), 5, 5);
        var route = PortalLiftRoute.find(List.of(link(A, other)), Level.OVERWORLD, MOTOR).orElseThrow();
        var v = PortalLiftCamera.map(route, 50, new Vec3(102, 118, 202),
                new Vec3(102, 120, 202), new Vec3(102, 122, 202));
        assertNotNull(v);
        assertEquals(72, v.position().y, 1.e-8);
        assertEquals(1, v.rotation().transform(new org.joml.Vector3f(0, 1, 0)).y, 1.e-6);
    }

    @Test
    void continuousOffsetUsesTheExitBelowTheCutAndReturnsToTheSource() {
        var path = PortalLiftPath.find(List.of(PAIR), Level.OVERWORLD, MOTOR).orElseThrow();
        assertEquals(new Vec3(2, 70.25, 2), path.anchor(8.75));
        assertEquals(new Vec3(102, 119.75, 202), path.anchor(9.25));
        assertEquals(new Vec3(102, 114, 202), path.anchor(15));
        assertEquals(new Vec3(2, 79, 2), path.anchor(0));
        assertEquals(64, path.logicalY(114));
        assertEquals(9.5, path.ropeCut(), 1e-7);
        assertFalse(path.remoteSegment(9.9));
        assertTrue(path.remoteSegment(10.1));
        assertEquals(193, path.range(-64, 256));
    }

    @Test
    void rotatingTheExitKeepsTheCabUprightAndMapsItsContactColumn() {
        var path = PortalLiftPath.find(List.of(PAIR), Level.OVERWORLD, MOTOR).orElseThrow();
        assertEquals(Direction.SOUTH, path.rotate(Direction.EAST));
        assertEquals(Direction.UP, path.rotate(Direction.UP));
        assertEquals(new BlockPos(102, 115, 204), path.mapBlock(new BlockPos(4, 65, 2)));
        assertTrue(path.fits(List.of(new BlockPos(-2, 0, 2), new BlockPos(2, 4, -2))));
        assertFalse(path.fits(List.of(new BlockPos(3, 0, 0))));
    }

    @Test
    void supportsAPulleyMountedAboveTheOtherMouth() {
        var reverseMotor = new BlockPos(102, 130, 202);

        var path = PortalLiftPath.find(List.of(PAIR), Level.OVERWORLD, reverseMotor).orElseThrow();

        assertEquals(9.5, path.ropeCut(), 1e-7);
        assertEquals(new BlockPos(2, 80, 2), path.projected());
        assertEquals(Direction.NORTH, path.rotate(Direction.EAST));
    }

    @Test
    void picksNearestPlaneAndRejectsMovingOffGridAndUnrelatedLinks() {
        PortalEndpoint higher = PortalEndpoint.world(new Vector3d(0, 74.5, 5), A.axisW(), A.axisH(), 5, 5);
        assertEquals(5.5, PortalLiftPath.find(List.of(PAIR, link(higher, B)), Level.OVERWORLD, MOTOR)
                .orElseThrow().ropeCut(), 1e-7);
        var moving = PortalEndpoint.onSubLevel(UUID.randomUUID(), B.localOrigin(), B.axisW(), B.axisH(), 5, 5);
        var offGrid = PortalEndpoint.world(new Vector3d(100.25, 120.5, 205), B.axisW(), B.axisH(), 5, 5);
        var cross = PortalLink.of(UUID.randomUUID(), A, B, Level.OVERWORLD, Level.NETHER);
        assertTrue(PortalLiftPath.find(List.of(link(A, moving), link(A, offGrid)), Level.OVERWORLD, MOTOR).isEmpty());
        assertTrue(PortalLiftPath.find(List.of(cross), Level.END, MOTOR).isEmpty());
        assertTrue(PortalLiftPath.find(List.of(PAIR), Level.OVERWORLD, MOTOR.east(3)).isEmpty());
    }

    @Test
    void crossingKeepsTheDimensionOfEachMouthEvenWhenOnlyTheReverseLinkIsLoaded() {
        var forward = PortalLink.of(UUID.randomUUID(), A, B, Level.OVERWORLD, Level.NETHER);
        var reverse = PortalLink.of(UUID.randomUUID(), forward.pairId(), B, A, Level.NETHER, Level.OVERWORLD);
        for (var links : List.of(List.of(forward), List.of(reverse), List.of(reverse, forward))) {
            var path = PortalLiftPath.find(links, Level.OVERWORLD, MOTOR).orElseThrow();
            assertEquals(Level.OVERWORLD, path.sourceDimension());
            assertEquals(Level.NETHER, path.targetDimension());
            assertEquals(new Vec3(102, 114, 202), path.anchor(15));
            assertEquals(64, path.logicalY(114));
            assertFalse(path.remote(9));
            assertTrue(path.remote(9.01));
            assertEquals(Level.OVERWORLD, path.directed(false).dimA());
            assertEquals(Level.OVERWORLD, path.directed(true).dimB());
            assertEquals(Level.NETHER, path.directed(true).dimA());
            assertEquals(path, PortalLiftPath.find(List.of(PortalLink.fromTag(path.link().toTag())),
                    Level.OVERWORLD, MOTOR).orElseThrow());
            assertTrue(PortalLiftPath.find(links, Level.NETHER, MOTOR).isEmpty());
            var other = PortalLiftPath.find(links, Level.NETHER, new BlockPos(102, 130, 202)).orElseThrow();
            assertEquals(Level.OVERWORLD, other.targetDimension());
            assertEquals(Direction.EAST, other.rotate(path.rotate(Direction.EAST)));
        }
    }

    @Test
    void wallAndMixedTrainLinksLeaveThePulleyAlone() {
        var wall = PortalEndpoint.world(new Vector3d(0, 68, 2.5),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 5, 5);
        var other = PortalEndpoint.world(new Vector3d(100, 118, 202.5),
                new Vector3d(0, 0, 1), new Vector3d(0, 1, 0), 5, 5);
        var train = PortalLink.of(UUID.randomUUID(), wall, other, Level.OVERWORLD, Level.NETHER);
        var mixed = PortalLink.of(UUID.randomUUID(), A, other, Level.OVERWORLD, Level.NETHER);
        assertTrue(PortalLiftPath.find(List.of(train, mixed), Level.OVERWORLD, MOTOR).isEmpty());
        assertEquals(PAIR, PortalLiftPath.find(List.of(train, mixed, PAIR), Level.OVERWORLD, MOTOR)
                .orElseThrow().link());
    }

    @Test
    void theViewFollowsTheUprightCabRegardlessOfTheClickedFaces() {
        for (var first : List.of(A, flipped(A))) {
            for (var second : List.of(B, flipped(B))) {
                var link = PortalLink.of(UUID.randomUUID(), first, second, Level.OVERWORLD, Level.NETHER);
                var path = PortalLiftPath.find(List.of(link), Level.OVERWORLD, MOTOR).orElseThrow();
                var out = path.directed(false);
                var back = path.directed(true);
                assertEquals(-90, path.angle());
                assertEquals(out.a(), back.b());
                assertEquals(out.b(), back.a());
                var view = PortalTransform.mapViewAcross(out.a().resolveOrEmpty(null).orElseThrow(), out.b().resolveOrEmpty(null).orElseThrow(), 10, 27, 0);
                assertEquals(100, view.yaw(), 1e-4);
                assertEquals(27, view.pitch(), 1e-4);
                var home = PortalTransform.mapViewAcross(back.a().resolveOrEmpty(null).orElseThrow(), back.b().resolveOrEmpty(null).orElseThrow(),
                        view.yaw(), view.pitch(), 0);
                assertEquals(10, home.yaw(), 1e-4);
                assertEquals(27, home.pitch(), 1e-4);
            }
        }
    }

    private static PortalEndpoint flipped(PortalEndpoint endpoint) {
        var face = endpoint.resolveOrEmpty(null).orElseThrow().flipped();
        return PortalEndpoint.world(face.origin(), face.axisW(), face.axisH(), face.width(), face.height());
    }
}
