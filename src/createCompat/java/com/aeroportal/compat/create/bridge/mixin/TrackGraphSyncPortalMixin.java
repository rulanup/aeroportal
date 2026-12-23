package com.aeroportal.compat.create.bridge.mixin;

import com.aeroportal.compat.create.bridge.PortalGraphPacket;
import com.simibubi.create.content.trains.graph.TrackEdge;
import com.simibubi.create.content.trains.graph.TrackGraph;
import com.simibubi.create.content.trains.graph.TrackGraphSyncPacket;
import com.simibubi.create.content.trains.graph.TrackNode;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "com.simibubi.create.content.trains.graph.TrackGraphSync", remap = false)
abstract class TrackGraphSyncPortalMixin {
    @Shadow private TrackGraphSyncPacket currentGraphSyncPacket;

    @Inject(method = "edgeAdded", at = @At("RETURN"))
    private void aeroportal$incremental(TrackGraph graph, TrackNode from, TrackNode to, TrackEdge edge, CallbackInfo ci) {
        ((PortalGraphPacket) currentGraphSyncPacket).aeroportal$remember(edge);
    }
}
