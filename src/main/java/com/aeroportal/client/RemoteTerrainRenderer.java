package com.aeroportal.client;

import com.aeroportal.portal.PortalGeometry;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.ItemBlockRenderTypes;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.block.BlockRenderDispatcher;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import org.joml.Matrix4f;
import org.joml.Matrix4fStack;
import org.joml.Vector3d;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 远端地形：用服务端流式下发的区块数据，在离屏通道里画出真实的方块几何。
 *
 * <p><b>它补的是哪一段：</b>同维度门对相距超过客户端视距时，出口那片区块原版根本不会下发，
 * 于是离屏通道 {@code LevelRenderer.renderLevel} 只能画到天空——"透过门看过去什么都没有"。
 * 这里在同一个离屏 FBO、同一套虚拟相机视图/投影下，把远端区块按方块模型逐面画出来，
 * 不新建第二套渲染器，也不往 {@code ClientChunkCache} 里塞任何东西。
 *
 * <p><b>只画看得见的面</b>：与相邻方块共面且相邻方块不透明时跳过，这是把 5×5 区块压到
 * 几千个方块的关键；再加上"距出口门心 ≤ {@link #MAX_DISTANCE} 格"与每帧 {@link #MAX_BLOCKS}
 * 的硬上限，保证这一层不会把帧时间吃掉。
 *
 * <p><b>光照</b>取服务端下发的 SkyLight/BlockLight（见 {@link RemoteBlockView}）。
 * 方块实体模型（箱子/告示牌这类）不在本层渲染：它们需要真实的 {@code BlockEntity} 与
 * 渲染调度器，而那会把远端数据拖进原版实体系统。
 */
final class RemoteTerrainRenderer {

    private static final Logger LOGGER = LoggerFactory.getLogger("aeroportal-remote");

    /** 以出口门心为圆心的水平渲染半径（格）。再远在这个视距下也看不到细节。 */
    static final int MAX_DISTANCE = 48;
    /** 竖直方向以出口门心为中心的半高（格）。 */
    static final int VERTICAL_HALF_RANGE = 32;
    /** 每帧最多画的方块数：超出按遍历顺序截断，宁可少画也不要掉帧。 */
    static final int MAX_BLOCKS = 4000;

    private static boolean disabled;
    private static long lastDrawnBlocks;

    private RemoteTerrainRenderer() {
    }

    static long lastDrawnBlocks() {
        return lastDrawnBlocks;
    }

    /** 只有"出口区块不在客户端区块表里"时才需要远端层；视距内的门仍走原版渲染。 */
    static boolean shouldDrawRemote(Minecraft minecraft, PortalGeometry exit) {
        if (disabled || exit == null || minecraft.level == null) {
            return false;
        }
        BlockPos pos = BlockPos.containing(exit.origin().x, exit.origin().y, exit.origin().z);
        return !minecraft.level.hasChunkAt(pos);
    }

    /**
     * 在已绑定的离屏 FBO 里画远端方块。
     *
     * @return 是否真的画了东西；没有远端数据、或全部被裁掉时返回 {@code false}
     */
    static boolean render(Minecraft minecraft, String dimension, PortalGeometry exit,
                          Matrix4f view, Matrix4f projection) {
        if (disabled || minecraft.level == null) {
            return false;
        }
        Map<Long, RemoteChunkData> chunks = RemoteChunkStorage.snapshot(dimension);
        if (chunks.isEmpty()) {
            return false;
        }
        Vector3d center = exit == null
                ? new Vector3d()
                : new Vector3d(exit.origin())
                        .fma(exit.width() * 0.5, exit.axisW())
                        .fma(exit.height() * 0.5, exit.axisH());
        int minY = Math.max(minecraft.level.getMinBuildHeight(),
                (int) Math.floor(center.y) - VERTICAL_HALF_RANGE);
        int maxY = Math.min(minecraft.level.getMaxBuildHeight(),
                (int) Math.floor(center.y) + VERTICAL_HALF_RANGE);
        RemoteBlockView blocks = new RemoteBlockView(chunks, minY, maxY);

        BlockRenderDispatcher dispatcher = minecraft.getBlockRenderer();
        PoseStack poseStack = new PoseStack();
        int drawn = 0;
        try {
            Matrix4fStack modelView = RenderSystem.getModelViewStack();
            modelView.pushMatrix();
            modelView.identity();
            modelView.mul(view);
            RenderSystem.applyModelViewMatrix();
            PortalRenderHook.ProjectionState portalProjection = PortalRenderHook.ProjectionState.capture(
                    projection, com.mojang.blaze3d.vertex.VertexSorting.DISTANCE_TO_ORIGIN);
            try (PortalRenderHook.ProjectionScope ignored =
                         PortalRenderHook.ProjectionScope.renderSystem(portalProjection)) {
                var buffers = minecraft.renderBuffers().bufferSource();
                RandomSource random = RandomSource.create();
                for (Map.Entry<Long, RemoteChunkData> entry : chunks.entrySet()) {
                    RemoteChunkData chunk = entry.getValue();
                    int baseX = chunk.chunkX() << 4;
                    int baseZ = chunk.chunkZ() << 4;
                    for (int y = minY; y < maxY && drawn < MAX_BLOCKS; y++) {
                        for (int dz = 0; dz < 16 && drawn < MAX_BLOCKS; dz++) {
                            for (int dx = 0; dx < 16 && drawn < MAX_BLOCKS; dx++) {
                                BlockPos pos = new BlockPos(baseX + dx, y, baseZ + dz);
                                if (!isVisible(blocks, pos, center)) {
                                    continue;
                                }
                                BlockState state = blocks.getBlockState(pos);
                                if (state.isAir()) {
                                    continue;
                                }
                                RenderType type = ItemBlockRenderTypes.getChunkRenderType(state);
                                VertexConsumer consumer = buffers.getBuffer(type);
                                poseStack.pushPose();
                                dispatcher.renderBatched(state, pos, blocks, poseStack, consumer, false, random);
                                poseStack.popPose();
                                drawn++;
                            }
                        }
                    }
                }
                buffers.endBatch();
            } finally {
                modelView.popMatrix();
                RenderSystem.applyModelViewMatrix();
            }
        } catch (Throwable failure) {
            // 远端层是"有更好、没有也能玩"的可选层：一次失败就整体关掉，绝不打断门面合成。
            disabled = true;
            lastDrawnBlocks = 0;
            LOGGER.error("remote terrain rendering disabled after failure", failure);
            return false;
        }
        lastDrawnBlocks = drawn;
        return drawn > 0;
    }

    /** 该位置是否值得画：非空气、距门心在半径内、且至少有一个面朝向空气。 */
    private static boolean isVisible(RemoteBlockView blocks, BlockPos pos, Vector3d center) {
        BlockState state = blocks.getBlockState(pos);
        if (state.isAir() || state.getRenderShape() == RenderShape.INVISIBLE) {
            return false;
        }
        double dx = pos.getX() + 0.5 - center.x;
        double dz = pos.getZ() + 0.5 - center.z;
        if (dx * dx + dz * dz > (double) MAX_DISTANCE * MAX_DISTANCE) {
            return false;
        }
        if (state.canOcclude() && occludedOnAllSides(blocks, pos)) {
            return false;
        }
        return true;
    }

    private static boolean occludedOnAllSides(RemoteBlockView blocks, BlockPos pos) {
        for (net.minecraft.core.Direction direction : net.minecraft.core.Direction.values()) {
            BlockPos neighbour = pos.relative(direction);
            if (!blocks.getBlockState(neighbour).canOcclude()) {
                return false;
            }
        }
        return true;
    }

    static void reset() {
        disabled = false;
        lastDrawnBlocks = 0;
    }

    /** 供诊断：本帧实际画出的方块数（0 表示远端层没有内容）。 */
    static String probe() {
        return "remoteBlocks=" + lastDrawnBlocks + (disabled ? " disabled" : "");
    }

}
