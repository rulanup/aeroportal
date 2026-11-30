package com.aeroportal.client;

import com.aeroportal.AeroPortals;
import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.portal.Pose;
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

/**
 * 门面渲染（M3b 第一步）：在真实客户端里把门画出来。
 *
 * <p>当前只画半透明四边形占位，用来证明"渲染挂载点在真实客户端里被调用到"。
 * 真正的二次世界渲染（斜裁剪面 + scissor）在下一步接进同一个挂载点。
 */
@EventBusSubscriber(modid = AeroPortals.MODID, value = Dist.CLIENT)
public final class PortalRenderHook {

    /** 至少成功画过一帧门面的次数，供冒烟 harness 断言。 */
    public static volatile int framesWithPortals;
    /** 最近一帧画出的门数量。 */
    public static volatile int lastFramePortals;

    private PortalRenderHook() {
    }

    @SubscribeEvent
    public static void onRenderLevel(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_TRANSLUCENT_BLOCKS) {
            return;
        }
        List<PortalLink> links = ClientPortalCache.links();
        if (links.isEmpty()) {
            lastFramePortals = 0;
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

        int drawn = 0;
        for (PortalLink link : links) {
            if (!link.dimA().equals(minecraft.level.dimension())) {
                continue;
            }
            PortalGeometry geometry = link.a().resolve(space -> Optional.of(Pose.IDENTITY));
            drawQuad(consumer, matrix, geometry);
            drawn++;
        }

        buffers.endBatch(RenderType.debugQuads());
        poseStack.popPose();

        lastFramePortals = drawn;
        if (drawn > 0) {
            framesWithPortals++;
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

        // 两个三角形，颜色青蓝半透明
        vertex(consumer, matrix, x0, y0, z0);
        vertex(consumer, matrix, x0 + wx, y0 + wy, z0 + wz);
        vertex(consumer, matrix, x0 + wx + hx, y0 + wy + hy, z0 + wz + hz);
        vertex(consumer, matrix, x0 + hx, y0 + hy, z0 + hz);
    }

    private static void vertex(VertexConsumer consumer, Matrix4f matrix, float x, float y, float z) {
        consumer.addVertex(matrix, x, y, z).setColor(0.2f, 0.8f, 1.0f, 0.45f);
    }
}
