package com.aeroportal.compat.iris.mixin;

import com.aeroportal.compat.iris.IrisPipelines;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

@Pseudo
@Mixin(targets = "net.irisshaders.iris.uniforms.MatrixUniforms$Previous", remap = false)
abstract class MatrixHistoryMixin {
    @Shadow private Matrix4f previous;

    @ModifyReturnValue(method = "get()Lorg/joml/Matrix4fc;", at = @At("RETURN"))
    private Matrix4fc aeroportal$resetPortalMatrix(Matrix4fc old) {
        // At RETURN Iris has stored the current matrix in 'previous' for the next frame.
        return IrisPipelines.resetHistory() ? new Matrix4f(previous) : old;
    }
}
