package com.aeroportal.client;

import com.aeroportal.AeroPortals;
import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.portal.Pose;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import java.util.List;
import java.util.Optional;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.Vec3;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3d;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 门面渲染 + 二次世界渲染。
 *
 * <p>探针 A 已确认 {@code LevelRenderer.renderLevel} 可以在 stage 事件里重入。
 * 探针 B 在此之上摆一个虚拟相机（ghost entity 方案，避免 mixin 访问 protected 的
 * {@code Camera#setPosition}）。
 */
@EventBusSubscriber(modid = AeroPortals.MODID, value = Dist.CLIENT)
public final class PortalRenderHook {

    private static final Logger LOGGER = LoggerFactory.getLogger("aeroportal-render");

    public static volatile int framesWithPortals;
    public static volatile int reentrantRenders;
    public static volatile int cameraMovedRenders;
    public static volatile String lastFailure;
    public static volatile String lastBounds;
    /** 最近一帧缓存里的门数量（诊断双四边形用）。 */
    public static volatile int lastLinkCount;

    private static boolean rendering;
    private static boolean reentrancySupported = true;

    private PortalRenderHook() {
    }

    @SubscribeEvent
    public static void onRenderLevel(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_TRANSLUCENT_BLOCKS || rendering) {
            return;
        }
        List<PortalLink> links = ClientPortalCache.links();
        lastLinkCount = links.size();
        if (links.isEmpty()) {
            return;
        }
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft.level == null) {
            return;
        }

        Vec3 cameraPos = event.getCamera().getPosition();
        PoseStack poseStack = event.getPoseStack();
        MultiBufferSource.BufferSource buffers = minecraft.renderBuffers().bufferSource();
        VertexConsumer consumer = buffers.getBuffer(RenderType.debugQuads());

        poseStack.pushPose();
        poseStack.translate(-cameraPos.x, -cameraPos.y, -cameraPos.z);
        Matrix4f matrix = poseStack.last().pose();

        PortalGeometry first = null;
        int drawn = 0;
        for (PortalLink link : links) {
            if (!link.dimA().equals(minecraft.level.dimension())) {
                continue;
            }
            PortalGeometry geometry = link.a().resolve(space -> Optional.of(Pose.IDENTITY));
            // 每扇门不同颜色：两个青色四边形说明是重复绘制，两色说明是两条 link
            float[] color = drawn == 0 ? new float[]{0.2f, 0.8f, 1.0f} : new float[]{1.0f, 0.2f, 0.2f};
            drawQuad(consumer, matrix, geometry, color);
            if (first == null) {
                first = geometry;
            }
            drawn++;
        }
        buffers.endBatch(RenderType.debugQuads());
        poseStack.popPose();

        if (drawn > 0) {
            framesWithPortals++;
        }

        if (first != null && reentrancySupported) {
            renderPortalView(minecraft, event, first);
        }
    }

    /** 探针 B：摆虚拟相机 + 重入 renderLevel。 */
    private static void renderPortalView(Minecraft minecraft, RenderLevelStageEvent event, PortalGeometry portal) {
        rendering = true;
        boolean scissor = false;
        try {
            int screenW = minecraft.getWindow().getWidth();
            int screenH = minecraft.getWindow().getHeight();
            Matrix4f viewProjection = new Matrix4f(event.getProjectionMatrix()).mul(event.getModelViewMatrix());
            Optional<PortalScreenBounds.Bounds> computed =
                    PortalScreenBounds.compute(viewProjection, portal, screenW, screenH);

            PortalScreenBounds.Bounds b;
            if (computed.isPresent()) {
                b = computed.get();
                lastBounds = b.x() + "," + b.y() + " " + b.width() + "x" + b.height();
            } else {
                int w = Math.max(1, screenW / 3);
                int h = Math.max(1, screenH / 3);
                b = new PortalScreenBounds.Bounds((screenW - w) / 2, (screenH - h) / 2, w, h);
                lastBounds = "fallback " + b.x() + "," + b.y() + " " + b.width() + "x" + b.height()
                        + " (portal bounds empty, screen=" + screenW + "x" + screenH + ")";
            }

            RenderSystem.enableScissor(b.x(), screenH - b.y() - b.height(), b.width(), b.height());
            scissor = true;

            Camera camera = event.getCamera();
            // ghost entity：Camera 的 setPosition/setRotation 是 protected，用 setup() 绕开
            Vector3d target = new Vector3d(portal.origin())
                    .fma(portal.width() / 2.0, portal.axisW())
                    .fma(portal.height() / 2.0, portal.axisH())
                    .fma(3.0, portal.normal());
            ItemEntity ghost = new ItemEntity(minecraft.level, target.x, target.y - 0.2, target.z,
                    new ItemStack(Items.STONE));
            ghost.setYRot(minecraft.player == null ? 0.0f : minecraft.player.getYRot());
            ghost.setXRot(minecraft.player == null ? 0.0f : minecraft.player.getXRot());
            ghost.setOldPosAndRot();

            float partialTick = event.getPartialTick().getGameTimeDeltaPartialTick(false);
            camera.setup(minecraft.level, ghost, true, false, partialTick);
            try {
                Matrix4f view = new Matrix4f().rotation(new Quaternionf(camera.rotation()).conjugate());
                minecraft.levelRenderer.renderLevel(
                        event.getPartialTick(),
                        false,
                        camera,
                        minecraft.gameRenderer,
                        minecraft.gameRenderer.lightTexture(),
                        view,
                        event.getProjectionMatrix());
                reentrantRenders++;
                cameraMovedRenders++;
            } finally {
                Entity player = minecraft.player;
                if (player != null) {
                    camera.setup(minecraft.level, player, false, false, partialTick);
                }
            }
        } catch (Throwable t) {
            reentrancySupported = false;
            lastFailure = t.toString();
            LOGGER.error("portal view render failed, disabling portal pass", t);
        } finally {
            if (scissor) {
                RenderSystem.disableScissor();
            }
            rendering = false;
        }
    }

    private static void drawQuad(VertexConsumer consumer, Matrix4f matrix, PortalGeometry geometry, float[] color) {
        Vector3d o = geometry.origin();
        Vector3d w = geometry.axisW();
        Vector3d h = geometry.axisH();
        float width = (float) geometry.width();
        float height = (float) geometry.height();

        float x0 = (float) o.x;
        float y0 = (float) o.y;
        float z0 = (float) o.z;
        float wx = (float) w.x * width;
        float wy = (float) w.y * width;
        float wz = (float) w.z * width;
        float hx = (float) h.x * height;
        float hy = (float) h.y * height;
        float hz = (float) h.z * height;

        vertex(consumer, matrix, x0, y0, z0, color);
        vertex(consumer, matrix, x0 + wx, y0 + wy, z0 + wz, color);
        vertex(consumer, matrix, x0 + wx + hx, y0 + wy + hy, z0 + wz + hz, color);
        vertex(consumer, matrix, x0 + hx, y0 + hy, z0 + hz, color);
    }

    private static void vertex(VertexConsumer consumer, Matrix4f matrix, float x, float y, float z, float[] color) {
        consumer.addVertex(matrix, x, y, z).setColor(color[0], color[1], color[2], 0.45f);
    }
}