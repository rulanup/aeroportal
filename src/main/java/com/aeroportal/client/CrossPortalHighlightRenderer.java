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
 * <h2>为什么必须临时关深度测试</h2>
 * <p>门面（或门面后绘制的半透明层）已经写了深度缓冲，而镜像回来的方块轮廓按定义落在门面
 * <b>之后</b>——深度测试一开，这些线段会被门面片元整条丢弃，表现为"准星对了但没有框"。
 * 关掉深度后轮廓恒可见；代价是它不会被门框正确遮挡，而这是原版选框本身就不做的取舍。
 *
 * <h2>为什么裂纹<b>先</b>画、选框<b>后</b>画</h2>
 * <p>两者对深度测试的要求正好相反：裂纹是<b>带纹理的方块面片</b>，必须参与深度测试，否则它会
 * 穿透门框、穿透挡在前面的方块，看上去像贴在屏幕上的贴纸；选框是<b>线框</b>，必须关掉深度测试
 * （理由见上一节）。把裂纹放在前面，{@code disableDepthTest()} 就只需要包住选框那一小段，
 * 且"关-恢复"成对出现在同一个方法里，不会出现"某条提前 return 把深度测试留在关闭状态"
 * 的隐患——那会让同一帧之后的所有渲染（包括别的模组的 HUD/世界层）都不做深度判定。
 * 这个顺序也与原版一致：原版的裂纹是区块渲染阶段画在方块上的，选框在其后由
 * {@code LevelRenderer#renderHitOutline} 补上。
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
            // 顺序不可交换：裂纹要深度测试，选框要关深度测试（见类注释）。
            renderBreaking(pose, target);
            renderOutline(pose, target, buffers);
        } finally {
            pose.popPose();
        }
    }

    /**
     * 画挖掘裂纹覆层（{@link CrossPortalBreakOverlay} 负责实际的贴图面片）。
     *
     * <p>阶段换算：{@link CrossPortalDigging#progressPercent()} 是 0..10，裂纹纹理是 0..9，
     * 所以先减 1 再显式夹到 {@code [0, 9]}。夹取而不是直接减：进度读数在"刚 FINISH 但
     * 会话尚未清账"的窗口里可能读到 10，减 1 得 9 尚在界内，但一旦将来进度口径变成
     * 0..11 或 0..100，未夹取的写法就会直接越界崩渲染线程。
     */
    private static void renderBreaking(PoseStack pose, CrossPortalPick.Target target) {
        int progress = CrossPortalDigging.progressPercent();
        if (!CrossPortalDigging.isActive() || progress <= 0) {
            // progress <= 0 = 还没挖动（第一 tick）。原版这个阶段也什么都不画，
            // 画 stage 0 会凭空给方块贴一层"已经挖了一下"的裂纹。
            return;
        }
        int stage = Math.min(MAX_BREAK_STAGE, Math.max(0, progress - 1));
        try {
            // 裂纹是面片，必须在深度测试开启的默认状态下画；上一帧若有人留下关闭状态，
            // 这里先纠正回来（与下面的 finally 成对，保证退出时仍是"开启"）。
            RenderSystem.enableDepthTest();
            CrossPortalBreakOverlay.render(pose, target, stage);
        } catch (RuntimeException broken) {
            // 渲染期异常绝不能冒回 LevelRenderer：一帧抛出去就是整块画面黑掉。
            // 这里刻意**不**作废拾取缓存：裂纹只是视觉层，而 invalidate 会让下一 tick
            // 目标变空、正在进行的挖掘会话被 ABORT 掉，代价远大于少画一层裂纹。
        } finally {
            RenderSystem.enableDepthTest();
        }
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
            RenderSystem.enableDepthTest();
            buffers.endBatch(RenderType.lines());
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
