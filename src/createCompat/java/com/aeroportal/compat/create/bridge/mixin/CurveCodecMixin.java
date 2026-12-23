package com.aeroportal.compat.create.bridge.mixin;

import com.aeroportal.compat.create.bridge.CurveHandle;
import com.aeroportal.compat.create.PortalRailCurve;
import com.simibubi.create.content.trains.track.BezierConnection;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets = "com.simibubi.create.content.trains.track.BezierConnection", remap = false)
abstract class CurveCodecMixin {
    @Unique private static final long aeroportal$magic = 0x4150435552564531L;

    @Unique
    private PortalRailCurve aeroportal$curve() {
        var bc = (BezierConnection) (Object) this;
        Vec3 start = bc.starts.getFirst();
        Vec3 end = bc.starts.getSecond();
        return new PortalRailCurve(start, start.add(bc.axes.getFirst()), end.add(bc.axes.getSecond()), end);
    }

    // Avoid float-weighted sums of large absolute world coordinates on a short sub-curve.
    @Inject(method = "getPosition", at = @At("HEAD"), cancellable = true)
    private void aeroportal$position(double t, CallbackInfoReturnable<Vec3> cir) {
        if (((BezierConnection) (Object) this).axes.getFirst() instanceof CurveHandle) {
            cir.setReturnValue(aeroportal$curve().at(t));
        }
    }

    @Inject(method = "getNormal", at = @At("HEAD"), cancellable = true)
    private void aeroportal$normal(double t, CallbackInfoReturnable<Vec3> cir) {
        var bc = (BezierConnection) (Object) this;
        if (bc.axes.getFirst() instanceof CurveHandle) {
            Vec3 tangent = aeroportal$curve().derivative(t).normalize();
            Vec3 up = bc.normals.getFirst().lerp(bc.normals.getSecond(), t);
            cir.setReturnValue(tangent.cross(up.cross(tangent)).normalize());
        }
    }

    @Inject(method = "incrementT", at = @At("HEAD"), cancellable = true)
    private void aeroportal$advance(double t, double distance, CallbackInfoReturnable<Double> cir) {
        var bc = (BezierConnection) (Object) this;
        if (bc.axes.getFirst() instanceof CurveHandle) {
            double speed = aeroportal$curve().derivative(t).length();
            cir.setReturnValue(t + distance * bc.getLength() / Math.max(1e-9, speed));
        }
    }

    @Inject(method = "write(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/nbt/CompoundTag;", at = @At("RETURN"))
    private void aeroportal$save(BlockPos origin, CallbackInfoReturnable<CompoundTag> cir) {
        var curve = (BezierConnection) (Object) this;
        if (curve.axes.getFirst() instanceof CurveHandle) {
            cir.getReturnValue().putBoolean("AeroPortalSplit", true);
        }
    }

    @Inject(method = "<init>(Lnet/minecraft/nbt/CompoundTag;Lnet/minecraft/core/BlockPos;)V", at = @At("RETURN"))
    private void aeroportal$load(CompoundTag tag, BlockPos origin, CallbackInfo ci) {
        if (tag.getBoolean("AeroPortalSplit")) {
            ((BezierConnection) (Object) this).axes.replace(CurveHandle::new);
        }
    }

    // Send doubles for the exact sub-curve in both full and incremental graph packets.
    @Inject(method = "write(Lnet/minecraft/network/FriendlyByteBuf;)V", at = @At("RETURN"))
    private void aeroportal$send(FriendlyByteBuf buf, CallbackInfo ci) {
        var curve = (BezierConnection) (Object) this;
        if (curve.axes.getFirst() instanceof CurveHandle) {
            buf.writeLong(aeroportal$magic);
            buf.writeVec3(curve.starts.getFirst());
            buf.writeVec3(curve.starts.getSecond());
            buf.writeVec3(curve.axes.getFirst());
            buf.writeVec3(curve.axes.getSecond());
        }
    }

    @Inject(method = "<init>(Lnet/minecraft/network/FriendlyByteBuf;)V", at = @At("RETURN"))
    private void aeroportal$receive(FriendlyByteBuf buf, CallbackInfo ci) {
        if (buf.readableBytes() >= 104 && buf.getLong(buf.readerIndex()) == aeroportal$magic) {
            buf.skipBytes(8);
            var curve = (BezierConnection) (Object) this;
            curve.starts.setFirst(buf.readVec3());
            curve.starts.setSecond(buf.readVec3());
            curve.axes.setFirst(new CurveHandle(buf.readVec3()));
            curve.axes.setSecond(new CurveHandle(buf.readVec3()));
        }
    }
}
