package com.aeroportal.compat.create.bridge.mixin;

import com.aeroportal.compat.create.bridge.CurvePortals;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.simibubi.create.content.trains.track.BezierConnection;
import com.simibubi.create.content.trains.track.TrackBlockEntity;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "com.simibubi.create.content.trains.track.TrackBlockEntity", remap = false)
abstract class CurveTrackEntityMixin {
    @Inject(method = {"addConnection", "removeConnection", "initialize", "remove"}, at = @At("RETURN"))
    private void aeroportal$observe(CallbackInfo ci) {
        CurvePortals.INSTANCE.observe((TrackBlockEntity) (Object) this);
    }

    @WrapOperation(method = "lazyTick", at = @At(value = "INVOKE",
            target = "Lcom/simibubi/create/content/trains/track/TrackBlockEntity;manageFakeTracksAlong(Lcom/simibubi/create/content/trains/track/BezierConnection;Z)V"))
    private void aeroportal$skipUncut(TrackBlockEntity be, BezierConnection curve, boolean remove,
                                       Operation<Void> original) {
        if (!CurvePortals.INSTANCE.replaced(be, curve)) {
            original.call(be, curve, remove);
        }
    }

    @Inject(method = "lazyTick", at = @At("RETURN"))
    private void aeroportal$maintain(CallbackInfo ci) {
        CurvePortals.INSTANCE.maintainSegments((TrackBlockEntity) (Object) this);
    }

    @Inject(method = "write", at = @At("RETURN"))
    private void aeroportal$clientCurves(CompoundTag tag, HolderLookup.Provider registries,
                                           boolean clientPacket, CallbackInfo ci) {
        if (clientPacket) {
            CurvePortals.INSTANCE.writeClient((TrackBlockEntity) (Object) this, tag);
        }
    }
}
