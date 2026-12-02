package com.aeroportal.client;

import com.aeroportal.portal.PortalGeometry;
import java.util.ArrayDeque;
import java.util.Deque;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Vector3d;

/**
 * 传送门离屏渲染上下文（参考 Immersive Portals {@code PortalRendering} / {@code CrossPortalEntityRenderer}）。
 *
 * <p>在重入 {@code LevelRenderer#renderLevel} 渲染离屏 FBO 期间维护当前激活的门侧几何与虚拟相机位置，
 * 用于在 {@code EntityRenderDispatcherMixin} 中：
 * <ul>
 *   <li>放行本地玩家（{@link LocalPlayer}）第三人称模型渲染（虚拟相机距玩家真实眼位超过
 *       {@value #MIN_LOCAL_PLAYER_DISTANCE} 格且不在玩家碰撞盒内时才画，防止贴脸穿帮）；</li>
 *   <li>裁剪完全落在目的地门面背面的实体，消除斜裁剪平面边缘闪烁；</li>
 *   <li>在主画面通道保持 100% 不介入，确保第一人称视角与手臂渲染完全不受影响。</li>
 * </ul>
 */
public final class PortalRenderContext {

    /** 虚拟相机到玩家真实眼位的最小放行距离（格），与 IP {@code shouldRenderPlayerNormally} 一致。 */
    public static final double MIN_LOCAL_PLAYER_DISTANCE = 1.0;

    /** 目的地门面背侧实体裁剪容差（格），仅完全落在平面后方超过该值时才剔除，防止贴面实体闪烁。 */
    public static final double BACKSIDE_ENTITY_CULL_EPSILON = 0.05;

    public record Layer(PortalGeometry source, PortalGeometry destination, Vec3 virtualCameraPos,
                        Frustum standardFrustum, Matrix4f standardProjection,
                        PortalScreenBounds.Bounds scissorBounds) {
    }

    private static final Deque<Layer> STACK = new ArrayDeque<>();

    private PortalRenderContext() {
    }

    /** 当前是否正在离屏渲染传送门内部视野。 */
    public static boolean isRendering() {
        return !STACK.isEmpty();
    }

    /**
     * 仅在离屏传送门渲染通道（{@code renderDepth >= 1}）中强制 {@code Camera#isDetached()} 返回 {@code true}，
     * 放开原版对第一人称 {@code LocalPlayer} 的自剔除，同时完全不污染主画面第一人称与手臂渲染。
     */
    public static boolean shouldForceDetachedCamera() {
        return isRendering();
    }

    public static Layer current() {
        return STACK.peek();
    }

    public static void push(PortalGeometry source, PortalGeometry destination, Vec3 virtualCameraPos) {
        push(source, destination, virtualCameraPos, null, null, null);
    }

    public static void push(PortalGeometry source, PortalGeometry destination, Vec3 virtualCameraPos,
                            Frustum standardFrustum, Matrix4f standardProjection) {
        push(source, destination, virtualCameraPos, standardFrustum, standardProjection, null);
    }

    public static void push(PortalGeometry source, PortalGeometry destination, Vec3 virtualCameraPos,
                            Frustum standardFrustum, Matrix4f standardProjection,
                            PortalScreenBounds.Bounds scissorBounds) {
        STACK.push(new Layer(source, destination, virtualCameraPos, standardFrustum,
                standardProjection == null ? null : new Matrix4f(standardProjection), scissorBounds));
    }

    /** 当前离屏通道受到的外层门洞屏幕裁剪窗口（无外层约束时返回 {@code null}）。 */
    public static PortalScreenBounds.Bounds currentScissorBounds() {
        Layer layer = current();
        return layer == null ? null : layer.scissorBounds();
    }

    /** 当前离屏通道未经斜裁剪收窄的标准透视视锥（缺失时返回 {@code null}）。 */
    public static Frustum standardFrustum() {
        Layer layer = current();
        return layer == null ? null : layer.standardFrustum();
    }

    /** 当前离屏通道的虚拟相机眼位（缺失时返回 {@code null}）。 */
    public static Vec3 virtualCameraPos() {
        Layer layer = current();
        return layer == null ? null : layer.virtualCameraPos();
    }

    /** 当前离屏通道的标准对称投影矩阵（嵌套通道复用，避免把斜裁剪投影再传进视锥构造）。 */
    public static Matrix4f standardProjection() {
        Layer layer = current();
        return layer == null || layer.standardProjection() == null ? null : new Matrix4f(layer.standardProjection());
    }

    public static void pop() {
        if (!STACK.isEmpty()) {
            STACK.pop();
        }
    }

    /** 清空残留栈帧（仅异常兜底）。 */
    public static void clear() {
        STACK.clear();
    }

    /**
     * 判断离屏渲染期间是否具备渲染本地玩家第三人称模型的基本前提（参考 {@code shouldRenderPlayerDefault}）。
     */
    public static boolean shouldRenderPlayerDefault(boolean renderingPortal, boolean sameLevel, boolean isSpectator) {
        return renderingPortal && sameLevel && !isSpectator;
    }

    /**
     * 判断本地玩家模型是否不会贴脸遮挡虚拟相机（参考 {@code shouldRenderPlayerNormally}）。
     */
    public static boolean shouldRenderPlayerNormally(boolean isFirstPerson,
                                                   Vec3 playerEyePos,
                                                   AABB playerBox,
                                                   Vec3 virtualCameraPos) {
        if (!isFirstPerson) {
            return true;
        }
        if (virtualCameraPos == null || playerEyePos == null) {
            return false;
        }
        if (playerBox != null && playerBox.contains(virtualCameraPos)) {
            return false;
        }
        return playerEyePos.distanceTo(virtualCameraPos) > MIN_LOCAL_PLAYER_DISTANCE;
    }

    /**
     * 判断跨门场景下某实体是否位于出口门面的可见前方（含跨越门面的实体），
     * 仅将完全落在出口背面的实体剔除，防止斜裁剪边缘出现实体闪烁。
     */
    public static boolean shouldRenderEntityInPortal(PortalGeometry destination, AABB entityBox, Vec3 entityPos) {
        if (destination == null) {
            return true;
        }
        if (entityBox != null) {
            double maxSigned = Double.NEGATIVE_INFINITY;
            for (int ix = 0; ix <= 1; ix++) {
                double x = ix == 0 ? entityBox.minX : entityBox.maxX;
                for (int iy = 0; iy <= 1; iy++) {
                    double y = iy == 0 ? entityBox.minY : entityBox.maxY;
                    for (int iz = 0; iz <= 1; iz++) {
                        double z = iz == 0 ? entityBox.minZ : entityBox.maxZ;
                        double d = destination.signedDistance(new Vector3d(x, y, z));
                        if (d > maxSigned) {
                            maxSigned = d;
                        }
                    }
                }
            }
            if (maxSigned >= -BACKSIDE_ENTITY_CULL_EPSILON) {
                return true;
            }
        }
        if (entityPos != null) {
            return destination.signedDistance(new Vector3d(entityPos.x, entityPos.y, entityPos.z))
                    >= -BACKSIDE_ENTITY_CULL_EPSILON;
        }
        return false;
    }

    /**
     * 客户端实体裁剪总入口：仅在 {@link #isRendering()} 为 {@code true} 时参与判定。
     */
    public static boolean shouldRenderClientEntity(Entity entity) {
        Layer layer = current();
        if (layer == null || entity == null) {
            return true;
        }
        Minecraft minecraft = Minecraft.getInstance();
        LocalPlayer localPlayer = minecraft.player;
        if (entity == localPlayer) {
            boolean sameLevel = minecraft.level != null && minecraft.level == localPlayer.level();
            if (!shouldRenderPlayerDefault(true, sameLevel, localPlayer.isSpectator())) {
                return false;
            }
            boolean isFirstPerson = minecraft.options.getCameraType().isFirstPerson();
            float partialTick = minecraft.getTimer().getGameTimeDeltaPartialTick(false);
            Vec3 eyePos = localPlayer.getEyePosition(partialTick);
            if (!shouldRenderPlayerNormally(isFirstPerson, eyePos, localPlayer.getBoundingBox(),
                    layer.virtualCameraPos())) {
                return false;
            }
        }
        return shouldRenderEntityInPortal(layer.destination(), entity.getBoundingBoxForCulling(), entity.position());
    }
}
