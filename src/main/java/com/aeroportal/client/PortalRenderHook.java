package com.aeroportal.client;

import com.aeroportal.AeroPortals;
import com.aeroportal.compat.iris.IrisPipelines;
import com.aeroportal.compat.iris.IrisPortal;
import com.aeroportal.compat.iris.PortalClip;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.LightLayer;
import com.aeroportal.compat.sodium.SodiumCompat;
import com.aeroportal.compat.create.PortalLiftCamera;
import com.aeroportal.compat.sodium.SodiumView;
import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalFrameProvider;
import com.aeroportal.portal.PortalLink;
import com.aeroportal.portal.PortalLinkManager;
import com.aeroportal.portal.Pose;
import com.aeroportal.portal.PortalTransform;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.platform.Lighting;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexSorting;
import org.lwjgl.opengl.GL11;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.client.Camera;
import net.minecraft.client.CameraType;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import org.joml.Matrix4f;
import org.joml.Matrix4fStack;
import org.joml.Vector4f;
import org.joml.Quaterniond;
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
    /** 跨维度地形渲染的帧数（探针指标）。 */
    public static volatile int crossDimensionFrames;
    public static volatile int crossDimensionDrawnChunks;
    /** 最近一帧映射后地形顶点的包围盒（诊断用）。 */
    public static volatile String lastTerrainBox = "none";
    /** 最近一次虚拟相机姿态（诊断用）。 */
    public static volatile String lastCamera = "none";
    /**
     * 最近一次虚拟相机姿态是否被**完整**写入（含 roll + 精确位置）。
     *
     * <p>false 通常意味着反射通道不可用，此时门内画面仍然按完整四元数渲染
     * （视图矩阵不信相机），但实体的朝向广告牌、雾等读 {@code camera.rotation()} 的子系统
     * 只看到 yaw/pitch。像素断言和人工验收都可以先看这一位。
     */
    public static volatile boolean lastPoseExact;
    /** 最近一次离屏通道是否已将 RenderSystem ModelViewStack 隔离为单位矩阵（解除实体对主相机联动）。 */
    public static volatile boolean lastMvStackDecoupled;
    /** 最近一层离屏通道中，实体批次使用的全局投影是否与 terrain 显式投影一致。 */
    public static volatile boolean lastProjectionAligned;
    private static volatile boolean probeLocalPlayerRenderedInPass;
    private static volatile boolean probeLocalPlayerSupplemented;
    /**
     * 模板测试的读/写端。
     *
     * <p>这里<b>只能</b>用裸 {@code GL11}：NeoForge 21.1 的 {@code GlStateManager} 只包了
     * {@code _stencilFunc/_stencilMask/_stencilOp/_clearStencil}，<b>没有</b> stencil 的
     * enable/disable 包装（实测 {@code _enableStencilTest()} 不存在）。它内部的能力缓存也不跟踪
     * {@code GL_STENCIL_TEST}，所以裸调用不会让它的缓存与真实 GL 状态脱节——
     * Immersive Portals 走的同样是裸 GL，两边口径一致。
     */
    private static final PortalGlStateGuard.StencilState STENCIL_STATE = new PortalGlStateGuard.StencilState() {
        @Override
        public boolean isEnabled() {
            return GL11.glIsEnabled(GL11.GL_STENCIL_TEST);
        }

        @Override
        public void setEnabled(boolean enabled) {
            if (enabled) {
                GL11.glEnable(GL11.GL_STENCIL_TEST);
            } else {
                GL11.glDisable(GL11.GL_STENCIL_TEST);
            }
        }
    };

    /** 最近一次 scissor 矩形（像素断言用）。 */
    public static volatile PortalScreenBounds.Bounds lastBoundsRect;
    /**
     * 最近一次斜裁剪是否真的被写进了投影矩阵。
     *
     * <p>false 的含义很具体：{@link ObliqueProjection} 走了退化出口，这一帧的近平面
     * <b>仍是主相机的常规近平面</b>，于是出口门的黑曜石框会整块出现在门洞里。
     * 没有这一位时，那种画面和"裁剪面算错"无法区分。
     */
    public static volatile boolean lastObliqueApplied;

    /** 当前重入深度：由配置上限与 FPS 自适应控制器共同决定「门里看门」允许画几层。 */
    private static int renderDepth;
    private static final AdaptiveRecursionController ADAPTIVE_RECURSION = new AdaptiveRecursionController();
    private static int frameMaxRenderDepth = com.aeroportal.config.AeroPortalsConfig.DEFAULT_NESTED_RENDER_DEPTH;

    // ------------------------------------------------------------------
    // 单帧诊断探针状态（只读消费方是 PortalRenderDebugLogger）
    // ------------------------------------------------------------------
    /** 帧序号：快照里用来对齐"连续走动采样"的多次输出。 */
    private static long frameCounter;
    /** 本帧真正做了离屏透视的门数量。 */
    private static int probeRenderedPortals;
    /** 本帧因达到递归上限或降级而绘制纯黑虚空兜底的嵌套门数量。 */
    private static int probeNestedSkipped;
    /** 嵌套回退填充模式（none / void）。 */
    private static String probeNestedFallback = "none";
    private static int probeConfiguredMaxDepth = com.aeroportal.config.AeroPortalsConfig.DEFAULT_NESTED_RENDER_DEPTH;
    private static int probeMaxReachedDepth;
    private static int probeSkipDepthLimit;
    private static int probeSkipFrustum;
    private static int probeSkipScissorEmpty;
    private static int probeSkipHiddenByExit;
    private static int probeSkipMaxPortals;
    private static PortalGeometry probeSource;
    private static PortalGeometry probeDestination;
    private static String probeVirtualCamera = "none";
    private static String probeFrustumOrigin = "none";
    private static String probeClipPlane = "none";
    private static double probeClipOffset;
    /**
     * 区块可见性计数，由 {@code SectionOcclusionGraphMixin} 在离屏通道里写入。
     *
     * <p>这三个数是判断"门内孤岛蓝天"的关键证据：若 {@code inFrustum} 远小于
     * {@code viewAreaSections}，说明虚拟视锥确实把目标世界剔掉了；若两者都正常却仍看不见，
     * 说明问题在"区块没有被编译"或"目标区块根本没加载"，而不是视锥。
     */
    public static volatile int probeViewAreaSections;
    public static volatile int probeSectionsInFrustum;
    public static volatile int probeSectionsCompiled;
    /**
     * 进视锥的区段里，真正<b>有实体层编译网格</b>的数量。
     *
     * <p>与 {@link #probeSectionsCompiled} 并列存在，是因为两者语义不同且极易混淆：
     * 前者是 {@code !isDirty()}（会被异步队列提前置位），后者是
     * {@code !getCompiled().isEmpty(RenderType.solid())}（才是真能画的）。
     * 两个数一起看，"虚高"与"真缺"才能分开。
     */
    public static volatile int probeSectionsDrawable;
    /** 离屏通道显式收集到的区段数（{@code -1} 表示拿不到 ViewArea）。 */
    public static volatile int probeCollectedSections = -1;
    public static volatile boolean probeSectionUpdateCalled;
    public static volatile boolean probeFrustumApplied;
    /**
     * 离屏通道虚拟相机的真实世界坐标（{@code null} = 本帧还没做过离屏渲染）。
     *
     * <p><b>为什么要单独记它：</b>{@code virtualCamInsideViewArea} 曾经用<b>主相机</b>坐标去问
     * {@code aeroportal$isInsideViewArea}，而主相机按定义就在网格中心附近 —— 那个字段因此恒为
     * {@code true}，把"门对面超出渲染距离"这条归因永久排除了。判定必须用这个坐标。
     */
    private static volatile Vector3d probeVirtualCameraPos;
    /** 斜裁剪实际采用的远平面安全缩放系数（来自 {@link ObliqueProjection#lastFarScale}）。 */
    private static volatile double probeFarScale = 1.0;
    /** 沿虚拟相机视线 20 / 65 格处的裁剪空间 z_ndc（> 1 表示该距离外被远平面切掉）。 */
    private static volatile double probeZndc20 = Double.NaN;
    private static volatile double probeZndc65 = Double.NaN;
    /** 客户端第三方地形/渲染引擎存在性摘要，只算一次。 */
    private static volatile String probeEnvironment;
    /**
     * 绘制期采样：离屏通道调用 {@code renderSectionLayer(solid)} 那一刻 {@code visibleSections} 的长度。
     *
     * <p>与 {@code inFrustum}（收集期）对比，能直接回答"收集之后列表有没有被谁清空/替换"。
     * 两者不一致说明 {@code setupRender} 里的 {@code applyFrustum} 分支又跑了一遍，
     * 而它拿到的是另一个视锥。
     */
    public static volatile int probeVisibleAtDraw = -1;
    /**
     * 绘制期采样：真正满足 {@code renderSectionLayer} 提交条件的区段数。
     *
     * <p><b>这个数才是"画了几个区段"。</b>{@code sectionsCompiled} 用的是 {@code !isDirty()}，
     * 而 {@code LevelRenderer.compileSections} 在把区段<b>排进异步队列之后立刻</b>调用
     * {@code setNotDirty()}——队列里还没编译完的区段同样满足 {@code !isDirty()}。
     * 于是"非脏"会把"排了队但还没有网格"的区段一起算进去，读数虚高。
     * 真正的判据是 {@code !section.getCompiled().isEmpty(RenderType.solid())}。
     */
    public static volatile int probeDrawableSections = -1;
    /** 绘制期采样：可绘制区段的包围盒中心（世界坐标；无可绘制区段时为 none）。 */
    public static volatile String probeDrawnCenter = "none";
    /** 本次离屏通道是否拦住了原版 {@code applyFrustum} 的清空（{@link SectionListLock}）。 */
    public static volatile boolean probeApplyFrustumBlocked;
    private static boolean reentrancySupported = true;
    // Consecutive-failure render backoff (5s -> 30s -> 120s cap). Never permanently disables reentry;
    // F3+T (releaseRenderResources) and pack switch reset it. Full stack traces are logged rate-limited.
    private static int viewFailureStreak;
    private static long viewFailureRetryAtNanos;
    private static long lastViewFailureLogNanos = Long.MIN_VALUE / 2;
    private static long suppressedViewFailureLogs;

    private static void resetRenderFailureBackoff() {
        viewFailureStreak = 0;
        viewFailureRetryAtNanos = 0L;
        suppressedViewFailureLogs = 0L;
        lastViewFailureLogNanos = Long.MIN_VALUE / 2;
    }

    private static boolean renderViewInFailureCooldown() {
        return viewFailureRetryAtNanos != 0L && System.nanoTime() < viewFailureRetryAtNanos;
    }

    private static void noteRenderViewFailure(Throwable t) {
        viewFailureStreak++;
        long delayMillis = viewFailureStreak <= 1 ? 5000L : (viewFailureStreak == 2 ? 30000L : 120000L);
        viewFailureRetryAtNanos = System.nanoTime() + delayMillis * 1_000_000L;
        lastFailure = t.toString();
        long now = System.nanoTime();
        if (now - lastViewFailureLogNanos >= 10_000_000_000L) {
            long suppressed = suppressedViewFailureLogs;
            suppressedViewFailureLogs = 0L;
            lastViewFailureLogNanos = now;
            // SLF4J (String, Throwable) overload: prints full stack trace; suppressed count is info-only.
            LOGGER.error("portal view render failed (backoff=" + delayMillis + "ms, consecutiveFailures="
                    + viewFailureStreak + ", suppressedSinceLastLog=" + suppressed + ")", t);
        } else {
            suppressedViewFailureLogs++;
        }
    }
    /** 离屏传送门渲染帧缓冲（同视口大小，带深度缓冲）。 */
    private static final PortalRenderFrameBuffer PORTAL_FRAME_BUFFER = new PortalRenderFrameBuffer();
    private static final boolean[] WORLD_MATRIX = new boolean[PortalRenderFrameBuffer.MAX_DEPTH];
    private static final ItemEntity[] GHOST_CACHE = new ItemEntity[PortalRenderFrameBuffer.MAX_DEPTH];
    private static final java.util.HashMap<com.aeroportal.portal.PortalEndpoint, PortalGeometry> SUBLEVEL_GEOMETRY_MEMO =
            new java.util.HashMap<>();
    private static final int VIEW_FAILED = -1;
    private static final int VIEW_SKIPPED_CULLED = 0;
    private static final int VIEW_RENDERED = 1;

    /** Vanilla's renderLevel has a push/pop pair without finally. Track only an active inner call. */
    public static void worldMatrixPushed(boolean pushed) {
        if (renderDepth > 0 && renderDepth <= WORLD_MATRIX.length) WORLD_MATRIX[renderDepth - 1] = pushed;
    }

    // Match the homogeneous divide guard. A 5 mm gap used to reveal the source world for a
    // frame when the last interpolated eye sample was only 0.000526 blocks in front of a door.
    private static final double MIN_RENDER_DISTANCE = 1.0e-6;
    private static final double NEAR_PORTAL_DISTANCE = 1.5;
    private static final double MAX_RENDER_DISTANCE = 128.0;
    /**
     * 出口斜裁剪平面沿外法线前推的距离（格）：收紧为 {@code 0.02} 格，
     * 紧贴出口门面消除底边与门后草地之间的天蓝色切缝，同时保持与 coplanar `.500` / `0.0` 零厚度渲染严格对齐。
     */
    public static final double OBLIQUE_CLIP_FORWARD_OFFSET = 0.02;
    /** 跨维度地形每列向下画的裙边高度（方块）。 */
    private static final double SKIRT_DEPTH = 6.0;
    private static final boolean OBLIQUE_ENABLED = !"false".equals(System.getProperty("aeroportal.oblique"));
    private static final boolean PORTAL_VIEW_ENABLED =
            !"false".equals(System.getProperty("aeroportal.portalView"));

    private PortalRenderHook() {
    }

    /** Implemented by the optional Create camera. Only the outer scene owns a follow camera. */
    public interface LiftCamera {
        void aeroportal$drawCrossing(float partialTick);
        PortalLiftCamera aeroportal$followView();
    }

    public static boolean canFollowLift() {
        return renderDepth == 0 && reentrancySupported && PORTAL_VIEW_ENABLED
                && !com.aeroportal.compat.IpCompat.pipelineDelegated()
                && (!SodiumCompat.installed() || SodiumCompat.supported())
                && PortalRenderShaders.portalFbShader() != null;
    }

    /** 当前是否正处于传送门透视重入渲染期间（供客户端 Mixin 隔离视锥与遮挡图状态）。 */
    /**
     * 当前离屏递归深度（0 = 主画面，1 = 第一层门内，2 = 门里看门）。
     *
     * <p>探针按这个深度分槽记录。不分槽时一次帧里多个离屏通道会互相覆盖，
     * 快照就会并排印出"最外层的 inFrustum 配最内层的 visibleAtDraw"这种假读数。
     */
    public static int currentRenderDepth() {
        return renderDepth;
    }

    public static boolean isRenderingPortalView() {
        return renderDepth > 0;
    }

    @SubscribeEvent
    public static void onRenderLevel(RenderLevelStageEvent event) {
        if (event.getStage() == RenderLevelStageEvent.Stage.AFTER_ENTITIES
                && renderDepth == 0 && event.getCamera() instanceof LiftCamera lift) {
            lift.aeroportal$drawCrossing(event.getPartialTick().getGameTimeDeltaPartialTick(false));
        }
        if (IrisPortal.installed()) {
            // Iris emits the terrain stages for shadow maps too. Re-entering renderLevel there
            // destroys its still-active pipeline field, even with the shader pack switched off.
            if (renderDepth != 0) {
                if (event.getStage() == RenderLevelStageEvent.Stage.AFTER_BLOCK_ENTITIES) IrisPortal.drawLayer(false);
                if (event.getStage() == RenderLevelStageEvent.Stage.AFTER_TRANSLUCENT_BLOCKS) IrisPortal.drawLayer(true);
                return;
            }
            if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_LEVEL || IrisPortal.shadow()) return;
            if (IrisPortal.beginFrame()) {
                // Switching packs also changes vertex stride, material ids and AO conventions.
                PlotRenderer.reload();
                RemoteTerrainRenderer.reset();
                ADAPTIVE_RECURSION.reset();
                reentrancySupported = true;
                resetRenderFailureBackoff();
            }
        } else if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_TRANSLUCENT_BLOCKS) {
            return;
        }
        if (com.aeroportal.compat.IpCompat.pipelineDelegated()) {
            // IP 全权托管：本方法是 aeroportal 透视渲染的**唯一**入口。
            // 在这里返回等价于整条离屏链路停用——PortalSurfaceRenderer 的门面/虚空四边形、
            // LevelRenderer 的递归重入、FrustumMixin 与 SectionOcclusionGraphMixin 的视锥/遮挡图重写，
            // 全部只在 renderDepth > 0 时才动作，而 renderDepth 只由本方法递增。
            return;
        }
        var level = Minecraft.getInstance().level;
        if (level != null) renderViews(event, level.dimension());
    }

    private static void renderViews(RenderLevelStageEvent event,
                                    net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level> sourceDimension) {
        List<PortalLink> links = ClientPortalCache.links();
        lastLinkCount = links.size();
        if (renderDepth == 0) {
            SUBLEVEL_GEOMETRY_MEMO.clear();
            RemoteMeshCache.beginFrame();
            PlotRenderer.beginFrame();
        }
        if (links.isEmpty()) {
            return;
        }
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft.level == null) {
            return;
        }
        if (renderDepth == 0) {
            // 每帧（主画面通道）清空一次分层探针与单帧字段：上一帧的读数不许冒充本帧。
            resetFrameProbes();
            probeConfiguredMaxDepth = nestedRenderDepth();
            frameMaxRenderDepth = ADAPTIVE_RECURSION.sample(
                    probeConfiguredMaxDepth, minecraft.getFps(), adaptiveMinFps());
        }
        // 重入守卫：待进入门的层级为 targetDepth = renderDepth + 1（1 = 最外层主门，>= 2 = 门内嵌套子门）。
        // 硬性不变量：最外层主门（targetDepth == 1）永远正常渲染目标世界，绝不因低 FPS 降级变纯黑；
        // 仅当嵌套子门 targetDepth >= 2 且超过当前允许最大层级时，才停止重入并绘制纯黑（#000000）虚空兜底。
        int targetDepth = renderDepth + 1;
        boolean canRecurse = shouldRenderPortalPass(targetDepth, frameMaxRenderDepth);
        boolean drawNestedVoid = shouldDrawVoidFallback(targetDepth, frameMaxRenderDepth);

        // 端点几何必须走 frame provider：船载门的 space 是 SubLevel，
        // 之前这里写死恒等姿态，等于把"门跟着船动"这条路彻底断掉。
        // provider 缺失（未初始化）时退回恒等，与世界坐标门的行为一致。
        PortalFrameProvider frames = frameProvider();
        Vec3 cameraPos = event.getCamera().getPosition();
        // 渲染侧也要刷新：客户端没有服务端 tick，只能借渲染帧；
        // SableCompat 内部按 gameTime 去重，所以这里每帧调用也只是一次比较。
        if (renderDepth == 0 && minecraft.level != null) {
            // 仅主画面通道声明兴趣与刷新索引；递归离屏层复用本轮已刷新索引，避免每层重复合并兴趣盒。
            // 声明关注范围：以相机为中心 96 格。Sable 的 getAllIntersecting 内部是对全部子层级的
            // 惰性过滤（包围盒只影响结果不影响遍历次数），所以这里的收益在于**减少枚举频率**，
            // 以及把每 tick 的姿态换算/速度差分限制在范围内的船，而不是让 Sable 内部变快。
            com.aeroportal.compat.SableCompat.declareInterestAround(minecraft.level,
                    new org.joml.Vector3d(cameraPos.x, cameraPos.y, cameraPos.z), 96.0);
            com.aeroportal.compat.SableCompat.refresh(minecraft.level, minecraft.level.getGameTime());
        }
        record PortalCandidate(PortalLink link, PortalGeometry geometry,
                               boolean useFbPortal, double distSq, boolean throughLift, boolean backSide,
                               double opening) {}
        record RenderEntry(PortalLink link, PortalGeometry geometry, PortalGeometry mirror) {}
        List<RenderEntry> viewPortals = new java.util.ArrayList<>();
        List<PortalGeometry> overlayPortals = new java.util.ArrayList<>();
        List<Integer> overlayColors = new java.util.ArrayList<>();
        ShaderInstance fbShader = PortalRenderShaders.portalFbShader();
        boolean fbPipelineReady = reentrancySupported && PORTAL_VIEW_ENABLED
                && fbShader != null && (minecraft instanceof PortalMinecraftAccess);
        boolean showDebugOverlay = minecraft.getDebugOverlay() != null
                && minecraft.getDebugOverlay().showDebugScreen();
        int maxPortals = maxVisiblePortals();
        Vector3d camVec = new Vector3d(cameraPos.x, cameraPos.y, cameraPos.z);
        PortalRenderContext.Layer activeLayer = PortalRenderContext.current();
        PortalGeometry currentExit = (renderDepth >= 1 && activeLayer != null) ? activeLayer.destination() : null;
        PortalLiftCamera follow = renderDepth == 0 && event.getCamera() instanceof LiftCamera lift
                ? lift.aeroportal$followView() : null;
        var movingExit = renderDepth == 0 && !event.getCamera().isDetached()
                && event.getCamera().getEntity() == minecraft.player
                ? PortalVisibilityGrace.GLOBAL.movingExit(minecraft.level, minecraft.level.getGameTime(), System.nanoTime())
                : null;
        List<PortalCandidate> candidates = new java.util.ArrayList<>();
        for (PortalLink link : links) {
            if (!link.dimA().equals(sourceDimension)) {
                continue;
            }
            // SubLevel 姿态缺失时不要退回恒等姿态：那会把 plot 局部坐标当世界坐标，
            // 虚拟相机会被摆到几百万格外，画面/裁剪全错。跳过本帧候选，等 Sable 索引恢复。
            PortalGeometry rawGeometry = renderGeometry(link.a(), frames);
            if (rawGeometry == null) {
                continue;
            }
            // 离屏通道内（renderDepth >= 1）忽略当前出口门本身（例如双向门的反向连接 B->A）及完全落在出口背面的门，
            // 防止在出口门洞上递归自身或覆盖一层 #000000 纯黑遮罩把最外层主门涂黑。
            if (currentExit != null && isPortalHiddenByCurrentExit(rawGeometry, currentExit)) {
                if (renderDepth >= 1) {
                    probeSkipHiddenByExit++;
                }
                continue;
            }
            double opening = FrameLight.opening(link.id(), event.getPartialTick().getGameTimeDeltaPartialTick(false));
            rawGeometry = FrameLight.crop(rawGeometry, opening);
            double signedDistance = rawGeometry.signedDistance(camVec);
            // 双面自适应。只在齐次除法退化时跳过，贴近门面时仍需用深度钳制绘制。
            if (Math.abs(signedDistance) < MIN_RENDER_DISTANCE) {
                continue;
            }
            if (movingExit != null && Math.abs(signedDistance) < NEAR_PORTAL_DISTANCE
                    && movingExit.occludes(link.pairId(), link.a(), rawGeometry, camVec, event.getCamera().getLookVector())) {
                continue;
            }
            Vector3d center = new Vector3d(rawGeometry.origin())
                    .fma(rawGeometry.width() * 0.5, rawGeometry.axisW())
                    .fma(rawGeometry.height() * 0.5, rawGeometry.axisH());
            double distSq = center.distanceSquared(cameraPos.x, cameraPos.y, cameraPos.z);
            // 距离过远的门不渲染：虚拟相机坐标会爆掉，软光栅会挂死
            if (distSq > MAX_RENDER_DISTANCE * MAX_RENDER_DISTANCE) {
                if (renderDepth >= 1) {
                    probeSkipFrustum++;
                }
                continue;
            }
            boolean backSide = signedDistance < 0.0;
            PortalGeometry geometry = backSide ? rawGeometry.flipped() : rawGeometry;
            boolean useFbPortal = fbPipelineReady && canRecurse;
            // 主画面通道用主相机视锥；离屏递归通道（renderDepth >= 1）严禁使用主相机视锥，
            // 必须改用当前层虚拟相机的 standardFrustum。跨维门同样在候选期做视锥预筛（保留近门/相机盒豁免），
            // 避免视野外跨维门占用 maxVisiblePortals 名额与镜像端点解析开销。
            if (shouldCullCandidatePortal(renderDepth, geometry, camVec,
                    event.getFrustum(), PortalRenderContext.standardFrustum())) {
                if (renderDepth >= 1) {
                    probeSkipFrustum++;
                }
                continue;
            }
            // Lift shafts always preserve vertical direction, even for clicks on matching faces.
            boolean throughLift = follow != null && follow.looksThrough(link);
            // The opening between the follow camera and its rider must fit in the same
            // per-view budget even if another portal's centre happens to be closer.
            double priority = throughLift ? -1.0 : distSq;
            // 镜像端点延后到预算入选后再解析，视野外与超预算候选不再重复解析 link.b()。
            candidates.add(new PortalCandidate(link, geometry, useFbPortal, priority,
                    throughLift, backSide, opening));
        }
        if (candidates.size() > 1) {
            candidates.sort(java.util.Comparator.comparingDouble(PortalCandidate::distSq));
        }
        List<PortalGeometry> voidFallbackPortals = new java.util.ArrayList<>();
        int drawn = 0;
        for (PortalCandidate candidate : candidates) {
            PortalGeometry geometry = candidate.geometry();
            boolean useFbPortal = candidate.useFbPortal();

            if (drawn >= maxPortals) {
                if (renderDepth >= 1) {
                    probeSkipMaxPortals++;
                    voidFallbackPortals.add(geometry);
                }
                continue;
            }

            if (useFbPortal) {
                PortalGeometry rawMirror = renderGeometry(candidate.link().b(), frames);
                if (rawMirror == null) {
                    continue;
                }
                rawMirror = FrameLight.crop(rawMirror, candidate.opening());
                PortalGeometry mirror = candidate.backSide() ? rawMirror.flipped() : rawMirror;
                if (candidate.throughLift() && geometry.normal().dot(mirror.normal()) > 0) {
                    mirror = mirror.flipped();
                }
                viewPortals.add(new RenderEntry(candidate.link(), geometry, mirror));
            } else if (renderDepth >= 1) {
                // A depth-limited opening must also mask the parent sky for cross-dimension links.
                if (!canRecurse) {
                    probeSkipDepthLimit++;
                }
                voidFallbackPortals.add(geometry);
            }

            // 正常连接的同维度传送门默认 100% 透明无染色、无调试边框；
            // 仅在开启 F3 调试覆盖层，或跨维度/透视不可用降级时才绘制半透明遮罩与调试线框。
            if (showDebugOverlay || (!useFbPortal && renderDepth == 0)) {
                overlayPortals.add(geometry);
                overlayColors.add(drawn);
            }
            drawn++;
        }

        if (drawn > 0) {
            framesWithPortals++;
        }

        if (drawn == 0 && voidFallbackPortals.isEmpty()) {
            publishProbe(minecraft, event, cameraPos);
            return;
        }
        try (var parentState = new PortalDrawState()) {
            if (drawNestedVoid) {
                // 仅嵌套子门（targetDepth >= 2）超过允许深度时停止重入并绘制纯黑（#000000）不透明虚空遮罩
                if (!voidFallbackPortals.isEmpty()) {
                    probeNestedSkipped += voidFallbackPortals.size();
                    probeNestedFallback = "void";
                    drawNestedFallback(minecraft, event, voidFallbackPortals, cameraPos);
                }
                publishProbe(minecraft, event, cameraPos);
                return;
            }

            // 同维度与跨维度门都在隔离 FBO 中渲染；跨维度分支从不重入源 LevelRenderer。
            if (canRecurse && !viewPortals.isEmpty() && fbPipelineReady) {
                for (RenderEntry candidate : viewPortals) {
                    int outcome = renderPortalView(minecraft, event, candidate.geometry(), candidate.mirror(),
                            candidate.link(), fbShader, parentState);
                    if (outcome == VIEW_RENDERED) {
                        probeRenderedPortals++;
                    } else if (outcome == VIEW_FAILED && renderDepth >= 1) {
                        // Only genuine failures fall back to the nested mask; visibility-culled portals draw nothing.
                        voidFallbackPortals.add(candidate.geometry());
                    }
                }
            }

            if (!voidFallbackPortals.isEmpty()) {
                probeNestedSkipped += voidFallbackPortals.size();
                probeNestedFallback = "void";
                drawNestedFallback(minecraft, event, voidFallbackPortals, cameraPos);
            }

            // 仅在需要调试叠加或降级占位时绘制边框与半透明指示层（绘制在 FBO 门面之后以免被覆盖）
            if (!overlayPortals.isEmpty()) {
                PoseStack poseStack = event.getPoseStack();
                MultiBufferSource.BufferSource buffers = minecraft.renderBuffers().bufferSource();
                poseStack.pushPose();
                poseStack.translate(-cameraPos.x, -cameraPos.y, -cameraPos.z);
                Matrix4f matrix = poseStack.last().pose();
                for (int i = 0; i < overlayPortals.size(); i++) {
                    PortalGeometry geometry = overlayPortals.get(i);
                    int idx = overlayColors.get(i);
                    VertexConsumer consumer = buffers.getBuffer(RenderType.lines());
                    float[] color = idx == 0 ? new float[]{0.35f, 0.85f, 1.0f} : new float[]{1.0f, 0.35f, 0.35f};
                    drawOutline(consumer, matrix, geometry, color);
                    PortalSurfaceRenderer.render(buffers, poseStack, geometry, 0x5FF0FFFF);
                }
                buffers.endBatch(RenderType.lines());
                poseStack.popPose();
            }

        }
        publishProbe(minecraft, event, cameraPos);
    }

    /**
     * 嵌套到顶或低 FPS 降级时的门面虚空兜底：在子门洞绘制一块完全不透明的纯黑（{@code #000000}）遮罩，
     * 彻底挡住子门背后的原世界方块与天空雾色，严格保持与门面共面 {@code 0.0} 零偏移，并通过
     * {@link PortalRenderContext#currentScissorBounds()} 开启 GL_SCISSOR_TEST 把子门兜底裁死在外层门洞屏幕边界内。
     */
    private static void drawNestedFallback(Minecraft minecraft, RenderLevelStageEvent event,
                                           List<PortalGeometry> portals, Vec3 cameraPos) {
        if (renderDepth < 1 || portals.isEmpty()) {
            return;
        }
        PortalScreenBounds.Bounds scissor = PortalRenderContext.currentScissorBounds();
        if (scissor != null && (scissor.width() <= 0 || scissor.height() <= 0)) {
            return;
        }
        withScissor(scissor, () -> {
            // 纯黑兜底必须是"无论如何都盖满"的一块面：模板测试若还开着（IP 遗留），
            // 这块遮罩会被整块丢弃，门里就透出后面的世界而不是纯黑。
            try (PortalGlStateGuard ignored = PortalGlStateGuard.suspendStencil(STENCIL_STATE)) {
                if (GameRenderer.getPositionColorShader() != null) {
                    Matrix4f modelView = event.getModelViewMatrix();
                    Matrix4f projection = event.getProjectionMatrix();
                    PortalSurfaceRenderer.renderVoidQuads(portals, cameraPos, modelView, projection);
                    return;
                }
                PoseStack poseStack = event.getPoseStack();
                MultiBufferSource.BufferSource buffers = minecraft.renderBuffers().bufferSource();
                poseStack.pushPose();
                poseStack.translate(-cameraPos.x, -cameraPos.y, -cameraPos.z);
                for (PortalGeometry geometry : portals) {
                    PortalSurfaceRenderer.renderFallbackInlay(buffers, poseStack, geometry,
                            PortalSurfaceRenderer.FALLBACK_INLAY_RGB);
                }
                poseStack.popPose();
            }
        });
    }

    private static final int[] SCISSOR_SCRATCH = new int[4];

    private static void withScissor(PortalScreenBounds.Bounds scissor, Runnable drawAction) {
        if (scissor == null) {
            drawAction.run();
            return;
        }
        boolean hadScissor = GlStateManager.SCISSOR.mode.enabled;
        int sx = 0, sy = 0, sw = 0, sh = 0;
        if (hadScissor) {
            GL11.glGetIntegerv(GL11.GL_SCISSOR_BOX, SCISSOR_SCRATCH);
            sx = SCISSOR_SCRATCH[0];
            sy = SCISSOR_SCRATCH[1];
            sw = SCISSOR_SCRATCH[2];
            sh = SCISSOR_SCRATCH[3];
        }
        RenderSystem.enableScissor(scissor.x(), scissor.y(), scissor.width(), scissor.height());
        try {
            drawAction.run();
        } finally {
            if (hadScissor) {
                RenderSystem.enableScissor(sx, sy, sw, sh);
            } else {
                RenderSystem.disableScissor();
            }
        }
    }

    /**
     * Offscreen non-Iris passes sample portalFb 1:1 by gl_FragCoord inside the portal's screen window only.
     * Restricting rasterization/scissor to that window (plus a small safety margin) never reduces resolution
     * and cannot drop pixels sampled by renderFramebufferQuad. Pure static for unit tests; null means "no scissor".
     */
    static PortalScreenBounds.Bounds offscreenScissorBounds(PortalScreenBounds.Bounds parent,
                                                           PortalScreenBounds.Bounds self,
                                                           int fbWidth, int fbHeight, int margin) {
        if (fbWidth <= 0 || fbHeight <= 0) return null;
        PortalScreenBounds.Bounds base = self != null ? self : parent;
        if (base == null || base.width() <= 0 || base.height() <= 0) return null;
        int m = Math.max(0, margin);
        PortalScreenBounds.Bounds expanded = new PortalScreenBounds.Bounds(
                base.x() - m, base.y() - m, base.width() + 2 * m, base.height() + 2 * m);
        PortalScreenBounds.Bounds clipped = PortalScreenBounds.intersect(parent, expanded);
        PortalScreenBounds.Bounds fbBox = new PortalScreenBounds.Bounds(0, 0, fbWidth, fbHeight);
        PortalScreenBounds.Bounds out = PortalScreenBounds.intersect(fbBox, clipped);
        if (out.width() <= 0 || out.height() <= 0) return null;
        return out;
    }

    /**
     * 组装并提交本帧诊断快照。
     *
     * <p>只有 {@link PortalRenderDebugLogger} 决定"写不写"（dump 请求 / 配置开关 + 1 秒限频），
     * 这里无条件组装——组装本身是几次字符串格式化，代价可以忽略，而把它放在
     * {@code publish} 里判断会让"本帧有没有门"这个前提条件散落到两处。
     */
    private static void publishProbe(Minecraft minecraft, RenderLevelStageEvent event, Vec3 cameraPos) {
        // 只在最外层（主画面）提交快照：离屏通道是重入的，一帧会进来好几次，
        // 每次都写就会让"帧"这个字段变成"通道数"，而且真正想看的
        // "这一帧最终生效的那次离屏渲染"会被后一次覆盖。
        // 区块可见性计数由 mixin 在离屏通道里写入，主画面通道不碰它们，
        // 所以这里读到的是本帧最后一次离屏渲染的结果。
        if (renderDepth != 0 || !PortalRenderDebugLogger.wantsSnapshot()) {
            return;
        }
        frameCounter++;
        Camera main = event.getCamera();
        double mainFov = fovDegrees(event.getProjectionMatrix());
        String mainCamera = PortalRenderDebug.camera(
                new Vector3d(main.getPosition().x, main.getPosition().y, main.getPosition().z),
                main.getYRot(), main.getXRot(), main.getRoll(), mainFov);

        int loadedChunks = 0;
        int viewAreaSections = probeViewAreaSections;
        try {
            if (minecraft.level != null) {
                loadedChunks = minecraft.level.getChunkSource().getLoadedChunksCount();
            }
        } catch (Throwable ignored) {
            // 某些实现不提供该计数；诊断字段缺失不影响主流程
        }

        double occluders = probeSource == null ? 0.0 : PortalRenderDebug.frameHalfThickness(probeSource);
        // 虚拟相机是否还在 ViewArea 网格内：false 表示"门对面超出渲染距离，根本没有区段可画"，
        // 与"视锥把它剔掉了"是两件完全不同的事，必须在读数里能分开。
        //
        // 这里**必须**用虚拟相机坐标。历史上这里传的是 main.getPosition()，而主相机按定义就在
        // 网格中心附近 —— 于是该字段恒为 true，把"超出渲染距离"这条归因永久排除了。
        // 没有离屏渲染的帧（probeVirtualCameraPos == null）如实记为 false。
        Vector3d virtualPos = probeVirtualCameraPos;
        boolean insideGrid;
        if (virtualPos != null && minecraft.levelRenderer instanceof PortalLevelRendererState state) {
            insideGrid = state.aeroportal$isInsideViewArea(virtualPos.x, virtualPos.z);
        } else {
            insideGrid = false;
        }
        // 区段读数一律取自 depth=1（最外层离屏通道 = "透过门看进去"那一层）。
        // 更深层的数字单独汇总进 note，供判断嵌套门是否有别的问题。
        PortalSectionProbe.Slot outer = PortalSectionProbe.slot(1);
        Vec3 localPlayerPos = minecraft.player != null ? minecraft.player.position() : null;
        String playerDiag = formatPlayerDiagnostics(
                probeSource, probeDestination, localPlayerPos, virtualPos, lastMvStackDecoupled);
        String lpFilterDiag = formatLocalPlayerFilterDiagnostics(PortalRenderContext.outerLocalPlayerProbe());
        String recursionDiag = formatRecursionDiagnostics(
                probeConfiguredMaxDepth, frameMaxRenderDepth, probeMaxReachedDepth,
                probeSkipDepthLimit, probeSkipFrustum, probeSkipScissorEmpty,
                probeSkipHiddenByExit, probeSkipMaxPortals,
                com.aeroportal.config.AeroPortalsConfig.legacyOverrideSummary());
        PortalRenderDebug snapshot = new PortalRenderDebug(
                frameCounter,
                renderDepth,
                probeRenderedPortals,
                probeNestedSkipped,
                probeNestedFallback,
                PortalRenderDebug.geometry(probeSource),
                PortalRenderDebug.geometry(probeDestination),
                mainCamera,
                probeVirtualCamera,
                lastPoseExact,
                probeFrustumOrigin,
                loadedChunks,
                viewAreaSections,
                outer.inFrustum(),
                outer.compiled(),
                probeSectionUpdateCalled,
                probeFrustumApplied,
                lastObliqueApplied,
                probeClipPlane,
                probeClipOffset,
                occluders > 0.0,
                (int) Math.round(occluders * 2.0),
                insideGrid,
                probeFarScale,
                probeZndc20,
                probeZndc65,
                environmentSummary(),
                outer.drawableSolid(),
                outer.visibleAtDraw(),
                outer.drawn(),
                outer.center(),
                probeApplyFrustumBlocked,
                "collected=" + probeCollectedSections
                        // drawable 的口径必须写清楚：solid 只数实体层，超平坦世界里空气层天然为空，
                        // 数字小是正常的；drawableAny 才是"任一层有网格"的可视地形量。
                        + " drawableSolid=" + outer.drawableSolid()
                        + " drawableAny=" + outer.drawableAny()
                        + " inner=" + PortalSectionProbe.describeInner(1)
                        + " " + recursionDiag
                        + " " + playerDiag
                        + " " + lpFilterDiag
                        + " remote(" + RemoteTerrainRenderer.probe() + ")"
                        + " " + PortalTerrainBridge.probe()
                        + (lastFailure == null ? "" : " lastFailure=" + lastFailure));
        PortalRenderDebugLogger.publish(snapshot);
    }

    /** 格式化本帧递归配置上限、实际到达层级及 nestedSkipped 分项计数，供 /aeroportal debug dump 定位多层套娃状态。 */
    static String formatRecursionDiagnostics(int maxConfiguredDepth,
                                             int allowedDepth,
                                             int reachedDepth,
                                             int depthLimitSkips,
                                             int frustumSkips,
                                             int scissorEmptySkips,
                                             int hiddenByExitSkips,
                                             int maxPortalsSkips,
                                             String legacyOverride) {
        String base = String.format(java.util.Locale.ROOT,
                "maxConfiguredDepth=%d allowedDepth=%d reachedDepth=%d "
                        + "nestedSkip(depthLimit=%d,frustum=%d,scissorEmpty=%d,hiddenByExit=%d,maxPortals=%d)",
                maxConfiguredDepth, allowedDepth, reachedDepth,
                depthLimitSkips, frustumSkips, scissorEmptySkips, hiddenByExitSkips, maxPortalsSkips);
        if (legacyOverride != null && !legacyOverride.isEmpty()) {
            return base + " " + legacyOverride;
        }
        return base;
    }

    /** 格式化离屏通道下的玩家世界坐标、虚拟相机坐标与门局部 (u, v, d) 投影，供 /aeroportal debug dump 排障。 */
    static String formatPlayerDiagnostics(PortalGeometry source,
                                          PortalGeometry destination,
                                          Vec3 playerPos,
                                          Vector3d virtualCameraPos,
                                          boolean mvStackDecoupled) {
        String pWorld = playerPos == null
                ? "none"
                : String.format(java.util.Locale.ROOT, "(%.3f,%.3f,%.3f)",
                        playerPos.x, playerPos.y, playerPos.z);
        String pLocal = "none";
        if (source != null && playerPos != null) {
            Vector3d uv = source.toLocal(new Vector3d(playerPos.x, playerPos.y, playerPos.z));
            pLocal = String.format(java.util.Locale.ROOT, "(u=%.3f,v=%.3f,d=%.3f)", uv.x, uv.y, uv.z);
        }
        String vWorld = virtualCameraPos == null
                ? "none"
                : String.format(java.util.Locale.ROOT, "(%.3f,%.3f,%.3f)",
                        virtualCameraPos.x, virtualCameraPos.y, virtualCameraPos.z);
        String vLocal = "none";
        if (destination != null && virtualCameraPos != null) {
            Vector3d uv = destination.toLocal(virtualCameraPos);
            vLocal = String.format(java.util.Locale.ROOT, "(u=%.3f,v=%.3f,d=%.3f)", uv.x, uv.y, uv.z);
        }
        return "playerWorld=" + pWorld
                + " playerLocal=" + pLocal
                + " virtCamWorld=" + vWorld
                + " virtCamLocal=" + vLocal
                + " mvDecoupled=" + mvStackDecoupled;
    }

    /** 格式化最外层离屏通道（depth=1）的 LocalPlayer 裁剪分支诊断信息，供 /aeroportal debug dump 输出。 */
    static String formatLocalPlayerFilterDiagnostics(PortalRenderContext.LocalPlayerProbe probe) {
        return formatLocalPlayerFilterDiagnostics(
                probe, probeLocalPlayerRenderedInPass, probeLocalPlayerSupplemented);
    }

    static String formatLocalPlayerFilterDiagnostics(PortalRenderContext.LocalPlayerProbe probe,
                                                     boolean renderedInPass,
                                                     boolean supplemented) {
        if (probe == null || !probe.sampled() || probe.decision() == null) {
            return String.format(java.util.Locale.ROOT,
                    "lpShouldRender=unseen lpPassRendered=%s lpSupplemented=%s",
                    renderedInPass, supplemented);
        }
        PortalRenderContext.LocalPlayerDecision d = probe.decision();
        return String.format(java.util.Locale.ROOT,
                "lpShouldRender=%s lpPassRendered=%s lpSupplemented=%s "
                        + "lpBranch(default=%s,normal=%s,inSrc=%s,inDst=%s,frustum=%s,secCompiled=%s,"
                        + "virtDist=%.3f,srcD=%.3f,dstD=%.3f)",
                d.shouldRender(),
                renderedInPass,
                supplemented,
                d.defaultOk(),
                d.normallyOk(),
                d.inSource(),
                d.inDestination(),
                d.frustumOk(),
                probe.sectionCompiled(),
                d.virtualCameraDistance(),
                d.sourceSignedDistance(),
                d.destinationSignedDistance());
    }

    /** 从投影矩阵反解垂直视场角（度）。矩阵里可能含 bob/hurt 变换，作为诊断量足够。 */
    static double fovDegrees(Matrix4f projection) {
        if (projection == null || Math.abs(projection.m11()) < 1e-9f) {
            return 0.0;
        }
        return Math.toDegrees(2.0 * Math.atan(1.0 / Math.abs(projection.m11())));
    }

    /**
     * 读渲染相关配置；配置未加载时（早期 tick / GameTest）回落到默认值。
     * 用 try/catch 而不是静态缓存，是因为配置可以在运行时被 /reload 改掉。
     */
    private static int nestedRenderDepth() {
        return com.aeroportal.config.AeroPortalsConfig.effectiveNestedRenderDepth();
    }

    private static int maxVisiblePortals() {
        try {
            return com.aeroportal.config.AeroPortalsConfig.MAX_VISIBLE_PORTALS.get();
        } catch (IllegalStateException notLoadedYet) {
            return 4;
        }
    }

    private static int adaptiveMinFps() {
        return com.aeroportal.config.AeroPortalsConfig.effectiveAdaptiveMinFps();
    }

    /**
     * 硬性递归放行判定：给定待进入门深度 {@code targetDepth = renderDepth + 1} 与有效上限 {@code allowedMaxDepth}，
     * 当且仅当 {@code allowedMaxDepth > 0} 且 {@code targetDepth <= Math.max(1, allowedMaxDepth)} 时允许重入；
     * 最外层主门（{@code targetDepth == 1}）只要未显式关闭透视（{@code allowedMaxDepth > 0}）就永不降级跳过。
     */
    static boolean shouldRenderPortalPass(int targetDepth, int allowedMaxDepth) {
        if (allowedMaxDepth <= 0) {
            return false;
        }
        return targetDepth <= 1 || targetDepth <= allowedMaxDepth;
    }

    /**
     * 硬性纯黑虚空兜底判定：仅当嵌套子门深度 {@code targetDepth >= 2} 且超过当前允许最大递归层级
     * （{@code targetDepth > Math.max(1, allowedMaxDepth)}）时返回 {@code true}；
     * 最外层主门（{@code targetDepth == 1}）绝不允许因递归上限或低 FPS 降级变成纯黑。
     */
    static boolean shouldDrawVoidFallback(int targetDepth, int allowedMaxDepth) {
        return targetDepth >= 2 && targetDepth > Math.max(1, allowedMaxDepth);
    }

    /**
     * 判断离屏通道内某候选门是否共面于或完全落在当前出口门 {@code currentDestination} 背面：
     * 双向门的反向连接（B→A）正好位于出口开口处，若不在离屏通道中跳过它，
     * 低 FPS 降级到 1 层时会把它画成纯黑，直接涂黑整扇最外层主门。
     */
    static boolean isPortalHiddenByCurrentExit(PortalGeometry candidate, PortalGeometry currentDestination) {
        if (candidate == null || currentDestination == null) {
            return false;
        }
        double maxSigned = Double.NEGATIVE_INFINITY;
        for (int iu = 0; iu <= 1; iu++) {
            double u = iu == 0 ? 0.0 : candidate.width();
            for (int iv = 0; iv <= 1; iv++) {
                double v = iv == 0 ? 0.0 : candidate.height();
                Vector3d corner = new Vector3d(candidate.origin())
                        .fma(u, candidate.axisW())
                        .fma(v, candidate.axisH());
                double d = currentDestination.signedDistance(corner);
                if (d > maxSigned) {
                    maxSigned = d;
                }
            }
        }
        return maxSigned <= 1.0e-2;
    }

    /**
     * 取当前的 frame provider（世界恒等 + 子层级姿态）。
     *
     * <p>独立客户端没有服务端链接管理器，因此直接读取客户端世界/Sable姿态来源。
     */
    private static final PortalFrameProvider CLIENT_FRAME_PROVIDER = new com.aeroportal.frame.WorldFrameProvider();

    static PortalFrameProvider frameProvider() {
        PortalLinkManager manager = AeroPortals.links();
        if (manager != null) {
            return manager.frameProvider();
        }
        // A remote client has no server link manager. Resolve real client Sable poses as well.
        return CLIENT_FRAME_PROVIDER;
    }

    /** Match Sable's interpolated mesh. Keep simulation, selection and prediction on logical poses. */
    static PortalGeometry renderGeometry(com.aeroportal.portal.PortalEndpoint endpoint, PortalFrameProvider frames) {
        if (endpoint.space() instanceof com.aeroportal.portal.FrameSpace.SubLevel ship) {
            if (SUBLEVEL_GEOMETRY_MEMO.containsKey(endpoint)) {
                return SUBLEVEL_GEOMETRY_MEMO.get(endpoint);
            }
            PortalGeometry result = null;
            if (com.aeroportal.compat.SableCompat.isAvailable()) {
                // Sable companion client renderPose() is already frame-interpolated and cached by partialTick.
                // Do not look up by ship-local origin as a plot chunk position.
                var interpolated = com.aeroportal.compat.SableCompat.renderPoseOfSubLevel(ship.id());
                if (interpolated.isPresent()) {
                    Pose pose = interpolated.get();
                    Vector3d origin = endpoint.localOrigin();
                    result = new PortalGeometry(pose.transform(origin), pose.rotate(endpoint.axisW()),
                            pose.rotate(endpoint.axisH()), endpoint.width(), endpoint.height());
                }
            }
            if (result == null) {
                var pose = PlotRenderer.pose(ship.id());
                if (pose != null) result = endpoint.resolve(space -> java.util.Optional.of(pose));
            }
            if (result == null) result = endpoint.resolveOrEmpty(frames).orElse(null);
            if (SUBLEVEL_GEOMETRY_MEMO.size() < 512) SUBLEVEL_GEOMETRY_MEMO.put(endpoint, result);
            return result;
        }
        return endpoint.resolveOrEmpty(frames).orElse(null);
    }

    /** 把跨维度地形画在门框矩形内（独立 scissor 批次）。 */
    private static void drawRemoteTerrainClipped(Minecraft minecraft, RenderLevelStageEvent event,
                                                 PortalGeometry portal, PortalGeometry mirrorTarget,
                                                 PortalLink link) {
        int screenW = minecraft.getWindow().getWidth();
        int screenH = minecraft.getWindow().getHeight();
        Vector3d cameraPos = new Vector3d(
                event.getCamera().getPosition().x,
                event.getCamera().getPosition().y,
                event.getCamera().getPosition().z);
        Optional<PortalScreenBounds.Bounds> computed = PortalScreenBounds.compute(
                event.getProjectionMatrix(), cameraPos, event.getCamera().rotation(), portal, screenW, screenH);
        if (computed.isEmpty()) {
            return;
        }
        PortalScreenBounds.Bounds b = computed.get();
        if (b.width() <= 0 || b.height() <= 0 || b.width() > screenW || b.height() > screenH) {
            return;
        }
        withScissor(b, () -> {
            PoseStack poseStack = event.getPoseStack();
            poseStack.pushPose();
            poseStack.translate(-cameraPos.x, -cameraPos.y, -cameraPos.z);
            MultiBufferSource.BufferSource buffers = minecraft.renderBuffers().bufferSource();
            VertexConsumer consumer = buffers.getBuffer(RenderType.lines());
            drawRemoteTerrain(consumer, poseStack.last().pose(), link, portal, mirrorTarget);
            buffers.endBatch(RenderType.lines());
            poseStack.popPose();
        });
    }

    /**
     * 门被移除后作废本帧的渲染/宽限期状态。
     *
     * <p><b>为什么必须显式作废：</b>本类与 {@link PortalLevelRendererState} 里没有任何按门 id
     * 建立的长期缓存——{@code PortalLevelRendererState} 只是"重入 renderLevel 前后保存/恢复外层共享状态"
     * 的接口，快照的生命周期是一帧。真正会跨帧残留的是三处：
     * <ul>
     *   <li>{@link PortalSectionProbe} 与 {@link SectionListLock}：上一帧为某扇门强行改过的
     *       区段列表与探针槽位；</li>
     *   <li>{@link PortalVisibilityGrace#GLOBAL}：预测穿门后的 2 tick 可见性宽限，
     *       它会让 {@code SectionOcclusionGraph} 绕过旧图；门没了之后这段宽限只会让画面闪一下；</li>
     *   <li>{@link PortalTerrainBridge}：穿门后把远端网格"桥"回主网格的那段窗口，
     *       它持有对远端网格的引用，不重置就等于替被删的门继续占着网格内存。</li>
     * </ul>
     * 三处都是"全局唯一、与具体门无关"的状态，所以这里不需要按 id 精确匹配——
     * 保守地整体作废，最坏代价是下一帧重建一次。
     */
    public static void invalidatePortalRenderState(Collection<UUID> removedIds) {
        resetFrameProbes();
        PortalVisibilityGrace.GLOBAL.reset();
        PortalTerrainBridge.reset();
        LOGGER.debug("invalidated portal frame state after removing {}", removedIds);
    }

    static void releaseRenderResources() {
        SUBLEVEL_GEOMETRY_MEMO.clear();
        java.util.Arrays.fill(GHOST_CACHE, null);
        IrisPortal.release();
        PORTAL_FRAME_BUFFER.destroy();
        ADAPTIVE_RECURSION.reset();
        PortalVisibilityGrace.GLOBAL.reset();
        SodiumView.release();
        PlotRenderer.reload();
        RemoteTerrainRenderer.reset();
        PortalRenderContext.clear();
        resetFrameProbes();
        reentrancySupported = true;
        IrisPipelines.resetFailureBackoff();
        resetRenderFailureBackoff();
    }

    static void resetFrameProbes() {
        PortalSectionProbe.reset();
        SectionListLock.resetAll();
        PortalRenderContext.resetLocalPlayerProbe();
        probeRenderedPortals = 0;
        probeNestedSkipped = 0;
        probeNestedFallback = "none";
        probeConfiguredMaxDepth = com.aeroportal.config.AeroPortalsConfig.DEFAULT_NESTED_RENDER_DEPTH;
        probeMaxReachedDepth = 0;
        probeSkipDepthLimit = 0;
        probeSkipFrustum = 0;
        probeSkipScissorEmpty = 0;
        probeSkipHiddenByExit = 0;
        probeSkipMaxPortals = 0;
        probeSource = null;
        probeDestination = null;
        probeVirtualCamera = "none";
        probeVirtualCameraPos = null;
        probeFrustumOrigin = "none";
        probeClipPlane = "none";
        probeClipOffset = 0.0;
        probeViewAreaSections = 0;
        probeSectionsInFrustum = 0;
        probeSectionsCompiled = 0;
        probeSectionsDrawable = 0;
        probeCollectedSections = -1;
        probeSectionUpdateCalled = false;
        probeFrustumApplied = false;
        probeApplyFrustumBlocked = false;
        probeVisibleAtDraw = -1;
        probeDrawableSections = -1;
        probeDrawnCenter = "none";
        probeFarScale = 1.0;
        probeZndc20 = Double.NaN;
        probeZndc65 = Double.NaN;
        lastPoseExact = false;
        lastObliqueApplied = false;
        lastMvStackDecoupled = false;
        probeLocalPlayerRenderedInPass = false;
        probeLocalPlayerSupplemented = false;
    }

    /** 探针 B：摆虚拟相机 + 离屏 FBO 重入 renderLevel + 3D 门面深度采样合成。 */
    private static int renderPortalView(Minecraft minecraft, RenderLevelStageEvent event,
                                             PortalGeometry portal, PortalGeometry mirrorTarget,
                                             PortalLink link, ShaderInstance fbShader, PortalDrawState parentState) {
        // A recursive view can return from a remote dimension to the resident ClientLevel.
        boolean crossDimension = !minecraft.level.dimension().equals(link.dimB());
        net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level> targetDimension = link.dimB();
        RemoteDimensionState targetState = crossDimension
                ? RemoteDimensionStateCache.get(targetDimension) : null;
        if (crossDimension && !RemoteTerrainRenderer.canRenderRemote(targetDimension, targetState)) {
            return VIEW_FAILED;
        }
        if (renderViewInFailureCooldown()) {
            return VIEW_SKIPPED_CULLED;
        }
        renderDepth++;
        boolean isOuterDepth = renderDepth == 1;
        probeMaxReachedDepth = Math.max(probeMaxReachedDepth, renderDepth);
        try {
            PortalMinecraftAccess minecraftAccess = (PortalMinecraftAccess) minecraft;
            RenderTarget oldMainTarget = minecraftAccess.aeroportal$getMainRenderTarget();
            int screenW = oldMainTarget != null ? Math.max(1, oldMainTarget.width) : minecraft.getWindow().getWidth();
            int screenH = oldMainTarget != null ? Math.max(1, oldMainTarget.height) : minecraft.getWindow().getHeight();
            Vector3d cameraPos = new Vector3d(
                    event.getCamera().getPosition().x,
                    event.getCamera().getPosition().y,
                    event.getCamera().getPosition().z);

            // 最外层（depth=1）使用主相机视锥；嵌套递归层（depth>=2）严禁使用主相机视锥，改用当前层虚拟相机的 standardFrustum
            Frustum entryCullFrustum = isOuterDepth ? event.getFrustum() : PortalRenderContext.standardFrustum();
            if (shouldCullByFrustum(portal, cameraPos, entryCullFrustum)) {
                if (!isOuterDepth) {
                    probeSkipFrustum++;
                }
                return VIEW_SKIPPED_CULLED;
            }

            // 渲染门面与虚拟相机/斜裁剪/穿门平面严格保持 0.0 共面；
            // parentScissor 仅在嵌套子门（renderDepth > 1）非空，最外层主门（targetDepth == 1）绝不被 scissor 误裁。
            PortalScreenBounds.Bounds parentScissor = PortalRenderContext.currentScissorBounds();
            Matrix4f boundsProj = isOuterDepth ? event.getProjectionMatrix()
                    : (PortalRenderContext.standardProjection() != null
                            ? PortalRenderContext.standardProjection()
                            : event.getProjectionMatrix());
            PortalScreenBounds.Bounds thisBounds = PortalScreenBounds.compute(
                    boundsProj, cameraPos, event.getCamera().rotation(),
                    portal, screenW, screenH).orElse(null);
            // 内层裁剪窗口内缩 1 像素：包围盒取整是多覆盖的（floor/ceil），直接拿它裁内层内容
            // 会让内层像素画到外层门洞之外，表现为门框边缘一条细亮边。
            PortalScreenBounds.Bounds rawClip = PortalScreenBounds.intersect(parentScissor, thisBounds);
            if ((!isOuterDepth && (thisBounds == null || rawClip.width() <= 0 || rawClip.height() <= 0))
                    || (parentScissor != null && (rawClip.width() <= 0 || rawClip.height() <= 0))) {
                probeSkipScissorEmpty++;
                return VIEW_SKIPPED_CULLED;
            }
            PortalScreenBounds.Bounds childScissor = PortalScreenBounds.inset(rawClip, 1);

            if (isOuterDepth && thisBounds != null) {
                if (thisBounds.width() > 0 && thisBounds.height() > 0
                        && thisBounds.width() <= screenW && thisBounds.height() <= screenH) {
                    lastBounds = thisBounds.x() + "," + thisBounds.y() + " "
                            + thisBounds.width() + "x" + thisBounds.height();
                    lastBoundsRect = thisBounds;
                }
            }

            Camera camera = event.getCamera();
            // 虚拟相机 = 真实相机经门的镜像变换；没有对侧几何时退化为沿法向前移 3 格
            Pose real = new Pose(cameraPos, new org.joml.Quaterniond(camera.rotation()));
            Pose virtual = mirrorTarget == null
                    ? new Pose(new Vector3d(portal.origin())
                            .fma(portal.width() / 2.0, portal.axisW())
                            .fma(portal.height() / 2.0, portal.axisH())
                            .fma(3.0, portal.normal()), new org.joml.Quaterniond(camera.rotation()))
                    : PortalCameraMath.virtualCamera(portal, mirrorTarget, real);
            if (virtual == null) {
                return VIEW_FAILED;
            }
            // 重入 renderLevel 会覆盖主相机的 cullingFrustum，退出时必须还原。
            // 注意要在动相机**之前**取：event.getCamera() 就是下面要改的那个对象。
            Vec3 savedCameraPos = new Vec3(cameraPos.x, cameraPos.y, cameraPos.z);
            Matrix4f savedView = new Matrix4f(event.getModelViewMatrix());
            Matrix4f savedProjection = new Matrix4f(event.getProjectionMatrix());
            // 完整姿态（含 roll）：任意平面的门，两侧基底之间的相对旋转是一个任意旋转，
            // 一般带 roll。这里直接拿四元数，不再从朝向反解——反解就是丢 roll 的地方。
            Quaternionf virtualRotation = new Quaternionf(virtual.rotation());
            PortalCameraOrientation.YawPitchRoll angles =
                    PortalCameraOrientation.fromRotation(virtualRotation);
            // 只有朝向的老分解：幽灵实体那条通道没有 roll，仅作反射不可用时的退路与诊断显示。
            PortalCameraOrientation.YawPitchRoll flat =
                    PortalCameraOrientation.yawPitchFromForward(virtualRotation);
            Vector3d virtualForward = virtual.rotate(new Vector3d(0, 0, -1));

            if (isOuterDepth) {
                lastCamera = String.format(
                        "pos=(%.2f,%.2f,%.2f) yaw=%.2f pitch=%.2f roll=%.2f fwd=(%.2f,%.2f,%.2f)",
                        virtual.position().x, virtual.position().y, virtual.position().z,
                        angles.yaw(), angles.pitch(), angles.roll(),
                        virtualForward.x, virtualForward.y, virtualForward.z);
                // 诊断快照：源门/目标门几何 + 虚拟相机完整姿态（含 fov，用主投影反解）
                if (PortalRenderDebugLogger.wantsSnapshot()) {
                    probeSource = portal;
                    probeDestination = mirrorTarget;
                    probeVirtualCameraPos = new Vector3d(virtual.position());
                    probeVirtualCamera = PortalRenderDebug.camera(virtual.position(),
                            angles.yaw(), angles.pitch(), angles.roll(), fovDegrees(savedProjection));
                }
            }

            // ghost entity：Camera 的 setPosition/setRotation 是 protected，setup() 是唯一公开入口。
            // 它负责把 level/entity/initialized 等字段按原版语义建起来；姿态随后由
            // PortalCameraPose 精确覆盖（反射拿 protected setter，见那个类的注释）。
            // Reuse one ghost per recursion depth slot: never share a slot across nested reentrant passes.
            // Avoids per-pass ItemEntity construction (EntityConstructing bus post + global entity id increment).
            int ghostSlot = Math.min(GHOST_CACHE.length - 1, Math.max(0, renderDepth - 1));
            ItemEntity ghost = GHOST_CACHE[ghostSlot];
            if (ghost == null || ghost.level() != minecraft.level) {
                ghost = new ItemEntity(minecraft.level,
                        virtual.position().x, virtual.position().y, virtual.position().z,
                        new ItemStack(Items.STONE));
                GHOST_CACHE[ghostSlot] = ghost;
            } else {
                ghost.setPos(virtual.position().x, virtual.position().y, virtual.position().z);
                ghost.setDeltaMovement(0.0, 0.0, 0.0);
            }
            ghost.setYRot(flat.yaw());
            ghost.setXRot(flat.pitch());
            ghost.setOldPosAndRot();

            float partialTick = event.getPartialTick().getGameTimeDeltaPartialTick(false);
            // 还原真实相机时直接按玩家视角模式取 detached/mirrored 语义，避免嵌套重入期间被 CameraMixin 污染；
            // 若当前已是嵌套层（!isOuterDepth），则必须保存并在 finally 还原父层的虚拟相机姿态，
            // 否则内层退出时会把共享 camera 重设回玩家主相机，导致外层补画 LocalPlayer 坐标错乱而消失。
            boolean wasDetached = minecraft.options.getCameraType() != CameraType.FIRST_PERSON;
            boolean wasMirrored = minecraft.options.getCameraType().isMirrored();
            Entity incomingCamEntity = camera.getEntity();
            boolean incomingCamDetached = camera.isDetached();
            // Euler round-tripping loses the exact axes supplied by camera mods (and signed zero).
            var incomingCamAngles = new PortalCameraOrientation.YawPitchRoll(
                    camera.getYRot(), camera.getXRot(), camera.getRoll());
            var incomingRotation = new Quaternionf(camera.rotation());
            var incomingLook = new org.joml.Vector3f(camera.getLookVector());
            var incomingUp = new org.joml.Vector3f(camera.getUpVector());
            var incomingLeft = new org.joml.Vector3f(camera.getLeftVector());
            // detached 传 false：detached=true 是第三人称分支，setup 会把相机沿视线向后推
            // 最多 4 格（move(-getMaxZoom(4.0))），虚拟相机不能有这种偏移。
            TextureTarget portalFb = null;
            boolean viewRendered = false;
            try {
                camera.setup(minecraft.level, ghost, false, false, partialTick);
                // setup 的旋转只有 yaw/pitch，位置还叠了 eyeHeight 插值（按**玩家**实体算的，
                // 不是幽灵的），两处都用完整姿态覆盖掉；反射不可用时保持 setup 的结果。
                boolean poseExact = PortalCameraPose.apply(camera,
                        new Vec3(virtual.position().x, virtual.position().y, virtual.position().z), angles);
                if (isOuterDepth) {
                    lastPoseExact = poseExact;
                }
                // 视图矩阵的旋转必须与相机位置**同源**。
                // poseExact 为 true 时相机位置 = T(E)、旋转 = R·Q，两者来自同一个虚拟姿态，画面与门框严格锁定；
                // 反射不可用时相机位置退回 setup 的结果（T(E) 再叠一个眼高）、旋转只剩 yaw/pitch——
                // 此时若仍拿 R·Q 构造视图矩阵，世界平移与旋转就来自两个**不同**姿态：转动视角时
                // 门内画面会整块相对门框滑动，看起来就是"主相机往右转、门里往左漂"。
                // 宁可按相机对象的实际姿态渲染（少一点 roll、眼位差一个眼高），
                // 也不要交出一对不一致的 (eye, view)——不一致的代价是画面滑动，而这两个代价都是静态的。
                Quaternionf poseRotation = poseExact
                        ? new Quaternionf(virtualRotation)
                        : new Quaternionf(camera.rotation());
                Vector3d forward = new Quaterniond(poseRotation).transform(new Vector3d(0, 0, -1));
                if (!isFinite(camera.getPosition()) || !Float.isFinite(camera.rotation().x)) {
                    return VIEW_FAILED;
                }
                // 视图矩阵与斜裁剪面必须用**同一个**旋转：poseRotation 已按"与眼位同源"的规则选好，
                // 这里只做一次共轭（世界→观察空间）。两者吃同一个姿态才自洽——只让其中一个用完整四元数、
                // 另一个用相机对象的残姿态，就是上面注释里那种"画面滑动"的来源。
                Quaternionf viewRotation = new Quaternionf(poseRotation).conjugate();
                Matrix4f view = PortalCameraOrientation.viewMatrix(poseRotation);
                // 嵌套门（renderDepth > 1）继承最外层的未斜裁剪标准对称投影矩阵，防止把外层的斜裁剪投影传进内层视锥构造
                Matrix4f inheritedBase = PortalRenderContext.standardProjection();
                Matrix4f baseProjection = inheritedBase != null ? inheritedBase : new Matrix4f(savedProjection);
                if (!PortalFrustumGuard.isFiniteMatrix(view) || !PortalFrustumGuard.isFiniteMatrix(baseProjection)) {
                    return VIEW_FAILED;
                }
                // 视锥与斜裁剪面的原点取**实际**写进相机的位置：三者不一致就会裁错。
                Vec3 eye = camera.getPosition();
                Vector3d renderEye = new Vector3d(eye.x, eye.y, eye.z);
                if (isOuterDepth) {
                    // 诊断快照：离屏通道视锥的真实基准点（prepareCullFrustum 用的就是这个点）
                    if (PortalRenderDebugLogger.wantsSnapshot()) {
                        probeFrustumOrigin = String.format(java.util.Locale.ROOT, "(%.3f,%.3f,%.3f)",
                                eye.x, eye.y, eye.z);
                    }
                    probeSectionUpdateCalled = false;
                    probeFrustumApplied = false;
                    probeApplyFrustumBlocked = false;
                }
                // 单变量验证：系统属性 -Daeroportal.oblique=false 时关闭斜裁剪
                boolean useOblique = !IrisPortal.active() && OBLIQUE_ENABLED;
                LocalPlayer localPlayer = minecraft.player;
                boolean playerInLevel = localPlayer != null && localPlayer.level() == minecraft.level;
                Matrix4f projection = useOblique
                        ? obliqueProjection(baseProjection, portal, mirrorTarget, renderEye, viewRotation,
                                playerInLevel ? localPlayer.getBoundingBox() : null,
                                playerInLevel ? new Vector3d(localPlayer.getX(), localPlayer.getY(), localPlayer.getZ()) : null,
                                isOuterDepth)
                        : new Matrix4f(baseProjection);
                if (!PortalFrustumGuard.isFiniteMatrix(projection)) {
                    projection = new Matrix4f(baseProjection);
                }
                if (isOuterDepth) {
                    probeFarScale = useOblique ? ObliqueProjection.lastFarScale : 1.0;
                    if (PortalRenderDebugLogger.wantsSnapshot()) {
                        probeZndc20 = clipZ(projection, view, renderEye, forward, 20.0);
                        probeZndc65 = clipZ(projection, view, renderEye, forward, 65.0);
                    }
                }

                // 按递归深度取独立目标：嵌套门会在本层离屏通道里再开一层，
                // 共用同一个 FBO 会让内层覆盖外层的画面（默认深度提到 2 后必然发生）。
                portalFb = PORTAL_FRAME_BUFFER.prepare(oldMainTarget, renderDepth - 1);

                // 保护外层 LevelRenderer 共享状态（visibleSections / capturedFrustum / prevCam* 等）
                // 与主 RenderTarget / GL FBO 绑定，避免重入与 Veil/Flywheel/Sable 产生状态串扰；
                // prepareCullFrustum 使用常规对称透视矩阵，彻底避免斜近平面触发 Frustum 死循环。
                PortalLevelRendererState levelRendererState =
                        minecraft.levelRenderer instanceof PortalLevelRendererState s ? s : null;
                PortalLevelRendererState.Snapshot savedLevelState =
                        levelRendererState != null ? levelRendererState.aeroportal$pushPortalRenderState() : null;
                boolean contextPushed = false;
                boolean matrixPushed = false;
                PortalScreenBounds.Bounds passFboScissor = !IrisPortal.active()
                        ? offscreenScissorBounds(parentScissor, thisBounds, portalFb.width, portalFb.height, 8)
                        : null;
                Matrix4fStack modelViewStack = RenderSystem.getModelViewStack();
                try {
                    // 主 FBO 上尚未提交的 entity/lines 批次不能跨 FBO 带入离屏层；先在父目标完成提交。
                    minecraft.renderBuffers().bufferSource().endBatch();
                    parentState.prepareOffscreen();
                    minecraftAccess.aeroportal$setMainRenderTarget(portalFb);
                    portalFb.bindWrite(true);
                    if (passFboScissor != null) {
                        RenderSystem.enableScissor(passFboScissor.x(), passFboScissor.y(),
                                passFboScissor.width(), passFboScissor.height());
                    }
                    GlStateManager._clearColor(0.0f, 0.0f, 0.0f, 1.0f);
                    GlStateManager._clearDepth(1.0);
                    GlStateManager._clear(GL11.GL_COLOR_BUFFER_BIT | GL11.GL_DEPTH_BUFFER_BIT, Minecraft.ON_OSX);

                    Frustum standardFrustum = new Frustum(view, baseProjection);
                    standardFrustum.prepare(eye.x, eye.y, eye.z);
                    if (!crossDimension) {
                        minecraft.levelRenderer.prepareCullFrustum(eye, view, baseProjection);
                    }
                    PortalRenderContext.push(portal, mirrorTarget, eye, standardFrustum, baseProjection,
                            childScissor, !crossDimension);
                    contextPushed = true;
                    // 显式按虚拟视锥重建离屏区段列表：不依赖 SectionOcclusionGraph 的连通扩散。
                    // 两扇门相距较远时，目标侧区段不在主相机的扩散链上，靠原版那张图一个都收不到。
                    // 收集后立即将完整列表快照存入 SectionListLock，确保 setupRender/renderSectionLayer 期间不被篡改。
                    if (!crossDimension && !SodiumCompat.installed() && levelRendererState != null) {
                        int collected = levelRendererState.aeroportal$collectPortalSections();
                        if (isOuterDepth) {
                            probeCollectedSections = collected;
                            if (collected >= 0) {
                                probeFrustumApplied = true;
                            }
                        }
                    }

                    // 离屏实体渲染解耦：RenderLevelStageEvent.AFTER_TRANSLUCENT_BLOCKS 触发时，
                    // RenderSystem.getModelViewStack() 栈顶仍压着主摄像机的 frustumMatrix；
                    // LevelRenderer.renderLevel 内层只会把虚拟相机 view 乘到当前栈顶上，若不清零栈顶，
                    // 门内所有实体与本地玩家模型都会叠加一层主相机旋转（表现为左右/上下反向及随主镜头漂移）。
                    modelViewStack.pushMatrix();
                    matrixPushed = true;
                    modelViewStack.identity();
                    RenderSystem.applyModelViewMatrix();
                    lastMvStackDecoupled = true;
                    // LevelRenderer 的 terrain 路径使用 renderLevel 显式传入的 projection，实体 shader/RenderType
                    // 使用 RenderSystem 当前全局 projection；两者必须在同一递归层绑定同一矩阵，否则实体深度
                    // 会按主相机矩阵写入，正对门时被门内地形深度错误遮挡。RenderSystem 的 backupProjectionMatrix
                    // 是单槽保存，递归层必须各自保存完整 projection + sorting，不能互相覆盖。
                    ProjectionState portalProjection = ProjectionState.capture(projection, VertexSorting.DISTANCE_TO_ORIGIN);
                    try (ProjectionScope ignoredProjection = ProjectionScope.renderSystem(portalProjection);
                         SodiumView sodium = crossDimension ? null : SodiumView.open(standardFrustum, eye)) {
                        lastProjectionAligned = projectionMatricesEqual(projection, RenderSystem.getProjectionMatrix());
                        try {
                        if (IrisPortal.active()) {
                            float margin = (float) LocalPlayerPortalClip.forwardOffset(
                                    effectiveObliqueForwardOffset(mirrorTarget, Math.abs(mirrorTarget.signedDistance(renderEye))),
                                    portal, mirrorTarget, playerInLevel ? localPlayer.getBoundingBox() : null,
                                    playerInLevel ? new Vector3d(localPlayer.getX(), localPlayer.getY(), localPlayer.getZ()) : null,
                                    renderEye);
                            var plane = ObliqueProjection.ensureForwardHalfSpace(
                                    ObliqueProjection.destinationClipPlane(mirrorTarget, renderEye, viewRotation, margin));
                            var clip = PortalClip.windowPlane(baseProjection, plane, screenW, screenH);
                            try (var pass = IrisPortal.open(targetDimension, link.id(), renderDepth, clip, targetState)) {
                                if (pass != null) {
                                    portalFb.bindWrite(true);
                                    renderShaderView(minecraft, event, pass, link, targetState, mirrorTarget, camera,
                                            renderEye, view, baseProjection, standardFrustum, partialTick, sodium, cameraPos);
                                } else {
                                    // Pipeline not open this frame (per-frame creation budget, failure backoff or all slots busy):
                                    // draw REAL non-reentrant destination geometry into portalFb. Never call bare renderLevel under Iris
                                    // (would bind Iris main G-buffer / finalize main pipeline instead of drawing into portalFb).
                                    // Do NOT return here: fall through to renderFramebufferQuad composition below.
                                    portalFb.bindWrite(true);
                                    RenderSystem.enableDepthTest();
                                    RenderSystem.depthMask(true);
                                    Vector3d targetCenter = new Vector3d(mirrorTarget.origin())
                                            .fma(mirrorTarget.width() * 0.5, mirrorTarget.axisW())
                                            .fma(mirrorTarget.height() * 0.5, mirrorTarget.axisH());
                                    var targetBlocks = RemoteViewFactory.create(targetDimension);
                                    BlockPos targetOrigin = BlockPos.containing(
                                            targetCenter.x, targetCenter.y, targetCenter.z);
                                    float viewDistance = Math.max(16.0F,
                                            minecraft.options.renderDistance().get() * 16.0F);
                                    try (RemoteDimensionEnvironmentRenderer.EnvironmentScope environment = crossDimension
                                            ? RemoteDimensionEnvironmentRenderer.activate(targetState, targetBlocks,
                                                    targetOrigin, viewDistance)
                                            : null) {
                                        // nativeView = null: draw cached local/streamed columns rather than skipping sections
                                        // Sodium built natively (native Sodium lists are not drawn in this placeholder).
                                        RemoteTerrainRenderer.render(minecraft, targetDimension, targetState, mirrorTarget,
                                                renderEye, view, projection, baseProjection, null);
                                        PlotRenderer.draw(minecraft, targetDimension, targetState, renderEye, view, projection,
                                                standardFrustum, partialTick, false);
                                        RemoteEntityRenderer.renderIntoOffscreen(minecraft,
                                                targetDimension.location().toString(), camera, view, projection,
                                                minecraft.renderBuffers().bufferSource(), partialTick, standardFrustum);
                                        minecraft.renderBuffers().bufferSource().endBatch();
                                    }
                                    portalFb.bindWrite(true);
                                    if (crossDimension) {
                                        crossDimensionFrames++;
                                        crossDimensionDrawnChunks = RemoteTerrainRenderer.lastDrawnChunks();
                                    }
                                }
                            }
                            reentrantRenders++;
                            cameraMovedRenders++;
                            viewRendered = true;
                        } else if (crossDimension) {
                            Vector3d targetCenter = new Vector3d(mirrorTarget.origin())
                                    .fma(mirrorTarget.width() * 0.5, mirrorTarget.axisW())
                                    .fma(mirrorTarget.height() * 0.5, mirrorTarget.axisH());
                            int minY = targetState.minBuildHeight();
                            int maxY = minY + targetState.height();
                            RemoteBlockView remoteView = new RemoteBlockView(
                                    RemoteChunkStorage.snapshot(targetDimension),
                                    minecraft.level.registryAccess(), targetState);
                            float viewDistance = Math.max(16.0F,
                                    minecraft.options.renderDistance().get() * 16.0F);
                            try (RemoteDimensionEnvironmentRenderer.EnvironmentScope ignoredEnvironment =
                                         RemoteDimensionEnvironmentRenderer.activate(targetState, remoteView,
                                                 net.minecraft.core.BlockPos.containing(
                                                         targetCenter.x, targetCenter.y, targetCenter.z),
                                                 viewDistance)) {
                                RemoteTerrainRenderer.render(minecraft, targetDimension, targetState,
                                        mirrorTarget, renderEye, view, projection, baseProjection);
                                PlotRenderer.draw(minecraft, targetDimension, targetState, renderEye, view, projection,
                                        standardFrustum, partialTick, false);
                            }
                            // **远端实体的唯一补画点（跨维度）。**
                            //
                            // 跨维度分支刻意不重入 `LevelRenderer#renderLevel`（远端地形是自绘网格），
                            // 所以原版那段 `for (Entity : level.entitiesForRendering())` 根本不存在——
                            // 门内一个实体都看不到，正是本缺陷的直接成因。
                            //
                            // 必须在 `RemoteTerrainRenderer.render` 之后、FBO 仍绑定时画：实体要叠在地形上。
                            // `standardFrustum` 已按虚拟相机 prepare 过（上面 1109-1110），不能换成主相机视锥。
                            RemoteEntityRenderer.renderIntoOffscreen(minecraft,
                                    targetDimension.location().toString(), camera, view, projection,
                                    minecraft.renderBuffers().bufferSource(),
                                    event.getPartialTick().getGameTimeDeltaPartialTick(false),
                                    standardFrustum);
                            crossDimensionFrames++;
                            crossDimensionDrawnChunks = RemoteTerrainRenderer.lastDrawnChunks();
                            // Snapshot terrain never fires LevelRenderer stages. Reuse the same depth,
                            // scissor and framebuffer stack, without posting a synthetic event to other mods.
                            // At the depth limit renderViews still draws the child aperture mask.
                            // Only renderPortalView enters another world pass.
                            var child = new RenderLevelStageEvent(event.getStage(), minecraft.levelRenderer,
                                    new PoseStack(), view, projection, event.getRenderTick(),
                                    event.getPartialTick(), camera, standardFrustum);
                            renderViews(child, targetDimension);
                            reentrantRenders++;
                            cameraMovedRenders++;
                            viewRendered = true;
                        } else {
                            if (!SodiumCompat.installed() || sodium != null) {
                                minecraft.levelRenderer.renderLevel(
                                        event.getPartialTick(), false, camera, minecraft.gameRenderer,
                                        minecraft.gameRenderer.lightTexture(), view, projection);
                            }
                            // A remote column can straddle the local build frontier. Only replay missing
                            // sections; submitting both meshes produces depth fighting and double glass.
                            boolean insideGrid = SodiumCompat.installed()
                                    ? sodium != null && sodium.built(Mth.floor(eye.x) >> 4,
                                            Mth.floor(eye.y) >> 4, Mth.floor(eye.z) >> 4)
                                    : levelRendererState == null
                                            || levelRendererState.aeroportal$isInsideViewArea(renderEye.x, renderEye.z);
                            if ((sodium != null && sodium.missingSections())
                                    || RemoteTerrainRenderer.shouldDrawRemote(minecraft, mirrorTarget, renderEye,
                                            new Vector3d(cameraPos.x, cameraPos.y, cameraPos.z), insideGrid)) {
                                RemoteTerrainRenderer.render(minecraft, minecraft.level.dimension(), null,
                                        mirrorTarget, renderEye, view, projection, baseProjection, sodium);
                            }
                            // 同维度的远端实体：重入的 `renderLevel` 只画**本地已追踪**的实体，
                            // 出口超出原版追踪距离时那些实体根本不在 `ClientLevel` 里，同样看不到。
                            // 去重由 `RemoteEntityPolicy.shouldDrawMirror` 负责——本地已有的同 UUID 实体
                            // 已经被上面那次 renderLevel 画过，这里必须跳过，否则就是像素级完全重合的重影。
                            PlotRenderer.draw(minecraft, targetDimension, null, renderEye, view, projection,
                                    standardFrustum, partialTick, !SodiumCompat.installed() || sodium != null);
                            RemoteEntityRenderer.renderIntoOffscreen(minecraft,
                                    minecraft.level.dimension().location().toString(), camera, view, projection,
                                    minecraft.renderBuffers().bufferSource(),
                                    event.getPartialTick().getGameTimeDeltaPartialTick(false),
                                    standardFrustum);
                            supplementOffscreenLocalPlayer(
                                    minecraft, portalFb, event.getPartialTick(), camera, ghost,
                                    virtual.position(), angles, poseExact, view, projection, isOuterDepth);
                            if (IrisPortal.installed()) {
                                renderChildViews(minecraft, event, link, camera, view, projection, standardFrustum);
                            }
                            reentrantRenders++;
                            cameraMovedRenders++;
                            viewRendered = true;
                        }
                        } finally {
                            // 防嵌套层或外部钩子改 scissor 后漏出窗口：重申本层 scissor，外层 finally 再统一关闭。
                            if (passFboScissor != null) {
                                RenderSystem.enableScissor(passFboScissor.x(), passFboScissor.y(),
                                        passFboScissor.width(), passFboScissor.height());
                            }
                        }
                    }
                } finally {
                    // 切回主目标与 restoreTarget 前先关离屏 scissor；restoreTarget 随后恢复父层 scissor。
                    if (passFboScissor != null) {
                        RenderSystem.disableScissor();
                    }
                    // These mutations start before rendering (including shader setup and list collection).
                    // Unwind even when opening an inner scope fails.
                    try {
                        if (matrixPushed) {
                            if (WORLD_MATRIX[renderDepth - 1]) {
                                WORLD_MATRIX[renderDepth - 1] = false;
                                modelViewStack.popMatrix();
                            }
                            modelViewStack.popMatrix();
                            RenderSystem.applyModelViewMatrix();
                        }
                    } finally {
                        SectionListLock.clearDepth(renderDepth);
                        if (contextPushed) PortalRenderContext.pop();
                        minecraftAccess.aeroportal$setMainRenderTarget(oldMainTarget);
                        if (levelRendererState != null) {
                            levelRendererState.aeroportal$popPortalRenderState(savedLevelState);
                        } else {
                            minecraft.levelRenderer.prepareCullFrustum(savedCameraPos, savedView, savedProjection);
                        }
                    }
                }
            } finally {
                parentState.restoreTarget();
                Entity parent = incomingCamEntity != null ? incomingCamEntity : minecraft.player;
                if (parent != null) {
                    camera.setup(minecraft.level, parent, isOuterDepth ? wasDetached : incomingCamDetached,
                            isOuterDepth && wasMirrored, partialTick);
                }
                PortalCameraPose.apply(camera, savedCameraPos, incomingCamAngles);
                camera.rotation().set(incomingRotation);
                camera.getLookVector().set(incomingLook);
                camera.getUpVector().set(incomingUp);
                camera.getLeftVector().set(incomingLeft);
                minecraft.getEntityRenderDispatcher().prepare(minecraft.level, camera, minecraft.crosshairPickEntity);
            }

            // 相机与主帧缓冲还原后，在真实主视角的 3D 门面四边形上开启深度测试采样离屏 FBO；
            // 嵌套子门（parentScissor != null）严格裁剪在外层门洞窗口内，最外层主门（parentScissor == null）不受 scissor 影响。
            if (viewRendered && portalFb != null) {
                final TextureTarget drawnFb = portalFb;
                withScissor(parentScissor, () -> PortalSurfaceRenderer.renderFramebufferQuad(
                        portal, savedCameraPos, drawnFb, fbShader, savedView, savedProjection));
            }
            if (viewRendered) {
                // A completed pass proves transient state recovered: reset consecutive-failure streak.
                viewFailureStreak = 0;
                viewFailureRetryAtNanos = 0L;
            }
            return viewRendered ? VIEW_RENDERED : VIEW_FAILED;
        } catch (Throwable t) {
            // Never permanently disable all portal views on one recoverable pass failure.
            // Keep reentrancySupported=true; apply timed 5s->30s->120s backoff and retry automatically.
            noteRenderViewFailure(t);
            return VIEW_FAILED;
        } finally {
            renderDepth--;
        }
    }

    /** Feed snapshots and local chunks into the same child G-buffer, never into completed color. */
    private static void renderShaderView(Minecraft mc, RenderLevelStageEvent event, IrisPortal pass, PortalLink link,
            RemoteDimensionState state, PortalGeometry exit, Camera camera, Vector3d eye, Matrix4f view,
            Matrix4f projection, Frustum frustum, float partial, SodiumView sodium, Vector3d parentEye) {
        var target = link.dimB();
        boolean remote = state != null;
        var blocks = RemoteViewFactory.create(target);
        var origin = BlockPos.containing(eye.x, eye.y, eye.z);
        var biome = blocks.biomeAt(origin);
        Vec3 sky = remote ? Vec3.fromRGB24(RemoteDimensionEnvironmentRenderer.colorsFor(state, biome.getSkyColor(), biome.getFogColor()).skyRgb())
                : mc.level.getSkyColor(camera.getPosition(), partial);
        pass.environment(blocks.getBrightness(LightLayer.BLOCK, origin), blocks.getBrightness(LightLayer.SKY, origin), sky);
        boolean inside = sodium != null && sodium.built(origin.getX() >> 4, origin.getY() >> 4, origin.getZ() >> 4);
        boolean drawTerrain = remote || (sodium != null && sodium.missingSections())
                || RemoteTerrainRenderer.shouldDrawRemote(mc, exit, eye, parentEye, inside);
        IrisPortal.ShadowLayer geometry = (passView, passProjection, passFrustum) -> {
            // During a native stage LevelRenderer already has view on the stack. Snapshot renderers
            // take an explicit view and push it themselves. Do not multiply by the camera twice.
            Matrix4fStack matrices = RenderSystem.getModelViewStack();
            matrices.pushMatrix();
            try {
                matrices.identity();
                RenderSystem.applyModelViewMatrix();
                if (drawTerrain) {
                    RemoteTerrainRenderer.render(mc, target, state, exit, eye, passView, passProjection, passProjection, sodium);
                }
                PlotRenderer.draw(mc, target, state, eye, passView, passProjection, passFrustum, partial, !remote && sodium != null);
                if (!IrisPortal.translucent()) {
                    String previous = IrisPortal.phase();
                    try {
                        IrisPortal.phase("ENTITIES");
                        RemoteEntityRenderer.renderIntoOffscreen(mc, target.location().toString(), camera, passView,
                                passProjection, mc.renderBuffers().bufferSource(), partial, passFrustum);
                    } finally { IrisPortal.phase(previous); }
                }
            } finally {
                matrices.popMatrix();
                RenderSystem.applyModelViewMatrix();
            }
        };
        Runnable layer = () -> geometry.draw(view, projection, frustum);
        pass.layers(layer, layer, geometry);
        if (!remote && sodium != null) {
            // The virtual camera's entity is the ghost ItemEntity, so Iris's hand pass is skipped.
            mc.levelRenderer.renderLevel(event.getPartialTick(), false, camera, mc.gameRenderer,
                    mc.gameRenderer.lightTexture(), view, projection);
        } else {
            try (var environment = remote ? RemoteDimensionEnvironmentRenderer.activate(state, blocks, origin,
                    Math.max(16, mc.options.renderDistance().get() * 16)) : null) {
                IrisPipelines.beginRemote(view, projection, partial);
                IrisPortal.drawLayer(false);
                IrisPipelines.translucentRemote();
                IrisPortal.drawLayer(true);
                IrisPipelines.finishRemote();
            }
            if (remote) {
                crossDimensionFrames++;
                crossDimensionDrawnChunks = RemoteTerrainRenderer.lastDrawnChunks();
            }
        }
        renderChildViews(mc, event, link, camera, view, projection, frustum);
    }

    private static void renderChildViews(Minecraft mc, RenderLevelStageEvent event, PortalLink link,
            Camera camera, Matrix4f view, Matrix4f projection, Frustum frustum) {
        var child = new RenderLevelStageEvent(event.getStage(), mc.levelRenderer, new PoseStack(), view,
                projection, event.getRenderTick(), event.getPartialTick(), camera, frustum);
        renderViews(child, link.dimB());
    }

    /**
     * 离屏渲染 {@code LevelRenderer#renderLevel} 结束、提交离屏 FBO 前，对门内可视范围的
     * {@code LocalPlayer} 执行去重补画（参考 Immersive Portals {@code CrossPortalEntityRenderer}）：
     * 若原版实体循环已在当前层画出 {@code LocalPlayer}，直接跳过避免重影；
     * 若被原版自剔除、区块编译判定或渲染兼容模组跳过，则同步当前层虚拟相机朝向并关闭阴影，
     * 显式绘制 {@code LocalPlayer} 后立即调用 {@code endBatch()} 提交至当前层离屏 FBO，防止跨层滞留串帧。
     */
    private static void supplementOffscreenLocalPlayer(Minecraft minecraft,
                                                       TextureTarget portalFb,
                                                       DeltaTracker deltaTracker,
                                                       Camera camera,
                                                       Entity virtualCameraEntity,
                                                       Vector3d virtualPosition,
                                                       PortalCameraOrientation.YawPitchRoll virtualAngles,
                                                       boolean poseExact,
                                                       Matrix4f view,
                                                       Matrix4f projection,
                                                       boolean isOuterDepth) {
        LocalPlayer player = minecraft.player;
        if (player == null || player.isRemoved() || minecraft.level == null) {
            return;
        }
        boolean alreadyRendered = PortalRenderContext.wasCurrentLayerLocalPlayerRendered();
        if (isOuterDepth) {
            probeLocalPlayerRenderedInPass = alreadyRendered;
        }
        PortalRenderContext.LocalPlayerDecision decision = PortalRenderContext.evaluateCurrentLocalPlayerCached(player);
        if (isOuterDepth && PortalRenderDebugLogger.wantsSnapshot()
                && !PortalRenderContext.outerLocalPlayerProbe().sampled() && decision != null) {
            boolean sectionCompiled = minecraft.level.isOutsideBuildHeight(player.blockPosition().getY())
                    || minecraft.levelRenderer.isSectionCompiled(player.blockPosition());
            PortalRenderContext.recordOuterLocalPlayerProbe(decision, sectionCompiled);
        }

        if (!PortalRenderContext.shouldSupplementOffscreenLocalPlayer(alreadyRendered, decision)) {
            // Same outcome as supplementOffscreenLocalPlayerStep returning false, with no lambda/scope allocations or camera.setup.
            return;
        }

        float partialTick = deltaTracker.getGameTimeDeltaPartialTick(
                !minecraft.level.tickRateManager().isEntityFrozen(player));
        if (poseExact && virtualPosition != null && virtualAngles != null) {
            // 同一 ghost 实体与精确位姿已在入口 setup+apply 建立；内层重入已在各自 finally 恢复，直接重刷精确位姿。
            PortalCameraPose.apply(camera, new Vec3(virtualPosition.x, virtualPosition.y, virtualPosition.z), virtualAngles);
        }

        MultiBufferSource.BufferSource buffers = minecraft.renderBuffers().bufferSource();
        EntityRenderDispatcher dispatcher = minecraft.getEntityRenderDispatcher();
        final ProjectionScope[] entityProjectionScope = new ProjectionScope[1];
        supplementOffscreenLocalPlayerStep(
                alreadyRendered,
                decision,
                () -> {
                    Vec3 camPos = camera.getPosition();
                    double px = Mth.lerp(partialTick, player.xOld, player.getX()) - camPos.x;
                    double py = Mth.lerp(partialTick, player.yOld, player.getY()) - camPos.y;
                    double pz = Mth.lerp(partialTick, player.zOld, player.getZ()) - camPos.z;
                    float rotY = Mth.lerp(partialTick, player.yRotO, player.getYRot());

                    portalFb.bindWrite(false);
                    dispatcher.prepare(minecraft.level, camera, null);
                    dispatcher.setRenderShadow(false);
                    if (minecraft.level.effects().constantAmbientLight()) {
                        Lighting.setupNetherLevel();
                    } else {
                        Lighting.setupLevel();
                    }

                    Matrix4fStack mvStack = RenderSystem.getModelViewStack();
                    mvStack.pushMatrix();
                    mvStack.mul(view);
                    RenderSystem.applyModelViewMatrix();
                    entityProjectionScope[0] = ProjectionScope.renderSystem(
                            ProjectionState.capture(projection, VertexSorting.DISTANCE_TO_ORIGIN));
                    // 刷空 renderLevel 尾段残留顶点后再绘制本层 LocalPlayer，避免不同投影矩阵串帧
                    buffers.endBatch();
                    PoseStack entityPose = new PoseStack();
                    int light = dispatcher.getPackedLightCoords(player, partialTick);
                    dispatcher.render(player, px, py, pz, rotY, partialTick, entityPose, buffers, light);
                },
                () -> {
                    try {
                        buffers.endLastBatch();
                        buffers.endBatch();
                    } finally {
                        dispatcher.setRenderShadow(minecraft.options.entityShadows().get());
                        if (entityProjectionScope[0] != null) {
                            entityProjectionScope[0].close();
                        }
                        RenderSystem.getModelViewStack().popMatrix();
                        RenderSystem.applyModelViewMatrix();
                    }
                },
                isOuterDepth);
    }

    /**
     * 当前层 {@code LocalPlayer} 离屏补画执行器（纯调度逻辑，供实机路径与多层递归单测共用）：
     * 同层已画过则去重跳过；未画过则严格先绘制、再立即提交 {@code endBatch} 刷新并置位当前层标记。
     */
    static boolean supplementOffscreenLocalPlayerStep(boolean alreadyRenderedInPass,
                                                      PortalRenderContext.LocalPlayerDecision decision,
                                                      Runnable drawPlayerAction,
                                                      Runnable endBatchAction,
                                                      boolean isOuterDepth) {
        if (!PortalRenderContext.shouldSupplementOffscreenLocalPlayer(alreadyRenderedInPass, decision)) {
            return false;
        }
        try {
            if (drawPlayerAction != null) {
                drawPlayerAction.run();
            }
        } finally {
            if (endBatchAction != null) {
                endBatchAction.run();
            }
        }
        PortalRenderContext.markCurrentLayerLocalPlayerRendered();
        if (isOuterDepth) {
            probeLocalPlayerSupplemented = true;
        }
        return true;
    }

    /**
     * 沿虚拟相机视线在 {@code distance} 格处取一点，返回它在裁剪空间的 {@code z_ndc}。
     *
     * <p>为什么采样"沿视线"而不是"沿门法向"：诊断要回答的是"远处几何会不会被远平面切掉"，
     * 而远平面作用在视锥上——视线方向上的点才是真正会被远平面截断的那条线。
     * 沿法向取点会落到视锥外，得到的 z_ndc 没有意义。
     *
     * @return {@code z_ndc}；输入退化或 {@code w ≈ 0}（点在相机平面上）时返回 {@link Double#NaN}
     */
    static double clipZ(Matrix4f projection, Matrix4f view, Vector3d eye, Vector3d forward, double distance) {
        if (projection == null || view == null || eye == null || forward == null) {
            return Double.NaN;
        }
        Vector4f world = new Vector4f(
                (float) (forward.x * distance),
                (float) (forward.y * distance),
                (float) (forward.z * distance),
                1.0f);
        Vector4f clip = projection.transform(view.transform(world));
        if (!Float.isFinite(clip.w) || Math.abs(clip.w) < 1.0e-6f) {
            return Double.NaN;
        }
        return clip.z / clip.w;
    }

    /**
     * 客户端第三方地形/渲染引擎的存在性摘要（只算一次）。
     *
     * <p><b>为什么快照里必须有它：</b>区块可见性走哪条路径完全取决于这一位——
     * 装了 Sodium/Embeddium 之后原版 {@code ViewArea.sections} 不再是地形真源，
     * 当前实现（遍历 ViewArea）在那条路径上会收到空列表。没有这条读数，
     * "门内全黑"会被误判成视锥问题，而不是"根本没有区段对象"。
     */
    static String environmentSummary() {
        String cached = probeEnvironment;
        if (cached != null) {
            return cached;
        }
        String built;
        try {
            built = "sodium=" + modPresence("sodium")
                    + " embeddium=" + modPresence("embeddium")
                    + " iris=" + modPresence("iris")
                    + " flywheel=" + modPresence("flywheel")
                    + " veil=" + modPresence("veil")
                    + " modernui=" + modPresence("modernui");
        } catch (Throwable modListUnavailable) {
            built = "unavailable";
        }
        probeEnvironment = built;
        return built;
    }

    private static String modPresence(String modId) {
        try {
            return net.neoforged.fml.ModList.get().isLoaded(modId) ? "present" : "absent";
        } catch (Throwable notReady) {
            return "unknown";
        }
    }

    private static AABB portalBoundingBox(PortalGeometry portal) {
        Vector3d[] c = PortalSurfaceRenderer.quadCorners(portal);
        double minX = Double.POSITIVE_INFINITY, minY = Double.POSITIVE_INFINITY, minZ = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY, maxZ = Double.NEGATIVE_INFINITY;
        for (Vector3d v : c) {
            minX = Math.min(minX, v.x);
            minY = Math.min(minY, v.y);
            minZ = Math.min(minZ, v.z);
            maxX = Math.max(maxX, v.x);
            maxY = Math.max(maxY, v.y);
            maxZ = Math.max(maxZ, v.z);
        }
        return new AABB(minX, minY, minZ, maxX, maxY, maxZ);
    }

    static boolean projectionMatricesEqual(Matrix4f expected, Matrix4f actual) {
        return expected != null && actual != null && expected.equals(actual);
    }

    /** 局部递归投影状态：每层持有自己的矩阵快照，避免 RenderSystem 单槽 backup 被嵌套覆盖。 */
    record ProjectionState(Matrix4f projection, VertexSorting sorting) {
        static ProjectionState capture(Matrix4f projection, VertexSorting sorting) {
            return new ProjectionState(new Matrix4f(projection), sorting);
        }

        static ProjectionState captureCurrent() {
            return capture(RenderSystem.getProjectionMatrix(), RenderSystem.getVertexSorting());
        }

        void apply() {
            RenderSystem.setProjectionMatrix(new Matrix4f(projection), sorting);
        }
    }

    /** 可嵌套、异常安全的投影 scope；构造时先捕获父状态，再写入当前门层状态。 */
    static final class ProjectionScope implements AutoCloseable {
        private final ProjectionState saved;
        private final java.util.function.Consumer<ProjectionState> setter;
        private boolean closed;

        ProjectionScope(java.util.function.Supplier<ProjectionState> capture,
                        java.util.function.Consumer<ProjectionState> setter,
                        ProjectionState portal) {
            this.saved = capture.get();
            this.setter = setter;
            setter.accept(portal);
        }

        static ProjectionScope renderSystem(ProjectionState portal) {
            return new ProjectionScope(ProjectionState::captureCurrent, ProjectionState::apply, portal);
        }

        @Override
        public void close() {
            if (!closed) {
                closed = true;
                setter.accept(saved);
            }
        }
    }

    /**
     * 候选门视锥过滤分派：
     * 主画面（{@code currentDepth == 0}）使用主相机视锥；离屏递归层（{@code currentDepth >= 1}）
     * 严禁调用主相机视锥，只认当前层虚拟相机未斜切的 {@code virtualStandardFrustum}。
     */
    static boolean shouldCullCandidatePortal(int currentDepth,
                                             PortalGeometry portal,
                                             Vector3d cameraPos,
                                             Frustum mainFrustum,
                                             Frustum virtualStandardFrustum) {
        if (currentDepth <= 0) {
            return shouldCullByMainFrustum(portal, cameraPos, mainFrustum);
        }
        return shouldCullByFrustum(portal, cameraPos, virtualStandardFrustum);
    }

    /**
     * 主视锥门框剔除判据（供单测与主画面渲染路径共用）。
     *
     * <p>贴近门平面（&lt; 1.5 格）或相机 1 格保护盒与膨胀门框相交时禁止剔除，
     * 避免近平面相交或大斜视角下把整扇门错判为不可见（{@code rendered=0}）。
     */
    static boolean shouldCullByMainFrustum(PortalGeometry portal, Vector3d cameraPos, Frustum frustum) {
        return shouldCullByFrustum(portal, cameraPos, frustum);
    }

    static boolean shouldCullByFrustum(PortalGeometry portal, Vector3d cameraPos, Frustum frustum) {
        if (portal == null || cameraPos == null || frustum == null) {
            return false;
        }
        double distanceToPlane = Math.abs(portal.signedDistance(cameraPos));
        if (distanceToPlane < NEAR_PORTAL_DISTANCE) {
            return false;
        }
        AABB portalBox = portalBoundingBox(portal).inflate(1.0);
        AABB cameraBox = new AABB(
                cameraPos.x - 1.0, cameraPos.y - 1.0, cameraPos.z - 1.0,
                cameraPos.x + 1.0, cameraPos.y + 1.0, cameraPos.z + 1.0);
        if (portalBox.intersects(cameraBox)) {
            return false;
        }
        return !frustum.isVisible(portalBox);
    }

    /**
     * 当前层统一斜近裁剪面：平常沿出口外法线略微前推（受近距离保护约束）。
     * LocalPlayer 碰撞箱跨过本层入口门洞时，仅将本层出口面退让最多 0.55 格；
     * 地形、常规实体与补画始终共享同一个投影，近眼时限幅以保持正常深度顺序。
     */
    static Matrix4f obliqueProjection(Matrix4f baseProjection, PortalGeometry source,
                                      PortalGeometry destination, Vector3d cameraEye, Quaternionf viewRotation,
                                      AABB localPlayerBox, Vector3d localPlayerPosition, boolean recordProbe) {
        Matrix4f projection = new Matrix4f(baseProjection);
        if (recordProbe) {
            lastObliqueApplied = false;
        }
        // 提前复位：下面有几条 return 分支根本不调用 applyIfPossible，
        // 不复位就会把上一扇门的 farScale 当成这一扇的读数。
        ObliqueProjection.lastFarScale = 1.0f;
        if (destination == null) {
            return projection;
        }
        double dist = Math.abs(destination.signedDistance(cameraEye));
        // source/destination belong to the layer being entered. The RenderContext stack still holds
        // its parent here; consulting that parent would incorrectly propagate a retreat into child layers.
        double effectiveOffset = LocalPlayerPortalClip.forwardOffset(
                effectiveObliqueForwardOffset(destination, dist), source, destination,
                localPlayerBox, localPlayerPosition, cameraEye);
        Vector4f rawPlane = ObliqueProjection.destinationClipPlane(
                destination, cameraEye, viewRotation, effectiveOffset);
        Vector4f plane = ObliqueProjection.ensureForwardHalfSpace(rawPlane);
        // 诊断快照：内裁剪平面方程与实际前推量（确保 C < 0，掠射时跳过）
        if (recordProbe) {
            if (PortalRenderDebugLogger.wantsSnapshot()) {
                probeClipPlane = PortalRenderDebug.plane(plane);
            }
            probeClipOffset = effectiveOffset;
        }
        if (plane == null) {
            return projection;
        }
        // 除前向射线外，还要校验"出口门槛前方地面"：微俯视时被斜近平面切穿的正是这几格草地，
        // 而它们不在相机视线方向上，前向采样抓不到（见 ObliqueProjection 的重载注释）。
        Matrix4f validated = ObliqueProjection.applyValidatedOrNull(baseProjection, plane, viewRotation,
                cameraEye, ObliqueProjection.thresholdGroundSamples(destination));
        if (validated == null) {
            return projection;
        }
        if (recordProbe) {
            lastObliqueApplied = true;
        }
        return validated;
    }

    /**
     * 计算当前出口门的斜裁剪平面法向偏移量：
     * 对于 {@code .500} 居中落面的黑曜石门框（本身无方块表面共面），或相机贴近门面进入半格框体范围内
     * （{@code dist < 0.65}）时收紧至 {@code 0.0}，避免斜裁剪把出口黑曜石柱体劈出天空裂隙。
     */
    static double effectiveObliqueForwardOffset(PortalGeometry destination, double observerDistance) {
        if (destination == null || !Double.isFinite(observerDistance) || observerDistance < 0.0) {
            return 0.0;
        }
        if (PortalRenderDebug.frameHalfThickness(destination) > 0.0 || observerDistance < 0.65) {
            return 0.0;
        }
        return ObliqueProjection.safeForwardOffset(OBLIQUE_CLIP_FORWARD_OFFSET, observerDistance);
    }

    /**
     * 跨维度地形：把服务端下发的高度场画成网格。
     *
     * <p>绕开 ClientLevel（它强制要求 ClientPacketListener），代价是没有真实光照与方块细节，
     * 先拿到「透视里确实是对侧地形」这个可验证结果。
     */
    private static void drawRemoteTerrain(VertexConsumer consumer, Matrix4f matrix, PortalLink link,
                                          PortalGeometry portalA, PortalGeometry portalB) {
        RemoteTerrainCache.Terrain terrain = RemoteTerrainCache.get(link.dimB().location().toString());
        if (terrain == null || terrain.heights().length == 0) {
            return;
        }
        int size = terrain.size();
        // size 与 heights 是 payload 里两个独立字段，解码端不保证一致；
        // 按 i*size+j 索引前必须自校验，否则损坏包会直接 AIOOBE。
        if (size <= 0 || terrain.heights().length != size * size) {
            return;
        }
        boolean drew = false;
        double minX = Double.MAX_VALUE, minY = Double.MAX_VALUE, minZ = Double.MAX_VALUE;
        double maxX = -Double.MAX_VALUE, maxY = -Double.MAX_VALUE, maxZ = -Double.MAX_VALUE;

        for (int i = 0; i < size; i++) {
            for (int j = 0; j < size; j++) {
                int height = terrain.heights()[i * size + j];
                Vector3d[] column = RemoteTerrainMath.columnGeometry(
                        portalA, portalB,
                        terrain.baseX(), terrain.baseY(), terrain.baseZ(),
                        i, j, height, SKIRT_DEPTH, 1.0);
                if (column == null) {
                    continue;
                }
                float shade = 0.35f + Math.min(0.65f, Math.max(0f, height / 40.0f));
                float[] colour = new float[]{0.15f, shade * 0.6f, 1.0f};
                for (int k = 0; k < 4; k++) {
                    Vector3d p1 = column[k];
                    Vector3d p2 = column[(k + 1) % 4];
                    line(consumer, matrix,
                            (float) p1.x, (float) p1.y, (float) p1.z,
                            (float) p2.x, (float) p2.y, (float) p2.z,
                            0, 1, 0, colour);
                }
                Vector3d top = column[0];
                Vector3d bottom = column[4];
                line(consumer, matrix,
                        (float) top.x, (float) top.y, (float) top.z,
                        (float) bottom.x, (float) bottom.y, (float) bottom.z,
                        0, 1, 0, colour);
                for (Vector3d corner : column) {
                    minX = Math.min(minX, corner.x); maxX = Math.max(maxX, corner.x);
                    minY = Math.min(minY, corner.y); maxY = Math.max(maxY, corner.y);
                    minZ = Math.min(minZ, corner.z); maxZ = Math.max(maxZ, corner.z);
                }
                drew = true;
            }
        }
        if (drew) {
            crossDimensionFrames++;
            lastTerrainBox = String.format("x[%.1f,%.1f] y[%.1f,%.1f] z[%.1f,%.1f]",
                    minX, maxX, minY, maxY, minZ, maxZ);
        }
    }

    /** B 维度坐标 -> A 维度坐标（PortalTransform 的逆变换，见 RemoteTerrainMath）。 */
    private static Vector3d mapToSource(PortalGeometry portalA, PortalGeometry portalB,
                                        double x, double y, double z) {
        return RemoteTerrainMath.toSourceFrame(portalA, portalB, x, y, z);
    }

    /** 画门框：四条边，用 lines 渲染类型。 */
    private static boolean isFinite(Vec3 v) {
        return Double.isFinite(v.x) && Double.isFinite(v.y) && Double.isFinite(v.z);
    }

    private static void drawOutline(VertexConsumer consumer, Matrix4f matrix, PortalGeometry geometry, float[] color) {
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

        Vector3d n = geometry.normal();
        float nx = (float) n.x;
        float ny = (float) n.y;
        float nz = (float) n.z;

        float ax = x0, ay = y0, az = z0;
        float bx = x0 + wx, by = y0 + wy, bz = z0 + wz;
        float cx = x0 + wx + hx, cy = y0 + wy + hy, cz = z0 + wz + hz;
        float dx = x0 + hx, dy = y0 + hy, dz = z0 + hz;

        line(consumer, matrix, ax, ay, az, bx, by, bz, nx, ny, nz, color);
        line(consumer, matrix, bx, by, bz, cx, cy, cz, nx, ny, nz, color);
        line(consumer, matrix, cx, cy, cz, dx, dy, dz, nx, ny, nz, color);
        line(consumer, matrix, dx, dy, dz, ax, ay, az, nx, ny, nz, color);
    }

    private static void line(VertexConsumer consumer, Matrix4f matrix,
                             float x1, float y1, float z1, float x2, float y2, float z2,
                             float nx, float ny, float nz, float[] color) {
        vertex(consumer, matrix, x1, y1, z1, nx, ny, nz, color);
        vertex(consumer, matrix, x2, y2, z2, nx, ny, nz, color);
    }

    private static void vertex(VertexConsumer consumer, Matrix4f matrix, float x, float y, float z,
                               float nx, float ny, float nz, float[] color) {
        consumer.addVertex(matrix, x, y, z)
                .setColor(color[0], color[1], color[2], 1.0f)
                .setNormal(nx, ny, nz);
    }
}
