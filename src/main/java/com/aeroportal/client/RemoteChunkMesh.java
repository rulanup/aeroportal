package com.aeroportal.client;

import com.aeroportal.compat.sodium.SodiumView;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.client.renderer.ItemBlockRenderTypes;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.block.BlockRenderDispatcher;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;

/**
 * 一个远端区块的<b>预烘焙网格</b>：暴露面顶点一次算好，之后每帧只做顶点回放。
 *
 * <p><b>为什么必须烘焙：</b>原来的实现每帧逐方块扫描（查方块、查六个邻居、跑方块模型），
 * 再用一个 4000 块的硬上限提前退出——上限一到，剩下的视野就是虚空，这正是实机看到的
 * "只有门口一小块地形"。烘焙把"扫描 + 模型求值"从每帧一次降到每区块一次，
 * 渲染阶段只剩下把顶点写进 RenderType 的 consumer。
 *
 * <p>顶点按 RenderType 分组（solid / cutout / translucent …），与 {@code ItemBlockRenderTypes}
 * 的判定一致，回放时整组提交，避免逐块切换状态。
 */
final class RemoteChunkMesh {
    record Batch(RenderType layer, int sectionY) { }

    /** x,y,z,u,v,lightU,lightV,r,g,b,a,nx,ny,nz。 */
    static final int FLOATS_PER_VERTEX = 14;
    static final int VERTICES_PER_QUAD = 4;

    private final Map<Batch, float[]> groups;
    private final int quads;
    private RemoteGpuMesh uploaded;
    /** 烘焙时减掉的锚点（世界坐标）。顶点存的是「相对锚点」的坐标，避免大世界坐标在 float 里抖。 */
    private final double anchorX;
    private final double anchorY;
    private final double anchorZ;

    private RemoteChunkMesh(Map<Batch, float[]> groups, int quads,
                            double anchorX, double anchorY, double anchorZ) {
        this.groups = groups;
        this.quads = quads;
        this.anchorX = anchorX;
        this.anchorY = anchorY;
        this.anchorZ = anchorZ;
    }

    /**
     * 顶点坐标契约：烘焙时存 {@code 世界坐标 - 锚点}，绘制时再减去 {@code 相机 - 锚点}。
     *
     * <p>两步都是 double 运算，最终才落到 float，所以即使门在几百万格外，
     * 送进 GPU 的坐标也只有几十格大小、没有大坐标精度抖动。
     */
    static float cameraRelative(double bakedRelativeToAnchor, double cameraCoordinate, double anchorCoordinate) {
        return (float) (bakedRelativeToAnchor - (cameraCoordinate - anchorCoordinate));
    }

    int quads() {
        return quads;
    }

    RemoteGpuMesh uploaded() {
        if (uploaded == null) uploaded = RemoteGpuMesh.upload(this, groups, anchorX, anchorY, anchorZ);
        return uploaded;
    }

    void release() {
        if (uploaded != null) {
            uploaded.close();
            uploaded = null;
        }
    }

    boolean isEmpty() {
        return quads == 0;
    }

    /** 该区块烘焙后占用的顶点数（诊断用）。 */
    int vertices() {
        int total = 0;
        for (float[] data : groups.values()) {
            total += data.length / FLOATS_PER_VERTEX;
        }
        return total;
    }

    /**
     * 诊断用：汇总第一个非空 {@code RenderType} 分组的第一个顶点原始数值，以及各分组的顶点数。
     *
     * <p>为什么要直接读这些数：A/B 测试立方体已经证明"离屏渲染 → 合成回屏幕"这条管线
     * 本身是通的（玩家确实看到了测试几何，只是贴图色不对——那是测试代码自己的 UV 取值问题，
     * 不影响这个结论）。真正的嫌疑缩小到了 {@link #bakeChunk} 烘焙出来的真实顶点数据本身：
     * 如果光照贴图坐标（{@code lightU,lightV}，对应 {@code setUv2}）被烘焙成了接近 0 的暗值，
     * 或者顶点色被烘焙成了接近黑色，这批几何在视觉上就会和离屏缓冲本来就是纯黑的清屏背景
     * 融为一体——表现正好是玩家看到的"纯空"。不读数字就只能继续猜，这里把它钉死。
     */
    String describeFirstVertex() {
        if (groups.isEmpty()) {
            return "no-groups";
        }
        StringBuilder sb = new StringBuilder();
        boolean first = true;
        for (Map.Entry<Batch, float[]> entry : groups.entrySet()) {
            float[] data = entry.getValue();
            int vertexCount = data.length / FLOATS_PER_VERTEX;
            if (!first) {
                sb.append(' ');
            }
            first = false;
            sb.append(renderTypeShortName(entry.getKey().layer())).append("@y=")
                    .append(entry.getKey().sectionY()).append("=").append(vertexCount);
        }
        // 取第一个非空分组的第一个顶点，原始烘焙值（相对锚点的坐标，不做相机相对化）。
        for (Map.Entry<Batch, float[]> entry : groups.entrySet()) {
            float[] data = entry.getValue();
            if (data.length < FLOATS_PER_VERTEX) {
                continue;
            }
            sb.append(" first(").append(renderTypeShortName(entry.getKey().layer())).append(")=")
                    .append(String.format(java.util.Locale.ROOT,
                            "pos=(%.2f,%.2f,%.2f) uv=(%.3f,%.3f) uv2=(%d,%d) color=(%d,%d,%d,%d) normal=(%.2f,%.2f,%.2f)",
                            data[0], data[1], data[2], data[3], data[4],
                            (int) data[5], (int) data[6],
                            (int) data[7], (int) data[8], (int) data[9], (int) data[10],
                            data[11], data[12], data[13]));
            break;
        }
        return sb.toString();
    }

    private static String renderTypeShortName(RenderType type) {
        String full = type.toString();
        int slash = full.lastIndexOf('/');
        return slash >= 0 ? full.substring(slash + 1) : full;
    }

    /**
     * 烘焙一个区块在 {@code [minY, maxY)} 内的暴露面。
     *
     * <p>只处理"服务端真的下发过、且不是整段空气"的区段（{@link RemoteChunkData#sectionHasBlocks}）：
     * 一个地表区块通常只有 2~5 个非空区段，这一步把逐方块扫描量降了一个数量级。
     */
    static RemoteChunkMesh bake(RemoteChunkData chunk, RemoteBlockView view, int minY, int maxY,
                                 BlockRenderDispatcher dispatcher, double anchorX, double anchorY, double anchorZ) {
        return bakeChunk(chunk.chunkX(), chunk.chunkZ(), chunk.sectionCount(), chunk::sectionBaseY,
                chunk::sectionHasBlocks, view, minY, maxY, dispatcher, anchorX, anchorY, anchorZ);
    }

    /**
     * 烘焙<b>本地已加载</b>的区块（数据来自客户端真实世界，见 {@link RemoteBlockView}）。
     *
     * <p>没有 {@link RemoteChunkData} 可以问"哪些区段非空"，所以按竖直窗口扫一遍；
     * 窗口是门心 ±48 格（6 个区段），代价可控。
     */
    static RemoteChunkMesh bakeLocal(int chunkX, int chunkZ, RemoteBlockView view, int minY, int maxY,
                                     BlockRenderDispatcher dispatcher,
                                     double anchorX, double anchorY, double anchorZ) {
        int firstSection = Math.floorDiv(minY, 16);
        int sectionCount = maxY <= minY ? 0 : Math.floorDiv(maxY - 1, 16) - firstSection + 1;
        return bakeChunk(chunkX, chunkZ, sectionCount, section -> (firstSection + section) << 4,
                section -> true, view, minY, maxY, dispatcher, anchorX, anchorY, anchorZ);
    }

    private static RemoteChunkMesh bakeChunk(int chunkX, int chunkZ,
                                             int sectionCount,
                                             java.util.function.IntUnaryOperator sectionBaseY,
                                             java.util.function.IntPredicate sectionHasBlocks,
                                             RemoteBlockView view, int minY, int maxY,
                                             BlockRenderDispatcher dispatcher,
                                             double anchorX, double anchorY, double anchorZ) {
        Map<Batch, Capture> captures = new LinkedHashMap<>();
        PoseStack poseStack = new PoseStack();
        // 顶点存成「相对锚点」：renderBatched 走 poseStack.last().pose()，平移一次即可。
        RandomSource random = RandomSource.create();
        int baseX = chunkX << 4;
        int baseZ = chunkZ << 4;
        for (int section = 0; section < sectionCount; section++) {
            if (!sectionHasBlocks.test(section)) {
                continue;
            }
            int sectionY = sectionBaseY.applyAsInt(section);
            for (int dy = 0; dy < 16; dy++) {
                int y = sectionY + dy;
                if (y < minY || y >= maxY) {
                    continue;
                }
                for (int dz = 0; dz < 16; dz++) {
                    for (int dx = 0; dx < 16; dx++) {
                        BlockPos pos = new BlockPos(baseX + dx, y, baseZ + dz);
                        BlockState state = view.getBlockState(pos);
                        if (state.isAir() || state.getRenderShape() == RenderShape.INVISIBLE) {
                            continue;
                        }
                        if (state.canOcclude() && occludedOnAllSides(view, pos)) {
                            continue;
                        }
                        RenderType type = ItemBlockRenderTypes.getChunkRenderType(state);
                        Batch batch = new Batch(type, sectionY >> 4);
                        Capture capture = captures.computeIfAbsent(batch, ignored -> new Capture());
                        // 每个方块必须先平移到自己在世界坐标里的位置（与顶层 -anchor 平移叠加后
                        // 得到「世界坐标 - 锚点」），再烘焙，结束后立刻弹栈还原到区块基准姿态；
                        // 之前这里漏了逐方块的 pushPose/translate/popPose，导致整区块方块全部
                        // 叠在同一个锚点附近的同一个点上。
                        poseStack.pushPose();
                        // Subtract before conversion to float. Sable plots lie beyond exact float integers.
                        poseStack.translate(pos.getX() - anchorX, pos.getY() - anchorY, pos.getZ() - anchorZ);
                        // Use the model's own side-occlusion rules. In particular, a surface block in
                        // a solid wall needs no internal faces. Unknown neighbours read as air.
                        dispatcher.renderBatched(state, pos, view, poseStack, capture, true, random);
                        poseStack.popPose();
                    }
                }
            }
        }
        if (captures.isEmpty()) {
            return new RemoteChunkMesh(Map.of(), 0, anchorX, anchorY, anchorZ);
        }
        // 本地烘焙没有区段级空判据，整段空气会白扫，但不影响正确性
        Map<Batch, float[]> groups = new LinkedHashMap<>();
        int quads = 0;
        for (Map.Entry<Batch, Capture> entry : captures.entrySet()) {
            float[] data = entry.getValue().toArray();
            if (data.length == 0) {
                continue;
            }
            groups.put(entry.getKey(), data);
            quads += data.length / FLOATS_PER_VERTEX / VERTICES_PER_QUAD;
        }
        return new RemoteChunkMesh(groups, quads, anchorX, anchorY, anchorZ);
    }

    private static boolean occludedOnAllSides(RemoteBlockView view, BlockPos pos) {
        for (net.minecraft.core.Direction direction : net.minecraft.core.Direction.values()) {
            if (!view.getBlockState(pos.relative(direction)).canOcclude()) {
                return false;
            }
        }
        return true;
    }

    /**
     * 回放到本帧的 {@link MultiBufferSource}：纯顶点写入，不再查方块、不再求模型。
     *
     * <p><b>必须传相机位置：</b>原版区块顶点是"相对相机"的（{@code renderLevel} 先把 poseStack
     * 平移 {@code -cameraPos}），而 {@code PortalCameraOrientation.viewMatrix} 只含旋转。
     * 若把世界绝对坐标直接交给只含旋转的 model-view，地形会被整体推开 {@code cameraPos} 那么远——
     * 远端门对就是"隔着大片超平坦"或干脆被视锥裁成空气。
     */
    static int drawRemaining(List<RemoteGpuMesh.Draw> draws, MultiBufferSource buffers, SodiumView view,
                             double cameraX, double cameraY, double cameraZ) {
        // An immediate buffer flushes on layer changes. Finish opaque geometry for ALL columns
        // before sorting glass so it blends against the actual scenery, even on the CPU fallback.
        if (draws.isEmpty()) return 0;
        int drawn = 0;
        for (RenderType layer : RenderType.chunkBufferLayers()) {
            VertexConsumer consumer = null;
            for (var draw : draws) {
                if (draw.mesh() != null && RemoteGpuMesh.opaque(layer)) continue;
                var mesh = draw.source();
                for (Batch batch : mesh.groups.keySet()) {
                    if (batch.layer() != layer) continue;
                    if (consumer == null) consumer = buffers.getBuffer(layer);
                    drawn += mesh.drawLayer(layer, view == null ? sy -> true
                            : sy -> !view.built(draw.cx(), sy, draw.cz()), consumer, cameraX, cameraY, cameraZ);
                    break;
                }
            }
        }
        return drawn;
    }

    java.util.Set<Batch> batches() {
        return java.util.Collections.unmodifiableSet(groups.keySet());
    }

    /** Reuse the exact cached vertices; selection is by source section, never by a face's Y. */
    int drawLayer(RenderType layer, java.util.function.IntPredicate missingSection, VertexConsumer consumer,
                  double cameraX, double cameraY, double cameraZ) {
        int drawnQuads = 0;
        for (Map.Entry<Batch, float[]> entry : groups.entrySet()) {
            if (entry.getKey().layer() != layer || !missingSection.test(entry.getKey().sectionY())) continue;
            float[] data = entry.getValue();
            for (int i = 0; i + FLOATS_PER_VERTEX <= data.length; i += FLOATS_PER_VERTEX) {
                consumer.addVertex(
                                cameraRelative(data[i], cameraX, anchorX),
                                cameraRelative(data[i + 1], cameraY, anchorY),
                                cameraRelative(data[i + 2], cameraZ, anchorZ))
                        .setUv(data[i + 3], data[i + 4])
                        .setUv2((int) data[i + 5], (int) data[i + 6])
                        .setColor((int) data[i + 7], (int) data[i + 8], (int) data[i + 9], (int) data[i + 10])
                        .setNormal(data[i + 11], data[i + 12], data[i + 13]);
            }
            drawnQuads += data.length / FLOATS_PER_VERTEX / VERTICES_PER_QUAD;
        }
        return drawnQuads;
    }

    /**
     * 捕获型 {@link VertexConsumer}：把方块模型输出的顶点按 {@link #FLOATS_PER_VERTEX} 原样存下来。
     *
     * <p>只实现 6 个抽象方法即可——方块模型最终都走 {@code addVertex + setUv/setUv2/setColor/setNormal}，
     * 连 {@code putBulkData} 的默认实现也是经由它们写出的，所以这里捕获到的就是最终顶点。
     */
    private static final class Capture implements VertexConsumer {
        // A dense array avoids one allocation per captured vertex during a remote rebuild.
        private float[] data = new float[64 * FLOATS_PER_VERTEX];
        private int base = -FLOATS_PER_VERTEX;

        private void begin() {
            base += FLOATS_PER_VERTEX;
            if (base + FLOATS_PER_VERTEX > data.length) data = java.util.Arrays.copyOf(data, data.length * 2);
        }

        private void ensureVertex() {
            if (base < 0) begin();
        }

        @Override
        public VertexConsumer addVertex(float x, float y, float z) {
            begin();
            data[base] = x;
            data[base + 1] = y;
            data[base + 2] = z;
            data[base + 5] = 0.0F;
            data[base + 6] = 0.0F;
            data[base + 7] = 255.0F;
            data[base + 8] = 255.0F;
            data[base + 9] = 255.0F;
            data[base + 10] = 255.0F;
            return this;
        }

        @Override
        public VertexConsumer setColor(int red, int green, int blue, int alpha) {
            ensureVertex();
            data[base + 7] = red;
            data[base + 8] = green;
            data[base + 9] = blue;
            data[base + 10] = alpha;
            return this;
        }

        @Override
        public VertexConsumer setUv(float u, float v) {
            ensureVertex();
            data[base + 3] = u;
            data[base + 4] = v;
            return this;
        }

        @Override
        public VertexConsumer setUv1(int u, int v) {
            return this;
        }

        @Override
        public VertexConsumer setUv2(int u, int v) {
            ensureVertex();
            data[base + 5] = u;
            data[base + 6] = v;
            return this;
        }

        @Override
        public VertexConsumer setNormal(float normalX, float normalY, float normalZ) {
            ensureVertex();
            data[base + 11] = normalX;
            data[base + 12] = normalY;
            data[base + 13] = normalZ;
            return this;
        }

        private float[] toArray() {
            return java.util.Arrays.copyOf(data, base + FLOATS_PER_VERTEX);
        }
    }
}
