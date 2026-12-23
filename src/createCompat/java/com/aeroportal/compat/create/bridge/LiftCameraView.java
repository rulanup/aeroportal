package com.aeroportal.compat.create.bridge;

import com.aeroportal.client.ClientPortalCache;
import com.aeroportal.client.PortalRenderHook;
import com.aeroportal.compat.create.PortalLiftCamera;
import com.aeroportal.portal.FrameSpace;
import com.aeroportal.portal.PortalEndpoint;
import com.mojang.blaze3d.vertex.PoseStack;
import com.simibubi.create.content.contraptions.ControlledContraptionEntity;
import com.simibubi.create.content.contraptions.pulley.PulleyBlockEntity;
import java.util.UUID;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

/** Main-camera follow pose for one frame. No references to the level, player, or contraption survive it. */
public record LiftCameraView(PortalLiftCamera path, Vec3 original, int carId, UUID uuid, boolean detached) {
    /** Flywheel only owns the real car. Its projection uses Create's normal buffered geometry. */
    public static final class ProjectedPose extends PoseStack { }

    @Nullable
    public static LiftCameraView find(Camera camera, Entity entity, float partial) {
        var mc = Minecraft.getInstance();
        if (entity != mc.player || mc.level == null || camera != mc.gameRenderer.getMainCamera()
                || !nearOpening(entity, camera.getPosition()) || !PortalRenderHook.canFollowLift()) return null;
        var car = LiftRiders.carrier(entity);
        if (car == null || LiftDrive.foreign(car)) return null;
        var controller = ((LiftAngles) car).aeroportal$controller();
        if (controller == null || mc.level.getChunkSource().getChunkNow(controller.getX() >> 4, controller.getZ() >> 4) == null
                || !(mc.level.getBlockEntity(controller) instanceof PulleyBlockEntity pulley)) return null;
        var route = LiftHost.of(pulley).path();
        if (route == null) return null;
        var raw = camera.getPosition();
        var mapping = PortalLiftCamera.map(route, LiftDrive.rise(car), car.position(), entity.getEyePosition(partial), raw);
        if (mapping == null || mc.level.getChunkSource().getChunkNow(Mth.floor(mapping.position().x) >> 4,
                Mth.floor(mapping.position().z) >> 4) == null) return null;
        return new LiftCameraView(mapping, raw, car.getId(), car.getUUID(), camera.isDetached());
    }

    // Avoid an entity search for ordinary views. The exact finite intersection
    // and shaft identity are checked later using the car's active route.
    private static boolean nearOpening(Entity player, Vec3 eye) {
        var level = player.level().dimension();
        for (var link : ClientPortalCache.links()) {
            if (!level.equals(link.dimA()) || !level.equals(link.dimB())) continue;
            if (near(link.a(), player, eye) || near(link.b(), player, eye)) return true;
        }
        return false;
    }

    private static boolean near(PortalEndpoint end, Entity player, Vec3 eye) {
        if (!(end.space() instanceof FrameSpace.World)
                || Math.abs(end.axisW().y) > 1.e-6 || Math.abs(end.axisH().y) > 1.e-6) return false;
        var corner = end.localOrigin();
        double extent = end.width() + end.height();
        return Math.abs(corner.y - eye.y) <= Math.abs(player.getY() - eye.y) + 12
                && Math.abs(corner.x - eye.x) <= extent + Math.abs(player.getX() - eye.x) + 3
                && Math.abs(corner.z - eye.z) <= extent + Math.abs(player.getZ() - eye.z) + 3;
    }

    public void render(float partial) {
        var mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null
                || !(mc.level.getEntity(carId) instanceof ControlledContraptionEntity car)
                || !uuid.equals(car.getUUID()) || !LiftDrive.active(car)) return;
        if (detached) draw(mc, mc.player, partial);
        draw(mc, car, partial);
    }

    private void draw(Minecraft mc, Entity actor, float partial) {
        var pos = actor.getPosition(partial);
        var box = actor.getBoundingBoxForCulling();
        double offsetY = pos.y - actor.getY();
        if (!path.protrudes(box.minY + offsetY, box.maxY + offsetY)) return;

        // Submit before the aperture. Its ordinary depth write covers the far half and
        // the oblique projection supplies it, so no terrain clipping planes need to move.
        var relative = pos.subtract(original);
        var pose = new ProjectedPose();
        pose.mulPose(path.rotation());
        var renderer = mc.getEntityRenderDispatcher();
        float yaw = Mth.lerp(partial, actor.yRotO, actor.getYRot());
        renderer.render(actor, relative.x, relative.y, relative.z, yaw, partial, pose,
                mc.renderBuffers().bufferSource(), renderer.getPackedLightCoords(actor, partial));
    }
}
