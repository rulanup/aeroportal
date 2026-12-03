package com.aeroportal.portal;

import org.joml.Vector3d;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

class PortalExitPlacementTest {
    private final PortalGeometry a=new PortalGeometry(new Vector3d(),new Vector3d(1,0,0),new Vector3d(0,1,0),2,3);
    private final PortalGeometry b=new PortalGeometry(new Vector3d(32,0,0),new Vector3d(1,0,0),new Vector3d(0,1,0),2,3);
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
