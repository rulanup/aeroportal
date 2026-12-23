package com.aeroportal.compat.create.bridge;

import com.simibubi.create.content.trains.graph.TrackEdge;

public interface PortalGraphPacket {
    void aeroportal$remember(TrackEdge edge);

    boolean aeroportal$virtual(int from, int to);
}
