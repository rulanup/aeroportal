package com.aeroportal.compat.create.bridge.mixin;

import com.aeroportal.client.PortalCameraOrientation;
import com.aeroportal.client.PortalRenderHook;
import com.aeroportal.compat.create.PortalLiftCamera;
import com.aeroportal.compat.create.bridge.LiftCameraView;
import net.minecraft.client.Camera;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Camera.class)
abstract class LiftCameraMixin implements PortalRenderHook.LiftCamera {
    @Shadow protected abstract void setPosition(Vec3 position);
    @Shadow protected abstract void setRotation(float yaw, float pitch, float roll);

    @Unique private LiftCameraView aeroportal$lift;
    @Unique private PortalLiftCamera aeroportal$path;

    @Inject(method = "setup(Lnet/minecraft/world/level/BlockGetter;Lnet/minecraft/world/entity/Entity;ZZF)V",
            at = @At("RETURN"))
    private void aeroportal$follow(BlockGetter level, Entity entity, boolean detached, boolean reverse,
                                    float partial, CallbackInfo ci) {
        // Nested setup() also restores the parent camera. Never remap or consume its pass twice.
        if (PortalRenderHook.isRenderingPortalView()) return;
        aeroportal$lift = null;
        aeroportal$path = null;
        // First-person eyes can also emerge through the ceiling before the moving deck.
        if (level != entity.level()) return;
        Camera camera = (Camera) (Object) this;
        var view = LiftCameraView.find(camera, entity, partial);
        if (view == null) return;
        var path = view.path();
        var angles = PortalCameraOrientation.fromRotation(new Quaternionf(path.rotation()).mul(camera.rotation()));
        setRotation(angles.yaw(), angles.pitch(), angles.roll());
        setPosition(path.position());
        aeroportal$path = path;
        aeroportal$lift = view;
    }

    @Override
    public PortalLiftCamera aeroportal$followView() {
        return aeroportal$path;
    }

    @Override
    public void aeroportal$drawCrossing(float partialTick) {
        var view = aeroportal$lift;
        aeroportal$lift = null;
        if (view != null) view.render(partialTick);
    }
}
