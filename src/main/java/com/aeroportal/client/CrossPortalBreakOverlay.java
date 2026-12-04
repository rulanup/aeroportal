package com.aeroportal.client;

import com.aeroportal.AeroPortals;
import com.aeroportal.portal.PortalGeometry;
import com.aeroportal.portal.PortalTransform;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.SheetedDecalTextureGenerator;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.resources.model.ModelBakery;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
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
 * <h2>为什么还要自己判一次"镜像点在门的哪一侧"</h2>
 * <p>{@code CrossPortalPick} 解析出的 {@code srcGeometry}/{@code dstGeometry} 是门的<b>原始</b>几何，
 * 没有经过 {@link PortalGeometry#facing(Vector3d)} 归一化：{@code normal()} 的符号取决于门框
 * {@code axisW} 的选取方向，同一扇门换一条建门路径就可能整体反过来。而裂纹面片的位置完全由
 * {@code mapPosition(dst, src, …)} 决定——一旦镜像点落到门面的<b>玩家背侧</b>，它就在相机背后，
 * 会被近裁剪整片丢掉；表现与"这一帧什么都没画"一模一样，日志里也不会有任何异常，
 * 排查时极易被误判成"stage 没推进"或"区块没加载"。
 * 所以这里补一道防御：把远端方块中心映射回源帧，若它与眼睛相对门面的有符号距离<b>异号</b>，
 * 说明画了也是白画，直接返回（debug 开关下记一条 {@code flip-side}）。
 * 刻意不去改 {@code CrossPortalPick}：它同时被选框、点击判定与服务端复核消费，
 * 朝向归一化属于渲染层的自我防护，不该顺手改掉交互层的几何语义。
 *
 * <h2>异常绝不外抛</h2>
 * <p>本方法在 {@code LevelRenderer} 的渲染循环里被调用：一个 {@link RuntimeException} 冒出去
 * 就是整帧崩、画面黑掉。几何解析、远端区块、烘焙模型都可能给出坏数据，因此整段包在
 * {@code try/catch} 里，失败就当"这一帧没有裂纹"，并且<b>不清任何缓存</b>——裂纹是纯表现，
 * 不该反过来影响拾取/交互的判定。被吞掉的那一条会连同类名与消息前 80 字记进
 * {@link #lastFailure()}，让"裂纹不出现"能在调试行里直接看到原因，而不是只能盯着一个计数猜。
 */
final class CrossPortalBreakOverlay {

    /** 渲染期异常被吞掉的次数（诊断用：有裂纹不出现时，先看这里是 0 还是持续增长）。 */
    private static volatile int suppressedFailures;

    /**
     * 最近一次被吞异常的「类名 + 消息前 80 字」，从未失败过时为空串。
     *
     * <p>只有次数没有原因是没法排查的：{@code IndexOutOfBounds}（stage 越界）、
     * {@code NullPointerException}（远端视图缺数据）与 {@code IllegalStateException}
     * （批次已被别人 flush）修法完全不同，而它们都会让计数 +1。
     * 取前 80 字是因为消息里常带整段坐标/模型路径，原样塞进 HUD 调试行会把别的信息挤掉。
     */
    private static volatile String lastFailure = "";

    /**
     * 诊断开关：{@code -Daeroportal.crossPortalDebug=true}。
     *
     * <p>与 {@code CrossPortalDigging}/{@code CrossPortalDiggingService} 的开关同名同义——
     * 排查"隔门挖掘没裂纹"时必须能同时看到客户端会话、服务端各道闸与覆层自己的结论。
     * 常态关闭：这里的两种结论（背侧镜像、被吞异常）在真实游玩里都可能每帧触发。
     */
    private static final boolean DEBUG = Boolean.getBoolean("aeroportal.crossPortalDebug");

    /**
     * 本轮「镜像点落在背侧」是否已经记过日志。
     *
     * <p>渲染每帧都跑，不节流的话一次背侧判定就能把日志刷满，反而看不到别的信息；
     * 按"进入该状态记一条"处理，离开时复位，于是每次进出门的背侧都能各留一条痕迹。
     * 只在渲染线程读写（本类的 {@link #render} 与 {@link #facesEntrySide} 都只在渲染线程执行）。
     */
    private static boolean flipSideLogged;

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
        PortalGeometry srcGeometry = target.srcGeometry();
        PortalGeometry dstGeometry = target.dstGeometry();
        if (srcGeometry == null || dstGeometry == null) {
            return;
        }
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft == null) {
            return;
        }
        try {
            // 这里**不再**做「镜像点在门的哪一侧」的守卫。
            //
            // 那条守卫的判据是 srcGeometry.signedDistance(eye) 与 srcGeometry.signedDistance(镜像点) 异号，
            // 但 mapPosition 的局部 d 恰好是 -c（映射把「门后 d 格」映到「门前 d 格」），
            // 所以「命中在进入侧 ⇒ 镜像点必在另一侧」恒成立，异号是**正常情况**而不是异常。
            // 照那条判据写，任何一次成功的跨门拾取都会被判成「落在背侧」直接 return，
            // 结果是裂纹永远不画——比原来的深度遮挡更彻底地不可见。已删除。
            //
            // 真正需要保证的是「镜像点没有被近裁剪吃掉」，而这由深度处理（glDepthRange(0,0)）负责。

            // 远端（出口侧）坐标 → 源世界坐标：线性部分取旋转，平移部分取"原点映射"的结果。
            // mapPosition 是仿射的，所以 M(p) = R'·p + b 对任意 p 都成立，取 p=0 即得 b。
            Quaterniond rotation = PortalTransform.rotationBetween(dstGeometry, srcGeometry);
            Vector3d offset = PortalTransform.mapPosition(dstGeometry, srcGeometry,
                    new Vector3d(0.0, 0.0, 0.0));
            if (!isFinite(rotation) || !isFinite(offset)) {
                // 退化门（宽高为 0、基底不正交）会算出 NaN/Inf；画出来是整屏乱飞的三角形，直接放弃。
                return;
            }

            // 继承调用方的相机相对帧，再叠上"远端 → 源"的仿射映射，最后落到远端那一格的方块原点。
            PoseStack inner = new PoseStack();
            inner.last().pose().set(pose.last().pose());
            // 法线矩阵：先继承，mulPose 之后**重置成单位阵**。
            //
            // <p>这里曾经把理由写反了，留一笔免得再改回去：{@link SheetedDecalTextureGenerator}
            // 构造时取的是 {@code inverse(pose.pose())} 与 {@code inverse(pose.normal())}，而喂给它的
            // 顶点**已经**被 pose 变换过（{@code putBulkData} 用 {@code pose.pose()} 变换位置、
            // {@code applyBakedNormals} 用 {@code pose.normal()} 变换法线），所以生成器里那两次求逆
            // 正好把 pose 那一层<b>抵消</b>掉，顶点与法线回到方块局部空间，UV 才按方块局部坐标算得对。
            // 也就是说：即便这里保留 R，R 与 inverse(R) 相互抵消，sheet 的选择<b>并无差别</b>。
            // 所以 identity() 不是为了修 bug，只是把「传进生成器的法线就是方块局部法线」这条语义
            // 直接写在代码里，不必依赖那对抵消关系——将来若有人换成一条不经 pose 变换法线的
            // 渲染路径（直接 setNormal(float,float,float)），保留 R 就会把 sheet 选到反面。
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
            recordFailure(broken);
        }
    }

    /** 被吞掉的渲染期异常次数（诊断用）。 */
    public static int suppressedFailures() {
        return suppressedFailures;
    }

    /**
     * 最近一次被吞异常的「类名 + 消息前 80 字」；从未失败过时为空串（不是 {@code null}）。
     *
     * <p>供渲染调试行直接拼接，所以返回值恒非 {@code null}：调用方不必为"没有失败"多写一次判空。
     */
    public static String lastFailure() {
        return lastFailure;
    }

    /**
     * 镜像点是否与玩家同处门面的<b>进入侧</b>。
     *
     * <p>判据是两者相对门面的有符号距离是否同号（{@code PortalGeometry#signedDistance}：进入侧为正）。
     * 异号意味着映射回来的方块在玩家<b>背后</b>，整块面片都会被近裁剪丢掉——不是"画歪了"，
     * 而是"画了完全看不见"，所以直接放弃这一帧。
     *
     * <p>没有玩家时（世界刚卸载、相机是自由视角）<b>放行</b>而不是拒绝：判不了就维持改造前的行为，
     * 让裂纹照旧尝试绘制，避免把"取不到眼睛"变成"永远没裂纹"。
     *
     * @return {@code true} 表示可以继续画
     */
    private static boolean facesEntrySide(Minecraft minecraft, PortalGeometry srcGeometry, Vector3d mapped) {
        LocalPlayer player = minecraft.player;
        if (player == null) {
            return true;
        }
        Vec3 eyeVec = player.getEyePosition();
        Vector3d eye = new Vector3d(eyeVec.x, eyeVec.y, eyeVec.z);
        double eyeSide = srcGeometry.signedDistance(eye);
        double mappedSide = srcGeometry.signedDistance(mapped);
        // 乘积为负 = 严格异号。任一侧是 0（点正好落在门平面上）或 NaN（退化几何）时放行：
        // 这两种情况都不是"确定画不出来"，宁可多画一帧也不要凭一次浮点抖动把裂纹抹掉。
        if (eyeSide * mappedSide < 0.0) {
            noteFlipSide(eyeSide, mappedSide);
            return false;
        }
        // 离开背侧状态后复位，下一次再进去还能各留一条日志。
        flipSideLogged = false;
        return true;
    }

    /** 记一条 {@code flip-side}（只在 debug 开关下、且每次进入该状态只记一条）。 */
    private static void noteFlipSide(double eyeSide, double mappedSide) {
        if (!DEBUG || flipSideLogged) {
            return;
        }
        flipSideLogged = true;
        AeroPortals.LOGGER.info(
                "[cross-portal-break] flip-side eyeSide={} mappedSide={} (镜像点落在门面背侧，本帧不画裂纹)",
                eyeSide, mappedSide);
    }

    /** 记一次被吞的异常：计数、留原因，debug 开关下把首次出现的那条（含栈）打进日志。 */
    private static void recordFailure(RuntimeException broken) {
        suppressedFailures++;
        String described = describe(broken);
        // 只在"换了原因"时打日志：同一条异常每帧都抛时，不节流会把日志刷满。
        boolean changed = !described.equals(lastFailure);
        lastFailure = described;
        if (DEBUG && changed) {
            AeroPortals.LOGGER.info("[cross-portal-break] swallowed render failure #{}: {}",
                    suppressedFailures, described, broken);
        }
    }

    /** 「类名 + 消息前 80 字」；消息为空时只留类名，免得调试行里挂一个孤零零的冒号。 */
    private static String describe(RuntimeException broken) {
        String name = broken.getClass().getSimpleName();
        String message = broken.getMessage();
        if (message == null || message.isEmpty()) {
            return name;
        }
        return name + ": " + (message.length() > 80 ? message.substring(0, 80) : message);
    }

    private static boolean isFinite(Vector3d v) {
        return v != null && Double.isFinite(v.x) && Double.isFinite(v.y) && Double.isFinite(v.z);
    }

    private static boolean isFinite(Quaterniond q) {
        return q != null && Double.isFinite(q.x) && Double.isFinite(q.y) && Double.isFinite(q.z)
                && Double.isFinite(q.w);
    }
}
