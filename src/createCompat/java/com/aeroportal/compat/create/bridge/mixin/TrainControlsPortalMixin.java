package com.aeroportal.compat.create.bridge.mixin;

import com.aeroportal.compat.create.bridge.TrainHandoffClient;
import net.minecraft.world.level.LevelAccessor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "com.simibubi.create.content.contraptions.actors.trainControls.ControlsHandler")
abstract class TrainControlsPortalMixin {
    @Inject(method = "levelUnloaded", at = @At("HEAD"), remap = false)
    private static void aeroportal$clearOldArrival(LevelAccessor level, CallbackInfo ci) {
        TrainHandoffClient.unload(level);
    }

    @Inject(method = "tick", at = @At("HEAD"), remap = false)
    private static void aeroportal$resumeDriver(CallbackInfo ci) {
        TrainHandoffClient.tick();
    }
}
