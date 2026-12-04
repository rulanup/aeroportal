package com.aeroportal.client;

import com.aeroportal.portal.PortalTransform;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.SheetedDecalTextureGenerator;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.resources.model.ModelBakery;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.client.model.data.ModelData;
import org.joml.Quaterniond;
import org.joml.Quaternionf;
import org.joml.Vector3d;

/**
 * 隔门挖掘时，在<b>源世界</b>对应的镜像位置给挖掘者本人画一层原版的破坏裂纹。
 *
 * <h2>为什么必须自己画</h2>
 * <p>原版裂纹的唯一来源是 {@code LevelRenderer} 里的 {@code destructionProgress} 表：它由
 * {@code MultiPlayerGameMode.destroyProgress} 推进，而后者只在 {@code continueDestroyBlock}
 * 里被写。本模组把 {@code startAttack}/{@code continueAttack} 接管成「把挖掘请求发给服务端」，
 * 客户端 {@code destroyProgress} 于是<b>恒为 0</b>，{@code getDestroyStage()} 恒为 {@code -1}，
 * 原版那条绘制分支一次都不会进——表现就是"方块在掉耐久、屏幕上却毫无裂痕"。
 * 服务端的 {@code destroyBlockProgress} 包也救不了：它只发给目标维度里的玩家，挖掘者本人在
 * 源维度，收不到自己正在挖的那一格。
 *
 * <h2>为什么是"仿射分解"而不是逐顶点映射</h2>
 * <p>{@code BlockRenderDispatcher#renderBreakingTexture} 只按给定的 {@code PoseStack} 吐顶点，
 * 调用方拿不到顶点流，也就无法对每个顶点单独套 {@link PortalTransform#mapPosition}。
 * 好在这条映射本身就是仿射的（{@code PortalTransform} 的类注释钉住了
 * {@code M(p) = R·p + b}，{@code R} 即 {@link PortalTransform#rotationBetween}），
 * 于是把"远端世界坐标 → 源世界坐标"整段塞进 PoseStack 即可：
 * {@code P_src = R' · p_dst + b}，其中 {@code b = mapPosition(0)}。三次矩阵操作替代了逐顶点改写，
 * 而且与原版 {@code renderBreakingTexture} 的用法完全一致（原版也只是先 translate 到方块坐标再画）。
 *
 * <h2>为什么 consumer 必须包一层 {@link SheetedDecalTextureGenerator}</h2>
 * <p>裂纹贴图不是模型 UV：它要按方块<b>面朝向</b>选一张 sheet，再把顶点在方块局部空间里的
 * 位置当 UV 用。这一步只有 {@code SheetedDecalTextureGenerator} 会做（它拿传入 {@code Pose} 的
 * 逆矩阵把顶点还原回方块局部空间，再按法线主轴旋转）。直接拿
 * {@code crumblingBufferSource().getBuffer(...)} 当 consumer 写出去，UV 全是模型 UV，
 * 裂纹会糊成一片错位的纹理。注意它要求传入的 {@code Pose} 与 {@code renderBreakingTexture}
 * 收到的 {@code PoseStack} 是<b>同一个最终状态</b>——所以这里先构造好 {@code inner} 再取
 * {@code inner.last()}，不能提前取。
 *
 * <h2>异常绝不外抛</h2>
 * <p>本方法在 {@code LevelRenderer} 的渲染循环里被调用：一个 {@link RuntimeException} 冒出去
 * 就是整帧崩、画面黑掉。几何解析、远端区块、烘焙模型都可能给出坏数据，因此整段包在
 * {@code try/catch} 里，失败就当"这一帧没有裂纹"，并且<b>不清任何缓存</b>——裂纹是纯表现，
 * 不该反过来影响拾取/交互的判定。
 */
final class CrossPortalBreakOverlay {

    /** 渲染期异常被吞掉的次数（诊断用：有裂纹不出现时，先看这里是 0 还是持续增长）。 */
    private static volatile int suppressedFailures;

    private CrossPortalBreakOverlay() {
    }

    /**
     * 画一层裂纹覆层。
     *
     * @param pose   调用方的 {@code PoseStack}，<b>已 translate(-cameraPos)</b>（相机相对帧）。
     *               本方法只读它，不改动它。
     * @param target 当前穿门拾取目标；为 {@code null} 时什么都不做
     * @param stage  破坏阶段，原版语义 {@code 0..9}（{@code getDestroyStage()} 的取值域）；
     *               越界会被夹到 {@code [0, DESTROY_TYPES.size() - 1]}
     */
    static void render(PoseStack pose, CrossPortalPick.Target target, int stage) {
        if (pose == null || target == null) {
            return;
        }
        int stages = ModelBakery.DESTROY_TYPES.size();
        if (stages <= 0 || stage < 0) {
            // 只有「还没开始挖」（stage<0）才跳过。
            // 注意**不能**连 stage 0 一起跳：DESTROY_TYPES 的 0 号就是第一档裂纹，
            // 原版也是在 progress>0 时就画它。把 0 也跳过会让挖掘进度 1/10 的那一段
            // 完全没有视觉反馈，看上去像「按下去没反应」。
            return;
        }
        int clamped = Math.min(stage, stages - 1);
        BlockState state = target.remoteState();
        BlockPos remotePos = target.remotePos();
        if (state == null || remotePos == null || state.isAir()) {
            return;
        }
        // renderBreakingTexture 内部对非 MODEL 形状的方块直接 return（火、流体、箱子等实体渲染的方块）。
        // 这里提前判一次，免得白拿一个 buffer、白 flush 一次。
        if (state.getRenderShape() != RenderShape.MODEL) {
            return;
        }
        if (target.srcGeometry() == null || target.dstGeometry() == null) {
            return;
        }
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft == null) {
            return;
        }
        try {
            // 远端（出口侧）坐标 → 源世界坐标：线性部分取旋转，平移部分取"原点映射"的结果。
            // mapPosition 是仿射的，所以 M(p) = R'·p + b 对任意 p 都成立，取 p=0 即得 b。
            Quaterniond rotation = PortalTransform.rotationBetween(target.dstGeometry(), target.srcGeometry());
            Vector3d offset = PortalTransform.mapPosition(target.dstGeometry(), target.srcGeometry(),
                    new Vector3d(0.0, 0.0, 0.0));
            if (!isFinite(rotation) || !isFinite(offset)) {
                // 退化门（宽高为 0、基底不正交）会算出 NaN/Inf；画出来是整屏乱飞的三角形，直接放弃。
                return;
            }

            // 继承调用方的相机相对帧，再叠上"远端 → 源"的仿射映射，最后落到远端那一格的方块原点。
            PoseStack inner = new PoseStack();
            inner.last().pose().set(pose.last().pose());
            // 法线矩阵先继承、再在 mulPose 之后**重置成单位阵**。
            //
            // <p>这里有一个很容易踩反的点：{@code mulPose(rotation)} 会把法线矩阵也一起转过去，
            // 于是传给 {@link SheetedDecalTextureGenerator} 的 {@code normalInversePose} 变成 R 的逆。
            // 但该生成器拿到的顶点法线是<b>方块局部量</b>（{@code tesselateBlock} 不做变换），
            // 它乘法线矩阵只为抵消「相机 → 方块」那一层的逆；原版能对，是因为原版的 pose 只做平移，
            // 法线矩阵恒为单位阵。我们这里额外叠了旋转，若把旋转也带进法线矩阵，
            // {@code Direction.getNearest(invR·n)} 会选到<b>反面</b>的 sheet，UV 转向也跟着错。
            inner.last().normal().set(pose.last().normal());
            inner.translate(offset.x, offset.y, offset.z);
            inner.mulPose(new Quaternionf(rotation));
            inner.last().normal().identity();
            inner.translate(remotePos.getX(), remotePos.getY(), remotePos.getZ());

            RenderType type = ModelBakery.DESTROY_TYPES.get(clamped);
            MultiBufferSource.BufferSource buffers = minecraft.renderBuffers().crumblingBufferSource();
            VertexConsumer decal = new SheetedDecalTextureGenerator(buffers.getBuffer(type), inner.last(), 1.0F);
            try {
                // 视图必须取"远端方块视图"：目标区块可能根本没在本地加载，拿本地 Level 读同一格
                // 会读到空气，裂纹就成了空批次。
                BlockAndTintGetter view = RemoteViewFactory.create(target.remoteDimension());
                minecraft.getBlockRenderer().renderBreakingTexture(state, remotePos, view, inner, decal,
                        ModelData.EMPTY);
            } finally {
                // 原版只在 LevelRenderer 末尾统一 flush 一次（时机晚于本钩子），所以这里必须自己冲刷，
                // 否则顶点会留在 buffer 里等下一帧——裂纹就会"延迟一帧、且与其它门的批次混在一起"。
                buffers.endBatch(type);
            }
        } catch (RuntimeException broken) {
            // 渲染期异常绝不能冒回 LevelRenderer：一帧抛出去就是整块画面黑掉。
            // 也不作废拾取缓存——裂纹画不出来不影响"挖的是哪一格"的判定。
            suppressedFailures++;
        }
    }

    /** 被吞掉的渲染期异常次数（诊断用）。 */
    static int suppressedFailures() {
        return suppressedFailures;
    }

    private static boolean isFinite(Vector3d v) {
        return v != null && Double.isFinite(v.x) && Double.isFinite(v.y) && Double.isFinite(v.z);
    }

    private static boolean isFinite(Quaterniond q) {
        return q != null && Double.isFinite(q.x) && Double.isFinite(q.y) && Double.isFinite(q.z)
                && Double.isFinite(q.w);
    }
}
