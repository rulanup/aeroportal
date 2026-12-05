package com.aeroportal.portal;

import org.joml.Vector3d;

public final class PortalEndpointMapping {
    public record State(Vector3d current,Vector3d renderPrevious,Vector3d entityPrevious,Vector3d correction) { }
    private PortalEndpointMapping() { }
    public static State map(PortalGeometry oldSource,PortalGeometry oldDestination,PortalGeometry source,
            PortalGeometry destination,Vector3d current,Vector3d renderPrevious,Vector3d entityPrevious,
            double alpha,double eyeHeight) {
        Vector3d mapped=PortalTransform.mapPlayerFeetViaEye(source,destination,current,eyeHeight);
        Vector3d renderOld=PortalTransform.mapPlayerFeetViaEye(oldSource,oldDestination,renderPrevious,eyeHeight);
        Vector3d entityOld=PortalTransform.mapPlayerFeetViaEye(oldSource,oldDestination,entityPrevious,eyeHeight);
        Vector3d beforeEye=new Vector3d(renderPrevious).lerp(current,alpha).add(0,eyeHeight,0);
        Vector3d wantedEye=PortalTransform.mapPosition(source,destination,beforeEye);
        Vector3d afterEye=new Vector3d(renderOld).lerp(mapped,alpha).add(0,eyeHeight,0);
        Vector3d shift=wantedEye.sub(afterEye);
        return new State(mapped.add(shift),renderOld.add(shift),entityOld.add(shift),shift);
    }
}
