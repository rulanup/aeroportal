package com.aeroportal.teleport;

import com.aeroportal.portal.*;
import java.util.Optional;
import java.util.UUID;
import org.joml.Quaterniond;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

class PortalPredictionSamplerTest {
    private final PortalEndpoint world = PortalEndpoint.world(new Vector3d(),new Vector3d(1,0,0),new Vector3d(0,1,0),2,3);
    private static PortalPredictionSampler.Sample sample(double d, double time) {
        return new PortalPredictionSampler.Sample(new Vector3d(1,0.4,d),Pose.IDENTITY,time);
    }
    @Test void zeroPlaneSampleRetainsItsNonzeroPositionPoseAndTimeTogether() {
        var s = new PortalPredictionSampler();
        assertTrue(s.observe(world,sample(.2,1),.6,1.8,true).isEmpty());
        assertTrue(s.observe(world,sample(0,2),.6,1.8,true).isEmpty());
        var sweep=s.observe(world,sample(-.2,3),.6,1.8,true).orElseThrow();
        assertEquals(1,sweep.previous().time());
        assertEquals(.2,sweep.previous().feet().z,1e-12);
        assertEquals(.5,sweep.crossing().t(),1e-12);
    }
    @ParameterizedTest @ValueSource(ints={0,1,2,5,10})
    void everySimulationTickIsObservedRegardlessOfRenderFrequency(int ticksPerFrame) {
        var s=new PortalPredictionSampler(); int crossings=0;
        s.observe(world,sample(.3,0),.6,1.8,true);
        if(ticksPerFrame==0) {
            for(int frame=1;frame<=10;frame++)
                if(s.observe(world,sample(.3-.06*frame,frame*.1),.6,1.8,true).isPresent())crossings++;
        } else {
            for(int tick=1;tick<=20;tick++) {
                if(s.observe(world,sample(.3-.1*tick,tick),.6,1.8,true).isPresent())crossings++;
                if(tick%ticksPerFrame==0)
                    assertTrue(s.observe(world,sample(.3-.1*tick,tick),.6,1.8,true).isEmpty());
            }
        }
        assertEquals(1,crossings,"a dropped render must neither swallow nor duplicate the sweep");
    }
    @Test void cooldownAdvancesPoseAndFeetTogetherBeforeRearming() {
        var door=PortalEndpoint.onSubLevel(UUID.randomUUID(),new Vector3d(),new Vector3d(1,0,0),new Vector3d(0,1,0),2,3);
        var s=new PortalPredictionSampler();
        s.observe(door,sample(.3,0),.6,1.8,true);
        Pose moved=new Pose(new Vector3d(0,0,10),new Quaterniond());
        s.observe(door,new PortalPredictionSampler.Sample(new Vector3d(1,.4,10.3),moved,10),.6,1.8,false);
        assertTrue(s.observe(door,new PortalPredictionSampler.Sample(new Vector3d(1,.4,9.8),moved,11),.6,1.8,true).isPresent());
    }
    @Test void tiltedDoorSwapsAtTheActualEyePlaneRatherThanTheFeetPlane() {
        double q=Math.sqrt(.5);
        var door=PortalEndpoint.world(new Vector3d(),new Vector3d(1,0,0),new Vector3d(0,q,q),2,3);
        var geometry=door.resolve(space->Optional.of(Pose.IDENTITY));
        var s=new PortalPredictionSampler();
        s.observe(door,new PortalPredictionSampler.Sample(geometry.fromLocal(new Vector3d(1,.5,1.3)),Pose.IDENTITY,1),.6,1.8,1.62,true);
        var result=s.observe(door,new PortalPredictionSampler.Sample(geometry.fromLocal(new Vector3d(1,.5,1.0)),Pose.IDENTITY,2),.6,1.8,1.62,true);
        assertTrue(result.isPresent(),"eye crossed while both feet endpoints remain on the positive side");
    }

    @Test void horizontalTickAndRenderSamplersIgnoreEyeOnlyCrossingsBelowTheDoor() {
        var floor = PortalEndpoint.world(new Vector3d(0, -59.5, 0),
                new Vector3d(1, 0, 0), new Vector3d(0, 0, -1), 2, 3);
        var belowA = new PortalPredictionSampler.Sample(new Vector3d(1, -61.25, -1), Pose.IDENTITY, 10);
        var belowB = new PortalPredictionSampler.Sample(new Vector3d(1, -61.0, -1), Pose.IDENTITY, 11);
        for (PortalPredictionSampler sampler : new PortalPredictionSampler[]{
                new PortalPredictionSampler(), new PortalPredictionSampler()}) {
            assertTrue(sampler.observe(floor, belowA, .6, 1.8, 1.62, true).isEmpty());
            assertTrue(sampler.observe(floor, belowB, .6, 1.8, 1.62, true).isEmpty(),
                    "V3 tick and render samplers must not report an eye-only crossing of a horizontal door");
        }
    }

    @Test void tickAndRenderSamplersCrossHorizontalDoorAtFeetYMinus59Point50() {
        var floor = PortalEndpoint.world(new Vector3d(0, -59.5, 0),
                new Vector3d(1, 0, 0), new Vector3d(0, 0, -1), 2, 3);
        var above = new PortalPredictionSampler.Sample(new Vector3d(1, -59.4, -1), Pose.IDENTITY, 10);
        var below = new PortalPredictionSampler.Sample(new Vector3d(1, -59.6, -1), Pose.IDENTITY, 11);
        for (PortalPredictionSampler sampler : new PortalPredictionSampler[]{
                new PortalPredictionSampler(), new PortalPredictionSampler()}) {
            assertTrue(sampler.observe(floor, above, .6, 1.8, 1.62, true).isEmpty());
            var crossing = sampler.observe(floor, below, .6, 1.8, 1.62, true).orElseThrow();
            assertTrue(Math.abs(crossing.crossing().point().y + 59.5) < 1.0e-8,
                    "V3 sample path must trigger at the feet crossing y=-59.50, got " + crossing.crossing().point());
        }
    }

    @Test void translatingDoorDoesNotInventRelativeMotion() {
        var door=PortalEndpoint.onSubLevel(UUID.randomUUID(),new Vector3d(),new Vector3d(1,0,0),new Vector3d(0,1,0),2,3);
        var s=new PortalPredictionSampler();
        s.observe(door,sample(.3,0),.6,1.8,true);
        Pose moved=new Pose(new Vector3d(0,0,-3),new Quaterniond());
        assertTrue(s.observe(door,new PortalPredictionSampler.Sample(new Vector3d(1,.4,-2.7),moved,1),.6,1.8,true).isEmpty());
    }
    @Test void previousSampleSnapshotReportsTheActualSweepAnchorEvenAfterDuplicateTimeObservation() {
        var sampler = new PortalPredictionSampler();
        sampler.observe(world, sample(.3, 1), .6, 1.8, true);
        sampler.observe(world, sample(-.3, 1), .6, 1.8, true);
        var previous = sampler.previousSample().orElseThrow();
        assertEquals(.3, previous.feet().z, 1e-12, "duplicate-time observation must not replace the sampler's actual previous anchor");
        assertEquals(1.0, previous.time(), 1e-12);
    }

    @Test void pauseAndDiscontinuousJumpRebuildInsteadOfJoiningAnOldChord() {
        var s=new PortalPredictionSampler();
        s.observe(world,sample(.3,0),.6,1.8,true);
        assertTrue(s.observe(world,sample(-.3,10),.6,1.8,true).isEmpty());
        assertTrue(s.observe(world,sample(.3,11),.6,1.8,true).isPresent());
        assertTrue(s.observe(world,sample(-20,12),.6,1.8,true).isEmpty());
    }
}
