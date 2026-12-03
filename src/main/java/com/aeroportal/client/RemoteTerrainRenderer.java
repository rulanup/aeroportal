package com.aeroportal.client;

import com.aeroportal.portal.PortalGeometry;
import com.mojang.blaze3d.systems.RenderSystem;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.block.BlockRenderDispatcher;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.AABB;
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
 * 这里在同一个离屏 FBO、同一套虚拟相机视图/投影下，把远端区块画出来，
 * 不新建第二套渲染器，也不往 {@code ClientChunkCache} 里塞任何东西。
 *
 * <p><b>为什么是"烘焙 + 回放"而不是逐帧逐方块：</b>上一版每帧都要扫一遍方块、查六个邻居、
 * 跑方块模型，只能靠一个 4000 块的硬上限收尾——上限一到，剩下的视野就是虚空，
 * 实机表现正是"只有门口一小块地形"。现在网格在区块数据到达时烘焙一次
 * （{@link RemoteChunkMesh}），每帧只做视锥裁剪 + 顶点回放，覆盖范围由流式半径决定，
 * 不再有任何按方块数截断的逻辑。
 *
 * <p><b>光照</b>取服务端下发的 SkyLight/BlockLight（见 {@link RemoteBlockView}）。
 * 方块实体模型（箱子/告示牌这类）不在本层渲染：它们需要真实的 {@code BlockEntity} 与
 * 渲染调度器，而那会把远端数据拖进原版实体系统。
 */
final class RemoteTerrainRenderer {

    private static final Logger LOGGER = LoggerFactory.getLogger("aeroportal-remote");

    /**
     * 竖直方向以出口门心为中心的半高（格）。
     *
     * <p>96 格的竖向窗口覆盖了绝大多数"门口能看到的"地形起伏；再高/再低的方块在门框视角里
     * 本来就被视锥裁掉，多烘焙只是白花时间。
     */
    static final int VERTICAL_HALF_RANGE = 48;

    private static boolean disabled;
    private static int lastDrawnChunks;
    private static int lastDrawnQuads;

    private RemoteTerrainRenderer() {
    }

    static int lastDrawnChunks() {
        return lastDrawnChunks;
    }

    static int lastDrawnQuads() {
        return lastDrawnQuads;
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
     * @param eye 虚拟相机位置（视锥裁剪要用它，不能用主相机）
     * @return 是否真的画了东西；没有远端数据、或全部被裁掉时返回 {@code false}
     */
    static boolean render(Minecraft minecraft, String dimension, PortalGeometry exit, Vector3d eye,
                          Matrix4f view, Matrix4f projection) {
        if (disabled || minecraft.level == null || eye == null) {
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
        Frustum frustum = new Frustum(view, projection);
        frustum.prepare(eye.x, eye.y, eye.z);
        RemoteMeshCache.beginFrame();
        RemoteMeshCache.prune(dimension, chunks.keySet());

        BlockRenderDispatcher dispatcher = minecraft.getBlockRenderer();
        int drawnChunks = 0;
        int drawnQuads = 0;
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
                for (RemoteChunkData chunk : nearestFirst(chunks.values(), center)) {
                    int baseX = chunk.chunkX() << 4;
                    int baseZ = chunk.chunkZ() << 4;
                    AABB bounds = new AABB(baseX, minY, baseZ, baseX + 16, maxY, baseZ + 16);
                    if (!frustum.isVisible(bounds)) {
                        continue;
                    }
                    RemoteChunkMesh mesh = RemoteMeshCache.meshFor(dimension, chunk, blocks, minY, maxY, dispatcher,
                            center.x, center.y, center.z);
                    if (mesh == null || mesh.isEmpty()) {
                        continue;
                    }
                    // 顶点是"相对锚点"的，这里按虚拟相机位置再减一次，得到原版区块那套"相对相机"坐标。
                    mesh.draw(buffers, eye.x, eye.y, eye.z);
                    drawnChunks++;
                    drawnQuads += mesh.quads();
                }
                buffers.endBatch();
            } finally {
                modelView.popMatrix();
                RenderSystem.applyModelViewMatrix();
            }
        } catch (Throwable failure) {
            // 远端层是"有更好、没有也能玩"的可选层：一次失败就整体关掉，绝不打断门面合成。
            disabled = true;
            lastDrawnChunks = 0;
            lastDrawnQuads = 0;
            LOGGER.error("remote terrain rendering disabled after failure", failure);
            return false;
        }
        lastDrawnChunks = drawnChunks;
        lastDrawnQuads = drawnQuads;
        return drawnChunks > 0;
    }

    /** 近的区块先烘焙/先画：烘焙预算只有每帧一个，先做视野中心那圈。 */
    private static List<RemoteChunkData> nearestFirst(Iterable<RemoteChunkData> chunks, Vector3d center) {
        List<RemoteChunkData> sorted = new ArrayList<>();
        for (RemoteChunkData chunk : chunks) {
            sorted.add(chunk);
        }
        sorted.sort(java.util.Comparator.comparingDouble(chunk -> {
            double dx = (chunk.chunkX() << 4) + 8.0 - center.x;
            double dz = (chunk.chunkZ() << 4) + 8.0 - center.z;
            return dx * dx + dz * dz;
        }));
        return sorted;
    }

    static void reset() {
        disabled = false;
        lastDrawnChunks = 0;
        lastDrawnQuads = 0;
        RemoteMeshCache.clear();
    }

    /** 供诊断：本帧画出的区块数与四边形数（0 表示远端层没有内容）。 */
    static String probe() {
        return "remoteChunks=" + lastDrawnChunks + " remoteQuads=" + lastDrawnQuads
                + (disabled ? " disabled" : "");
    }
}
