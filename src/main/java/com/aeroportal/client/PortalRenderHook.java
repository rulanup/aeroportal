package com.aeroportal.client;

import com.aeroportal.AeroPortals;
import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.portal.Pose;
import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import java.util.List;
import java.util.Optional;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.world.phys.Vec3;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import org.joml.Matrix4f;
import org.joml.Vector3d;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 门面渲染 + 二次世界渲染探针。
 *
 * <p>当前阶段（M3b 探针 A）只回答一个问题：<b>能不能在 {@code RenderLevelStageEvent} 里重入
 * {@code LevelRenderer.renderLevel}</b>。因此这一步故意用同一个相机、只加 scissor，
 * 不引入相机姿态，把风险隔离成单一变量。
 *
 * <p>递归保护是必须的：重入会再次触发同一个 stage 事件。
 */
@EventBusSubscriber(modid = AeroPortals.MODID, value = Dist.CLIENT)
public final class PortalRenderHook {

    private static final Logger LOGGER = LoggerFactory.getLogger("aeroportal-render");

    /** 至少成功画过一帧门面的帧数。 */
    public static volatile int framesWithPortals;
    /** 成功完成的重入渲染次数（探针 A 的核心指标）。 */
    public static volatile int reentrantRenders;
    /** 最近一次重入渲染抛出的异常（null 表示没有）。 */
    public static volatile String lastFailure;
    /** 最近一次算出的 scissor 包围盒（诊断用）。 */
    public static volatile String lastBounds;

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
        if (links.isEmpty()) {
            return;
        }
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft.level == null) {
            return;
        }

        Vec3 camera = event.getCamera().getPosition();
        PoseStack poseStack = event.getPoseStack();
        MultiBufferSource.BufferSource buffers = minecraft.renderBuffers().bufferSource();
        VertexConsumer consumer = buffers.getBuffer(RenderType.debugQuads());

        poseStack.pushPose();
        poseStack.translate(-camera.x, -camera.y, -camera.z);
        Matrix4f matrix = poseStack.last().pose();

        PortalGeometry first = null;
        int drawn = 0;
        for (PortalLink link : links) {
            if (!link.dimA().equals(minecraft.level.dimension())) {
                continue;
            }
            PortalGeometry geometry = link.a().resolve(space -> Optional.of(Pose.IDENTITY));
            drawQuad(consumer, matrix, geometry);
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
            probeReentrantRender(minecraft, event, first);
        }
    }

    /** 探针 A：同相机、只加 scissor，验证 renderLevel 能否在 stage 事件里重入。 */
    private static void probeReentrantRender(Minecraft minecraft, RenderLevelStageEvent event, PortalGeometry portal) {
        rendering = true;
        boolean scissor = false;
        try {
            int screenW = minecraft.getWindow().getWidth();
            int screenH = minecraft.getWindow().getHeight();
            Matrix4f viewProjection = new Matrix4f(event.getProjectionMatrix()).mul(event.getModelViewMatrix());
            Optional<PortalScreenBounds.Bounds> bounds =
                    PortalScreenBounds.compute(viewProjection, portal, screenW, screenH);
            // 探针 A 的变量是"能不能重入 renderLevel"，不是"包围盒算得对不对"。
            // 包围盒为空时退化成屏幕中央的固定矩形，保证重入一定会被触发。
            PortalScreenBounds.Bounds b;
            if (bounds.isPresent()) {
                b = bounds.get();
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

            minecraft.levelRenderer.renderLevel(
                    event.getPartialTick(),
                    false,
                    event.getCamera(),
                    minecraft.gameRenderer,
                    minecraft.gameRenderer.lightTexture(),
                    event.getModelViewMatrix(),
                    event.getProjectionMatrix());

            reentrantRenders++;
        } catch (Throwable t) {
            reentrancySupported = false;
            lastFailure = t.toString();
            LOGGER.error("reentrant renderLevel failed, disabling portal pass", t);
        } finally {
            if (scissor) {
                RenderSystem.disableScissor();
            }
            rendering = false;
        }
    }

    private static void drawQuad(VertexConsumer consumer, Matrix4f matrix, PortalGeometry geometry) {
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

        vertex(consumer, matrix, x0, y0, z0);
        vertex(consumer, matrix, x0 + wx, y0 + wy, z0 + wz);
        vertex(consumer, matrix, x0 + wx + hx, y0 + wy + hy, z0 + wz + hz);
        vertex(consumer, matrix, x0 + hx, y0 + hy, z0 + hz);
    }

    private static void vertex(VertexConsumer consumer, Matrix4f matrix, float x, float y, float z) {
        consumer.addVertex(matrix, x, y, z).setColor(0.2f, 0.8f, 1.0f, 0.45f);
    }
}