package com.aeroportal.client;

import com.aeroportal.portal.PortalGeometry;
import com.mojang.blaze3d.systems.RenderSystem;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.block.BlockRenderDispatcher;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.AABB;
import org.joml.Matrix4f;
import org.joml.Matrix4fStack;
import org.joml.Vector3d;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 远端地形：用服务端流式下发的区块（以及客户端本地已加载的区块）在离屏通道里画出真实方块几何。
 *
 * <p><b>它补的是哪一段：</b>离屏通道复用主相机的 {@code ViewArea}（以玩家为中心的网格）。
 * 出口一旦落在网格之外——不论是因为超远（区块压根没下发）还是中远距离（区块已同步但不在网格里）——
 * 原版 {@code LevelRenderer} 都取不到区段，门里就是空的。这里在同一 FBO、同一虚拟相机视图/投影下
 * 把出口周围的方块自己画出来，不新建第二套渲染器，也不往 {@code ClientChunkCache} 里塞东西。
 *
 * <p><b>数据来源是"并集"</b>：本地已加载的区块直接读真实世界（状态与光照最新，不必等网络），
 * 本地没有的区块用 {@link RemoteChunkStorage} 里流式下发的快照。两者的方块读取都走
 * {@link RemoteBlockView}，所以烘焙逻辑只有一套。
 *
 * <p><b>烘焙 + 回放</b>：网格在区块数据到达（或本地刷新间隔到）时烘焙一次，
 * 每帧只做视锥裁剪 + 顶点回放，不存在按方块数截断的逻辑。
 */
final class RemoteTerrainRenderer {

    private static final Logger LOGGER = LoggerFactory.getLogger("aeroportal-remote");

    /** 竖直方向以出口门心为中心的半高（格）。 */
    static final int VERTICAL_HALF_RANGE = 48;

    /** 以出口门所在区块为中心处理的半径（区块），与服务端 {@code STREAM_RADIUS_CHUNKS} 对齐。 */
    static final int RADIUS_CHUNKS = 4;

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

    /**
     * 纯判定：这个出口是否必须由远端层来画。
     *
     * <p><b>为什么不能只看"区块在不在 ClientChunkCache"：</b>离屏通道复用主相机的
     * {@code ViewArea}（以玩家为中心的网格）。出口在 200~260 格时区块往往已经同步到客户端，
     * 却落在网格之外——原版一个区段都取不到，虚拟相机前方的近景整片是空。实测日志里
     * {@code virtDist=239.666}、{@code virtualCamInside=false} 就是这个形态。
     *
     * @param exitChunkLoaded         出口区块是否已在客户端区块表里
     * @param virtualCameraInsideGrid 虚拟相机是否落在主相机的 ViewArea 网格内
     * @param virtualCameraDistance   虚拟相机到主相机的距离（格）
     * @param renderDistanceChunks    客户端视距（区块）
     */
    static boolean needsRemoteTerrain(boolean exitChunkLoaded, boolean virtualCameraInsideGrid,
                                      double virtualCameraDistance, int renderDistanceChunks) {
        if (!exitChunkLoaded) {
            return true;
        }
        if (!virtualCameraInsideGrid) {
            return true;
        }
        if (!Double.isFinite(virtualCameraDistance)) {
            return true;
        }
        // 距主相机超过"视距 - 4 个区块"时，ViewArea 边缘随时可能把出口切掉，直接交给远端层更稳。
        return virtualCameraDistance > remoteReachBlocks(renderDistanceChunks);
    }

    /** 远端层的安全半径（格）：视距减去 4 个区块，下限 32 格。 */
    static double remoteReachBlocks(int renderDistanceChunks) {
        return Math.max(32.0, (Math.max(0, renderDistanceChunks) - 4) * 16.0);
    }

    /** 只有"原版通道保证画得到"时才走原版渲染；其余情况一律远端层。 */
    static boolean shouldDrawRemote(Minecraft minecraft, PortalGeometry exit, Vector3d virtualCamera,
                                    Vector3d mainCamera, boolean virtualCameraInsideGrid) {
        if (disabled || exit == null || minecraft.level == null) {
            return false;
        }
        BlockPos pos = BlockPos.containing(exit.origin().x, exit.origin().y, exit.origin().z);
        double distance = virtualCamera != null && mainCamera != null
                ? virtualCamera.distance(mainCamera) : Double.NaN;
        return needsRemoteTerrain(minecraft.level.hasChunkAt(pos), virtualCameraInsideGrid,
                distance, renderDistanceChunks(minecraft));
    }

    private static int renderDistanceChunks(Minecraft minecraft) {
        try {
            return minecraft.options.renderDistance().get();
        } catch (RuntimeException notReady) {
            return 12;
        }
    }

    /**
     * 在已绑定的离屏 FBO 里画远端方块。
     *
     * @param eye 虚拟相机位置（视锥裁剪与顶点相对化都要用它，不能用主相机）
     * @return 是否真的画了东西；没有可用数据、或全部被裁掉时返回 {@code false}
     */
    static boolean render(Minecraft minecraft, String dimension, PortalGeometry exit, Vector3d eye,
                          Matrix4f view, Matrix4f projection) {
        if (disabled || minecraft.level == null || eye == null) {
            return false;
        }
        Map<Long, RemoteChunkData> chunks = RemoteChunkStorage.snapshot(dimension);
        Vector3d center = exit == null
                ? new Vector3d()
                : new Vector3d(exit.origin())
                        .fma(exit.width() * 0.5, exit.axisW())
                        .fma(exit.height() * 0.5, exit.axisH());
        int centerY = Mth.floor(center.y);
        int exitChunkX = Mth.floor(center.x) >> 4;
        int exitChunkZ = Mth.floor(center.z) >> 4;
        // 快速失败：既没有流式数据，出口也不在本地，那这一帧确实没东西可画。
        if (chunks.isEmpty()
                && !minecraft.level.hasChunkAt(new BlockPos(exitChunkX << 4, centerY, exitChunkZ << 4))) {
            return false;
        }
        int minY = Math.max(minecraft.level.getMinBuildHeight(), centerY - VERTICAL_HALF_RANGE);
        int maxY = Math.min(minecraft.level.getMaxBuildHeight(), centerY + VERTICAL_HALF_RANGE);
        RemoteBlockView blocks = new RemoteBlockView(chunks, minecraft.level, minY, maxY);
        Frustum frustum = new Frustum(view, projection);
        frustum.prepare(eye.x, eye.y, eye.z);
        long tick = minecraft.level.getGameTime();
        List<int[]> region = new ArrayList<>();
        Set<Long> liveKeys = new HashSet<>();
        for (int dx = -RADIUS_CHUNKS; dx <= RADIUS_CHUNKS; dx++) {
            for (int dz = -RADIUS_CHUNKS; dz <= RADIUS_CHUNKS; dz++) {
                int cx = exitChunkX + dx;
                int cz = exitChunkZ + dz;
                region.add(new int[]{cx, cz});
                liveKeys.add(((long) cx << 32) ^ (cz & 0xFFFFFFFFL));
            }
        }
        region.sort(Comparator.comparingInt(pos -> {
            int dx = pos[0] - exitChunkX;
            int dz = pos[1] - exitChunkZ;
            return dx * dx + dz * dz;
        }));
        RemoteMeshCache.beginFrame();
        RemoteMeshCache.prune(dimension, liveKeys);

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
                for (int[] chunkPos : region) {
                    int cx = chunkPos[0];
                    int cz = chunkPos[1];
                    AABB bounds = new AABB(cx << 4, minY, cz << 4, (cx << 4) + 16, maxY, (cz << 4) + 16);
                    if (!frustum.isVisible(bounds)) {
                        continue;
                    }
                    RemoteChunkData data = chunks.get(((long) cx << 32) ^ (cz & 0xFFFFFFFFL));
                    RemoteChunkMesh mesh;
                    if (data != null) {
                        mesh = RemoteMeshCache.meshFor(dimension, data, blocks, minY, maxY, dispatcher,
                                center.x, center.y, center.z);
                    } else if (minecraft.level.hasChunkAt(new BlockPos(cx << 4, centerY, cz << 4))) {
                        // 中远距离盲区：区块就在本地，只是不在主相机 ViewArea 里——直接本地烘焙，不等网络。
                        mesh = RemoteMeshCache.localMeshFor(dimension, cx, cz, blocks, minY, maxY, dispatcher,
                                center.x, center.y, center.z, tick);
                    } else {
                        continue;
                    }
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
