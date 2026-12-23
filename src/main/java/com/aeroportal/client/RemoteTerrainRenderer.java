package com.aeroportal.client;

import com.aeroportal.compat.sodium.SodiumView;
import com.aeroportal.compat.sodium.SodiumCompat;
import com.aeroportal.portal.PortalGeometry;
import com.mojang.blaze3d.systems.RenderSystem;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.block.BlockRenderDispatcher;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.util.Mth;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import org.joml.Matrix4f;
import org.joml.Matrix4fStack;
import org.joml.Vector3d;
import org.joml.Vector4f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL30;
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

    private record Offset(int x, int z) {
        int distanceSquared() { return x * x + z * z; }
    }

    private static final List<Offset> REGION = offsets();

    private static List<Offset> offsets() {
        List<Offset> positions = new ArrayList<>();
        for (int x = -RADIUS_CHUNKS; x <= RADIUS_CHUNKS; x++) {
            for (int z = -RADIUS_CHUNKS; z <= RADIUS_CHUNKS; z++) positions.add(new Offset(x, z));
        }
        positions.sort(Comparator.comparingInt(Offset::distanceSquared));
        return List.copyOf(positions);
    }

    private static final boolean DIAGNOSTICS = Boolean.getBoolean("aeroportal.renderDiagnostics");
    private static boolean disabled;
    private static int lastDrawnChunks;
    private static int lastDrawnQuads;
    /**
     * 诊断用：画之前采样到的 GL 状态（帧缓冲绑定、viewport、颜色/深度写入掩码、深度测试）。
     *
     * <p>加这个字段的理由很具体：日志显示这一层确实提交了几十个区块、十几万个顶点
     * （{@code remoteChunks>0}），但玩家实机看到的是空画面。"提交了"和"写进了可见的颜色缓冲"
     * 中间隔着这些状态——GPU 完全可能正常处理了这批顶点，只是写入目标被上游（{@code renderLevel}
     * 内部的天气/粒子/描边或兼容模组收尾代码）关掉了，或者绑错了帧缓冲。不采样就只能靠猜。
     */
    private static volatile String lastGlState = "unsampled";
    /** 诊断用：第一个真正提交绘制的区块，其包围盒中心变换到裁剪空间后的 NDC 坐标（x,y,z,w）。 */
    private static volatile String lastClipSample = "none";
    /** 诊断用：第一个真正提交绘制的区块烘焙出的真实顶点原始数值。 */
    private static volatile String lastVertexSample = "none";
    private static volatile String lastSkip = "unsampled";
    private static volatile Selection lastSelection;

    // Save only primitive counters here. Formatting a full selection trace used to allocate
    // on every portal pass, even with logging and overlays turned off.
    private record Selection(int frustum, int projection, int missing, int deferred, int empty,
                             int streamed, int local, int snapshots, int baked, int cx, int cz,
                             double eyeX, double eyeY, double eyeZ) {
        String describe() {
            return String.format(java.util.Locale.ROOT,
                    "candidates=%d rejectedFrustum=%d rejectedPortalProjection=%d missingData=%d bakeDeferred=%d emptyMesh=%d"
                            + " streamed=%d local=%d snapshotChunks=%d baked=%d exit=(%d,%d) virtualEye=(%.3f,%.3f,%.3f)",
                    REGION.size(), frustum, projection, missing, deferred, empty, streamed, local,
                    snapshots, baked, cx, cz, eyeX, eyeY, eyeZ);
        }
    }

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
        return needsRemoteTerrain(RemoteBlockView.loaded(minecraft.level, pos.getX() >> 4, pos.getZ() >> 4), virtualCameraInsideGrid,
                distance, renderDistanceChunks(minecraft));
    }

    static boolean canRenderRemote(ResourceKey<Level> dimension, RemoteDimensionState state) {
        return dimension != null && state != null && dimension.equals(state.dimension()) && !disabled;
    }

    static RemoteDimensionState stateForRender(ResourceKey<Level> currentDimension,
                                               ResourceKey<Level> requestedDimension) {
        return currentDimension.equals(requestedDimension)
                ? null : RemoteDimensionStateCache.get(requestedDimension);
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
    static boolean render(Minecraft minecraft, ResourceKey<Level> dimension, PortalGeometry exit, Vector3d eye,
                          Matrix4f view, Matrix4f projection, Matrix4f baseProjection) {
        RemoteDimensionState state = minecraft.level == null
                ? null : stateForRender(minecraft.level.dimension(), dimension);
        boolean remoteDimension = minecraft.level == null || !minecraft.level.dimension().equals(dimension);
        if (remoteDimension && !canRenderRemote(dimension, state)) {
            lastDrawnChunks = 0;
            lastDrawnQuads = 0;
            lastSkip = "skipped=missing-target-state";
            lastSelection = null;
            return false;
        }
        return render(minecraft, dimension, state, exit, eye, view, projection, baseProjection);
    }

    static boolean render(Minecraft minecraft, ResourceKey<Level> dimension, RemoteDimensionState state,
                          PortalGeometry exit, Vector3d eye, Matrix4f view,
                          Matrix4f projection, Matrix4f baseProjection) {
        return render(minecraft, dimension, state, exit, eye, view, projection, baseProjection, null);
    }

    static boolean render(Minecraft minecraft, ResourceKey<Level> dimension, RemoteDimensionState state,
                          PortalGeometry exit, Vector3d eye, Matrix4f view,
                          Matrix4f projection, Matrix4f baseProjection, SodiumView nativeView) {
        lastDrawnChunks = 0;
        lastDrawnQuads = 0;
        lastClipSample = "none";
        lastVertexSample = "none";
        lastSkip = "skipped=no-level-or-eye";
        lastSelection = null;
        boolean remoteOnly = state != null;
        if (minecraft.level == null || eye == null
                || (remoteOnly && !canRenderRemote(dimension, state))
                || (!remoteOnly && !minecraft.level.dimension().equals(dimension))) {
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
        int minY = remoteOnly
                ? Math.max(state.minBuildHeight(), centerY - VERTICAL_HALF_RANGE)
                : Math.max(minecraft.level.getMinBuildHeight(), centerY - VERTICAL_HALF_RANGE);
        int maxY = remoteOnly
                ? Math.min(state.minBuildHeight() + state.height(), centerY + VERTICAL_HALF_RANGE)
                : Math.min(minecraft.level.getMaxBuildHeight(), centerY + VERTICAL_HALF_RANGE);
        RemoteBlockView blocks = remoteOnly
                ? new RemoteBlockView(chunks, minecraft.level.registryAccess(), state)
                : new RemoteBlockView(chunks, minecraft.level, minY, maxY);
        // 两个视锥都来自当前出口虚拟姿态。标准视锥与门投影分别计数，避免把缺数据误记成误剔除。
        Frustum frustum = new Frustum(view, baseProjection);
        frustum.prepare(eye.x, eye.y, eye.z);
        Frustum portalFrustum = new Frustum(view, projection);
        portalFrustum.prepare(eye.x, eye.y, eye.z);
        long tick = remoteOnly ? state.gameTime() : minecraft.level.getGameTime();
        BlockRenderDispatcher dispatcher = minecraft.getBlockRenderer();
        int drawnChunks = 0;
        int drawnQuads = 0;
        int frustumRejected = 0;
        int portalRejected = 0;
        int missing = 0;
        int deferred = 0;
        int empty = 0;
        int streamed = 0;
        int local = 0;
        // 画之前采样一次 GL 状态：帧缓冲绑定、viewport、写入掩码、深度测试。
        // 必须在 push modelview / 投影切换之前采样——这些状态与我们自己的矩阵操作无关，
        // 要看的正是"进来时继承的是谁留下的状态"。
        if (DIAGNOSTICS) lastGlState = sampleGlState();
        try {
            Matrix4fStack modelView = RenderSystem.getModelViewStack();
            modelView.pushMatrix();
            modelView.identity();
            modelView.mul(view);
            RenderSystem.applyModelViewMatrix();
            PortalRenderHook.ProjectionState portalProjection = PortalRenderHook.ProjectionState.capture(
                    projection, com.mojang.blaze3d.vertex.VertexSorting.DISTANCE_TO_ORIGIN);
            // Remote layers own their buffers so a flush cannot submit pending source-world geometry.
            try (PortalRenderHook.ProjectionScope ignored =
                         PortalRenderHook.ProjectionScope.renderSystem(portalProjection);
                 var remoteBacking = remoteOnly
                        ? new com.mojang.blaze3d.vertex.ByteBufferBuilder(net.minecraft.client.renderer.RenderType.SMALL_BUFFER_SIZE)
                        : null;
                 var ignoredLightmap = remoteOnly ? RemoteDimensionLightmap.activate(state,
                             minecraft.options.gamma().get().floatValue()) : null) {
                var buffers = remoteOnly
                        ? net.minecraft.client.renderer.MultiBufferSource.immediate(remoteBacking)
                        : minecraft.renderBuffers().bufferSource();
                net.minecraft.client.renderer.MultiBufferSource destinationBuffers = remoteOnly
                        ? layer -> buffers.getBuffer(RemoteRenderTypes.forLayer(layer)) : buffers;
                boolean useGpuCache = SodiumCompat.supported();
                List<RemoteGpuMesh.Draw> draws = new ArrayList<>();
                for (Offset offset : REGION) {
                    int cx = exitChunkX + offset.x();
                    int cz = exitChunkZ + offset.z();
                    AABB bounds = new AABB(cx << 4, minY, cz << 4, (cx << 4) + 16, maxY, (cz << 4) + 16);
                    if (!frustum.isVisible(bounds)) {
                        frustumRejected++;
                        continue;
                    }
                    if (!portalFrustum.isVisible(bounds)) {
                        portalRejected++;
                        continue;
                    }
                    // Skip baking a complete local column. A built empty section also owns its space.
                    if (nativeView != null && nativeView.covers(cx, cz, minY, maxY)) continue;
                    RemoteChunkData data = chunks.get(((long) cx << 32) ^ (cz & 0xFFFFFFFFL));
                    RemoteChunkMesh mesh;
                    if (data != null) {
                        streamed++;
                        mesh = RemoteMeshCache.meshFor(dimension, data, blocks, minY, maxY, dispatcher,
                                center.x, center.y, center.z);
                    } else if (!remoteOnly && RemoteBlockView.loaded(minecraft.level, cx, cz)) {
                        local++;
                        mesh = RemoteMeshCache.localMeshFor(dimension, cx, cz, blocks, minY, maxY, dispatcher,
                                center.x, center.y, center.z, tick);
                    } else {
                        missing++;
                        continue;
                    }
                    if (mesh == null) {
                        deferred++;
                        continue;
                    }
                    if (mesh.isEmpty()) {
                        empty++;
                        continue;
                    }
                    if (drawnChunks == 0 && DIAGNOSTICS) {
                        // 只采样第一个真正要画的区块：这足以回答"这批几何到底落在裁剪空间哪里"、
                        // "烘焙出来的真实顶点数值到底是什么"，不需要对全部命中区块都算一遍
                        // （那只是重复同一结论）。
                        lastClipSample = sampleClipSpace(bounds, view, projection, eye);
                        lastVertexSample = mesh.describeFirstVertex();
                    }
                    // 顶点是"相对锚点"的，这里按虚拟相机位置再减一次，得到原版区块那套"相对相机"坐标。
                    if (nativeView != null && mesh.batches().stream().allMatch(b -> nativeView.built(cx, b.sectionY(), cz))) {
                        continue;
                    }
                    draws.add(new RemoteGpuMesh.Draw(mesh, useGpuCache ? mesh.uploaded() : null, cx, cz));
                    drawnChunks++;
                }
                if (useGpuCache && !draws.isEmpty()) {
                    drawnQuads += RemoteGpuMesh.draw(draws, remoteOnly, nativeView, eye, view, projection);
                }
                drawnQuads += RemoteChunkMesh.drawRemaining(draws, destinationBuffers, nativeView, eye.x, eye.y, eye.z);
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
        lastSelection = new Selection(frustumRejected, portalRejected, missing, deferred, empty, streamed, local,
                chunks.size(), RemoteMeshCache.bakedThisFrame(), exitChunkX, exitChunkZ, eye.x, eye.y, eye.z);
        return drawnChunks > 0;
    }

    static void reset() {
        disabled = false;
        lastDrawnChunks = 0;
        lastDrawnQuads = 0;
        lastGlState = "unsampled";
        lastClipSample = "none";
        lastVertexSample = "none";
        lastSkip = "unsampled";
        lastSelection = null;
        RemoteMeshCache.clear();
        RemoteDimensionLightmap.clear();
        PortalTerrainBridge.reset();
    }

    /**
     * 只读采样当前 GL 状态，不修改任何东西。
     *
     * <p>颜色写入掩码没有直接的单值查询路径，这里用
     * {@code GL11.glGetBooleanv(GL_COLOR_WRITEMASK, ...)} 读四个分量；深度写入掩码与深度测试
     * 开关同理。帧缓冲绑定号、viewport 直接整型查询。
     */
    private static String sampleGlState() {
        try {
            int drawFbo = GL30.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
            int[] viewport = new int[4];
            GL11.glGetIntegerv(GL11.GL_VIEWPORT, viewport);
            // 这个 LWJGL 绑定的 glGetBooleanv 要的是 ByteBuffer，不是 boolean[]；
            // 用 org.lwjgl.BufferUtils 开一个小的本机缓冲，0 = false，非 0 = true。
            java.nio.ByteBuffer colorMaskBuf = org.lwjgl.BufferUtils.createByteBuffer(4);
            GL11.glGetBooleanv(GL11.GL_COLOR_WRITEMASK, colorMaskBuf);
            boolean depthTest = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
            java.nio.ByteBuffer depthMaskBuf = org.lwjgl.BufferUtils.createByteBuffer(1);
            GL11.glGetBooleanv(GL11.GL_DEPTH_WRITEMASK, depthMaskBuf);
            boolean blend = GL11.glIsEnabled(GL11.GL_BLEND);
            return "drawFbo=" + drawFbo
                    + " viewport=(" + viewport[0] + "," + viewport[1] + "," + viewport[2] + "," + viewport[3] + ")"
                    + " colorMask=(" + (colorMaskBuf.get(0) != 0) + "," + (colorMaskBuf.get(1) != 0) + ","
                    + (colorMaskBuf.get(2) != 0) + "," + (colorMaskBuf.get(3) != 0) + ")"
                    + " depthTest=" + depthTest + " depthMask=" + (depthMaskBuf.get(0) != 0) + " blend=" + blend;
        } catch (Throwable failure) {
            // 诊断探针本身绝不能让远端层崩掉；采样失败就如实记录失败，继续往下画。
            return "sample-failed:" + failure;
        }
    }

    /**
     * 只读采样：把一个世界坐标 AABB 的全部 8 个角点，按本次绘制实际使用的 view/projection
     * 变换到裁剪空间，汇总成"有几个角点在近裁剪面内侧（w>0）"、"透视除法后 NDC xyz 的范围"。
     *
     * <p><b>为什么不能只采样中心点：</b>远端区块的包围盒是 16×16×96 格（竖直 ±48），框很大。
     * 中心点落在相机背后（w<0）完全可能同时成立"框的某个角点仍探进视锥"——只看中心点会把
     * "这一帧全部区块客观上没有任何部分落进可见范围"这件事误判为真，污染后续排查方向。
     * 全角点扫描能回答一个更精确的问题：到底是全部 8 个角点都在近裁剪面背面（near-plane 裁剪），
     * 还是角点在前方但 NDC xyz 跑出了 [-1,1]（far-plane 或视口裁剪），还是真的有角点落在裁剪体内
     * （裁剪没问题，问题在裁剪体之后的某个环节）。
     *
     * <p>这里故意不复用 mesh 内部顶点，直接拿 AABB 角点做独立的矩阵乘法：
     * 问题若出在"顶点本身被烘焙错了坐标"，这个独立路径不会复现同一个错误，
     * 能把"几何本身算错"和"matrix/视锥之外的别的环节"分开。
     */
    private static String sampleClipSpace(AABB bounds, Matrix4f view, Matrix4f projection, Vector3d eye) {
        Matrix4f viewProj = new Matrix4f(projection).mul(view);
        int insideNearPlane = 0;
        int insideNdcCube = 0;
        float minNdcX = Float.POSITIVE_INFINITY;
        float maxNdcX = Float.NEGATIVE_INFINITY;
        float minNdcY = Float.POSITIVE_INFINITY;
        float maxNdcY = Float.NEGATIVE_INFINITY;
        float minNdcZ = Float.POSITIVE_INFINITY;
        float maxNdcZ = Float.NEGATIVE_INFINITY;
        for (int ix = 0; ix <= 1; ix++) {
            double x = ix == 0 ? bounds.minX : bounds.maxX;
            for (int iy = 0; iy <= 1; iy++) {
                double y = iy == 0 ? bounds.minY : bounds.maxY;
                for (int iz = 0; iz <= 1; iz++) {
                    double z = iz == 0 ? bounds.minZ : bounds.maxZ;
                    // view 矩阵只含旋转（见类头注释：mesh.draw 用 cameraRelative 做
                    // "世界坐标 - 相机坐标"），所以在送进 view 之前必须先手动减去虚拟相机位置，
                    // 否则这里算出来的裁剪坐标与实际绘制路径不是同一回事。
                    Vector4f clip = new Vector4f(
                            (float) (x - eye.x), (float) (y - eye.y), (float) (z - eye.z), 1.0f);
                    viewProj.transform(clip);
                    if (clip.w > 0) {
                        insideNearPlane++;
                        float ndcX = clip.x / clip.w;
                        float ndcY = clip.y / clip.w;
                        float ndcZ = clip.z / clip.w;
                        minNdcX = Math.min(minNdcX, ndcX);
                        maxNdcX = Math.max(maxNdcX, ndcX);
                        minNdcY = Math.min(minNdcY, ndcY);
                        maxNdcY = Math.max(maxNdcY, ndcY);
                        minNdcZ = Math.min(minNdcZ, ndcZ);
                        maxNdcZ = Math.max(maxNdcZ, ndcZ);
                        if (Math.abs(ndcX) <= 1.0f && Math.abs(ndcY) <= 1.0f && ndcZ >= -1.0f && ndcZ <= 1.0f) {
                            insideNdcCube++;
                        }
                    }
                }
            }
        }
        if (insideNearPlane == 0) {
            // 全部 8 个角点都在近裁剪面背面：这一块几何整体上在相机"背后"，
            // 不是远平面/视口裁掉的，是近裁剪面裁掉的。
            return "corners=0/8 behindNearPlane allInside=false";
        }
        return String.format(java.util.Locale.ROOT,
                "corners=%d/8 insideNdcCube=%d ndcX=[%.3f,%.3f] ndcY=[%.3f,%.3f] ndcZ=[%.3f,%.3f]",
                insideNearPlane, insideNdcCube, minNdcX, maxNdcX, minNdcY, maxNdcY, minNdcZ, maxNdcZ);
    }

    /** 供诊断：本帧画出的区块数与四边形数（0 表示远端层没有内容）。 */
    static String probe() {
        Selection sample = lastSelection;
        return "remoteChunks=" + lastDrawnChunks + " remoteQuads=" + lastDrawnQuads
                + (disabled ? " disabled" : "")
                + " selection(" + (sample == null ? lastSkip : sample.describe()) + ")"
                + " gl(" + lastGlState + ") firstChunk(" + lastClipSample + ") vertex(" + lastVertexSample + ")";
    }
}
