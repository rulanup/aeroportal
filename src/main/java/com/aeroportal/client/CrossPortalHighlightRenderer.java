package com.aeroportal.client;

import com.aeroportal.AeroPortals;
import com.aeroportal.portal.PortalTransform;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import java.util.List;
import java.util.Optional;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import org.joml.Matrix4f;
import org.joml.Vector3d;
import org.lwjgl.opengl.GL11;

/**
 * 穿门准星指向远端方块时，在<b>源世界</b>对应位置画一圈原版风格的黑色选框，
 * 并在挖掘进行中叠一层原版的破坏裂纹。
 *
 * <h2>为什么必须画在源世界，而不是远端世界</h2>
 * <p>门内画面是离屏 FBO 重入渲染出来的"贴图"，真正的几何仍在出口侧。若把选框画在出口侧，
 * 它要么落在离屏通道里（被门面深度/裁剪吃掉），要么要参与一次虚拟相机变换——两种做法都会
 * 让选框与门内看到的方块错开几像素。这里改成把方块形状经 {@link PortalTransform#mapPosition}
 * <b>反向映射回源世界</b>（与跨维度地形渲染 {@code RemoteTerrainMath} 同一条数学），
 * 于是选框就是一个普通的世界空间线框，跟着门一起动。裂纹覆层同理。
 *
 * <h2>为什么两段都必须临时关深度测试</h2>
 * <p>门面由 {@code PortalRenderHook}（{@code @SubscribeEvent} 默认 NORMAL 优先级）在
 * {@code PortalSurfaceRenderer#renderFramebufferQuad} 里绘制，那里连着做了
 * {@code _enableDepthTest()} + {@code depthFunc(GL_LESS)} + {@code _depthMask(true)}——
 * <b>门平面被写进了深度缓冲</b>。而这里两段画的都是经 {@link PortalTransform#mapPosition}
 * 反向映射回源世界的几何，映射是刚体变换、保距：门内看到的东西在出口侧门面<b>之后</b>，
 * 镜像回来就必然在源门面<b>之后</b>。于是只要深度测试开着，这些片元对着门平面那份更近的深度
 * 一律 {@code GL_LEQUAL} 必败、整片被丢弃：选框表现为"准星对了但没有框"，裂纹表现为
 * "挖了半天方块一点没变"。关掉深度后两者恒可见；代价是不会被门框/挡在前面的方块正确遮挡，
 * 而这是原版选框本身就不做的取舍。
 *
 * <h2>为什么裂纹<b>先</b>画、选框<b>后</b>画</h2>
 * <p>这个顺序现在不再由"两段对深度的要求相反"决定（两段都要关），而是保留成
 * "先画带纹理的面片、再画线框"的稳定次序：线框最后落笔，不会被同帧的面片盖住。
 * 两段各自把 {@code disableDepthTest()} / {@code enableDepthTest()} 关在自己的
 * {@code try/finally} 里，任何一段提前 return 或抛异常都不会把"深度测试关闭"漏给同一帧
 * 之后的渲染——那会让别的模组的 HUD/世界层全部不做深度判定。顺序也与原版一致：
 * 原版的裂纹是区块渲染阶段画在方块上的，选框在其后由 {@code LevelRenderer#renderHitOutline} 补上。
 *
 * <h2>为什么收尾要顺手复位 {@code depthFunc}</h2>
 * <p>{@code PortalSurfaceRenderer#renderFramebufferQuad} 把 {@code depthFunc} 改成
 * {@code GL_LESS} 之后<b>没有</b>在它的 finally 里还原（那边只还了 blend/cull/depthMask），
 * 而原版默认是 {@code GL_LEQUAL}——这份脏状态会一直留到本帧结束。我们既然已经在动深度状态，
 * 就顺手把比较函数复位成原版默认值，别让后续渲染层继承一个非默认的 {@code depthFunc}。
 *
 * <h2>两段各自 try/catch</h2>
 * <p>裂纹是纯视觉层，选框则是"准星到底指着哪一格"的反馈，任何一段抛异常都不该把另一段吞掉。
 * 裂纹失败只让这一帧少一层纹理（因此<b>不</b>作废拾取缓存——那会让下一 tick 目标消失、
 * 正在进行的挖掘会话立刻 ABORT，代价远大于少画一层裂纹）；选框失败才作废缓存。
 *
 * <p>优先级 {@link EventPriority#LOWEST}：让其它 {@code RenderLevelStageEvent} 监听者先把各自
 * 的批次画完，避免我们在 {@code endBatch} 之后还有人往同一个 buffer 里写。
 */
@EventBusSubscriber(modid = AeroPortals.MODID, value = Dist.CLIENT)
public final class CrossPortalHighlightRenderer {

    /** 原版选框色（{@code LevelRenderer.renderHitOutline} 的 {@code 0.0F, 0.0F, 0.0F, 0.4F}）。 */
    private static final float[] OUTLINE_COLOR = {0.0F, 0.0F, 0.0F, 0.4F};

    /**
     * 裂纹阶段的上界（含）。
     *
     * <p>{@code ModelBakery.DESTROY_TYPES} 是 10 项列表，合法下标 0..9，越界会直接
     * {@link IndexOutOfBoundsException}；而 {@link CrossPortalDigging#progressPercent()} 的
     * 读数区间是 0..10（10 = 已到 FINISH 判定线）。两者差 1，且 10 会溢出成 10 项列表的第 11 项。
     */
    private static final int MAX_BREAK_STAGE = 9;

    /**
     * 裂纹段异常诊断的限流窗口（tick）。
     *
     * <p>裂纹失败通常是"每帧都失败"，不限流会把日志刷成一片并拖慢渲染线程；100 tick（约 5 秒）
     * 一条既足够让实机排查看到变化，又不会污染日志。
     */
    private static final long BREAK_FAILURE_LOG_INTERVAL_TICKS = 100L;

    /**
     * 上次打印裂纹失败诊断的 tick，{@link Long#MIN_VALUE} 表示"还没打过"。
     *
     * <p>只在渲染线程读写（{@code RenderLevelStageEvent} 只在渲染线程触发），因此不需要 volatile。
     */
    private static long lastBreakFailureLogTick = Long.MIN_VALUE;

    /** 盒子的 12 条边；角点索引按位解释（bit0 = x，bit1 = y，bit2 = z）。 */
    private static final int[][] EDGES = {
            {0, 1}, {2, 3}, {4, 5}, {6, 7},
            {0, 2}, {1, 3}, {4, 6}, {5, 7},
            {0, 4}, {1, 5}, {2, 6}, {3, 7}
    };

    private CrossPortalHighlightRenderer() {
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public static void onRenderLevel(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_TRANSLUCENT_BLOCKS) {
            return;
        }
        // 只在主通道画：离屏通道里的相机是虚拟相机，源世界的镜像坐标对它没有意义，
        // 而且那样每扇门都会重复画一遍同一个框。
        if (PortalRenderHook.currentRenderDepth() != 0) {
            return;
        }
        Optional<CrossPortalPick.Target> maybeTarget = CrossPortalPick.current();
        if (maybeTarget.isEmpty()) {
            return;
        }
        CrossPortalPick.Target target = maybeTarget.get();
        if (target.srcGeometry() == null || target.dstGeometry() == null) {
            return;
        }
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft == null || minecraft.level == null) {
            return;
        }
        PoseStack pose = event.getPoseStack();
        Camera camera = event.getCamera();
        Vec3 cameraPos = camera.getPosition();
        MultiBufferSource.BufferSource buffers = minecraft.renderBuffers().bufferSource();
        pose.pushPose();
        try {
            pose.translate(-cameraPos.x, -cameraPos.y, -cameraPos.z);
            // 顺序固定：先裂纹（面片）、后选框（线框），线框最后落笔不会被面片盖住；
            // 两段都关深度测试，各自成对恢复（见类注释）。
            renderBreaking(pose, target);
            renderOutline(pose, target, buffers);
        } finally {
            pose.popPose();
        }
    }

    /**
     * 画挖掘裂纹覆层（{@code CrossPortalBreakOverlay} 负责实际的贴图面片）。
     *
     * <p><b>深度测试必须关掉。</b>门面（{@code PortalRenderHook}，NORMAL 优先级）以
     * {@code depthFunc(GL_LESS)} + {@code depthMask(true)} 在门平面写了深度，而裂纹面片按
     * {@link PortalTransform#mapPosition} 保距映射回来必然落在门面<b>之后</b>：{@code GL_LEQUAL}
     * 对着门平面那份更近的深度必败，整片片元被丢弃——这就是"生存模式挖了半天一点裂纹都没有"
     * 的根因。选框一直看得见，恰恰是因为它关掉了深度测试；裂纹此前漏了同一条，于是只有它消失。
     *
     * <p>阶段换算：{@link CrossPortalDigging#progressPercent()} 是 0..10，裂纹纹理是 0..9，
     * 所以先减 1 再显式夹到 {@code [0, 9]}。{@code progress == 1} <b>要</b>画（减 1 得 stage 0，
     * 即第一档裂纹，overlay 侧明确支持 stage 0）：跳过它会让挖掘的前 1/10 完全没有视觉反馈，
     * 看上去像"按下去没反应"。只有 {@code progress <= 0}（还没挖动）才不画。
     * 夹取而不是直接减：进度读数在"刚 FINISH 但会话尚未清账"的窗口里可能读到 10，
     * 减 1 得 9 尚在界内，但一旦将来进度口径变成 0..11 或 0..100，未夹取的写法就会直接越界崩渲染线程。
     */
    /**
     * 是否应该绘制破坏裂纹（**包可见纯函数**，供单测钉真值表）。
     *
     * <p>渲染类在纯 JUnit 下起不来（需要 GL 上下文与 `Dist.CLIENT` 类初始化），所以把判据抽成
     * 纯函数是唯一能自动化的锁。判据三条：
     * <ol>
     *   <li>{@code active}：没有跨门挖掘会话就不画；</li>
     *   <li>{@code progress > 0}：还没挖动（第一 tick）不画——原版这个阶段也什么都不画。</li>
     *       注意 {@code progress == 1} 是**要画**的：减 1 得 stage 0，就是第一档裂纹；</li>
     *   <li>{@code creative}：创造模式**不画**。原版创造一击即碎、从不走进度条，屏幕上
     *       不会出现 destroy_stage 贴图；而我们的隔门挖掘为了「创造不该等生存时长」把
     *       breakTicks 设成 1（{@code CrossPortalDigging:521}），begin 后第一个 tick 就进
     *       finishing，而 {@code progressPercent()} 在 finishing 时直通 10 → stage 9 → 满格裂纹。</li>
     * </ol>
     * <p>判据用 {@code hasInfiniteMaterials()}（= abilities.instabuild）而不是 isCreative()：
     * 它与 {@code CrossPortalDigging.begin()} 里决定 breakTicks 的那一条同源，两处不会漂移。
     */
    static boolean shouldDrawBreaking(boolean active, int progress, boolean creative) {
        return active && progress > 0 && !creative;
    }

    private static void renderBreaking(PoseStack pose, CrossPortalPick.Target target) {
        // **创造模式不画破坏裂纹。**
        //
        // 原版创造模式是一击即碎（ServerPlayerGameMode#destroyBlock 直接 removeBlock），
        // 根本不走进度条，屏幕上从来不会出现 destroy_stage 贴图。
        // 而我们的隔门挖掘为了「创造不该等生存时长」把 breakTicks 设成 1
        // （CrossPortalDigging:521），于是 begin() 后的第一个 tick 就满足
        // now - startTick >= 1 进入 finishing，而 progressPercent() 在 finishing 时
        // **直接返回 10** → stage = 9 → 画满格裂纹。
        // 实机表现就是「创造模式下点一下对面的方块，整块立刻铺满裂纹」。
        //
        // 判据用 hasInfiniteMaterials()（= abilities.instabuild）而不是 isCreative()：
        // 它与 CrossPortalDigging.begin() 里决定 breakTicks 的那一条同源，两处不会漂移。
        Minecraft minecraft = Minecraft.getInstance();
        boolean creative = minecraft == null || minecraft.player == null
                || minecraft.player.hasInfiniteMaterials();
        int progress = CrossPortalDigging.progressPercent();
        if (!shouldDrawBreaking(CrossPortalDigging.isActive(), progress, creative)) {
            // progress <= 0 = 还没挖动（第一 tick）。原版这个阶段也什么都不画。
            // 注意 progress == 1 是**要画**的：减 1 得 stage 0，就是第一档裂纹。
            return;
        }
        int stage = Math.min(MAX_BREAK_STAGE, Math.max(0, progress - 1));
        try {
            // 与选框一致地关掉深度测试：裂纹面片必然落在门面之后（见方法注释）。
            // 与下面的 finally 成对，保证无论中途是否抛异常，退出时深度测试都是"开启"。
            RenderSystem.disableDepthTest();
            // 只 disableDepthTest 是**不够**的：crumbling 用的 RenderType 自带 depthTestState
            // （CompositeState 默认 LEQUAL_DEPTH_TEST），而 RenderType#draw 会在 flush 时
            // setupRenderState() 把深度测试重新打开、并把 depthFunc 设成 LEQUAL——
            // 我们在批处理外面关掉的开关会被这一下覆盖掉。
            //
            // 把窗口深度范围压成 [0,0] 才是真正管用的：所有裂纹片元的窗口深度都被钉到 0.0，
            // 对任何已存深度都满足 LEQUAL，无论 RenderType 怎么设置深度状态。
            // crumbling 的写掩码是 COLOR_WRITE（不写深度），所以这次压缩不会污染深度缓冲。
            // 代价与选框一致：裂纹不再被门框遮挡——这是「能看见」的必要取舍。
            GL11.glDepthRange(0.0, 0.0);
            CrossPortalBreakOverlay.render(pose, target, stage);
        } catch (RuntimeException broken) {
            // 渲染期异常绝不能冒回 LevelRenderer：一帧抛出去就是整块画面黑掉。
            // 这里刻意**不**作废拾取缓存：裂纹只是视觉层，而 invalidate 会让下一 tick
            // 目标变空、正在进行的挖掘会话被 ABORT 掉，代价远大于少画一层裂纹。
            // 但"裂纹还是不出现"在实机上没有任何别的观测入口，所以留一条限流 debug：
            // overlay 的吞异常计数 + 准星拾取的最近判定原因，一起打在同一行里。
            logBreakFailure(target, stage, broken);
        } finally {
            // 恢复深度测试，并把 depthFunc 复位成原版默认的 GL_LEQUAL：
            // PortalSurfaceRenderer#renderFramebufferQuad 把比较函数改成 GL_LESS 之后没有还原，
            // 不顺手复位就会把这份脏状态漏给同一帧后面的渲染层。
            GL11.glDepthRange(0.0, 1.0);
            RenderSystem.enableDepthTest();
            RenderSystem.depthFunc(GL11.GL_LEQUAL);
        }
    }

    /**
     * 裂纹段异常的一次限流诊断输出（每 {@value #BREAK_FAILURE_LOG_INTERVAL_TICKS} tick 最多一条）。
     *
     * <p>裂纹是"画不出来也不报错"的视觉层：异常被吞掉、几何被深度丢弃、远端区块没就绪，
     * 三种原因在屏幕上完全一样——都是没有裂纹。实机排查只能靠这一行日志区分，所以它把
     * {@code CrossPortalBreakOverlay.suppressedFailures()}（被吞掉的渲染异常计数）与
     * {@code CrossPortalPick.lastReason()}（准星拾取的最近判定原因）绑在一起打出来，
     * 再补上阶段、远端坐标与维度、异常本身。
     */
    private static void logBreakFailure(CrossPortalPick.Target target, int stage, RuntimeException broken) {
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft == null || minecraft.level == null) {
            return;
        }
        long now = minecraft.level.getGameTime();
        if (lastBreakFailureLogTick != Long.MIN_VALUE
                && now - lastBreakFailureLogTick < BREAK_FAILURE_LOG_INTERVAL_TICKS) {
            return;
        }
        lastBreakFailureLogTick = now;
        String remotePos = target.remotePos() == null ? "?" : target.remotePos().toShortString();
        String remoteDim = target.remoteDimension() == null
                ? "?" : target.remoteDimension().location().toString();
        AeroPortals.LOGGER.debug(
                "cross-portal break overlay failed at tick {} (stage={}, remote={} in {}, "
                        + "suppressed={}, pick={}): {}",
                now, stage, remotePos, remoteDim,
                CrossPortalBreakOverlay.suppressedFailures(), CrossPortalPick.lastReason(),
                broken.toString());
    }

    /**
     * 画黑色选框线框。
     *
     * <p>{@code disableDepthTest()} 只包在这一段里：{@code finally} 保证无论中途是否
     * 提前 return / 抛异常，深度测试都会回到默认的"开启"，不给同一帧后面的渲染留下脏状态。
     */
    private static void renderOutline(PoseStack pose, CrossPortalPick.Target target,
                                      MultiBufferSource.BufferSource buffers) {
        try {
            RenderSystem.disableDepthTest();
            // 形状要按<b>远端</b>视图取：本地 Level 里那一格可能是空气或另一块方块，
            // 拿它算形状会画出与实际目标不同的轮廓（例如远处是台阶、本地是同位置的石英）。
            VoxelShape shape = target.remoteState().getShape(
                    RemoteViewFactory.create(target.remoteDimension()), target.remotePos());
            if (shape == null || shape.isEmpty()) {
                return;
            }
            VertexConsumer consumer = buffers.getBuffer(RenderType.lines());
            List<AABB> boxes = shape.toAabbs();
            for (AABB box : boxes) {
                drawBox(consumer, pose, target, box);
            }
        } catch (RuntimeException broken) {
            // 渲染期异常绝不能冒回 LevelRenderer：一帧抛出去就是整块画面黑掉。
            // 顺手作废拾取缓存，下一 tick 重新判定，避免每帧都踩同一个坏数据。
            CrossPortalPick.invalidate();
        } finally {
            // 顺序不能反：{@code RenderType.lines()} 的 CompositeState 用的是默认
            // {@code LEQUAL_DEPTH_TEST}，{@code draw()} 时先 setupRenderState()（enable + LEQUAL），
            // 收尾再 clearRenderState()（**disable**DepthTest + depthFunc(LEQUAL)）。
            // 所以 endBatch 必须在**前**：先 flush，再把深度测试恢复成开启。
            // 反过来的话（先 enable 后 endBatch），本帧后续所有绘制层——destroyProgress 裂纹、
            // renderHitOutline、云、天气、其它模组的世界层——都会失去深度判定，出现「隔墙全可见」。
            buffers.endBatch(RenderType.lines());
            RenderSystem.enableDepthTest();
            RenderSystem.depthFunc(GL11.GL_LEQUAL);
        }
    }

    /**
     * 把一个远端世界里的 {@link AABB} 画成 12 条线段。
     *
     * <p>角点先映射再连线（而不是先连线再映射）：映射是刚体变换，两者等价，但先映射能一次性
     * 把 8 个角点全部校验完——任一角点算出非有限值时整块跳过，不会出现"半个框"。
     */
    private static void drawBox(VertexConsumer consumer, PoseStack pose,
                                CrossPortalPick.Target target, AABB box) {
        // toAabbs() 返回的是**方块局部**坐标（0..1），不是世界坐标。
        // 直接送进 mapPosition 会把整个框画到「远端世界原点 (0,0,0) 的镜像」附近，
        // 表现为准星明明指着门内方块、轮廓却飘在门洞外的空中。
        // 原版 LevelRenderer#renderShape 也是把 blockPos 的整数部分当偏移加回去的。
        BlockPos base = target.remotePos();
        Vector3d[] corners = new Vector3d[8];
        for (int i = 0; i < 8; i++) {
            double x = base.getX() + ((i & 1) == 0 ? box.minX : box.maxX);
            double y = base.getY() + ((i & 2) == 0 ? box.minY : box.maxY);
            double z = base.getZ() + ((i & 4) == 0 ? box.minZ : box.maxZ);
            Vector3d mapped = PortalTransform.mapPosition(target.dstGeometry(), target.srcGeometry(),
                    new Vector3d(x, y, z));
            if (mapped == null || !isFinite(mapped)) {
                return;
            }
            corners[i] = mapped;
        }
        for (int[] edge : EDGES) {
            line(consumer, pose, corners[edge[0]], corners[edge[1]]);
        }
    }

    private static void line(VertexConsumer consumer, PoseStack pose, Vector3d a, Vector3d b) {
        Vector3d normal = new Vector3d(b).sub(a);
        if (normal.lengthSquared() < 1.0e-12) {
            // 退化边（零长度）：RenderType.lines() 不校验法线精确性，但不能是 0 向量，
            // 否则法线归一化会产出 NaN 并让整批顶点被判非法。
            normal.set(0.0, 1.0, 0.0);
        } else {
            normal.normalize();
        }
        float nx = (float) normal.x;
        float ny = (float) normal.y;
        float nz = (float) normal.z;
        // 1.21 的顶点 API 是 addVertex/setColor/setNormal（旧名 vertex/color/normal 已移除），
        // 与仓库既有范式 ClientPortalCreationPreview#line 完全一致。
        // 法线不传 PoseStack.Pose：RenderType.lines() 不做光照，单位向量足够，也少一次矩阵乘。
        Matrix4f matrix = pose.last().pose();
        consumer.addVertex(matrix, (float) a.x, (float) a.y, (float) a.z)
                .setColor(OUTLINE_COLOR[0], OUTLINE_COLOR[1], OUTLINE_COLOR[2], OUTLINE_COLOR[3])
                .setNormal(nx, ny, nz);
        consumer.addVertex(matrix, (float) b.x, (float) b.y, (float) b.z)
                .setColor(OUTLINE_COLOR[0], OUTLINE_COLOR[1], OUTLINE_COLOR[2], OUTLINE_COLOR[3])
                .setNormal(nx, ny, nz);
    }

    private static boolean isFinite(Vector3d v) {
        return Double.isFinite(v.x) && Double.isFinite(v.y) && Double.isFinite(v.z);
    }
}
