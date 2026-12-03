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
}
