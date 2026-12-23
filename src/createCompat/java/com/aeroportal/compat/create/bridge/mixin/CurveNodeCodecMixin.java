package com.aeroportal.compat.create.bridge.mixin;

import com.aeroportal.compat.create.bridge.CurveNode;
import com.simibubi.create.content.trains.graph.DimensionPalette;
import com.simibubi.create.content.trains.graph.TrackNodeLocation;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets = "com.simibubi.create.content.trains.graph.TrackNodeLocation", remap = false)
abstract class CurveNodeCodecMixin {
    @Inject(method = "read", at = @At("RETURN"), cancellable = true)
    private static void aeroportal$load(CompoundTag tag, DimensionPalette palette,
                                        CallbackInfoReturnable<TrackNodeLocation> cir) {
        if (tag.contains("AeroCurveX")) {
            cir.setReturnValue(new CurveNode(cir.getReturnValue().dimension,
                    new Vec3(tag.getDouble("AeroCurveX"), tag.getDouble("AeroCurveY"), tag.getDouble("AeroCurveZ")),
                    new Vec3(tag.getDouble("AeroCurveNormalX"), 0, tag.getDouble("AeroCurveNormalZ"))));
        }
    }

    @Inject(method = "receive", at = @At("RETURN"), cancellable = true)
    private static void aeroportal$receive(FriendlyByteBuf buf, DimensionPalette palette,
                                           CallbackInfoReturnable<TrackNodeLocation> cir) {
        if (cir.getReturnValue().yOffsetPixels == CurveNode.WIRE_MARKER) {
            cir.setReturnValue(new CurveNode(cir.getReturnValue().dimension, buf.readVec3(), buf.readVec3()));
        }
    }
}
