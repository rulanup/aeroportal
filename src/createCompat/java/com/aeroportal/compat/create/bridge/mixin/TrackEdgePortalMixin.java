package com.aeroportal.compat.create.bridge.mixin;

import com.aeroportal.compat.create.bridge.CreateRailPortals;
import com.aeroportal.compat.create.bridge.PortalEdge;
import com.aeroportal.compat.create.bridge.CurvePortals;
import com.simibubi.create.content.trains.graph.DimensionPalette;
import com.simibubi.create.content.trains.graph.TrackEdge;
import com.simibubi.create.content.trains.graph.TrackGraph;
import com.simibubi.create.content.trains.graph.TrackNode;
import net.minecraft.nbt.CompoundTag;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets = "com.simibubi.create.content.trains.graph.TrackEdge", remap = false)
abstract class TrackEdgePortalMixin implements PortalEdge {
    @Shadow boolean interDimensional;
    @Unique private boolean aeroportal$virtual;

    @Override
    public boolean aeroportal$isVirtual() {
        return aeroportal$virtual;
    }

    @Override
    public void aeroportal$markVirtual() {
        TrackEdge edge = (TrackEdge) (Object) this;
        if (!edge.isTurn() && !edge.node1.getLocation().equals(edge.node2.getLocation())) {
            aeroportal$virtual = true;
            interDimensional = true;
        }
    }

    @Inject(method = "<init>", at = @At("RETURN"))
    private void aeroportal$identify(CallbackInfo ci) {
        TrackEdge edge = (TrackEdge) (Object) this;
        if (!edge.isTurn() && (interDimensional
                ? CurvePortals.INSTANCE.joins(edge.node1.getLocation(), edge.node2.getLocation())
                : CreateRailPortals.INSTANCE.linksPivots(edge.node1.getLocation(), edge.node2.getLocation()))) {
            aeroportal$markVirtual();
        }
    }

    @Inject(method = "write", at = @At("RETURN"))
    private void aeroportal$save(CallbackInfoReturnable<CompoundTag> cir) {
        if (PortalEdge.virtual((TrackEdge) (Object) this)) {
            cir.getReturnValue().putBoolean("AeroPortalVirtual", true);
        }
    }

    @Inject(method = "read", at = @At("RETURN"))
    private static void aeroportal$load(TrackNode a, TrackNode b, CompoundTag tag, TrackGraph graph,
            DimensionPalette dimensions, CallbackInfoReturnable<TrackEdge> cir) {
        if (tag.getBoolean("AeroPortalVirtual")) {
            ((PortalEdge) cir.getReturnValue()).aeroportal$markVirtual();
        }
    }
}
