package com.aeroportal.client;

import com.aeroportal.AeroPortals;
import com.aeroportal.item.PortalConnectorItem;
import com.aeroportal.item.PortalConnectorState;
import com.aeroportal.item.PortalSelectionCursor;
import com.aeroportal.portal.DoorPlane;
import com.aeroportal.portal.ObsidianFrameScanner;
import com.aeroportal.portal.PortalDoorGeometry;
import com.aeroportal.portal.PortalPlaneMath;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import org.joml.Matrix4f;
import org.joml.Vector3d;

/**
 * 手持传送门连接器时的实时 3D 预览与操作栏（ActionBar）提示（参考 {@code ClientPortalWandPortalCreation} / {@code WandUtil}）。
 *
 * <p>严格只在主世界非重入渲染阶段（{@code !PortalRenderHook.isRenderingPortalView()}）绘制：
 * <ul>
 *   <li>角点高亮小立方框（起点、实时吸附终点、经典门框角点 A）；</li>
 *   <li>闭合黑曜石门框待激活内孔轮廓与网格；</li>
 *   <li>平面锁定两点拉框时的 8×8 3D 矩形网格线框 + 正法线方向箭头；</li>
 *   <li>已锁定门 A / 待配对门 B 轮廓参考。</li>
 * </ul>
 */
@EventBusSubscriber(modid = AeroPortals.MODID, value = Dist.CLIENT)
public final class ClientPortalCreationPreview {

    private static final double CUBE_HALF_SIZE = 0.08;
    private static final double NORMAL_ARROW_LENGTH = 0.75;
    private static final double NORMAL_ARROW_TIP = 0.18;
    private static final int GRID_SUBDIVISIONS = 8;

    private static final float[] COLOR_CURSOR = {0.98f, 0.15f, 0.92f};
    private static final float[] COLOR_DRAG_START = {0.95f, 0.85f, 0.25f};
    private static final float[] COLOR_DRAG_GRID = {0.99f, 0.56f, 0.08f};
    private static final float[] COLOR_OBSIDIAN_HOLE = {0.20f, 0.95f, 0.72f};
    private static final float[] COLOR_NORMAL_ARROW = {0.25f, 0.95f, 1.00f};
    private static final float[] COLOR_INVALID = {1.00f, 0.25f, 0.25f};
    private static final float[] COLOR_AWAITING = {0.35f, 0.80f, 1.00f};
    private static final float[] COLOR_CORNER_A = {0.95f, 0.75f, 0.20f};

    private static int hudTickCounter;
    private static String lastActionBarKey = "";
    private static boolean hadHeldConnector;

    private ClientPortalCreationPreview() {
    }

    @SubscribeEvent
    public static void onClientTick(ClientTickEvent.Post event) {
        Minecraft minecraft = Minecraft.getInstance();
        LocalPlayer player = minecraft.player;
        if (player == null || minecraft.level == null || minecraft.screen != null) {
            return;
        }
        ItemStack held = heldConnector(player);
        if (held.isEmpty()) {
            if (hadHeldConnector) {
                hadHeldConnector = false;
                lastActionBarKey = "";
            }
            return;
        }
        hadHeldConnector = true;
        hudTickCounter++;
        if (hudTickCounter % 4 != 0) {
            return;
        }

        PortalConnectorState state = PortalConnectorItem.stateOf(held);
        Component prompt = buildActionBarPrompt(player, state);
        if (prompt != null) {
            String key = prompt.getString();
            if (!key.equals(lastActionBarKey) || hudTickCounter % 20 == 0) {
                player.displayClientMessage(prompt, true);
                lastActionBarKey = key;
            }
        }
    }

    @SubscribeEvent
    public static void onRenderLevel(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_TRANSLUCENT_BLOCKS) {
            return;
        }
        if (PortalRenderHook.isRenderingPortalView()) {
            return;
        }
        Minecraft minecraft = Minecraft.getInstance();
        LocalPlayer player = minecraft.player;
        if (player == null || minecraft.level == null) {
            return;
        }
        ItemStack held = heldConnector(player);
        if (held.isEmpty()) {
            return;
        }

        PortalConnectorState state = PortalConnectorItem.stateOf(held);
        ResourceKey<Level> currentDim = minecraft.level.dimension();
        Vec3 cameraPos = event.getCamera().getPosition();

        PoseStack poseStack = event.getPoseStack();
        MultiBufferSource.BufferSource buffers = minecraft.renderBuffers().bufferSource();
        poseStack.pushPose();
        poseStack.translate(-cameraPos.x, -cameraPos.y, -cameraPos.z);
        Matrix4f matrix = poseStack.last().pose();
        VertexConsumer consumer = buffers.getBuffer(RenderType.lines());

        // 1. 若已有锁定门 A / 就绪门 B 且在当前维度，画轻量轮廓 + 法线箭头作空间参考
        if (state.awaiting() != null && currentDim.equals(state.awaiting().dimension())) {
            drawDoorPreviewOutline(consumer, matrix, state.awaiting(), COLOR_AWAITING);
        }
        if (state.fresh() != null && currentDim.equals(state.fresh().dimension())) {
            drawDoorPreviewOutline(consumer, matrix, state.fresh(), COLOR_OBSIDIAN_HOLE);
        }

        // 2. 若走门框旧路径已选角点 A，高亮该方块角点
        if (state.cornerA() != null && currentDim.equals(state.cornerDimension())) {
            BlockPos c = state.cornerA();
            drawSmallCube(consumer, matrix,
                    new Vector3d(c.getX() + 0.5, c.getY() + 0.5, c.getZ() + 0.5),
                    0.52, COLOR_CORNER_A);
        }

        // 3. 当前交互预览：平面锁定两点拉框中 vs 空闲光标 / 闭合黑曜石门框内孔扫描
        PortalConnectorState.PendingSide pending = state.pending();
        if (pending != null && currentDim.equals(pending.dimension()) && pending.hasLockedDrag()) {
            Vector3d first = pending.firstPoint();
            Vector3d lockedNormal = pending.normal();
            Vector3d second = PortalSelectionCursor.resolveDragEnd(player, first, lockedNormal);

            drawSmallCube(consumer, matrix, first, CUBE_HALF_SIZE, COLOR_DRAG_START);
            drawSmallCube(consumer, matrix, second, CUBE_HALF_SIZE, COLOR_CURSOR);

            PortalPlaneMath.Attempt attempt = PortalPlaneMath.fromDiagonalOnPlane(first, second, lockedNormal);
            if (attempt.ok()) {
                DoorPlane plane = attempt.plane();
                drawPortalAreaGrid(consumer, matrix, plane.origin(), plane.axisW(), plane.axisH(),
                        plane.width(), plane.height(), GRID_SUBDIVISIONS, COLOR_DRAG_GRID);
                drawNormalArrow(consumer, matrix,
                        planeCenter(plane.origin(), plane.axisW(), plane.axisH(), plane.width(), plane.height()),
                        plane.normal(), COLOR_NORMAL_ARROW);
            } else {
                Vector3d n = dirOrUp(first, second);
                line(consumer, matrix, first, second, n, COLOR_INVALID);
            }
        } else {
            PortalSelectionCursor.CursorTarget target = PortalSelectionCursor.resolveIdleCursor(player);
            ObsidianFrameScanner.FrameMatch match = target.obsidianMatch();
            if (match != null) {
                PortalDoorGeometry door = match.door();
                drawPortalAreaGrid(consumer, matrix, door.origin(), door.axisW(), door.axisH(),
                        door.width(), door.height(), 4, COLOR_OBSIDIAN_HOLE);
                Vector3d normal = new Vector3d(door.axisW()).cross(door.axisH()).normalize();
                drawNormalArrow(consumer, matrix,
                        planeCenter(door.origin(), door.axisW(), door.axisH(), door.width(), door.height()),
                        normal, COLOR_NORMAL_ARROW);
            } else {
                drawSmallCube(consumer, matrix, target.point(), CUBE_HALF_SIZE, COLOR_CURSOR);
                drawNormalArrow(consumer, matrix, target.point(), target.normal(), COLOR_NORMAL_ARROW);
            }
        }

        buffers.endBatch(RenderType.lines());
        poseStack.popPose();
    }

    private static ItemStack heldConnector(LocalPlayer player) {
        ItemStack main = player.getItemInHand(InteractionHand.MAIN_HAND);
        if (main.getItem() instanceof PortalConnectorItem) {
            return main;
        }
        ItemStack off = player.getItemInHand(InteractionHand.OFF_HAND);
        if (off.getItem() instanceof PortalConnectorItem) {
            return off;
        }
        return ItemStack.EMPTY;
    }

    private static Component buildActionBarPrompt(LocalPlayer player, PortalConnectorState state) {
        ResourceKey<Level> currentDim = player.level().dimension();
        if (state.readyToPair()) {
            PortalDoorGeometry a = state.awaiting();
            PortalDoorGeometry b = state.fresh();
            return Component.translatable("hud.aeroportal.ready_to_pair",
                            PortalPlaneMath.format(a.width()), PortalPlaneMath.format(a.height()),
                            PortalPlaneMath.format(b.width()), PortalPlaneMath.format(b.height()))
                    .withStyle(ChatFormatting.GREEN);
        }

        PortalConnectorState.PendingSide pending = state.pending();
        if (pending != null && currentDim.equals(pending.dimension()) && pending.hasLockedDrag()) {
            Vector3d first = pending.firstPoint();
            Vector3d second = PortalSelectionCursor.resolveDragEnd(player, first, pending.normal());
            PortalPlaneMath.Attempt attempt = PortalPlaneMath.fromDiagonalOnPlane(
                    first, second, pending.normal());
            if (attempt.ok()) {
                DoorPlane p = attempt.plane();
                return Component.translatable("hud.aeroportal.dragging_size",
                                PortalPlaneMath.format(p.width()), PortalPlaneMath.format(p.height()))
                        .withStyle(ChatFormatting.GOLD);
            }
            return Component.translatable("hud.aeroportal.dragging_too_small")
                    .withStyle(ChatFormatting.YELLOW);
        }

        PortalSelectionCursor.CursorTarget target = PortalSelectionCursor.resolveIdleCursor(player);
        if (target.obsidianMatch() != null) {
            PortalDoorGeometry d = target.obsidianMatch().door();
            if (state.awaiting() != null) {
                return Component.translatable("hud.aeroportal.obsidian_bind_second",
                                (int) d.width(), (int) d.height())
                        .withStyle(ChatFormatting.AQUA);
            }
            return Component.translatable("hud.aeroportal.obsidian_activate_first",
                            (int) d.width(), (int) d.height())
                    .withStyle(ChatFormatting.GREEN);
        }

        if (state.awaiting() != null) {
            return Component.translatable("hud.aeroportal.awaiting_hint",
                            PortalPlaneMath.format(state.awaiting().width()),
                            PortalPlaneMath.format(state.awaiting().height()))
                    .withStyle(ChatFormatting.YELLOW);
        }
        return Component.translatable("hud.aeroportal.idle_hint")
                .withStyle(ChatFormatting.GRAY);
    }

    private static void drawDoorPreviewOutline(VertexConsumer consumer, Matrix4f matrix,
                                               PortalDoorGeometry door, float[] color) {
        drawPortalAreaGrid(consumer, matrix, door.origin(), door.axisW(), door.axisH(),
                door.width(), door.height(), 1, color);
        Vector3d normal = new Vector3d(door.axisW()).cross(door.axisH()).normalize();
        drawNormalArrow(consumer, matrix,
                planeCenter(door.origin(), door.axisW(), door.axisH(), door.width(), door.height()),
                normal, COLOR_NORMAL_ARROW);
    }

    private static Vector3d planeCenter(Vector3d origin, Vector3d axisW, Vector3d axisH,
                                        double width, double height) {
        return new Vector3d(origin).fma(width * 0.5, axisW).fma(height * 0.5, axisH);
    }

    private static void drawPortalAreaGrid(VertexConsumer consumer, Matrix4f matrix,
                                           Vector3d origin, Vector3d axisW, Vector3d axisH,
                                           double width, double height, int divisions, float[] color) {
        Vector3d spanW = new Vector3d(axisW).mul(width);
        Vector3d spanH = new Vector3d(axisH).mul(height);
        Vector3d dirW = new Vector3d(axisW).normalize();
        Vector3d dirH = new Vector3d(axisH).normalize();

        for (int i = 0; i <= divisions; i++) {
            double ratio = (double) i / divisions;
            Vector3d s = new Vector3d(origin).fma(ratio, spanW);
            Vector3d e = new Vector3d(s).add(spanH);
            line(consumer, matrix, s, e, dirH, color);
        }
        for (int i = 0; i <= divisions; i++) {
            double ratio = (double) i / divisions;
            Vector3d s = new Vector3d(origin).fma(ratio, spanH);
            Vector3d e = new Vector3d(s).add(spanW);
            line(consumer, matrix, s, e, dirW, color);
        }
    }

    private static void drawNormalArrow(VertexConsumer consumer, Matrix4f matrix,
                                        Vector3d start, Vector3d normal, float[] color) {
        if (start == null || normal == null || normal.lengthSquared() < 1e-6) {
            return;
        }
        Vector3d n = new Vector3d(normal).normalize();
        Vector3d tip = new Vector3d(start).fma(NORMAL_ARROW_LENGTH, n);
        line(consumer, matrix, start, tip, n, color);

        Vector3d tangent = new Vector3d();
        Vector3d bitangent = new Vector3d();
        PortalPlaneMath.tangentBasis(n, tangent, bitangent);

        Vector3d back = new Vector3d(tip).fma(-NORMAL_ARROW_TIP, n);
        Vector3d wing1 = new Vector3d(back).fma(NORMAL_ARROW_TIP * 0.6, tangent);
        Vector3d wing2 = new Vector3d(back).fma(-NORMAL_ARROW_TIP * 0.6, tangent);
        Vector3d wing3 = new Vector3d(back).fma(NORMAL_ARROW_TIP * 0.6, bitangent);
        Vector3d wing4 = new Vector3d(back).fma(-NORMAL_ARROW_TIP * 0.6, bitangent);

        line(consumer, matrix, tip, wing1, dirOrUp(tip, wing1), color);
        line(consumer, matrix, tip, wing2, dirOrUp(tip, wing2), color);
        line(consumer, matrix, tip, wing3, dirOrUp(tip, wing3), color);
        line(consumer, matrix, tip, wing4, dirOrUp(tip, wing4), color);
    }

    private static void drawSmallCube(VertexConsumer consumer, Matrix4f matrix,
                                      Vector3d center, double halfSize, float[] color) {
        double x0 = center.x - halfSize, x1 = center.x + halfSize;
        double y0 = center.y - halfSize, y1 = center.y + halfSize;
        double z0 = center.z - halfSize, z1 = center.z + halfSize;

        Vector3d xDir = new Vector3d(1, 0, 0);
        Vector3d yDir = new Vector3d(0, 1, 0);
        Vector3d zDir = new Vector3d(0, 0, 1);

        line(consumer, matrix, new Vector3d(x0, y0, z0), new Vector3d(x1, y0, z0), xDir, color);
        line(consumer, matrix, new Vector3d(x0, y1, z0), new Vector3d(x1, y1, z0), xDir, color);
        line(consumer, matrix, new Vector3d(x0, y0, z1), new Vector3d(x1, y0, z1), xDir, color);
        line(consumer, matrix, new Vector3d(x0, y1, z1), new Vector3d(x1, y1, z1), xDir, color);

        line(consumer, matrix, new Vector3d(x0, y0, z0), new Vector3d(x0, y1, z0), yDir, color);
        line(consumer, matrix, new Vector3d(x1, y0, z0), new Vector3d(x1, y1, z0), yDir, color);
        line(consumer, matrix, new Vector3d(x0, y0, z1), new Vector3d(x0, y1, z1), yDir, color);
        line(consumer, matrix, new Vector3d(x1, y0, z1), new Vector3d(x1, y1, z1), yDir, color);

        line(consumer, matrix, new Vector3d(x0, y0, z0), new Vector3d(x0, y0, z1), zDir, color);
        line(consumer, matrix, new Vector3d(x1, y0, z0), new Vector3d(x1, y0, z1), zDir, color);
        line(consumer, matrix, new Vector3d(x0, y1, z0), new Vector3d(x0, y1, z1), zDir, color);
        line(consumer, matrix, new Vector3d(x1, y1, z0), new Vector3d(x1, y1, z1), zDir, color);
    }

    private static Vector3d dirOrUp(Vector3d a, Vector3d b) {
        Vector3d d = new Vector3d(b).sub(a);
        return d.lengthSquared() > 1e-8 ? d.normalize() : new Vector3d(0, 1, 0);
    }

    private static void line(VertexConsumer consumer, Matrix4f matrix,
                             Vector3d a, Vector3d b, Vector3d normal, float[] color) {
        consumer.addVertex(matrix, (float) a.x, (float) a.y, (float) a.z)
                .setColor(color[0], color[1], color[2], 1.0f)
                .setNormal((float) normal.x, (float) normal.y, (float) normal.z);
        consumer.addVertex(matrix, (float) b.x, (float) b.y, (float) b.z)
                .setColor(color[0], color[1], color[2], 1.0f)
                .setNormal((float) normal.x, (float) normal.y, (float) normal.z);
    }
}
