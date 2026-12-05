package com.aeroportal.portal;

import org.joml.Vector3d;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

class PortalEndpointMappingTest {
    private static PortalGeometry door(double x,double z) {
        return new PortalGeometry(new Vector3d(x,0,z),new Vector3d(1,0,0),new Vector3d(0,1,0),2,3);
    }
    @ParameterizedTest(name="{displayName} [{index}] alpha={0}") @ValueSource(doubles={.05,.5,.95})
    void horizontalDestinationKeepsMappedEyeExactAtEveryRenderPhase(double alpha) {
        PortalGeometry wall = new PortalGeometry(new Vector3d(0, 64, 0),
                new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), 2, 3);
        PortalGeometry floor = new PortalGeometry(new Vector3d(40, 70, -12),
                new Vector3d(1, 0, 0), new Vector3d(0, 0, 1), 2, 3);
        Vector3d oldFeet = new Vector3d(1, 64.2, -0.1);
        Vector3d feet = new Vector3d(1, 64.5, 0.2);
        double eyeHeight = 1.62;
        var state = PortalEndpointMapping.map(wall, floor, wall, floor, feet, oldFeet,
                new Vector3d(0.7, 64.1, 0.4), alpha, eyeHeight);
        Vector3d sourceEye = new Vector3d(oldFeet).lerp(feet, alpha).add(0, eyeHeight, 0);
        Vector3d renderedEye = new Vector3d(state.renderPrevious()).lerp(state.current(), alpha).add(0, eyeHeight, 0);
        Vector3d mappedEye = PortalTransform.mapPosition(wall, floor, sourceEye);
        assertEquals(0.0, mappedEye.distance(renderedEye), 1e-10, "floor exit must retain the rigidly mapped eye position");
        assertEquals(0.0, state.current().distance(PortalTransform.mapPlayerFeetViaEye(wall, floor, feet, eyeHeight)), 1e-10);
    }

    @ParameterizedTest(name="{displayName} [{index}] alpha={0}") @ValueSource(doubles={.05,.5,.95})
    void staticDoorPreservesRealDifferentXoAndXOldInsteadOfLastFrameSample(double alpha) {
        var state=PortalEndpointMapping.map(door(0,0),door(32,0),door(0,0),door(32,0),
                new Vector3d(1,.2,-.2),new Vector3d(.8,.1,.3),new Vector3d(.7,.05,.4),alpha,1.62);
        assertEquals(33,state.current().x,1e-12);
        assertEquals(33.2,state.renderPrevious().x,1e-12);
        assertEquals(33.3,state.entityPrevious().x,1e-12);
        assertEquals(-.3,state.renderPrevious().z,1e-12);
        assertEquals(-.4,state.entityPrevious().z,1e-12);
    }
    @ParameterizedTest(name="{displayName} [{index}] alpha={0}") @ValueSource(doubles={.05,.5,.95})
    void movingLogicalPoseUsesCorrespondingEndpointsAndKeepsTheImmediateCameraContinuous(double alpha) {
        Vector3d old=new Vector3d(.8,.1,.3),current=new Vector3d(1,.2,-.2);
        var state=PortalEndpointMapping.map(door(0,0),door(32,0),door(0,.1),door(32,.4),
                current,old,new Vector3d(.7,.05,.4),alpha,1.62);
        Vector3d camera=new Vector3d(state.renderPrevious()).lerp(state.current(),alpha).add(0,1.62,0);
        // Current source plane z=.1 and destination z=.4 give z'=.5-z.
        Vector3d want=new Vector3d(33.2-.2*alpha,.1+.1*alpha+1.62,.2+.5*alpha);
        assertTrue(camera.distance(want)<1e-10,"instant camera changed phase: "+camera);
        assertTrue(state.renderPrevious().distance(state.entityPrevious())>.1);
    }
}
