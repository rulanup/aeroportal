package com.aeroportal.client;

import com.aeroportal.portal.PortalApertureCells;
import com.aeroportal.portal.PortalGeometry;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.shaders.Uniform;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Vector3d;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL32;

/**
 * 门面「视觉占位」渲染器：把门的矩形区域填成半透明四边形，再叠一条中线。
 *
 * <p><b>为什么需要这一层</b>：真正的透视画面由 {@link PortalRenderHook} 的二次渲染
 * （虚拟相机 + 斜近裁剪 + scissor）提交，而它依赖对侧几何已经同步到客户端。
 * 在对侧几何还没到、透视被配置关闭、或者重入渲染失败被熔断之后，
 * 门就只剩四条描边，看上去像一个画歪的方块框，而不是门。
 * 这一层不读任何对侧数据，只按 {@link PortalGeometry} 画一块面，
 * 所以上面那些情况下一眼仍能认出"这里是一道门"。
 *
 * <p><b>它不是透视内容本身</b>：两者会叠在一起，这块半透明面正好给透视画面加一层色调；
 * 千万别把它当成替代品去扩展（想改透视就去改 PortalRenderHook 的相机/裁剪那段）。
 *
 * <p>顶点坐标系：{@code geometry} 的 origin/axisW/axisH 已经是世界坐标，
 * 调用方必须先把 PoseStack 平移到相机原点（{@code translate(-cameraPos)}），
 * 本类再统一用 {@code poseStack.last().pose()} 变换每个顶点 —— 与描边那条路径完全一致，
 * 否则门面会和描边错位。
 */
public final class PortalSurfaceRenderer {

    /**
     * 门面填充的不透明度：够看清是一整块面，又不至于把门后的世界糊成一片。
     * 这个值直接取 0.35 而不是从 tint 的 alpha 通道读，是因为 tint 调用方通常写 0xFFFF0000
     * 这类"不透明"常量，用它的 alpha 会让门面变成实心色块，挡住透视。
     */
    public static final float FACE_ALPHA = 0.35F;

    /**
     * 3D FBO 门面边缘外扩量（格）：严格收紧至 {@code 0.0}，令门面四边形精准贴合有效内孔
     * {@code [0, width] × [0, height]}，消除贴近斜看时门面切入黑曜石柱体导致的竖直切缝。
     */
    public static final double PORTAL_QUAD_EDGE_MARGIN = 0.0;

    /**
     * 门面四边形沿法向朝观察者前移后，与门框前表面保留的深度余量（格）。
     *
     * <p>前移到门框前表面时两者共面，深度比较由光栅化误差决定，表现为门洞边缘闪烁的细线。
     * 留 0.01 格（远小于一个方块像素）让门框稳赢那一条缝，同时把"门框前半格遮挡门面"
     * 从 0.5 格压到 0.01 格——实机上就是从"阶梯状锯齿"变成看不见。
     */
    public static final double APERTURE_CAP_EPSILON = 0.01;

    /** 中线颜色：偏暖的黄色，与门面填充的冷色调错开，肉眼一眼能分出哪条是中线。 */
    private static final int CENTER_LINE_RGB = 0xFFD24A;
    private static final float CENTER_LINE_ALPHA = 0.85F;

    /**
     * 中线画成一个细长四边形，而不是真正的 GL 线：{@link RenderType#debugQuads()} 只有四边形，
     * 换批次去画 lines 会多一次 draw call，而且线宽在多数驱动上恒为 1 像素，远近不可控。
     */
    public static final double CENTER_LINE_HALF_WIDTH = 0.03;

    /**
     * 中线沿法向抬起的距离。两个作用：
     * ① 让它不与门面共面（共面时两者深度几乎相等，会闪）；
     * ② 让它只出现在"进入侧"，于是从背面看门时中线被门面挡在后面 ——
     *    这就成了肉眼分辨朝向的线索（看得见中线 = 你站在进门的那一侧）。
     */
    public static final double CENTER_LINE_OFFSET = 0.02;

    private PortalSurfaceRenderer() {
    }

    /**
     * 画一道门的面：半透明填充 + 中线。
     *
     * <p>自带 {@code endBatch}：debugQuads 是一个独立批次，如果留给调用方收尾，
     * 漏掉一次就会静默什么都不显示（顶点留在 builder 里不提交），这种"没有报错的缺失"最难查。
     * {@code endBatch(RenderType)} 只刷这一个类型，不会打断调用方还开着的 lines 批次，
     * 所以在描边循环里逐个门调用是安全的。
     *
     * @param tintArgb 门面色调（ARGB 或 RGB 都行，alpha 会被 {@link #FACE_ALPHA} 覆盖）
     */
    public static void render(MultiBufferSource.BufferSource buffers, PoseStack poseStack,
                              PortalGeometry geometry, int tintArgb) {
        if (geometry == null) {
            return;
        }
        Matrix4f matrix = poseStack.last().pose();
        VertexConsumer consumer = buffers.getBuffer(RenderType.debugQuads());
        Vector3d normal = geometry.normal();

        drawQuad(consumer, matrix, quadCorners(geometry), normal, withAlpha(tintArgb, FACE_ALPHA));
        drawQuad(consumer, matrix, centerLineCorners(geometry), normal,
                withAlpha(CENTER_LINE_RGB, CENTER_LINE_ALPHA));

        buffers.endBatch(RenderType.debugQuads());
    }

    /**
     * 在主帧缓冲上绘制严格对齐门框内孔的 3D 门面四边形，并通过屏幕空间 UV
     * （{@code gl_FragCoord.xy / (w, h)}）采样离屏 FBO 中的传送门画面。
     *
     * <p>核心性质：
     * <ul>
     *   <li>开启深度测试并写入深度：前景黑曜石门框、遮挡方块与玩家手臂自然遮挡门内画面；</li>
     *   <li>关闭混合并输出 {@code alpha = 1.0}：消除调试蓝膜，正常连接时 100% 透明无染色；</li>
     *   <li>开启 {@link GL32#GL_DEPTH_CLAMP}：近距离（&lt; 0.25 格）时防止门面顶点被相机近平面裁掉闪断。</li>
     * </ul>
     */
    public static void renderFramebufferQuad(PortalGeometry geometry,
                                             Vec3 cameraPos,
                                             RenderTarget portalFb,
                                             ShaderInstance shader,
                                             Matrix4f modelView,
                                             Matrix4f projection) {
        if (geometry == null || cameraPos == null || portalFb == null || shader == null
                || modelView == null || projection == null) {
            return;
        }
        // 记录进入前 depthFunc 与 blend 开关（从 AT 开放的 GlStateManager 缓存读，无 glGet），
        // 收尾恢复真实前值而不是写死 LESS + 开 blend，避免污染下一个兄弟门或主画面后续 stage。
        int previousDepthFunc = GlStateManager.DEPTH.func;
        boolean previousBlend = GlStateManager.BLEND.mode.enabled;
        GlStateManager._colorMask(true, true, true, true);
        GlStateManager._enableDepthTest();
        RenderSystem.depthFunc(GL11.GL_LESS);
        GlStateManager._depthMask(true);
        RenderSystem.disableBlend();
        GlStateManager._enableCull();
        GL11.glEnable(GL32.GL_DEPTH_CLAMP);
        try {
            shader.setSampler("DiffuseSampler", portalFb.getColorTextureId());
            Uniform widthUniform = shader.getUniform("w");
            if (widthUniform != null) {
                widthUniform.set((float) portalFb.width);
            }
            Uniform heightUniform = shader.getUniform("h");
            if (heightUniform != null) {
                heightUniform.set((float) portalFb.height);
            }
            if (shader.MODEL_VIEW_MATRIX != null) {
                shader.MODEL_VIEW_MATRIX.set(modelView);
            }
            if (shader.PROJECTION_MATRIX != null) {
                shader.PROJECTION_MATRIX.set(projection);
            }
            shader.apply();
            try {
                emitApertureCells(geometry, cameraPos);
            } finally {
                shader.clear();
            }
        } finally {
            GL11.glDisable(GL32.GL_DEPTH_CLAMP);
            RenderSystem.depthFunc(previousDepthFunc);
            if (previousBlend) {
                RenderSystem.enableBlend();
            } else {
                RenderSystem.disableBlend();
            }
            GlStateManager._depthMask(true);
            GlStateManager._enableCull();
        }
    }

    /**
     * 按格发射门面：**被门洞内腔方块占据的格子不开窗**。
     *
     * <p>为什么必须逐格：门洞层里塞了传动轴/齿轮之后，那一格的世界方块在门面<b>后方</b>。
     * 整块门面四边形会把它整个盖住，玩家只看到传送门画面、看不到轴。
     * 格子位置与服务端镜像索引共用同一采样规则。只在区块已加载时读取方块状态；未知格按空气处理，
     * 保留门面，不触发区块加载。可见格子的三角形合并到单次缓冲区提交。
     *
     * <p>没有 {@code Level} 时（早期初始化/无客户端世界）退回整块四边形，保持旧行为。
     */
    private static void emitApertureCells(PortalGeometry geometry, Vec3 cameraPos) {
        net.minecraft.world.level.Level level = null;
        net.minecraft.client.Minecraft minecraft = net.minecraft.client.Minecraft.getInstance();
        if (minecraft != null) {
            level = minecraft.level;
        }
        if (level == null) {
            Vector3d[] corners = quadCornersWithMarginAndOffset(
                    geometry, PORTAL_QUAD_EDGE_MARGIN, apertureCapOffset(geometry));
            emitSolidQuad(corners, cameraPos, 255, 255, 255, 255);
            return;
        }
        // Keep the fractional strip of a freely drawn portal. Do not expand it beyond
        // the aperture the player confirmed or use the block outside the last strip.
        // 逐格开窗判定逻辑与方块状态读取完全不变（保护门洞内传动轴/齿轮可见性），
        // 只把每格重复的 normal()/lift/Vector3d[] 分配提升为循环外一次计算与标量复用。
        int width = (int) Math.ceil(geometry.width() - 1.0e-9);
        int height = (int) Math.ceil(geometry.height() - 1.0e-9);
        double offset = apertureCapOffset(geometry);
        Vector3d normal = geometry.normal();
        double sampleDepth = PortalApertureCells.isCenteredOnBlockLayer(geometry) ? 0.0 : -0.5;
        double[] cornerBuf = new double[12];
        double[] centerBuf = new double[3];
        net.minecraft.core.BlockPos.MutableBlockPos cellPos = new net.minecraft.core.BlockPos.MutableBlockPos();
        BufferBuilder builder = null;
        for (int u = 0; u < width; u++) {
            for (int v = 0; v < height; v++) {
                writeSampleCellXYZ(geometry, u, v, sampleDepth, normal, centerBuf);
                cellPos.set(centerBuf[0], centerBuf[1], centerBuf[2]);
                if (level.isLoaded(cellPos)
                        && level.getBlockState(cellPos).isSolidRender(level, cellPos)) {
                    continue;
                }
                if (builder == null) {
                    builder = RenderSystem.renderThreadTesselator()
                            .begin(VertexFormat.Mode.TRIANGLES, DefaultVertexFormat.POSITION_COLOR);
                }
                writeCellCornersScalar(geometry, u, v, offset, normal, cornerBuf);
                double u0 = cornerBuf[0] - cameraPos.x, v0 = cornerBuf[1] - cameraPos.y, w0 = cornerBuf[2] - cameraPos.z;
                double u1 = cornerBuf[3] - cameraPos.x, v1 = cornerBuf[4] - cameraPos.y, w1 = cornerBuf[5] - cameraPos.z;
                double u2 = cornerBuf[6] - cameraPos.x, v2 = cornerBuf[7] - cameraPos.y, w2 = cornerBuf[8] - cameraPos.z;
                double u3 = cornerBuf[9] - cameraPos.x, v3 = cornerBuf[10] - cameraPos.y, w3 = cornerBuf[11] - cameraPos.z;
                // 与 appendSolidQuad 相同的绕序 (0,1,2, 0,2,3) 与浮点 cast：corner.x - cameraPos 先算 double 再转 float
                // —— 注意这里 u0..w3 已是相减后的 double，直接转 float 与原 addRelativeColoredVertex 完全一致。
                builder.addVertex((float) u0, (float) v0, (float) w0).setColor(255, 255, 255, 255);
                builder.addVertex((float) u1, (float) v1, (float) w1).setColor(255, 255, 255, 255);
                builder.addVertex((float) u2, (float) v2, (float) w2).setColor(255, 255, 255, 255);
                builder.addVertex((float) u0, (float) v0, (float) w0).setColor(255, 255, 255, 255);
                builder.addVertex((float) u2, (float) v2, (float) w2).setColor(255, 255, 255, 255);
                builder.addVertex((float) u3, (float) v3, (float) w3).setColor(255, 255, 255, 255);
            }
        }
        if (builder != null) {
            BufferUploader.draw(builder.buildOrThrow());
        }
    }

    /** 单个内腔格子在门面上的四边形，绕序与 {@link #quadCorners} 一致。 */
    static net.minecraft.core.BlockPos sampleCell(PortalGeometry geometry, int u, int v) {
        double sampleDepth = PortalApertureCells.isCenteredOnBlockLayer(geometry) ? 0.0 : -0.5;
        double[] out = new double[3];
        writeSampleCellXYZ(geometry, u, v, sampleDepth, geometry.normal(), out);
        return net.minecraft.core.BlockPos.containing(out[0], out[1], out[2]);
    }

    static Vector3d[] cellCorners(PortalGeometry geometry, int u, int v, double normalOffset) {
        Vector3d normal = geometry.normal();
        double[] c = new double[12];
        writeCellCornersScalar(geometry, u, v, normalOffset, normal, c);
        return new Vector3d[]{
                new Vector3d(c[0], c[1], c[2]),
                new Vector3d(c[3], c[4], c[5]),
                new Vector3d(c[6], c[7], c[8]),
                new Vector3d(c[9], c[10], c[11])
        };
    }

    /**
     * 与 PortalApertureCells.blockAt / fromLocal 逐位相同的标量计算（JOML fma 与 dot/fromLocal 同序）：
     * fromLocal 做 origin.fma(lx, w).fma(ly, h).fma(lz, normal())，对应两次嵌套 fma。
     */
    private static void writeSampleCellXYZ(PortalGeometry geometry, int u, int v, double sampleDepth,
                                           Vector3d normal, double[] out) {
        double lx;
        double ly;
        if (u + 1 <= geometry.width() && v + 1 <= geometry.height()) {
            lx = u + 0.5;
            ly = v + 0.5;
        } else {
            lx = (u + Math.min(u + 1, geometry.width())) / 2.0;
            ly = (v + Math.min(v + 1, geometry.height())) / 2.0;
        }
        Vector3d origin = geometry.origin();
        Vector3d w = geometry.axisW();
        Vector3d h = geometry.axisH();
        double x1 = org.joml.Math.fma(lx, w.x, origin.x);
        double y1 = org.joml.Math.fma(lx, w.y, origin.y);
        double z1 = org.joml.Math.fma(lx, w.z, origin.z);
        double x2 = org.joml.Math.fma(ly, h.x, x1);
        double y2 = org.joml.Math.fma(ly, h.y, y1);
        double z2 = org.joml.Math.fma(ly, h.z, z1);
        out[0] = org.joml.Math.fma(sampleDepth, normal.x, x2);
        out[1] = org.joml.Math.fma(sampleDepth, normal.y, y2);
        out[2] = org.joml.Math.fma(sampleDepth, normal.z, z2);
    }

    /** 与基线 cellCorners 的 fma/add(lift) 链逐位相同的纯标量写入（out 长度 >= 12，零 Vector3d 分配）。 */
    private static void writeCellCornersScalar(PortalGeometry geometry, int u, int v, double normalOffset,
                                               Vector3d normal, double[] out) {
        double liftX = normal.x * normalOffset;
        double liftY = normal.y * normalOffset;
        double liftZ = normal.z * normalOffset;
        Vector3d origin = geometry.origin();
        Vector3d w = geometry.axisW();
        Vector3d h = geometry.axisH();
        double du = u;
        double dv = v;
        double u1 = Math.min(u + 1, geometry.width());
        double v1 = Math.min(v + 1, geometry.height());
        writeOneCorner(du, dv, origin, w, h, liftX, liftY, liftZ, out, 0);
        writeOneCorner(u1, dv, origin, w, h, liftX, liftY, liftZ, out, 3);
        writeOneCorner(u1, v1, origin, w, h, liftX, liftY, liftZ, out, 6);
        writeOneCorner(du, v1, origin, w, h, liftX, liftY, liftZ, out, 9);
    }

    private static void writeOneCorner(double cu, double cv, Vector3d origin, Vector3d w, Vector3d h,
                                       double liftX, double liftY, double liftZ, double[] out, int index) {
        double x1 = org.joml.Math.fma(cu, w.x, origin.x);
        double y1 = org.joml.Math.fma(cu, w.y, origin.y);
        double z1 = org.joml.Math.fma(cu, w.z, origin.z);
        double x2 = org.joml.Math.fma(cv, h.x, x1);
        double y2 = org.joml.Math.fma(cv, h.y, y1);
        double z2 = org.joml.Math.fma(cv, h.z, z1);
        out[index] = x2 + liftX;
        out[index + 1] = y2 + liftY;
        out[index + 2] = z2 + liftZ;
    }

    /**
     * 门面四角，顺序为「左下 → 右下 → 右上 → 左上」（相对 {@code axisW}/{@code axisH}）。
     *
     * <p>这个绕序不是随便定的：{@code (c1-c0) × (c2-c1)} 正好是 {@code axisW × axisH}，
     * 也就是 {@link PortalGeometry#normal()} 的方向，于是渲染时传的法向与顶点绕序一致。
     * 这个一致性由测试钉住：绕序一反转，法向就会与可见面相反 —— 平时看不出问题，
     * 一旦按法向着色或排查朝向就会显示成反面，白花时间。
     */
    public static Vector3d[] quadCorners(PortalGeometry geometry) {
        return quadCornersWithMargin(geometry, 0.0);
    }

    /**
     * 按给定边缘外扩量 {@code margin}（格）展开门面四角，绕序保持「左下 → 右下 → 右上 → 左上」。
     *
     * <p>用于 3D FBO 门面绘制：把门面四边嵌入四周实心门框内侧 {@value #PORTAL_QUAD_EDGE_MARGIN} 格，
     * 靠主帧缓冲深度测试遮住多余边缘，彻底消除光栅化子像素误差导致的左右漏天细缝。
     */
    public static Vector3d[] quadCornersWithMargin(PortalGeometry geometry, double margin) {
        return quadCornersWithMarginAndOffset(geometry, margin, 0.0);
    }

    /**
     * 同 {@link #quadCornersWithMargin}，但把整个四边形沿法向平移 {@code normalOffset} 格。
     *
     * <p>只用于 3D FBO 门面：把四边形挪到门框朝观察者那一侧的表面上（见 {@link #apertureCapOffset}）。
     * 描边与中线路径必须保持 {@code normalOffset = 0}，否则线框会和门框脱开。
     */
    public static Vector3d[] quadCornersWithMarginAndOffset(PortalGeometry geometry, double margin,
                                                            double normalOffset) {
        Vector3d origin = geometry.origin();
        Vector3d w = geometry.axisW();
        Vector3d h = geometry.axisH();
        Vector3d lift = new Vector3d(geometry.normal()).mul(normalOffset);
        double u0 = -margin;
        double v0 = -margin;
        double u1 = geometry.width() + margin;
        double v1 = geometry.height() + margin;
        return new Vector3d[]{
                new Vector3d(origin).fma(u0, w).fma(v0, h).add(lift),
                new Vector3d(origin).fma(u1, w).fma(v0, h).add(lift),
                new Vector3d(origin).fma(u1, w).fma(v1, h).add(lift),
                new Vector3d(origin).fma(u0, w).fma(v1, h).add(lift)
        };
    }

    /**
     * 门面四边形朝观察者一侧的平移量（格）。
     *
     * <p>取值来自门框方块与门平面的相对位置，不是调出来的：
     * <ul>
     *   <li>{@code ObsidianFrameScanner} 把门面放在 1 格厚黑曜石层的<b>正中心</b>，
     *       门框方块跨平面两侧各 0.5 格 —— 朝观察者的那半格就是"阶梯锯齿"的遮挡来源。
     *       此时前移到 {@code 0.5 - APERTURE_CAP_EPSILON}；</li>
     *   <li>{@code PortalFrameBlock} 把门面放在方块<b>边界</b>，门框整体在背面，
     *       门面本来就贴着门框表面，不需要前移（前移反而会让门洞看起来变大）。</li>
     * </ul>
     * 判定用 {@link PortalRenderDebug#frameHalfThickness}：它只看门面坐标沿法向轴是
     * 半整数还是整数，是纯函数、可单测。
     */
    /**
     * 门面法向绘制偏移量恒为 {@code 0.0}：渲染四边形、虚拟相机镜像面、斜裁剪平面与穿门判定平面
     * 严格共面重合在同一二维平面上，彻底杜绝框体表面几何刮擦与细缝。
     */
    public static double apertureCapOffset(PortalGeometry geometry) {
        return 0.0;
    }

    /**
     * 递归到顶或降级停止递归时门面用的纯黑虚空兜底色（{@code #000000}）与完全不透明度（{@code Alpha = 255}）。
     *
     * <p>必须彻底遮挡子门背后的方块与天空雾色，避免"门套门"到达递归上限或低 FPS 降级时
     * 透过子门直接看到子门背后的原世界，破坏空间沉浸感。
     */
    public static final int FALLBACK_INLAY_RGB = 0x000000;

    /** 纯黑虚空兜底不透明度：完全不透明（Alpha = 255）。 */
    public static final float FALLBACK_INLAY_ALPHA = 1.0F;

    /**
     * 在主/当前目标帧缓冲上绘制一块完全不透明的纯黑（{@code RGB = 0, 0, 0, Alpha = 255}）3D 门面遮罩，
     * 开启深度测试与深度写入并禁用混合，严格贴合门面共面 {@code 0.0}，用于递归到顶或低 FPS 降级时的虚空兜底。
     */
    public static void renderVoidQuad(PortalGeometry geometry,
                                      Vec3 cameraPos,
                                      Matrix4f modelView,
                                      Matrix4f projection) {
        if (geometry == null || cameraPos == null || modelView == null || projection == null) {
            return;
        }
        ShaderInstance shader = GameRenderer.getPositionColorShader();
        if (shader == null) {
            return;
        }
        GlStateManager._colorMask(true, true, true, true);
        GlStateManager._enableDepthTest();
        RenderSystem.depthFunc(GL11.GL_LEQUAL);
        GlStateManager._depthMask(true);
        RenderSystem.disableBlend();
        GlStateManager._enableCull();
        GL11.glEnable(GL32.GL_DEPTH_CLAMP);
        try {
            if (shader.MODEL_VIEW_MATRIX != null) {
                shader.MODEL_VIEW_MATRIX.set(modelView);
            }
            if (shader.PROJECTION_MATRIX != null) {
                shader.PROJECTION_MATRIX.set(projection);
            }
            shader.apply();
            try {
                Vector3d[] corners = quadCornersWithMarginAndOffset(geometry, PORTAL_QUAD_EDGE_MARGIN, 0.0);
                emitSolidQuad(corners, cameraPos, 0, 0, 0, 255);
            } finally {
                shader.clear();
            }
        } finally {
            GL11.glDisable(GL32.GL_DEPTH_CLAMP);
            RenderSystem.enableBlend();
            RenderSystem.defaultBlendFunc();
            GlStateManager._depthMask(true);
            GlStateManager._enableCull();
        }
    }

    /**
     * 一次 shader apply + 一个三角形缓冲提交绘制多扇纯黑虚空兜底四边形（替代逐门调用 {@link #renderVoidQuad}）。
     * GL 状态进入设置与 finally 收尾与 {@link #renderVoidQuad} 完全一致；跳过 null 几何；全空时零 draw call。
     */
    public static void renderVoidQuads(java.util.List<PortalGeometry> geometries,
                                       Vec3 cameraPos,
                                       Matrix4f modelView,
                                       Matrix4f projection) {
        if (geometries == null || geometries.isEmpty() || cameraPos == null
                || modelView == null || projection == null) {
            return;
        }
        ShaderInstance shader = GameRenderer.getPositionColorShader();
        if (shader == null) {
            return;
        }
        GlStateManager._colorMask(true, true, true, true);
        GlStateManager._enableDepthTest();
        RenderSystem.depthFunc(GL11.GL_LEQUAL);
        GlStateManager._depthMask(true);
        RenderSystem.disableBlend();
        GlStateManager._enableCull();
        GL11.glEnable(GL32.GL_DEPTH_CLAMP);
        try {
            if (shader.MODEL_VIEW_MATRIX != null) {
                shader.MODEL_VIEW_MATRIX.set(modelView);
            }
            if (shader.PROJECTION_MATRIX != null) {
                shader.PROJECTION_MATRIX.set(projection);
            }
            shader.apply();
            try {
                BufferBuilder builder = null;
                double[] cornerBuf = new double[12];
                for (PortalGeometry geometry : geometries) {
                    if (geometry == null) {
                        continue;
                    }
                    if (builder == null) {
                        builder = RenderSystem.renderThreadTesselator()
                                .begin(VertexFormat.Mode.TRIANGLES, DefaultVertexFormat.POSITION_COLOR);
                    }
                    // 与 renderVoidQuad 完全一致：quadCornersWithMarginAndOffset(geometry, PORTAL_QUAD_EDGE_MARGIN, 0.0)。
                    writeVoidQuadCorners(geometry, cornerBuf);
                    emitSolidQuad6(builder, cornerBuf, cameraPos);
                }
                if (builder != null) {
                    BufferUploader.draw(builder.buildOrThrow());
                }
            } finally {
                shader.clear();
            }
        } finally {
            GL11.glDisable(GL32.GL_DEPTH_CLAMP);
            RenderSystem.enableBlend();
            RenderSystem.defaultBlendFunc();
            GlStateManager._depthMask(true);
            GlStateManager._enableCull();
        }
    }

    private static void writeVoidQuadCorners(PortalGeometry geometry, double[] out) {
        Vector3d origin = geometry.origin();
        Vector3d w = geometry.axisW();
        Vector3d h = geometry.axisH();
        double margin = PORTAL_QUAD_EDGE_MARGIN;
        double u0 = -margin;
        double v0 = -margin;
        double u1 = geometry.width() + margin;
        double v1 = geometry.height() + margin;
        writeOneCorner(u0, v0, origin, w, h, 0.0, 0.0, 0.0, out, 0);
        writeOneCorner(u1, v0, origin, w, h, 0.0, 0.0, 0.0, out, 3);
        writeOneCorner(u1, v1, origin, w, h, 0.0, 0.0, 0.0, out, 6);
        writeOneCorner(u0, v1, origin, w, h, 0.0, 0.0, 0.0, out, 9);
    }

    private static void emitSolidQuad6(BufferBuilder builder, double[] c, Vec3 cameraPos) {
        double x0 = c[0] - cameraPos.x, y0 = c[1] - cameraPos.y, z0 = c[2] - cameraPos.z;
        double x1 = c[3] - cameraPos.x, y1 = c[4] - cameraPos.y, z1 = c[5] - cameraPos.z;
        double x2 = c[6] - cameraPos.x, y2 = c[7] - cameraPos.y, z2 = c[8] - cameraPos.z;
        double x3 = c[9] - cameraPos.x, y3 = c[10] - cameraPos.y, z3 = c[11] - cameraPos.z;
        builder.addVertex((float) x0, (float) y0, (float) z0).setColor(0, 0, 0, 255);
        builder.addVertex((float) x1, (float) y1, (float) z1).setColor(0, 0, 0, 255);
        builder.addVertex((float) x2, (float) y2, (float) z2).setColor(0, 0, 0, 255);
        builder.addVertex((float) x0, (float) y0, (float) z0).setColor(0, 0, 0, 255);
        builder.addVertex((float) x2, (float) y2, (float) z2).setColor(0, 0, 0, 255);
        builder.addVertex((float) x3, (float) y3, (float) z3).setColor(0, 0, 0, 255);
    }

    private static void emitSolidQuad(Vector3d[] corners, Vec3 cameraPos, int r, int g, int b, int a) {
        Tesselator tesselator = RenderSystem.renderThreadTesselator();
        BufferBuilder builder = tesselator.begin(VertexFormat.Mode.TRIANGLES, DefaultVertexFormat.POSITION_COLOR);
        appendSolidQuad(builder, corners, cameraPos, r, g, b, a);
        BufferUploader.draw(builder.buildOrThrow());
    }

    private static void appendSolidQuad(BufferBuilder builder, Vector3d[] corners, Vec3 cameraPos,
                                        int r, int g, int b, int a) {
        addRelativeColoredVertex(builder, corners[0], cameraPos, r, g, b, a);
        addRelativeColoredVertex(builder, corners[1], cameraPos, r, g, b, a);
        addRelativeColoredVertex(builder, corners[2], cameraPos, r, g, b, a);
        addRelativeColoredVertex(builder, corners[0], cameraPos, r, g, b, a);
        addRelativeColoredVertex(builder, corners[2], cameraPos, r, g, b, a);
        addRelativeColoredVertex(builder, corners[3], cameraPos, r, g, b, a);
    }

    private static void addRelativeColoredVertex(BufferBuilder builder, Vector3d corner, Vec3 cameraPos,
                                                 int r, int g, int b, int a) {
        builder.addVertex(
                        (float) (corner.x - cameraPos.x),
                        (float) (corner.y - cameraPos.y),
                        (float) (corner.z - cameraPos.z))
                .setColor(r, g, b, a);
    }

    /**
     * 画一块纯黑不透明虚空内衬（无中线），用于无直接着色器上下文时作为 {@link #renderVoidQuad} 的后备。
     *
     * @param argb 色调（alpha 会被 {@link #FALLBACK_INLAY_ALPHA} 覆盖为 255）
     */
    public static void renderFallbackInlay(MultiBufferSource.BufferSource buffers, PoseStack poseStack,
                                           PortalGeometry geometry, int argb) {
        if (geometry == null) {
            return;
        }
        Matrix4f matrix = poseStack.last().pose();
        VertexConsumer consumer = buffers.getBuffer(RenderType.debugQuads());
        int shaded = withAlpha(argb, FALLBACK_INLAY_ALPHA);
        drawQuad(consumer, matrix,
                quadCornersWithMarginAndOffset(geometry, PORTAL_QUAD_EDGE_MARGIN, 0.0),
                geometry.normal(), shaded);
        buffers.endBatch(RenderType.debugQuads());
    }

    /** 中线四角：沿门面中心竖着一条细长四边形，绕序与 {@link #quadCorners} 相同（便于共用同一份法向）。 */
    public static Vector3d[] centerLineCorners(PortalGeometry geometry) {
        double half = centerLineHalfWidth(geometry);
        double midU = geometry.width() / 2.0;
        double u0 = midU - half;
        double u1 = midU + half;
        Vector3d lift = new Vector3d(geometry.normal()).mul(CENTER_LINE_OFFSET);
        return new Vector3d[]{
                localToWorld(geometry, u0, 0.0).add(lift),
                localToWorld(geometry, u1, 0.0).add(lift),
                localToWorld(geometry, u1, geometry.height()).add(lift),
                localToWorld(geometry, u0, geometry.height()).add(lift)
        };
    }

    /**
     * 中线的半宽。窄门（宽度小于 4 倍半宽、约 0.12 格以下的异常门）时按宽度收窄，
     * 否则 u0 会跑到门面外，中线就"漏"出边界，看着像贴错位置。
     */
    public static double centerLineHalfWidth(PortalGeometry geometry) {
        return Math.min(CENTER_LINE_HALF_WIDTH, geometry.width() / 4.0);
    }

    /** 局部 {@code (u, v)} → 世界点（门面平面内，d = 0）。 */
    public static Vector3d localToWorld(PortalGeometry geometry, double u, double v) {
        return new Vector3d(geometry.origin())
                .fma(u, geometry.axisW())
                .fma(v, geometry.axisH());
    }

    /**
     * 把 ARGB 里的 alpha 换掉、只保留 RGB。
     *
     * <p>为什么不是乘一下：调用方给的 tint 常写成 0xFFFF0000（自以为是不透明的红），
     * 相乘得到 0.35 的同时也把"我本来想表达的主色"污染了；直接替换 alpha 语义更直白 ——
     * 这里只管色相，透明度由本类按场景决定。
     */
    public static int withAlpha(int argb, float alpha) {
        int a = Math.max(0, Math.min(255, Math.round(alpha * 255.0F)));
        return (a << 24) | (argb & 0x00FF_FFFF);
    }

    /** 4 个顶点按给定绕序喂给 QUADS：0-1-2-3 正好两个三角形，不必自己拆。 */
    private static void drawQuad(VertexConsumer consumer, Matrix4f matrix, Vector3d[] corners,
                                 Vector3d normal, int argb) {
        int r = (argb >> 16) & 0xFF;
        int g = (argb >> 8) & 0xFF;
        int b = argb & 0xFF;
        int a = (argb >> 24) & 0xFF;
        float nx = (float) normal.x;
        float ny = (float) normal.y;
        float nz = (float) normal.z;
        for (Vector3d corner : corners) {
            consumer.addVertex(matrix, (float) corner.x, (float) corner.y, (float) corner.z)
                    .setColor(r, g, b, a)
                    .setNormal(nx, ny, nz);
        }
    }
}
