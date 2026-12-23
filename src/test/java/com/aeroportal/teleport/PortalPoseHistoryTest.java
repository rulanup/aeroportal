package com.aeroportal.teleport;

import com.aeroportal.portal.*;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.world.level.Level;
import org.joml.Quaterniond;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PortalPoseHistoryTest {
    private static final UUID SHIP=UUID.randomUUID();
    private static final PortalEndpoint A=PortalEndpoint.onSubLevel(SHIP,new Vector3d(),new Vector3d(1,0,0),new Vector3d(0,1,0),2,3);
    private static final PortalEndpoint B=PortalEndpoint.world(new Vector3d(32,0,0),new Vector3d(1,0,0),new Vector3d(0,1,0),2,3);
    private static PortalLink link() { return new PortalLink(UUID.randomUUID(),A,B,Level.OVERWORLD,Level.OVERWORLD); }
    private static PortalFrameProvider pose(double z) {
        return space -> Optional.of(space instanceof FrameSpace.World ? Pose.IDENTITY : new Pose(new Vector3d(0,0,z),new Quaterniond()));
    }
    @Test void receiveTimePoseCannotReplaceTheSampleTickPose() {
        var history=new PortalPoseHistory();var l=link();
        history.remember(l,100,pose(0));history.remember(l,101,pose(3));
        var f=history.at(l,true,100.95,101).orElseThrow();
        assertEquals(0,f.source().origin().z,1e-12);
        assertEquals(100,f.tick());
        assertEquals(3,history.at(l,true,101.05,101).orElseThrow().source().origin().z,1e-12);
    }
    @Test void missingAndExpiredHistoryDoNotInventIdentityPoses() {
        var history=new PortalPoseHistory();var l=link();
        history.remember(l,100,space->space instanceof FrameSpace.World?Optional.of(Pose.IDENTITY):Optional.empty());
        assertTrue(history.at(l,true,100,100).isEmpty());
        history.remember(l,101,pose(2));
        assertTrue(history.at(l,true,101,142).isEmpty());
        assertTrue(history.at(l,true,144,142).isEmpty());
        assertTrue(history.at(l,true,Double.NaN,142).isEmpty());
    }
    @Test void legacySingleLinkBSourceUsesItsOwnPoseAndDestination() {
        var history=new PortalPoseHistory();var l=link();history.remember(l,100,pose(2));
        var f=history.at(l,false,100.5,100).orElseThrow();
        assertEquals(32,f.source().origin().x,1e-12);assertEquals(2,f.destination().origin().z,1e-12);
    }

    @Test void integratedPredictionUsesThePublishedTickAndCannotMutateValidationHistory() {
        var history = new PortalPoseHistory();
        var link = link();
        history.remember(link, 16, pose(4));
        history.remember(link, 17, pose(6));
        var first = history.predictionSample(link, true, 16).orElseThrow();
        assertEquals(4, first.source().position().z);
        first.source().position().z = 99;
        assertEquals(4, history.at(link, true, 16, 17).orElseThrow().source().origin().z);
        var latest = history.predictionSample(link, false, 18).orElseThrow();
        assertEquals(17, latest.tick());
        assertEquals(6, latest.destination().position().z);
        assertTrue(history.predictionSample(link, false, 19).isEmpty());
        assertTrue(history.predictionSample(link, true, 15).isEmpty());
        history.retain(java.util.Set.of());
        assertTrue(history.predictionSample(link, true, 17).isEmpty());
    }

    @Test void integratedCatchUpSelectsAnActualPublishedIntervalBeforeTestingGeometry() {
        var history = new PortalPoseHistory();
        var link = link();
        history.remember(link, 158, pose(4));
        history.remember(link, 159, pose(6));
        var current = history.publishedForClient(link, true, 162).orElseThrow();
        assertEquals(159, current.tick());
        assertEquals(6, current.source().position().z);
        var previous = history.publishedForClient(link, true, current.tick() - 1).orElseThrow();
        assertEquals(158, previous.tick());
        assertEquals(4, previous.source().position().z);
        assertTrue(history.at(link, true, 162.99, 159).isEmpty());
        assertTrue(history.publishedForClient(link, false, 200).isEmpty());
        history.retain(java.util.Set.of());
        assertTrue(history.publishedForClient(link, true, 159).isEmpty());
    }

    @Test void missingShipStopsNewPredictionsWithoutInvalidatingPreviousValidationPoses() {
        var history = new PortalPoseHistory();
        var link = link();
        history.remember(link, 15, pose(10));
        history.remember(link, 16, space -> Optional.empty());
        assertTrue(history.publishedForClient(link, true, 17).isEmpty());
        assertEquals(10, history.at(link, true, 15, 17).orElseThrow().source().origin().z);
        history.remember(link, 17, pose(12));
        assertTrue(history.publishedForClient(link, true, 16).isEmpty());
        history.clear();
        assertTrue(history.publishedForClient(link, true, 17).isEmpty());
    }
}
