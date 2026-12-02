package com.aeroportal.item;

import com.aeroportal.portal.ObsidianFrameScanner;
import com.aeroportal.portal.PortalPlaneMath;
import java.util.Optional;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3d;

/**
 * 选点光标与平面投影共用求解器（客户端预览与发包交互共用同一份算法，所见即所得）。
 */
public final class PortalSelectionCursor {

    public static final double GRID_STEP = PortalPlaneMath.ALIGNMENT;

    public record CursorTarget(Vector3d point, Vector3d normal, ObsidianFrameScanner.FrameMatch obsidianMatch) {
    }

    private PortalSelectionCursor() {
    }

    /** 解析空闲/起点阶段的光标吸附点、锁定平面法向以及黑曜石闭合门框命中结果。 */
    public static CursorTarget resolveIdleCursor(Player player) {
        double reach = player.blockInteractionRange();
        HitResult hit = player.pick(reach, 1.0F, false);
        Vec3 eye = player.getEyePosition();
        Vec3 look = player.getLookAngle();
        Vector3d eyeVec = new Vector3d(eye.x, eye.y, eye.z);
        Vector3d lookVec = new Vector3d(look.x, look.y, look.z);

        if (hit instanceof BlockHitResult blockHit && hit.getType() == HitResult.Type.BLOCK) {
            BlockPos pos = blockHit.getBlockPos();
            Direction face = blockHit.getDirection();
            Optional<ObsidianFrameScanner.FrameMatch> match = ObsidianFrameScanner.scan(
                    player.level(), player.level().dimension(), pos, face, eyeVec, lookVec);
            Vector3d faceNormal = new Vector3d(face.getStepX(), face.getStepY(), face.getStepZ());
            Vec3 loc = blockHit.getLocation();
            Vector3d snapped = PortalPlaneMath.snapToBlockSurfaceGrid(
                    new Vector3d(loc.x, loc.y, loc.z), faceNormal, GRID_STEP);
            return new CursorTarget(snapped, faceNormal, match.orElse(null));
        }

        Vector3d airAim = new Vector3d(eye.x + look.x * reach, eye.y + look.y * reach, eye.z + look.z * reach);
        Vector3d snappedAir = PortalPlaneMath.align(airAim);
        Vector3d airNormal = resolveAirNormal(lookVec);
        return new CursorTarget(snappedAir, airNormal, null);
    }

    /** 解析两点拉框第 2 点在锁定平面上的网格吸附坐标。 */
    public static Vector3d resolveDragEnd(Player player, Vector3d firstPoint, Vector3d lockedNormal) {
        Vec3 eye = player.getEyePosition();
        Vec3 look = player.getLookAngle();
        Vector3d intersection = PortalPlaneMath.projectRayOntoPlane(
                new Vector3d(eye.x, eye.y, eye.z),
                new Vector3d(look.x, look.y, look.z),
                firstPoint, lockedNormal);
        if (intersection == null) {
            return new Vector3d(firstPoint);
        }
        return PortalPlaneMath.snapOnLockedPlane(intersection, firstPoint, lockedNormal, GRID_STEP);
    }

    private static Vector3d resolveAirNormal(Vector3d look) {
        Vector3d negated = new Vector3d(look).negate();
        if (Math.abs(negated.y) < 0.70710678) {
            negated.y = 0.0;
        }
        if (negated.lengthSquared() < 1.0e-6) {
            return new Vector3d(0.0, 0.0, 1.0);
        }
        return negated.normalize();
    }
}
