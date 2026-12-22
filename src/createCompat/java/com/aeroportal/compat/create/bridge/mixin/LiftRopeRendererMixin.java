package com.aeroportal.compat.create.bridge.mixin;

import com.aeroportal.compat.create.bridge.LiftHost;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.math.Axis;
import com.simibubi.create.content.contraptions.pulley.PulleyBlockEntity;
import net.createmod.catnip.render.SuperByteBuffer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.LevelAccessor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;

@Pseudo
@Mixin(targets = "com.simibubi.create.content.contraptions.pulley.AbstractPulleyRenderer", remap = false)
abstract class LiftRopeRendererMixin {
    @WrapMethod(method = "renderAt")
    private static void aeroportal$segment(LevelAccessor world, SuperByteBuffer model, float offset, BlockPos pos,
                                             PoseStack stack, VertexConsumer buffer, Operation<Void> original) {
        if (world.getBlockEntity(pos) instanceof PulleyBlockEntity pulley) {
            var path = LiftHost.of(pulley).path();
            if (path != null && path.remote(offset - 1)) {
                var shaft = path.segment(offset);
                var delta = shaft.top().subtract(pos);
                stack.pushPose();
                try {
                    stack.translate(delta.getX() + .5, delta.getY(), delta.getZ() + .5);
                    stack.mulPose(Axis.YP.rotationDegrees(shaft.angle()));
                    stack.translate(-.5, 0, -.5);
                    original.call(world, model, offset, shaft.top(), stack, buffer);
                } finally {
                    stack.popPose();
                }
                return;
            }
        }
        original.call(world, model, offset, pos, stack, buffer);
    }
}
