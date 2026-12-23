package com.aeroportal.compat.create.bridge;

import com.simibubi.create.content.trains.graph.TrackEdge;

/** Only a same-world edge between two bound AeroPortal pivots may carry this flag. */
public interface PortalEdge {
    void aeroportal$markVirtual();

    boolean aeroportal$isVirtual();

    static boolean virtual(TrackEdge edge) {
        return edge instanceof PortalEdge marker && marker.aeroportal$isVirtual();
    }
}
