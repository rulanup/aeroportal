package com.aeroportal.client;

import com.aeroportal.portal.PortalEndpoint;
import com.aeroportal.portal.ObsidianFrameScanner;
import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalDoorGeometry;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.portal.PortalFrameProvider;
import com.aeroportal.portal.PortalApertureCells;
import com.aeroportal.portal.PortalTransform;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.BlockPos.MutableBlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PortalApertureClipMathTest {

    private static final ResourceKey<Level> OVERWORLD = ResourceKey.create(
            Registries.DIMENSION, ResourceLocation.parse("minecraft:overworld"));
    private static final ResourceKey<Level> NETHER = ResourceKey.create(
            Registries.DIMENSION, ResourceLocation.parse("minecraft:the_nether"));
    private static final PortalFrameProvider IDENTITY = space -> java.util.Optional.empty();

    private static PortalGeometry scannedCenteredDoor(double planeZ, boolean builderOnPositiveZ) {
        int layerZ = (int) Math.floor(planeZ);
        Set<BlockPos> obsidian = new HashSet<>();
        for (int x = 0; x <= 3; x++) {
            for (int y = 64; y <= 68; y++) {
                if (x == 0 || x == 3 || y == 64 || y == 68) {
                    obsidian.add(new BlockPos(x, y, layerZ));
                }
            }
        }
        Vector3d builderEye = new Vector3d(2.0, 66.0,
                planeZ + (builderOnPositiveZ ? 4.0 : -4.0));
        Vector3d look = new Vector3d(0.0, -0.3, builderOnPositiveZ ? -1.0 : 1.0).normalize();
        ObsidianFrameScanner.FullClassifier classifier = new ObsidianFrameScanner.FullClassifier() {
            @Override
            public boolean isFrame(BlockPos pos) {
                return obsidian.contains(pos);
            }

            @Override
            public boolean isOpen(BlockPos pos) {
                return !obsidian.contains(pos);
            }
        };
        var match = ObsidianFrameScanner.scan(classifier, OVERWORLD,
                new BlockPos(1, 64, layerZ), net.minecraft.core.Direction.UP, builderEye, look);
        assertTrue(match.isPresent(), "the scanner fixture must form a closed obsidian frame");
        PortalDoorGeometry door = match.orElseThrow().door();
        return new PortalGeometry(door.origin(), door.axisW(), door.axisH(), door.width(), door.height());
    }

    @Test
    void buildIncludesCenteredApertureCellsForBothEndpointsIndependently() {
        PortalLink link = link(endpointAt(100, 64, 10.5, 1, 0, 0),
                endpointAt(200, 64, 30.5, -1, 0, 0), OVERWORLD, OVERWORLD);

        PortalApertureClipMath.BuildResult result = PortalApertureClipMath.build(
                List.of(link), OVERWORLD, IDENTITY);

        assertEquals(Set.of(
                new BlockPos(100, 64, 10), new BlockPos(101, 64, 10),
                new BlockPos(100, 65, 10), new BlockPos(101, 65, 10),
                new BlockPos(198, 64, 30), new BlockPos(199, 64, 30),
                new BlockPos(198, 65, 30), new BlockPos(199, 65, 30)),
                result.planes().keySet());
        assertEquals(1.0, result.planeAt(new BlockPos(100, 64, 10)).nz(), 1.0e-9);
        assertEquals(-1.0, result.planeAt(new BlockPos(198, 64, 30)).nz(), 1.0e-9);
        assertTrue(result.ambiguousPositions().isEmpty());
    }

    @Test
    void buildResultCopiesMutableBlockPositionsIntoItsSnapshot() {
        MutableBlockPos planePosition = new MutableBlockPos(1, 2, 3);
        MutableBlockPos ambiguousPosition = new MutableBlockPos(4, 5, 6);
        PortalApertureClipMath.Plane plane = new PortalApertureClipMath.Plane(0, 0, 1, -3);
        Map<BlockPos, PortalApertureClipMath.Plane> planes = new HashMap<>();
        planes.put(planePosition, plane);
        Set<BlockPos> ambiguousPositions = new HashSet<>();
        ambiguousPositions.add(ambiguousPosition);

        PortalApertureClipMath.BuildResult snapshot =
                new PortalApertureClipMath.BuildResult(planes, ambiguousPositions);
        planePosition.set(10, 20, 30);
        ambiguousPosition.set(40, 50, 60);
        planes.clear();
        ambiguousPositions.clear();

        assertEquals(plane, snapshot.planeAt(new BlockPos(1, 2, 3)));
        assertEquals(Set.of(new BlockPos(1, 2, 3)), snapshot.planes().keySet());
        assertEquals(Set.of(new BlockPos(4, 5, 6)), snapshot.ambiguousPositions());
    }

    @Test
    void buildIgnoresNonCenteredAndCrossDimensionEndpoints() {
        PortalLink boundary = link(boundaryAt(20, 70, 4),
                endpointAt(40, 70, 8.5, 1, 0, 0), OVERWORLD, OVERWORLD);
        PortalLink crossDimension = link(endpointAt(60, 70, 12.5, 1, 0, 0),
                endpointAt(80, 70, 16.5, 1, 0, 0), OVERWORLD, NETHER);

        PortalApertureClipMath.BuildResult result = PortalApertureClipMath.build(
                List.of(boundary, crossDimension), OVERWORLD, IDENTITY);

        assertEquals(Set.of(new BlockPos(40, 70, 8), new BlockPos(41, 70, 8),
                        new BlockPos(40, 71, 8), new BlockPos(41, 71, 8)),
                result.planes().keySet());
        assertTrue(result.ambiguousPositions().isEmpty());
    }

    @Test
    void planeCoefficientsMatchPortalSignedDistanceAndFlipWithNormal() {
        PortalGeometry geometry = geometryAt(2, 3, 10.5, 1, 0, 0);
        PortalApertureClipMath.Plane plane = PortalApertureClipMath.Plane.from(geometry);

        assertEquals(0.0, plane.nx(), 1.0e-9);
        assertEquals(0.0, plane.ny(), 1.0e-9);
        assertEquals(1.0, plane.nz(), 1.0e-9);
        assertEquals(-10.5, plane.w(), 1.0e-9);
        assertEquals(0.0, plane.signedDistance(geometry.origin()), 1.0e-9);
        assertEquals(1.0, plane.signedDistance(new Vector3d(2, 3, 11.5)), 1.0e-9);
        assertEquals(-1.0, plane.signedDistance(new Vector3d(2, 3, 9.5)), 1.0e-9);
        assertEquals(-1.0, PortalApertureClipMath.Plane.from(geometry.flipped())
                .signedDistance(new Vector3d(2, 3, 11.5)), 1.0e-9);
    }

    @Test
    void clipPolygonKeepsPositiveHalfAndInterpolatesCrossings() {
        PortalApertureClipMath.Plane plane = new PortalApertureClipMath.Plane(0, 0, 1, 0);
        List<PortalApertureClipMath.ClipVertex> clipped = PortalApertureClipMath.clipPolygon(plane, List.of(
                new Vector3d(-1, -1, -1), new Vector3d(1, -1, 3),
                new Vector3d(1, 1, 3), new Vector3d(-1, 1, -1)));

        assertEquals(4, clipped.size());
        assertEquals(0.0, clipped.get(0).position().z, 1.0e-9);
        assertEquals(-1.0, clipped.get(0).position().y, 1.0e-9);
        assertEquals(-0.5, clipped.get(0).position().x, 1.0e-9);
        assertEquals(0, clipped.get(0).edgeStart());
        assertEquals(1, clipped.get(0).edgeEnd());
        assertEquals(0.25, clipped.get(0).interpolation(), 1.0e-9);
        assertEquals(3.0, clipped.get(1).position().z, 1.0e-9);
        assertEquals(3.0, clipped.get(2).position().z, 1.0e-9);
        assertEquals(0.0, clipped.get(3).position().z, 1.0e-9);
        assertEquals(2, clipped.get(3).edgeStart());
        assertEquals(3, clipped.get(3).edgeEnd());
        assertEquals(0.75, clipped.get(3).interpolation(), 1.0e-9);
        assertTrue(clipped.stream().allMatch(vertex -> plane.signedDistance(vertex.position()) >= -1.0e-9));
    }

    @Test
    void clipPolygonKeepsMixedCoplanarPositiveAndNegativeVertices() {
        PortalApertureClipMath.Plane plane = new PortalApertureClipMath.Plane(0, 0, 1, 0);
        List<PortalApertureClipMath.ClipVertex> clipped = PortalApertureClipMath.clipPolygon(plane, List.of(
                new Vector3d(-1, -1, 0), new Vector3d(1, -1, 2),
                new Vector3d(1, 1, -2), new Vector3d(-1, 1, 0)));

        assertEquals(4, clipped.size());
        assertEquals(new Vector3d(-1, -1, 0), clipped.get(0).position());
        assertEquals(new Vector3d(1, -1, 2), clipped.get(1).position());
        assertEquals(new Vector3d(1, 0, 0), clipped.get(2).position());
        assertEquals(new Vector3d(-1, 1, 0), clipped.get(3).position());
        assertEquals(1, clipped.get(2).edgeStart());
        assertEquals(2, clipped.get(2).edgeEnd());
        assertEquals(0.5, clipped.get(2).interpolation(), 1.0e-9);
    }

    @Test
    void clipPolygonKeepsCoplanarVerticesAndDropsNegativeOnlyPolygon() {
        PortalApertureClipMath.Plane plane = new PortalApertureClipMath.Plane(0, 0, 1, 0);

        List<PortalApertureClipMath.ClipVertex> coplanar = PortalApertureClipMath.clipPolygon(plane, List.of(
                new Vector3d(0, 0, 0), new Vector3d(1, 0, 0), new Vector3d(1, 1, 0)));
        List<PortalApertureClipMath.ClipVertex> negative = PortalApertureClipMath.clipPolygon(plane, List.of(
                new Vector3d(0, 0, -1), new Vector3d(1, 0, -1), new Vector3d(1, 1, -1)));

        assertEquals(3, coplanar.size());
        assertTrue(negative.isEmpty());
    }

    @Test
    void conflictingPlanesForOneCellFailOpen() {
        PortalGeometry facingPositive = geometryAt(0, 0, 0.5, 1, 0, 0);
        PortalGeometry facingNegative = new PortalGeometry(new Vector3d(2, 0, 0.5),
                new Vector3d(-1, 0, 0), new Vector3d(0, 1, 0), 2, 2);
        PortalLink link = link(PortalEndpoint.world(facingPositive.origin(), facingPositive.axisW(),
                        facingPositive.axisH(), 2, 2),
                PortalEndpoint.world(facingNegative.origin(), facingNegative.axisW(),
                        facingNegative.axisH(), 2, 2), OVERWORLD, OVERWORLD);

        PortalApertureClipMath.BuildResult result = PortalApertureClipMath.build(
                List.of(link), OVERWORLD, IDENTITY);

        assertNull(result.planeAt(new BlockPos(0, 0, 0)));
        assertTrue(result.ambiguousPositions().contains(new BlockPos(0, 0, 0)));
    }

    @Test
    void dynamicApertureCullingIsScopedToPortalPassAndUsesTheDoorwayBlockCenter() {
        PortalGeometry destination = geometryAt(0, 0, 0.5, 1, 0, 0);
        BlockPos aperture = new BlockPos(0, 0, 0);
        Vector3d doorwayBlockCenter = new Vector3d(0.5, 0.5, 0.5);
        assertEquals(0.0, destination.signedDistance(doorwayBlockCenter), 1.0e-9,
                "the centered aperture block center must lie on d=0");

        assertTrue(PortalApertureClipMath.shouldRenderDynamicInPortalPass(
                false, true, destination, aperture, new Vector3d(0, 0, 0)),
                "the main-world pass must always keep the complete aperture instance visible");
        assertTrue(PortalApertureClipMath.shouldRenderDynamicInPortalPass(
                true, false, destination, aperture, new Vector3d(0, 0, 0)),
                "cross-dimension terrain passes do not cull local kinetic instances");
        assertFalse(PortalApertureClipMath.shouldRenderDynamicInPortalPass(
                true, true, destination, aperture, new Vector3d(0, 0, 0)),
                "only the same-dimension portal pass hides an instance from behind the exit plane");
        assertTrue(PortalApertureClipMath.shouldRenderDynamicInPortalPass(
                true, true, destination, aperture, new Vector3d(0, 0, 0.5)),
                "an on-plane camera is not classified as behind the plane");
        assertTrue(PortalApertureClipMath.shouldRenderDynamicInPortalPass(
                true, true, destination, new BlockPos(4, 0, 0), new Vector3d(0, 0, 0)),
                "only cells belonging to the active exit aperture are considered");
    }

    @Test
    void shaftClipPlanesKeepComplementaryLocalAndPortalExitHalves() {
        PortalGeometry source = scannedCenteredDoor(10.5, true);
        PortalGeometry rawDestination = scannedCenteredDoor(30.5, true);
        BlockPos sourceCell = PortalApertureCells.blockAt(source, 1, 1);
        BlockPos exitCell = PortalApertureCells.blockAt(rawDestination, 1, 1);
        PortalApertureClipMath.Plane sourcePlane = PortalApertureClipMath.Plane.from(source);
        PortalApertureClipMath.Plane rawExitPlane = PortalApertureClipMath.Plane.from(rawDestination);

        PortalApertureClipMath.ShaftClip mainClip = PortalApertureClipMath.shaftClip(
                null, sourcePlane, sourceCell);
        assertEquals(sourcePlane.flipped(), mainClip.plane(),
                "main-world shaft clipping keeps raw d<=0 via a positive-kept flipped plane");
        assertFalse(mainClip.seamOnly());
        assertNull(PortalApertureClipMath.shaftClip(null, null, sourceCell.offset(4, 0, 0)),
                "a shaft next to the real aperture is not portal-clipped");

        // Front-facing source raw d<0 flips both directed geometries. The exit positive half then
        // maps to source raw d>0, complementary to the main local raw d<=0 half.
        PortalGeometry directedSource = source.flipped();
        PortalGeometry directedExit = rawDestination.flipped();
        PortalRenderContext.clear();
        try {
            PortalRenderContext.push(directedSource, directedExit, new net.minecraft.world.phys.Vec3(2, 66, 22),
                    null, null, null, true);
            PortalApertureClipMath.ShaftClip exitClip = PortalApertureClipMath.shaftClip(
                    PortalRenderContext.current(), rawExitPlane, exitCell);
            assertEquals(PortalApertureClipMath.Plane.from(directedExit), exitClip.plane(),
                    "the active FBO exit keeps its directed positive half-space");
            assertFalse(exitClip.seamOnly(),
                    "opposed raw and directed normals retain the same physical half-space");

            for (double sourceDistance : new double[]{0.25, -0.25}) {
                Vector3d sourcePoint = new Vector3d(source.origin())
                        .fma(1.5, source.axisW()).fma(1.5, source.axisH())
                        .fma(sourceDistance, source.normal());
                Vector3d mapped = PortalTransform.mapPosition(directedSource, directedExit, sourcePoint);
                double rawLocalDistance = sourcePlane.signedDistance(sourcePoint);
                double exitDistance = exitClip.plane().signedDistance(mapped);
                assertEquals(rawLocalDistance, exitDistance, 1.0e-9,
                        "PortalTransform maps the exit positive half to source raw d>0");
                assertTrue(exitDistance > 0.0 ? rawLocalDistance > 0.0 : rawLocalDistance < 0.0,
                        "main raw d<=0 and exit mapped raw d>0 halves do not overlap");
            }

            PortalGeometry nestedLocal = scannedCenteredDoor(50.5, true);
            BlockPos nestedCell = PortalApertureCells.blockAt(nestedLocal, 0, 0);
            PortalApertureClipMath.Plane nestedRaw = PortalApertureClipMath.Plane.from(nestedLocal);
            PortalApertureClipMath.ShaftClip nestedLocalClip = PortalApertureClipMath.shaftClip(
                    PortalRenderContext.current(), nestedRaw, nestedCell);
            assertEquals(nestedRaw.flipped(), nestedLocalClip.plane(),
                    "an unrelated local aperture in the FBO keeps raw d<=0");
            assertFalse(nestedLocalClip.seamOnly());

            PortalRenderContext.push(directedSource, nestedLocal.flipped(), new net.minecraft.world.phys.Vec3(2, 66, 42),
                    null, null, null, true);
            BlockPos nestedExitCell = PortalApertureCells.blockAt(nestedLocal.flipped(), 1, 1);
            PortalApertureClipMath.ShaftClip nestedExitClip = PortalApertureClipMath.shaftClip(
                    PortalRenderContext.current(), nestedRaw, nestedExitCell);
            assertEquals(PortalApertureClipMath.Plane.from(nestedLocal.flipped()), nestedExitClip.plane(),
                    "nested FBO selects its own active exit plane");
            assertFalse(nestedExitClip.seamOnly());
            PortalRenderContext.pop();
            assertEquals(PortalApertureClipMath.Plane.from(directedExit),
                    PortalApertureClipMath.shaftClip(
                            PortalRenderContext.current(), rawExitPlane, exitCell).plane(),
                    "popping a nested view restores the parent exit half-space");
            PortalRenderContext.pop();
            assertEquals(mainClip, PortalApertureClipMath.shaftClip(
                    PortalRenderContext.current(), sourcePlane, sourceCell),
                    "popping the final FBO restores the main-world raw d<=0 half");
            assertNull(PortalApertureClipMath.shaftClip(
                    PortalRenderContext.current(), null, sourceCell.offset(4, 0, 0)),
                    "a final pop leaves no stale clip plane for an adjacent shaft");

            PortalRenderContext.push(directedSource, rawDestination, new net.minecraft.world.phys.Vec3(2, 66, 22),
                    null, null, null, true);
            PortalApertureClipMath.ShaftClip seamClip = PortalApertureClipMath.shaftClip(
                    PortalRenderContext.current(), rawExitPlane, exitCell);
            assertTrue(seamClip.seamOnly(),
                    "same-oriented raw and directed exit normals impose opposed half-spaces meeting only at d=0");
            assertEquals(PortalApertureClipMath.Plane.from(rawDestination), seamClip.plane());
        } finally {
            PortalRenderContext.clear();
        }

    }

    private static PortalGeometry geometryAt(double x, double y, double z,
                                             double wx, double wy, double wz) {
        return new PortalGeometry(new Vector3d(x, y, z), new Vector3d(wx, wy, wz),
                new Vector3d(0, 1, 0), 2, 2);
    }

    private static PortalEndpoint endpointAt(double x, double y, double z,
                                             int wx, int wy, int wz) {
        PortalGeometry geometry = geometryAt(x, y, z, wx, wy, wz);
        return PortalEndpoint.world(geometry.origin(), geometry.axisW(), geometry.axisH(), 2, 2);
    }

    private static PortalEndpoint boundaryAt(double x, double y, double z) {
        return PortalEndpoint.world(new Vector3d(x, y, z), new Vector3d(1, 0, 0),
                new Vector3d(0, 1, 0), 2, 2);
    }

    private static PortalLink link(PortalEndpoint a, PortalEndpoint b,
                                   ResourceKey<Level> dimA, ResourceKey<Level> dimB) {
        UUID id = UUID.randomUUID();
        return PortalLink.of(id, a, b, dimA, dimB);
    }
}
