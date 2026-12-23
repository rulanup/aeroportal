package com.aeroportal.compat.create.bridge.mixin;

import com.aeroportal.compat.create.bridge.CurvePortals;
import com.simibubi.create.content.trains.graph.TrackNodeLocation;
import com.simibubi.create.content.trains.graph.TrackNodeLocation.DiscoveredLocation;
import java.util.Collection;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.BlockGetter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets = "com.simibubi.create.content.trains.track.ITrackBlock", remap = false)
interface CurveTrackWalkMixin {
    @Inject(method = "walkConnectedTracks", at = @At("RETURN"))
    private static void aeroportal$walk(BlockGetter world, TrackNodeLocation node, boolean linear,
            CallbackInfoReturnable<Collection<DiscoveredLocation>> cir) {
        if (!linear && world instanceof ServerLevel level) {
            CurvePortals.INSTANCE.walk(level, node, cir.getReturnValue());
        }
    }
}
