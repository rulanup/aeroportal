package com.aeroportal.portal;

import java.util.function.Predicate;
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
    // ---------------------------------------------------------------------------------------------
    // 混合朝向门对的"两侧兜底"：约定侧被方块挡住时必须退到对侧，而不是把已经发生的穿越判成没发生。
    // 墙↔墙不走兜底（映射是精确刚体，被挡住就是真的没地方站，既有安全契约要求不传送）。
    // ---------------------------------------------------------------------------------------------

    private static PortalGeometry floorDoor() {
        return new PortalGeometry(new Vector3d(9095, -59.5, 101200), new Vector3d(1, 0, 0),
                new Vector3d(0, 0, -1), 2, 3);
    }

    private static PortalGeometry wallDoor() {
        return new PortalGeometry(new Vector3d(9095, -59.0, 101200), new Vector3d(1, 0, 0),
                new Vector3d(0, 1, 0), 2, 3);
    }

    /**
     * 背面被挡住的混合门对：约定侧（背面）不可站时必须退到正面。
     *
     * <p>这条同时钉住"眼位锚定会把落点甩到门另一侧 1.6~1.9 格深处"这个前提：只有先跨过门面，
     * 对侧才可能被找到；单纯换符号再外推 0.32 格永远回不去。
     */
    @Test void mixedDoorExitFallsBackToTheOtherSideWhenTheConventionSideIsBlocked() {
        PortalGeometry floor = floorDoor();
        PortalGeometry wall = wallDoor();
        Vector3d behind = new Vector3d(9096, -59.0, 101198.13);
        assertEquals(-1.87, wall.signedDistance(behind), 1e-9, "夹具落点必须在竖门背面 1.87 格处");
        Predicate<Vector3d> onlyFrontFree = point -> wall.signedDistance(point) > 0.2;

        assertTrue(PortalExitPlacement.resolveMapped(wall, behind, -1.0, .6, 1.8, onlyFrontFree).isEmpty(),
                "约定侧被挡住时必须返回 empty（既有语义）");
        assertTrue(PortalExitPlacement.resolveMapped(wall, behind, 1.0, .6, 1.8, onlyFrontFree).isEmpty(),
                "只换符号不够：外推上限 0.32 格，跨不过 1.87 格的深度差");

        var flipped = PortalExitPlacement.resolveMappedEitherSide(floor, wall, behind, -1.0, .6, 1.8, onlyFrontFree);
        assertTrue(flipped.isPresent(), "混合门对的对侧兜底必须给出落点");
        assertTrue(wall.signedDistance(flipped.get()) > 0.2,
                "兜底落点必须在正面，实际深度=" + wall.signedDistance(flipped.get()));

        var placed = PortalExitPlacement.resolveCrossingEitherSide(floor, wall, behind, -1.0, .6, 1.8, 0.0,
                onlyFrontFree);
        assertTrue(placed.isPresent(), "resolveCrossing 的对侧兜底同样必须给出落点");
        assertTrue(wall.signedDistance(placed.get()) > 0.2,
                "兜底落点必须在正面，实际深度=" + wall.signedDistance(placed.get()));
    }

    /** 约定侧能放下时，兜底版本必须逐位返回约定侧的结果（既有行为不变）。 */
    @Test void mixedDoorExitKeepsTheConventionSideWhenItIsFree() {
        PortalGeometry floor = floorDoor();
        PortalGeometry wall = wallDoor();
        Vector3d inFront = new Vector3d(9096, -59.0, 101200.32);
        var direct = PortalExitPlacement.resolveMapped(wall, inFront, 1.0, .6, 1.8, point -> true).orElseThrow();
        var either = PortalExitPlacement.resolveMappedEitherSide(floor, wall, inFront, 1.0, .6, 1.8,
                point -> true).orElseThrow();
        assertEquals(0.0, either.distance(direct), 0.0, "约定侧可站时必须原样返回，不得改走对侧");
    }

    /** 墙↔墙不做两侧兜底：落点被挡住就是真的没地方站，必须拒绝（既有安全契约）。 */
    @Test void wallToWallExitStaysStrictWhenBlocked() {
        Vector3d behind = new Vector3d(33, 0, 0.0);
        Predicate<Vector3d> nothingFree = point -> false;
        assertTrue(PortalExitPlacement.resolveCrossingEitherSide(a, b, behind, 1.0, .6, 1.8, 0.0, nothingFree)
                        .isEmpty(),
                "墙↔墙落点被挡住时必须拒绝，不得退到墙的另一侧");
        assertTrue(PortalExitPlacement.resolveMappedEitherSide(a, b, behind, 1.0, .6, 1.8, nothingFree).isEmpty(),
                "墙↔墙落点被挡住时必须拒绝，不得退到墙的另一侧");
    }

    /**
     * 落点横向擦边时必须能收进门洞，否则"检测通过、放置失败"会让玩家永久卡在门口。
     *
     * <p>实机姿势：脚位映射到目标竖门 {@code u == 0} 的角上，整只 AABB 横向溢出 0.3 格。
     * 旧路径只有纵向底缘吸附，横向溢出直接返回 empty。
     */
    @Test void feetAtTheAperturePostAreSlidInsideSoTheWholeBodyFits() {
        Vector3d atPost = b.fromLocal(new Vector3d(0, 0, 0));
        assertFalse(PortalExitPlacement.isPlayerApertureFit(b, atPost, .6, 1.8),
                "角上的落点整只 AABB 横向溢出，旧判据必须拒绝");
        Vector3d fitted = PortalExitPlacement.fitPlayerFeetIntoApertureWidth(b, atPost, .6, 1.8);
        assertTrue(PortalExitPlacement.isPlayerApertureFit(b, fitted, .6, 1.8),
                "横向内缩后必须整只装进 2 格宽门洞：" + fitted);
        assertEquals(0.32, b.toLocal(fitted).x, 1e-12, "内缩量必须取 max(0.32, 半宽 + 0.02)");
        assertEquals(0.0, b.toLocal(fitted).y, 1e-12, "横向内缩不得改动纵向坐标");
    }

    /** 居中落点必须逐位不变：横向内缩只在真的溢出时才动。 */
    @Test void centeredFeetAreReturnedUnchanged() {
        Vector3d centered = b.fromLocal(new Vector3d(1, 1, 0));
        Vector3d fitted = PortalExitPlacement.fitPlayerFeetIntoApertureWidth(b, centered, .6, 1.8);
        assertEquals(0.0, fitted.distance(centered), 0.0, "居中落点必须原样返回");
    }

    /**
     * 落点本身已经在开口跨度之外（斜向高速冲过门洞）时不得硬拽回来。
     *
     * <p>孔径归属由<b>穿越点</b>决定（{@code testDetectedDiagonalPayloadReachesRealServerAdmission}
     * 钉住的那条语义）；把整段冲过门的落点拉回门洞会改变落点、并把合法的斜向过门判成落点不符。
     */
    @Test void feetBeyondTheOpeningSpanAreLeftAlone() {
        Vector3d overshot = b.fromLocal(new Vector3d(-1.2, 0.5, 0));
        Vector3d fitted = PortalExitPlacement.fitPlayerFeetIntoApertureWidth(b, overshot, .6, 1.8);
        assertEquals(0.0, fitted.distance(overshot), 0.0,
                "落点已在开口之外时不得横向内缩，孔径归属由穿越点决定");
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
